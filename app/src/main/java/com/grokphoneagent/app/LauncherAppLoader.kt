package com.grokphoneagent.app

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Environment
import com.grokphoneagent.launcher.FolderOverrideStore
import com.grokphoneagent.launcher.LauncherAppInfo
import com.grokphoneagent.launcher.LauncherSettingsStore
import java.io.File

/**
 * Shared launcher-app loading for LauncherActivity (folder pages)
 * and MainActivity (EXPORT APP FOLDERS in Saarthi Tools), so both
 * categorize exactly the same app list the same way.
 *
 * ApplicationInfo.category is read for every app and passed to
 * AppCategorizer; CATEGORY_UNDEFINED (-1) falls back to keyword
 * rules there before Other.
 */
object LauncherAppLoader {

    data class LoadedApp(
        val info: LauncherAppInfo,
        val icon: Drawable?
    )

    fun load(context: Context, withIcons: Boolean): List<LoadedApp> {
        val packageManager = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            packageManager.queryIntentActivities(
                intent, PackageManager.MATCH_ALL
            )
        } catch (e: Exception) {
            emptyList()
        }
        val seenPackages = mutableSetOf<String>()
        val entries = mutableListOf<LoadedApp>()
        for (resolveInfo in resolved) {
            val activityInfo = resolveInfo.activityInfo ?: continue
            val packageName = activityInfo.packageName ?: continue
            if (!seenPackages.add(packageName)) continue
            val appInfo: ApplicationInfo? = activityInfo.applicationInfo
            val label = resolveInfo.loadLabel(packageManager)?.toString()
                ?.takeIf { it.isNotBlank() } ?: packageName
            val icon = if (withIcons) {
                try {
                    resolveInfo.loadIcon(packageManager)
                } catch (e: Exception) {
                    null
                }
            } else {
                null
            }
            entries += LoadedApp(
                info = LauncherAppInfo(
                    packageName = packageName,
                    label = label,
                    activityName = activityInfo.name ?: "",
                    androidCategory = appInfo?.category ?: -1,
                    isSystem = appInfo != null &&
                        (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                ),
                icon = icon
            )
        }
        return entries.sortedBy { it.info.label.lowercase() }
    }

    fun downloadDir(): File? =
        Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        )

    fun overrideStore(): FolderOverrideStore =
        FolderOverrideStore(File(downloadDir(), FolderOverrideStore.FILE_NAME))

    fun settingsStore(): LauncherSettingsStore =
        LauncherSettingsStore(
            File(downloadDir(), LauncherSettingsStore.FILE_NAME)
        )
}
