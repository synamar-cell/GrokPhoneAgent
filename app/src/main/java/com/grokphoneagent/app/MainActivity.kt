package com.grokphoneagent.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.grokphoneagent.launcher.AppCategorizer
import com.grokphoneagent.tools.DuplicateExecutor
import com.grokphoneagent.tools.DuplicateFinder
import com.grokphoneagent.tools.OpType
import com.grokphoneagent.tools.Operation
import com.grokphoneagent.tools.Plan
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal Step 2/3/4 UI. READ-only except the quarantine test and,
 * from Step 4, ONE exact-duplicate group at a time: approval dialog
 * (KEEP/candidate paths, destination, risks, rollback) -> re-hash
 * abort check -> quarantine candidates only -> verify -> history
 * with rollback. All-groups stays plan-only; REVIEW_REQUIRED never
 * executes. No DELETE_PERMANENT or UNINSTALL exists in this build.
 */
class MainActivity : Activity() {

    private lateinit var output: TextView
    private lateinit var cancelScanButton: Button
    private lateinit var planAllButton: Button
    private lateinit var planOneButton: Button
    private lateinit var exportButton: Button
    private lateinit var opacityButton: Button

    private val scanCancelRequested = AtomicBoolean(false)
    @Volatile private var scanning = false
    @Volatile private var lastScan: DuplicateFinder.DuplicateScanResult? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        layout.addView(TextView(this).apply {
            text = "Saarthi Phone Agent — Phone Tools"
            textSize = 20f
        })
        layout.addView(TextView(this).apply {
            text = "READ -> PLAN -> EXECUTE -> VERIFY -> AUDIT\n" +
                "Delete = quarantine first. Nothing executes without approval."
            textSize = 14f
        })
        layout.addView(button("Request Storage Access") { requestStorageAccess() })
        layout.addView(button("Open Accessibility Settings") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        layout.addView(button("Run READ Audit") { runReadAudit() })
        layout.addView(button("Quarantine Test (with approval)") { quarantineTest() })
        layout.addView(button("FIND EXACT DUPLICATES") { findDuplicates() })
        cancelScanButton = button("Cancel Scan") {
            scanCancelRequested.set(true)
            output.text = "Cancelling scan…"
        }.apply { isEnabled = false }
        layout.addView(cancelScanButton)
        planAllButton = button("CREATE QUARANTINE PLAN (all groups)") {
            lastScan?.let { showDuplicatePlan(it.exactGroups, "all ${it.exactGroups.size} exact groups") }
        }.apply { isEnabled = false }
        layout.addView(planAllButton)
        planOneButton = button("CREATE QUARANTINE PLAN (one group)") { chooseGroupForPlan() }
            .apply { isEnabled = false }
        layout.addView(planOneButton)
        exportButton = button("Export Audit Log (.txt)") { exportAuditLog() }
            .apply { isEnabled = false }
        layout.addView(exportButton)
        layout.addView(button("TRANSACTION HISTORY / ROLLBACK") { showTransactionHistory() })
        layout.addView(button("EXPORT APP FOLDERS") { exportAppFolders() })
        layout.addView(button("SAARTHI GROUPS") {
            startActivity(Intent(this, LauncherActivity::class.java))
        })
        opacityButton = button("") { cycleCardOpacity() }
        layout.addView(opacityButton)
        refreshOpacityButton()
        output = TextView(this).apply {
            text = "Grant storage access, enable the accessibility service, " +
                "then Run READ Audit."
            textSize = 14f
            setTextIsSelectable(true)
        }
        layout.addView(output)

        setContentView(ScrollView(this).apply {
            addView(
                layout,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        })
    }

    /**
     * Step 7.1: export every launcher folder (count, label +
     * package, Other complete) to Download for rule tuning.
     * Same loader/categorizer as the launcher home.
     */
    private fun exportAppFolders() {
        output.text = "Exporting app folders\u2026"
        Thread {
            val apps = LauncherAppLoader.load(this, withIcons = false)
                .map { it.info }
            val overrides = LauncherAppLoader.overrideStore().load()
            val text = AppCategorizer.auditText(apps, overrides)
            val audit = AppCategorizer.audit(apps, overrides)
            val download = LauncherAppLoader.downloadDir()
            val file = File(download, LauncherActivity.AUDIT_FILE_NAME)
            val saved = try {
                download?.mkdirs()
                file.writeText(text)
                true
            } catch (e: Exception) {
                false
            }
            runOnUiThread {
                output.text = if (saved) {
                    "App folders exported: Download/${file.name}\n" +
                        audit.line() +
                        "\nShare this file for categorizer rule tuning."
                } else {
                    "Export failed \u2014 grant all-files access first " +
                        "(Request Storage Access), then retry."
                }
                toast(
                    if (saved) "Exported Download/${file.name}"
                    else "Export failed"
                )
            }
        }.start()
    }

    /** Folder card opacity: Solid (default) / Medium / Transparent. */
    private fun refreshOpacityButton() {
        val opacity = LauncherAppLoader.settingsStore().loadOpacity()
        opacityButton.text = "Folder card opacity: ${opacity.label} (tap to change)"
    }

    private fun cycleCardOpacity() {
        val store = LauncherAppLoader.settingsStore()
        val next = store.loadOpacity().next()
        val saved = store.saveOpacity(next)
        refreshOpacityButton()
        toast(
            if (saved) "Folder cards: ${next.label}"
            else "Could not save \u2014 grant all-files access first"
        )
    }

    private fun button(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }

    private fun requestStorageAccess() {
        if (Environment.isExternalStorageManager()) {
            toast("All-files access already granted")
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        }
    }

    private fun runReadAudit() {
        output.text = "Running READ audit…"
        Thread {
            val tools = AndroidPhoneTools(this)
            val report = StringBuilder()

            val device = tools.getDeviceInfo()
            report.appendLine("Device: ${device?.manufacturer} ${device?.model}")
            report.appendLine("Android: ${device?.androidVersion} (SDK ${device?.sdkInt})")

            val storage = tools.getStorageInfo()
            if (storage != null) {
                report.appendLine(
                    "Storage: ${formatBytes(storage.freeBytes)} free / " +
                        "${formatBytes(storage.totalBytes)} total"
                )
            } else {
                report.appendLine("Storage: unavailable")
            }
            report.appendLine(
                "All-files access: " +
                    if (Environment.isExternalStorageManager()) "granted" else "NOT granted"
            )
            report.appendLine(
                "Accessibility service: " +
                    if (PhoneAccessibilityService.instance != null) "enabled" else "NOT enabled"
            )

            val apps = tools.listApps(includeSystem = true)
            if (apps == null) {
                report.appendLine("Apps: unavailable (package visibility not effective)")
            } else {
                val systemCount = apps.count { it.isSystem }
                report.appendLine("Apps: ${apps.size} total ($systemCount system)")
            }

            report.appendLine()
            report.appendLine("Top 20 large files (Download + Documents):")
            val largeFiles = topLargeFiles()
            if (largeFiles == null) {
                report.appendLine(
                    "Not accessible — grant all-files access first " +
                        "(Request Storage Access)."
                )
            } else if (largeFiles.isEmpty()) {
                report.appendLine("No files found in Download/Documents.")
            } else {
                largeFiles.forEach { file ->
                    report.appendLine("${formatBytes(file.length())}  ${file.absolutePath}")
                }
            }

            runOnUiThread { output.text = report.toString() }
        }.start()
    }

    /** Null when neither folder is readable; never invented entries. */
    private fun topLargeFiles(): List<File>? {
        val roots = listOf(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        )
        if (roots.none { it != null && it.canRead() }) return null
        return roots.filterNotNull()
            .filter { it.canRead() }
            .flatMap { root ->
                root.walkTopDown()
                    .onEnter { dir -> dir.canRead() }
                    .filter { it.isFile }
                    .toList()
            }
            .sortedByDescending { it.length() }
            .take(20)
    }

    private fun quarantineTest() {
        Thread {
            val tools = AndroidPhoneTools(this)
            val testDir = getExternalFilesDir(null) ?: filesDir
            val testFile = File(testDir, "grok-quarantine-test-${System.currentTimeMillis()}.txt")
            testFile.writeText("GrokPhoneAgent quarantine test file. Safe to quarantine and roll back.\n")
            val plan = tools.createPlan(
                listOf(Operation(OpType.QUARANTINE, sourcePath = testFile.absolutePath))
            )
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("Approve quarantine plan?")
                    .setMessage(
                        "File: ${testFile.absolutePath}\n" +
                            "Plan / Transaction ID: ${plan.id}\n" +
                            "Items: ${plan.totalItems}\n" +
                            "Bytes: ${plan.totalBytes}\n" +
                            "Rollback possible: ${plan.rollbackPossible}\n" +
                            "Risks: ${if (plan.risks.isEmpty()) "none" else plan.risks.joinToString("; ")}"
                    )
                    .setNegativeButton("Cancel") { _, _ ->
                        output.text = "Quarantine test cancelled. Test file left at ${testFile.absolutePath}"
                    }
                    .setPositiveButton("Approve & Execute") { _, _ ->
                        Thread {
                            val transaction = tools.executePlan(plan.id, plan.approvalToken)
                            val result = transaction.results.firstOrNull()
                            val verified = tools.verifyTransaction(transaction.id)
                            runOnUiThread {
                                output.text =
                                    "Transaction ${transaction.id}\n" +
                                        "Status: ${transaction.status}\n" +
                                        "Result: ${result?.message}\n" +
                                        "Quarantined to: ${result?.outputPath}\n" +
                                        "Verified: $verified"
                                AlertDialog.Builder(this)
                                    .setTitle("Quarantine done")
                                    .setMessage("Roll back (restore the test file) now?")
                                    .setNegativeButton("Keep quarantined", null)
                                    .setPositiveButton("Roll back") { _, _ ->
                                        Thread {
                                            val rollback = tools.rollbackTransaction(transaction.id)
                                            runOnUiThread {
                                                output.text =
                                                    "Rollback: ${rollback.status}\n${rollback.message}\n" +
                                                        "Test file restored: ${testFile.exists()}"
                                            }
                                        }.start()
                                    }
                                    .show()
                            }
                        }.start()
                    }
                    .show()
            }
        }.start()
    }

    // ---- Step 3/4: duplicate finder; Step 4 one-group EXECUTE ----

    private fun findDuplicates() {
        if (scanning) {
            toast("Scan already running")
            return
        }
        if (!Environment.isExternalStorageManager()) {
            output.text = "Duplicate scan needs all-files access so results are complete, " +
                "not partial. Tap Request Storage Access, grant it, then FIND EXACT DUPLICATES again."
            return
        }
        val roots = listOf(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        ).filterNotNull()
        val readableRoots = roots.filter { it.canRead() }
        if (readableRoots.isEmpty()) {
            output.text = "Download/Documents are not accessible on this device. " +
                "No scan was run; nothing was guessed."
            return
        }

        scanning = true
        scanCancelRequested.set(false)
        cancelScanButton.isEnabled = true
        planAllButton.isEnabled = false
        planOneButton.isEnabled = false
        exportButton.isEnabled = false
        output.text = "Scanning Download + Documents recursively " +
            "(skipping Android/data, .grok_quarantine, files < 1 MB)…"

        Thread {
            var lastProgressUpdate = 0L
            val result = DuplicateFinder.scan(
                roots = readableRoots,
                isCancelled = { scanCancelRequested.get() },
                onProgress = { phase, scanned, hashed, path ->
                    val now = System.currentTimeMillis()
                    if (now - lastProgressUpdate >= 300L) {
                        lastProgressUpdate = now
                        runOnUiThread {
                            output.text = when (phase) {
                                DuplicateFinder.ScanPhase.SCANNING ->
                                    "Scanning… $scanned files seen\n${path ?: ""}"
                                DuplicateFinder.ScanPhase.HASHING ->
                                    "Hashing size collisions only… $hashed hashed " +
                                        "($scanned files scanned)\n${path ?: ""}"
                            }
                        }
                    }
                }
            )
            lastScan = result
            runOnUiThread {
                scanning = false
                cancelScanButton.isEnabled = false
                val hasGroups = result.exactGroups.isNotEmpty()
                planAllButton.isEnabled = hasGroups
                planOneButton.isEnabled = hasGroups
                exportButton.isEnabled = true
                output.text = renderScanResult(result)
            }
        }.start()
    }

    private fun renderScanResult(result: DuplicateFinder.DuplicateScanResult): String {
        val text = StringBuilder()
        if (result.cancelled) {
            text.appendLine("⚠️ Scan CANCELLED — results below are PARTIAL, not complete.")
        }
        text.appendLine(
            "Scanned ${result.scannedCount} files " +
                "(${result.eligibleCount} >= 1 MB, ${result.hashedCount} hashed — size collisions only)."
        )
        text.appendLine(
            "Exact duplicate groups: ${result.exactGroups.size}; " +
                "reclaimable if keep 1 per group: ${formatBytes(result.totalReclaimableBytes)} " +
                "(${result.totalReclaimableBytes} bytes)."
        )
        text.appendLine("Step 6: EXECUTE enabled for ONE exact group at a time (approval + re-hash). ALL GROUPS plan is plan-only. REVIEW_REQUIRED never executes.")
        text.appendLine()

        val maxGroupsShown = 50
        result.exactGroups.take(maxGroupsShown).forEachIndexed { index, group ->
            text.appendLine(
                "EXACT GROUP ${index + 1}: hash ${group.shortHash}…, count ${group.count}, " +
                    "size each ${formatBytes(group.sizeBytes)}, " +
                    "reclaimable ${formatBytes(group.reclaimableBytes)}"
            )
            if (!group.executable) {
                text.appendLine("  ${group.blockedReason}")
            }
            for (file in group.files) {
                val role = if (file.path == group.keep.path) "KEEP (preferred copy)" else "QUARANTINE candidate"
                text.appendLine("  [$role] ${file.path}")
            }
            text.appendLine()
        }
        if (result.exactGroups.size > maxGroupsShown) {
            text.appendLine(
                "…and ${result.exactGroups.size - maxGroupsShown} more exact groups " +
                    "(export the audit log for the full list)."
            )
            text.appendLine()
        }

        if (result.reviewRequiredGroups.isNotEmpty()) {
            text.appendLine("REVIEW_REQUIRED (similar, NOT exact — never auto-quarantined):")
            val maxReviewShown = 20
            result.reviewRequiredGroups.take(maxReviewShown).forEachIndexed { index, group ->
                text.appendLine("REVIEW GROUP ${index + 1}: ${group.reason}")
                for (file in group.files) {
                    text.appendLine("  [REVIEW_REQUIRED] ${formatBytes(file.sizeBytes)}  ${file.path}")
                }
            }
            if (result.reviewRequiredGroups.size > maxReviewShown) {
                text.appendLine(
                    "…and ${result.reviewRequiredGroups.size - maxReviewShown} more review groups " +
                        "(see exported audit log)."
                )
            }
        }
        return text.toString()
    }

    private fun chooseGroupForPlan() {
        val scan = lastScan ?: return
        if (scan.exactGroups.isEmpty()) return
        val labels = scan.exactGroups.mapIndexed { index, group ->
            "Group ${index + 1}: ${group.shortHash}… ×${group.count}, " +
                "${formatBytes(group.sizeBytes)} each, reclaim ${formatBytes(group.reclaimableBytes)}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("CREATE QUARANTINE PLAN — pick one group")
            .setItems(labels) { _, which ->
                showDuplicatePlan(listOf(scan.exactGroups[which]), "group ${which + 1}")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Step 4 plan dialog. ONE group: full KEEP/candidate paths,
     * items, bytes, exact quarantine destination, risks, rollback
     * note, CANCEL + APPROVE QUARANTINE (Cancel only when the group
     * is REVIEW_REQUIRED/blocked). ALL groups: plan-only, Cancel
     * only — execution is one group at a time in Step 4.
     */
    private fun showDuplicatePlan(
        groups: List<DuplicateFinder.ExactDuplicateGroup>,
        scopeLabel: String
    ) {
        if (groups.isEmpty()) {
            toast("No exact duplicate groups to plan")
            return
        }
        Thread {
            val executor = AndroidPhoneTools.duplicateExecutor(this)
            val single = groups.size == 1
            val duplicatePlan = if (single) {
                executor.createGroupPlan(groups.single(), scopeLabel)
            } else {
                executor.createAllGroupsPlan(groups, scopeLabel)
            }
            val plan = duplicatePlan.plan
            val message = StringBuilder()
            if (single) {
                val group = groups.single()
                message.appendLine("Group hash: ${group.sha256}")
                message.appendLine("KEEP (never moved): ${group.keep.path}")
                message.appendLine("QUARANTINE candidates:")
                group.candidates.forEach { message.appendLine("  ${it.path}") }
            } else {
                val blocked = groups.count { !it.executable }
                groups.take(10).forEach { group ->
                    message.appendLine("KEEP (never moved): ${group.keep.path}")
                }
                if (groups.size > 10) {
                    message.appendLine("…and ${groups.size - 10} more KEEP files (see audit log)")
                }
                if (blocked > 0) {
                    message.appendLine(
                        "$blocked REVIEW_REQUIRED group(s) excluded from this plan " +
                            "(temp/hidden KEEP — never executable)."
                    )
                }
            }
            message.appendLine("Items (quarantine candidates): ${plan.totalItems}")
            message.appendLine("Total bytes: ${plan.totalBytes} (${formatBytes(plan.totalBytes)})")
            message.appendLine("Plan / Transaction ID: ${duplicatePlan.transactionId}")
            message.appendLine("Quarantine destination: ${duplicatePlan.quarantineDestination}")
            message.appendLine(
                "Risks: ${if (plan.risks.isEmpty()) "none" else plan.risks.joinToString("; ")}"
            )
            message.appendLine(
                "Rollback: ${if (plan.rollbackPossible) "possible" else "NOT possible"} — " +
                    "candidates move to quarantine with manifest.json and can be restored " +
                    "from TRANSACTION HISTORY. Nothing is permanently deleted."
            )
            if (!duplicatePlan.executable) {
                message.appendLine()
                message.appendLine(duplicatePlan.blockedReason ?: "Not executable.")
                message.appendLine("No file will be moved.")
            }
            runOnUiThread {
                val dialog = AlertDialog.Builder(this)
                    .setTitle("Quarantine plan — $scopeLabel")
                    .setMessage(message.toString())
                    .setNegativeButton("CANCEL", null)
                if (single && duplicatePlan.executable) {
                    dialog.setPositiveButton("APPROVE QUARANTINE") { _, _ ->
                        executeDuplicatePlan(executor, duplicatePlan)
                    }
                }
                dialog.show()
            }
        }.start()
    }

    /** Approved one-group execution: re-hash, move, verify, report. */
    private fun executeDuplicatePlan(
        executor: DuplicateExecutor,
        duplicatePlan: DuplicateExecutor.DuplicatePlan
    ) {
        output.text = "Re-hashing KEEP + candidates, then quarantining…"
        Thread {
            val report = executor.execute(duplicatePlan, approved = true)
            val text = StringBuilder()
            text.appendLine("Transaction ${report.transactionId}")
            text.appendLine("Status: ${report.status}")
            text.appendLine(report.message)
            if (report.checks.isNotEmpty()) {
                text.appendLine()
                text.appendLine("VERIFY checks:")
                report.checks.forEach { check ->
                    text.appendLine("  ${check.name}: ${check.passed} (${check.detail})")
                }
            }
            // Step 5: scan is stale after EXECUTE — summary requires
            // re-scan and stale plan buttons stay disabled.
            val postExecute = executor.postExecuteState(report)
            text.appendLine()
            text.appendLine(postExecute.summaryText)
            runOnUiThread {
                output.text = text.toString()
                planAllButton.isEnabled = postExecute.planButtonsEnabled
                planOneButton.isEnabled = postExecute.planButtonsEnabled
            }
        }.start()
    }

    /**
     * Step 6: history rebuilt from `.grok_quarantine/<id>/manifest.json`
     * (shared storage), so it survives uninstall/reinstall. Orphan
     * folders are listed for inspection only — never auto-deleted,
     * never auto-rolled back, no guessed restore path.
     */
    private fun showTransactionHistory() {
        Thread {
            val executor = AndroidPhoneTools.duplicateExecutor(this)
            val history = executor.history()
            val orphans = executor.orphanedFolders()
            val summary = executor.historySummary()
            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            val text = StringBuilder()
            // Step 6 summary header (rebuilt; existing folders never 0).
            text.appendLine("TRANSACTION HISTORY SUMMARY")
            text.appendLine("COMPLETED transactions: ${summary.completedCount}")
            text.appendLine("ROLLED_BACK transactions: ${summary.rolledBackCount}")
            text.appendLine("ORPHANED folders (no manifest, status unknown): ${summary.orphanedCount}")
            text.appendLine("Candidates/files in quarantine: ${summary.candidatesInQuarantine}")
            text.appendLine(
                "Bytes in quarantine: ${summary.bytesInQuarantine} " +
                    "(${formatBytes(summary.bytesInQuarantine)})"
            )
            text.appendLine(
                "Oldest transaction: " +
                    (summary.oldestTransactionEpochMs?.let {
                        dateFormat.format(Date(it))
                    } ?: "none")
            )
            text.appendLine()
            if (history.isEmpty() && orphans.isEmpty()) {
                text.appendLine("No duplicate transactions yet.")
            } else if (history.isNotEmpty()) {
                text.appendLine("Transaction history (newest first):")
                history.forEach { record ->
                    text.appendLine()
                    text.appendLine("ID: ${record.id}")
                    text.appendLine("Time: ${dateFormat.format(Date(record.timeEpochMs))}")
                    text.appendLine("Group hash: ${record.groupSha256}")
                    text.appendLine(
                        "Items: ${record.items}, bytes: ${record.bytes} " +
                            "(${formatBytes(record.bytes)}), status: ${record.status}"
                    )
                    text.appendLine("KEEP: ${record.keepPath}")
                    record.candidatePaths.forEach {
                        text.appendLine("Candidate: $it")
                    }
                    text.appendLine("Quarantine: ${record.quarantineDir}")
                    if (record.message != null) text.appendLine(record.message)
                }
            }
            if (orphans.isNotEmpty()) {
                text.appendLine()
                text.appendLine(
                    "ORPHANED / RECOVERABLE folders (no valid manifest — " +
                        "never auto-deleted, never auto-rolled back):"
                )
                orphans.forEach { orphan ->
                    text.appendLine()
                    text.appendLine("ORPHANED ID: ${orphan.transactionId}")
                    text.appendLine("Folder: ${orphan.dir.absolutePath}")
                    text.appendLine(
                        "Files: ${orphan.files.size}, bytes: ${orphan.bytesInQuarantine} " +
                            "(${formatBytes(orphan.bytesInQuarantine)}), status: unknown"
                    )
                    text.appendLine(
                        "Oldest (folder/file modified): " +
                            (orphan.oldestEpochMs?.let { dateFormat.format(Date(it)) } ?: "unknown")
                    )
                    text.appendLine("Reason: ${orphan.orphanReason}")
                    orphan.files.forEach { file ->
                        text.appendLine("  ${formatBytes(file.length())}  ${file.absolutePath}")
                    }
                }
            }
            val rollbackable = history.filter { executor.canRollback(it) }
            runOnUiThread {
                output.text = text.toString()
                if (rollbackable.isNotEmpty() || orphans.isNotEmpty()) {
                    val labels = (
                        rollbackable.map { record ->
                            "ROLLBACK ${record.id.take(8)}… ${record.status}, " +
                                "${record.items} item(s), ${formatBytes(record.bytes)}, " +
                                dateFormat.format(Date(record.timeEpochMs))
                        } + orphans.map { orphan ->
                            "VIEW ORPHAN ${orphan.transactionId.take(8)}… " +
                                "${orphan.files.size} file(s), " +
                                formatBytes(orphan.bytesInQuarantine) +
                                " (no manifest — inspect only)"
                        }
                        ).toTypedArray()
                    AlertDialog.Builder(this)
                        .setTitle("Rollback a transaction, or view an orphan?")
                        .setItems(labels) { _, which ->
                            if (which < rollbackable.size) {
                                confirmRollback(executor, rollbackable[which].id)
                            } else {
                                showOrphanDetail(orphans[which - rollbackable.size])
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
        }.start()
    }

    /** Orphan inspection only: files shown, NO restore/delete action. */
    private fun showOrphanDetail(
        orphan: com.grokphoneagent.tools.QuarantineManager.QuarantineFolder
    ) {
        val message = StringBuilder()
        message.appendLine("ORPHANED / RECOVERABLE — status unknown")
        message.appendLine("ID: ${orphan.transactionId}")
        message.appendLine("Folder: ${orphan.dir.absolutePath}")
        message.appendLine("Reason: ${orphan.orphanReason}")
        message.appendLine(
            "Files: ${orphan.files.size}, bytes: ${orphan.bytesInQuarantine} " +
                "(${formatBytes(orphan.bytesInQuarantine)})"
        )
        orphan.files.forEach { file ->
            message.appendLine("  ${formatBytes(file.length())}  ${file.absolutePath}")
        }
        message.appendLine()
        message.appendLine(
            "Without manifest.json the original paths are unknown, so " +
                "no automatic restore is offered and no restore path is " +
                "guessed. Nothing here is auto-deleted or auto-rolled back. " +
                "Files stay exactly where they are."
        )
        AlertDialog.Builder(this)
            .setTitle("Orphaned quarantine folder")
            .setMessage(message.toString())
            .setPositiveButton("Close", null)
            .show()
    }

    private fun confirmRollback(executor: DuplicateExecutor, transactionId: String) {
        AlertDialog.Builder(this)
            .setTitle("Roll back transaction?")
            .setMessage(
                "Restore quarantined candidates to their original paths?\n" +
                    "Transaction: $transactionId\n" +
                    "Rollback refuses if a destination already exists, " +
                    "and verifies hashes after restoring."
            )
            .setNegativeButton("CANCEL", null)
            .setPositiveButton("ROLLBACK") { _, _ ->
                Thread {
                    val report = executor.rollback(transactionId)
                    val text = StringBuilder()
                    text.appendLine("Rollback transaction ${report.transactionId}")
                    text.appendLine("Status: ${report.status}")
                    text.appendLine(report.message)
                    report.checks.forEach { check ->
                        text.appendLine("  ${check.name}: ${check.passed}")
                    }
                    runOnUiThread { output.text = text.toString() }
                }.start()
            }
            .show()
    }

    private fun exportAuditLog() {
        val scan = lastScan
        if (scan == null) {
            toast("Run FIND EXACT DUPLICATES first")
            return
        }
        Thread {
            val tools = AndroidPhoneTools(this)
            val device = tools.getDeviceInfo()
            val deviceDescription = device?.let {
                "${it.manufacturer} ${it.model}, Android ${it.androidVersion} (SDK ${it.sdkInt})"
            }
            val executor = AndroidPhoneTools.duplicateExecutor(this)
            val auditText = AndroidPhoneTools.auditLogFile(this)
                .let { if (it.exists()) it.readText() else "" }
            val historyText = executor.history().joinToString("\n") { record ->
                "${record.id} ${record.status} group=${record.groupSha256} " +
                    "items=${record.items} bytes=${record.bytes} keep=${record.keepPath} " +
                    "candidates=${record.candidatePaths.joinToString(",")}"
            }
            val report = DuplicateFinder.buildAuditReport(scan, deviceDescription) +
                "\nTransaction history:\n" + historyText +
                "\n\nAudit log (PLAN_CREATED/APPROVED/REHASH_OK/ABORT/MOVED/VERIFIED/ROLLED_BACK):\n" +
                auditText
            val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val fileName = "grokphoneagent-duplicates-$timestamp.txt"
            val downloadDir =
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val targetDir = when {
                downloadDir != null && downloadDir.canWrite() -> downloadDir
                else -> getExternalFilesDir(null) ?: filesDir
            }
            val reportFile = File(targetDir, fileName)
            val saved = try {
                reportFile.writeText(report)
                true
            } catch (e: Exception) {
                false
            }
            runOnUiThread {
                if (saved) {
                    output.text = "Audit log saved (no file contents):\n${reportFile.absolutePath}\n\n" +
                        renderScanResult(scan)
                } else {
                    output.text = "Could not save audit log file; sharing the report text instead."
                }
                // Share the report text directly (no FileProvider /
                // AndroidX needed). Very large reports share a summary
                // pointing at the saved .txt to stay under intent limits.
                val shareText = if (report.length <= 50_000) {
                    report
                } else {
                    "GrokPhoneAgent duplicate audit: ${scan.exactGroups.size} exact groups, " +
                        "${formatBytes(scan.totalReclaimableBytes)} reclaimable. " +
                        "Full report saved at ${reportFile.absolutePath}"
                }
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, fileName)
                    putExtra(Intent.EXTRA_TEXT, shareText)
                }
                try {
                    startActivity(Intent.createChooser(shareIntent, "Share audit log"))
                } catch (e: Exception) {
                    toast("No app available to share the audit log")
                }
            }
        }.start()
    }


    private fun formatBytes(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        return String.format(Locale.US, "%.1f %s", value, units[unit])
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
