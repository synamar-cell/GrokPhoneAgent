package com.grokphoneagent.app

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.grokphoneagent.tools.AppEntry
import com.grokphoneagent.tools.AuditLog
import com.grokphoneagent.tools.DuplicateExecutor
import com.grokphoneagent.tools.TransactionStore
import com.grokphoneagent.tools.DeviceInfo
import com.grokphoneagent.tools.LocalPhoneTools
import com.grokphoneagent.tools.OpResult
import com.grokphoneagent.tools.OpStatus
import com.grokphoneagent.tools.Operation
import com.grokphoneagent.tools.PermissionGuards
import com.grokphoneagent.tools.PlanManager
import com.grokphoneagent.tools.QuarantineManager
import com.grokphoneagent.tools.ScreenSnapshot
import com.grokphoneagent.tools.StorageInfo
import com.grokphoneagent.tools.UiActionGuard
import java.io.File

/**
 * Android implementation of PhoneTools (Step 2).
 *
 * File reads/plans/execution reuse the v1 pure-Kotlin core
 * ([LocalPhoneTools] + [PlanManager] + [QuarantineManager]).
 * Device/storage/app/screen reads come from the real Android APIs.
 * Anything the device will not reveal returns null / FAILED with a
 * reason — state is never fabricated.
 *
 * Quarantine base: the external storage root (`/.grok_quarantine/`)
 * when all-files access is granted, otherwise the app-specific
 * external files directory, so the quarantine test still works
 * before the user grants MANAGE_EXTERNAL_STORAGE.
 */
class AndroidPhoneTools(context: Context) : LocalPhoneTools(
    planManager = PlanManager(QuarantineManager(quarantineBaseDir(context))),
    storageRoot = Environment.getExternalStorageDirectory()
) {
    private val appContext: Context = context.applicationContext

    override fun getDeviceInfo(): DeviceInfo = DeviceInfo(
        manufacturer = Build.MANUFACTURER,
        model = Build.MODEL,
        androidVersion = Build.VERSION.RELEASE ?: "unknown",
        sdkInt = Build.VERSION.SDK_INT
    )

    override fun getStorageInfo(): StorageInfo? {
        val path = Environment.getExternalStorageDirectory()?.path ?: return null
        val stat = StatFs(path)
        val total = stat.totalBytes
        val free = stat.availableBytes
        if (total <= 0L) return null
        return StorageInfo(totalBytes = total, freeBytes = free, usedBytes = total - free)
    }

    /**
     * PackageManager app list. Returns null (honest "unavailable")
     * when full package visibility is not in effect — i.e.
     * QUERY_ALL_PACKAGES is not declared, or Android still only lets
     * us see ourselves — rather than presenting a partial list as
     * complete. Size is the base APK length; lastUsed stays null
     * because it needs usage-access permission, which Step 2 does
     * not request.
     */
    override fun listApps(includeSystem: Boolean): List<AppEntry>? {
        val packageManager = appContext.packageManager
        val declared = try {
            val info = packageManager.getPackageInfo(
                appContext.packageName,
                PackageManager.GET_PERMISSIONS
            )
            info.requestedPermissions?.contains(QUERY_ALL_PACKAGES) == true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
        val installed = packageManager.getInstalledApplications(0)
        val visibilityEffective = declared && installed.size > 1
        return PermissionGuards.appsOrNull(visibilityEffective, includeSystem) {
            installed.map { app ->
                AppEntry(
                    packageName = app.packageName,
                    label = packageManager.getApplicationLabel(app).toString(),
                    versionName = try {
                        packageManager.getPackageInfo(app.packageName, 0).versionName
                    } catch (e: PackageManager.NameNotFoundException) {
                        null
                    },
                    isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                    apkPath = app.sourceDir,
                    sizeBytes = app.sourceDir?.let { path ->
                        val file = File(path)
                        if (file.exists()) file.length() else null
                    },
                    lastUsedEpochMs = null
                )
            }.sortedBy { it.label.lowercase() }
        }
    }

    override fun getScreenState(): ScreenSnapshot? =
        PermissionGuards.screenOrNull(
            serviceEnabled = PhoneAccessibilityService.instance != null
        ) {
            PhoneAccessibilityService.instance?.captureSnapshot()
        }?.also { registerSnapshot(it) }

    override fun executeUiAction(snapshotId: String, op: Operation): OpResult {
        val service = PhoneAccessibilityService.instance
            ?: return OpResult(
                operation = op,
                status = OpStatus.FAILED,
                message = UiActionGuard.SERVICE_NOT_ENABLED
            )
        return service.performUiAction(snapshotId, op)
    }

    companion object {
        private const val QUERY_ALL_PACKAGES = "android.permission.QUERY_ALL_PACKAGES"

        fun hasAllFilesAccess(): Boolean = Environment.isExternalStorageManager()

        /**
         * Step 4 duplicate executor sharing the same quarantine base
         * as the plan manager. History + audit log persist in the
         * app files dir so they survive restarts.
         */
        fun duplicateExecutor(context: Context): DuplicateExecutor {
            val quarantineManager = QuarantineManager(quarantineBaseDir(context))
            return DuplicateExecutor(
                quarantineManager = quarantineManager,
                planManager = PlanManager(quarantineManager),
                store = TransactionStore(File(context.filesDir, "duplicate-transactions.tsv")),
                audit = AuditLog(File(context.filesDir, "duplicate-audit.log"))
            )
        }

        fun auditLogFile(context: Context): File =
            File(context.filesDir, "duplicate-audit.log")

        fun quarantineBaseDir(context: Context): File {
            val externalRoot = Environment.getExternalStorageDirectory()
            return if (hasAllFilesAccess() && externalRoot != null) {
                externalRoot
            } else {
                context.getExternalFilesDir(null) ?: context.filesDir
            }
        }
    }
}
