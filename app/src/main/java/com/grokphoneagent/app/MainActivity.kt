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
import com.grokphoneagent.tools.OpType
import com.grokphoneagent.tools.Operation
import java.io.File
import java.util.Locale

/**
 * Minimal Step 2 UI. READ-only except one quarantine test button,
 * which still goes through PLAN -> approval dialog -> EXECUTE with
 * the plan's approval token, and offers rollback afterwards.
 * No DELETE_PERMANENT or UNINSTALL execution exists in this build.
 */
class MainActivity : Activity() {

    private lateinit var output: TextView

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
