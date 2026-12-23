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
 * Minimal Step 2/3 UI. READ-only except one quarantine test button,
 * which still goes through PLAN -> approval dialog -> EXECUTE with
 * the plan's approval token, and offers rollback afterwards.
 * Step 3 adds the duplicate finder: READ + PLAN only. Its plan
 * dialog has CANCEL only ("EXECUTE DISABLED IN STEP 3"); there is
 * deliberately no executePlan call path for real user files here.
 * No DELETE_PERMANENT or UNINSTALL execution exists in this build.
 */
class MainActivity : Activity() {

    private lateinit var output: TextView
    private lateinit var cancelScanButton: Button
    private lateinit var planAllButton: Button
    private lateinit var planOneButton: Button
    private lateinit var exportButton: Button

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
            text = "GrokPhoneAgent — Phone Tools"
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

    // ---- Step 3: duplicate finder (READ + PLAN only) ----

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
        text.appendLine("EXECUTE DISABLED IN STEP 3 — plan only, nothing will be moved.")
        text.appendLine()

        val maxGroupsShown = 50
        result.exactGroups.take(maxGroupsShown).forEachIndexed { index, group ->
            text.appendLine(
                "EXACT GROUP ${index + 1}: hash ${group.shortHash}…, count ${group.count}, " +
                    "size each ${formatBytes(group.sizeBytes)}, " +
                    "reclaimable ${formatBytes(group.reclaimableBytes)}"
            )
            for (file in group.files) {
                val role = if (file.path == group.keep.path) "KEEP (oldest)" else "QUARANTINE candidate"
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
     * Builds a real plan via PlanManager (keep-oldest, QUARANTINE
     * candidates) and shows totals/risks/rollback. Step 3: CANCEL
     * only — deliberately no execute path for real user files.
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
            val tools = AndroidPhoneTools(this)
            val operations = DuplicateFinder.quarantineOperations(groups)
            val plan: Plan = tools.createPlan(operations)
            val keepLines = groups.take(10).joinToString("\n") { group ->
                "KEEP (oldest): ${group.keep.path}"
            }
            val moreKeeps = if (groups.size > 10) {
                "\n…and ${groups.size - 10} more KEEP files (see audit log)"
            } else {
                ""
            }
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("Quarantine plan — $scopeLabel")
                    .setMessage(
                        "Items (quarantine candidates): ${plan.totalItems}\n" +
                            "Total bytes: ${plan.totalBytes} (${formatBytes(plan.totalBytes)})\n" +
                            "Rollback possible: ${plan.rollbackPossible}\n" +
                            "Risks: ${if (plan.risks.isEmpty()) "none" else plan.risks.joinToString("; ")}\n\n" +
                            keepLines + moreKeeps + "\n\n" +
                            "EXECUTE DISABLED IN STEP 3\n" +
                            "This plan will NOT run. No real file will be moved, " +
                            "quarantined or deleted in Step 3."
                    )
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }.start()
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
            val report = DuplicateFinder.buildAuditReport(scan, deviceDescription)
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
