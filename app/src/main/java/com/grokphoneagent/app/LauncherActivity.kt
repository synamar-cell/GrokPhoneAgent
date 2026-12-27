package com.grokphoneagent.app

import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.BaseAdapter
import com.grokphoneagent.launcher.AppCategorizer
import com.grokphoneagent.launcher.FolderOverrideStore
import com.grokphoneagent.launcher.LauncherAppInfo
import java.io.File

/**
 * Step 7 Launcher Mode: Saarthi Phone Agent as the Android HOME app.
 * Display name only; package/applicationId remain com.grokphoneagent
 * so updates install over v0.6.0.
 *
 * All launcher apps live in named usage folders on at most two
 * swipeable pages (search on top, fixed dock at the bottom,
 * wallpaper visible behind semi-transparent folders). Phone Tools
 * (MainActivity) is unchanged and reachable from the dock
 * "Saarthi Tools" button or by long-pressing empty launcher area.
 *
 * No uninstall / disable / clear-data anywhere in v1. Long-press
 * an app only offers Move to folder / App info. Manual moves are
 * saved to Download/grokphoneagent-app-folders.json (shared
 * storage, survives uninstall/reinstall).
 *
 * App list + icons are cached in memory; a package added/removed
 * broadcast marks the cache dirty. Home presses do not rescan.
 */
class LauncherActivity : Activity() {

    private data class AppEntry(
        val info: LauncherAppInfo,
        val icon: Drawable?,
        var folder: String
    )

    private lateinit var searchBox: EditText
    private lateinit var firstRunBanner: LinearLayout
    private lateinit var pager: HorizontalScrollView
    private lateinit var pagerContent: LinearLayout
    private lateinit var pageDots: TextView
    private lateinit var overlay: FrameLayout

    private var apps: List<AppEntry> = emptyList()
    private var folders: LinkedHashMap<String, List<AppEntry>> = linkedMapOf()
    @Volatile private var cacheDirty = true
    @Volatile private var loading = false

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            // Reload lazily on next resume; never scan on Home press
            // unless a package actually changed.
            cacheDirty = true
            if (!isFinishing) loadAppsIfNeeded()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(36), dp(12), dp(8))
        }

        searchBox = EditText(this).apply {
            hint = "Search apps"
            setSingleLine(true)
            textSize = 16f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.argb(200, 255, 255, 255))
            background = roundedBackground(Color.argb(90, 0, 0, 0), dp(24))
            setPadding(dp(18), dp(10), dp(18), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val query = s?.toString()?.trim().orEmpty()
                    if (query.isEmpty()) hideOverlay() else showSearchResults(query)
                }
            })
        }
        column.addView(searchBox, matchWrap())

        firstRunBanner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBackground(Color.argb(170, 0, 0, 0), dp(16))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            visibility = View.GONE
        }
        firstRunBanner.addView(TextView(this).apply {
            text = "Set Saarthi Phone Agent as your Home app to see all apps " +
                "in named folders on one or two pages. Fully reversible: " +
                "switch back to the vivo launcher anytime in Settings. " +
                "Your old home pages are not deleted."
            setTextColor(Color.WHITE)
            textSize = 14f
        })
        firstRunBanner.addView(TextView(this).apply {
            text = "Set Saarthi Phone Agent as Home app"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = roundedBackground(Color.argb(200, 33, 150, 243), dp(24))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { requestHomeRole() }
        }, matchWrap(topMargin = dp(10)))
        column.addView(firstRunBanner, matchWrap(topMargin = dp(10)))

        pagerContent = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        pager = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(pagerContent)
            setOnScrollChangeListener { _, scrollX, _, _, _ ->
                updatePageDots(scrollX)
            }
            setOnLongClickListener {
                showLauncherMenu()
                true
            }
        }
        column.addView(
            pager,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )

        pageDots = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 18f
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        column.addView(pageDots, matchWrap())

        column.addView(buildDock(), matchWrap(topMargin = dp(4)))

        root.addView(
            column,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        overlay = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.argb(190, 0, 0, 0))
            setOnClickListener { hideOverlay() }
        }
        root.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        setContentView(root)

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        registerReceiver(packageReceiver, filter)
    }

    override fun onResume() {
        super.onResume()
        updateFirstRunBanner()
        loadAppsIfNeeded()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(packageReceiver)
        } catch (e: Exception) {
            // Already unregistered; nothing to clean up.
        }
        super.onDestroy()
    }

    /** Standard launcher behaviour: Back on Home stays Home. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (overlay.visibility == View.VISIBLE) {
            hideOverlay()
            if (searchBox.text.isNotEmpty()) searchBox.setText("")
        }
        // Otherwise do nothing: stay on the launcher home.
    }

    // ---------------------------------------------------------------
    // App loading / categorization (cached)
    // ---------------------------------------------------------------

    private fun loadAppsIfNeeded() {
        if (!cacheDirty || loading) return
        loading = true
        Thread {
            val loaded = queryLauncherApps()
            val overrides = overrideStore().load()
            val infos = loaded.map { it.info }
            val groupedInfos = AppCategorizer.categorizeAll(infos, overrides)
            val byPackage = loaded.associateBy { it.info.packageName }
            val grouped = LinkedHashMap<String, List<AppEntry>>()
            for ((folder, folderInfos) in groupedInfos) {
                grouped[folder] = folderInfos.mapNotNull { info ->
                    byPackage[info.packageName]?.also { it.folder = folder }
                }
            }
            runOnUiThread {
                apps = loaded
                folders = grouped
                cacheDirty = false
                loading = false
                renderFolderPages()
            }
        }.start()
    }

    private fun queryLauncherApps(): List<AppEntry> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved: List<ResolveInfo> = try {
            packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        } catch (e: Exception) {
            emptyList()
        }
        val seenPackages = mutableSetOf<String>()
        val entries = mutableListOf<AppEntry>()
        for (resolveInfo in resolved) {
            val activityInfo = resolveInfo.activityInfo ?: continue
            val packageName = activityInfo.packageName ?: continue
            if (!seenPackages.add(packageName)) continue
            val appInfo: ApplicationInfo? = activityInfo.applicationInfo
            val label = resolveInfo.loadLabel(packageManager)?.toString()
                ?.takeIf { it.isNotBlank() } ?: packageName
            val icon = try {
                resolveInfo.loadIcon(packageManager)
            } catch (e: Exception) {
                null
            }
            entries += AppEntry(
                info = LauncherAppInfo(
                    packageName = packageName,
                    label = label,
                    activityName = activityInfo.name ?: "",
                    androidCategory = appInfo?.category ?: -1,
                    isSystem = appInfo != null &&
                        (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                ),
                icon = icon,
                folder = AppCategorizer.OTHER
            )
        }
        return entries.sortedBy { it.info.label.lowercase() }
    }

    private fun overrideStore(): FolderOverrideStore {
        val download = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        )
        return FolderOverrideStore(File(download, FolderOverrideStore.FILE_NAME))
    }

    // ---------------------------------------------------------------
    // Folder pages
    // ---------------------------------------------------------------

    private fun renderFolderPages() {
        pagerContent.removeAllViews()
        val folderNames = folders.keys.toList()
        val pageWidth = resources.displayMetrics.widthPixels - dp(24)
        val pages = folderNames.chunked(AppCategorizer.FOLDERS_PER_PAGE)
            .ifEmpty { listOf(emptyList()) }
        for (pageFolders in pages) {
            val grid = GridView(this).apply {
                numColumns = 3
                horizontalSpacing = dp(10)
                verticalSpacing = dp(10)
                setPadding(dp(4), dp(10), dp(4), dp(10))
                adapter = FolderAdapter(pageFolders)
                setOnItemClickListener { _, _, position, _ ->
                    showFolderContents(pageFolders[position])
                }
                setOnLongClickListener {
                    showLauncherMenu()
                    true
                }
            }
            pagerContent.addView(
                grid,
                LinearLayout.LayoutParams(
                    pageWidth, ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        updatePageDots(pager.scrollX)
    }

    private fun updatePageDots(scrollX: Int) {
        val pageCount = maxOf(
            1,
            AppCategorizer.pageCount(folders.size)
        )
        if (pageCount <= 1) {
            pageDots.text = ""
            return
        }
        val pageWidth = maxOf(1, resources.displayMetrics.widthPixels - dp(24))
        val current = (scrollX / pageWidth).coerceIn(0, pageCount - 1)
        pageDots.text = (0 until pageCount).joinToString(" ") {
            if (it == current) "●" else "○"
        }
    }

    private inner class FolderAdapter(
        private val folderNames: List<String>
    ) : BaseAdapter() {
        override fun getCount(): Int = folderNames.size
        override fun getItem(position: Int): String = folderNames[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val folder = folderNames[position]
            val inFolder = folders[folder].orEmpty()
            val cell = LinearLayout(this@LauncherActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = roundedBackground(Color.argb(110, 255, 255, 255), dp(20))
                setPadding(dp(8), dp(10), dp(8), dp(10))
            }
            // Mini icons of the first apps inside (2x2) + count badge.
            val miniGrid = LinearLayout(this@LauncherActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            for (row in 0 until 2) {
                val rowLayout = LinearLayout(this@LauncherActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                for (col in 0 until 2) {
                    val entry = inFolder.getOrNull(row * 2 + col)
                    rowLayout.addView(ImageView(this@LauncherActivity).apply {
                        if (entry?.icon != null) setImageDrawable(entry.icon)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }, LinearLayout.LayoutParams(dp(30), dp(30)))
                }
                miniGrid.addView(rowLayout)
            }
            cell.addView(miniGrid)
            cell.addView(TextView(this@LauncherActivity).apply {
                text = folder
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 13f
                maxLines = 2
                setShadowLayer(4f, 0f, 1f, Color.BLACK)
            }, matchWrap(topMargin = dp(6)))
            cell.addView(TextView(this@LauncherActivity).apply {
                text = "${inFolder.size}"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 12f
                background = roundedBackground(Color.argb(180, 0, 0, 0), dp(12))
                setPadding(dp(10), dp(2), dp(10), dp(2))
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) })
            return cell
        }
    }

    // ---------------------------------------------------------------
    // Folder contents / search results overlay
    // ---------------------------------------------------------------

    private fun showFolderContents(folder: String) {
        val inFolder = folders[folder].orEmpty()
        showAppGrid(title = folder, entries = inFolder, showFolderName = false)
    }

    private fun showSearchResults(query: String) {
        val lower = query.lowercase()
        val results = apps.filter {
            it.info.label.lowercase().contains(lower) ||
                it.info.packageName.lowercase().contains(lower)
        }
        showAppGrid(
            title = if (results.isEmpty()) "No apps found for \"$query\""
            else "Search: $query",
            entries = results,
            showFolderName = true
        )
    }

    private fun showAppGrid(
        title: String,
        entries: List<AppEntry>,
        showFolderName: Boolean
    ) {
        overlay.removeAllViews()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBackground(Color.argb(235, 30, 30, 30), dp(20))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            // Taps inside the panel must not close the overlay.
            setOnClickListener { }
        }
        panel.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 18f
        }, matchWrap())
        val grid = GridView(this).apply {
            numColumns = 4
            horizontalSpacing = dp(8)
            verticalSpacing = dp(12)
            setPadding(0, dp(12), 0, dp(4))
            adapter = AppAdapter(entries, showFolderName)
            setOnItemClickListener { _, _, position, _ ->
                launchApp(entries[position])
            }
            setOnItemLongClickListener { _, _, position, _ ->
                showAppOptions(entries[position])
                true
            }
        }
        panel.addView(
            grid,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ).apply {
            setMargins(dp(14), dp(90), dp(14), dp(90))
        }
        overlay.addView(panel, params)
        overlay.visibility = View.VISIBLE
    }

    private fun hideOverlay() {
        overlay.visibility = View.GONE
        overlay.removeAllViews()
    }

    private inner class AppAdapter(
        private val entries: List<AppEntry>,
        private val showFolderName: Boolean
    ) : BaseAdapter() {
        override fun getCount(): Int = entries.size
        override fun getItem(position: Int): AppEntry = entries[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val entry = entries[position]
            val cell = LinearLayout(this@LauncherActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(4), dp(6), dp(4), dp(6))
            }
            cell.addView(ImageView(this@LauncherActivity).apply {
                if (entry.icon != null) setImageDrawable(entry.icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(dp(52), dp(52)))
            cell.addView(TextView(this@LauncherActivity).apply {
                text = entry.info.label
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 12f
                maxLines = 2
            }, matchWrap(topMargin = dp(4)))
            if (showFolderName) {
                cell.addView(TextView(this@LauncherActivity).apply {
                    text = entry.folder
                    gravity = Gravity.CENTER
                    setTextColor(Color.argb(200, 255, 255, 255))
                    textSize = 10f
                    maxLines = 2
                }, matchWrap())
            }
            return cell
        }
    }

    // ---------------------------------------------------------------
    // App actions: launch / move / app info (no uninstall in v1)
    // ---------------------------------------------------------------

    private fun launchApp(entry: AppEntry) {
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = ComponentName(entry.info.packageName, entry.info.activityName)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        }
        try {
            startActivity(intent)
            hideOverlay()
            if (searchBox.text.isNotEmpty()) searchBox.setText("")
        } catch (e: Exception) {
            Toast.makeText(
                this, "Could not open ${entry.info.label}", Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun showAppOptions(entry: AppEntry) {
        AlertDialog.Builder(this)
            .setTitle(entry.info.label)
            .setItems(arrayOf("Move to folder", "App info")) { _, which ->
                when (which) {
                    0 -> showMoveToFolder(entry)
                    1 -> openAppInfo(entry)
                }
            }
            .show()
    }

    private fun showMoveToFolder(entry: AppEntry) {
        val folderNames = AppCategorizer.FOLDERS.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Move ${entry.info.label} to")
            .setItems(folderNames) { _, which ->
                val target = folderNames[which]
                Thread {
                    val saved = overrideStore().move(entry.info.packageName, target)
                    runOnUiThread {
                        if (saved) {
                            Toast.makeText(
                                this,
                                "${entry.info.label} moved to $target",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            Toast.makeText(
                                this,
                                "Could not save move to Download/" +
                                    FolderOverrideStore.FILE_NAME +
                                    " — grant all-files access in Saarthi Tools",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        // Recategorize from cache; no package rescan.
                        cacheDirty = true
                        hideOverlay()
                        loadAppsIfNeeded()
                    }
                }.start()
            }
            .show()
    }

    private fun openAppInfo(entry: AppEntry) {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${entry.info.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Toast.makeText(this, "App info unavailable", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------
    // Dock: Phone, Messages, Camera, Saarthi Tools
    // ---------------------------------------------------------------

    private fun buildDock(): LinearLayout {
        val dock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = roundedBackground(Color.argb(110, 0, 0, 0), dp(24))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        dock.addView(dockButton("Phone", Intent(Intent.ACTION_DIAL)), dockParams())
        dock.addView(
            dockButton(
                "Messages",
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MESSAGING)
            ),
            dockParams()
        )
        dock.addView(
            dockButton("Camera", Intent(MediaStore.ACTION_IMAGE_CAPTURE)),
            dockParams()
        )
        val toolsCell = dockCell("Saarthi Tools", null) {
            startActivity(Intent(this, MainActivity::class.java))
        }
        dock.addView(toolsCell, dockParams())
        return dock
    }

    private fun dockParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun dockButton(label: String, intent: Intent): LinearLayout {
        val resolved = try {
            packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        } catch (e: Exception) {
            null
        }
        val icon = try {
            resolved?.loadIcon(packageManager)
        } catch (e: Exception) {
            null
        }
        return dockCell(label, icon) {
            if (resolved == null) {
                Toast.makeText(this, "$label app not found", Toast.LENGTH_SHORT).show()
            } else {
                try {
                    startActivity(
                        Intent(intent).apply {
                            component = ComponentName(
                                resolved.activityInfo.packageName,
                                resolved.activityInfo.name
                            )
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK
                        }
                    )
                } catch (e: Exception) {
                    Toast.makeText(
                        this, "Could not open $label", Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun dockCell(
        label: String,
        icon: Drawable?,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setOnClickListener { onClick() }
            addView(ImageView(this@LauncherActivity).apply {
                if (icon != null) {
                    setImageDrawable(icon)
                } else {
                    setImageResource(android.R.drawable.sym_def_app_icon)
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(TextView(this@LauncherActivity).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 12f
                setShadowLayer(4f, 0f, 1f, Color.BLACK)
            })
        }
    }

    // ---------------------------------------------------------------
    // Long-press menu: tools, audit, export, set-as-home
    // ---------------------------------------------------------------

    private fun showLauncherMenu() {
        val audit = AppCategorizer.audit(apps.map { it.info }, overrideStore().load())
        AlertDialog.Builder(this)
            .setTitle("Saarthi Phone Agent Launcher")
            .setMessage(
                audit.line() + "\n" +
                    folders.entries.joinToString("\n") { (folder, inFolder) ->
                        "$folder: ${inFolder.size}"
                    }
            )
            .setItems(
                arrayOf(
                    "Open Phone Tools",
                    "Export app folder audit (.txt)",
                    "Set Saarthi Phone Agent as Home app"
                )
            ) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(this, MainActivity::class.java))
                    1 -> exportAudit(audit)
                    2 -> requestHomeRole()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun exportAudit(audit: AppCategorizer.Audit) {
        Thread {
            val download = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS
            )
            val file = File(download, "grokphoneagent-launcher-audit.txt")
            val text = buildString {
                appendLine("Saarthi Phone Agent Launcher — app folder audit")
                appendLine(audit.line())
                appendLine()
                for ((folder, inFolder) in folders) {
                    appendLine("$folder (${inFolder.size})")
                    for (entry in inFolder) {
                        appendLine("  ${entry.info.label}  [${entry.info.packageName}]")
                    }
                }
            }
            val saved = try {
                download?.mkdirs()
                file.writeText(text)
                true
            } catch (e: Exception) {
                false
            }
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (saved) "Audit exported: Download/${file.name}"
                    else "Export failed — grant all-files access in Saarthi Tools",
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    // ---------------------------------------------------------------
    // Default-home handling (reversible, old pages untouched)
    // ---------------------------------------------------------------

    private fun isDefaultHome(): Boolean {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = try {
            packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        } catch (e: Exception) {
            null
        }
        return resolved?.activityInfo?.packageName == packageName
    }

    private fun updateFirstRunBanner() {
        firstRunBanner.visibility = if (isDefaultHome()) View.GONE else View.VISIBLE
    }

    private fun requestHomeRole() {
        val roleManager = getSystemService(RoleManager::class.java)
        if (roleManager != null &&
            roleManager.isRoleAvailable(RoleManager.ROLE_HOME) &&
            !roleManager.isRoleHeld(RoleManager.ROLE_HOME)
        ) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(
                    roleManager.createRequestRoleIntent(RoleManager.ROLE_HOME),
                    REQUEST_HOME_ROLE
                )
                return
            } catch (e: Exception) {
                // Fall through to Home settings.
            }
        }
        try {
            startActivity(Intent(Settings.ACTION_HOME_SETTINGS))
        } catch (e: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (e2: Exception) {
                Toast.makeText(
                    this,
                    "Open Settings > Apps > Default apps > Home app",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // ---------------------------------------------------------------
    // Small view helpers
    // ---------------------------------------------------------------

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun matchWrap(topMargin: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { this.topMargin = topMargin }

    private fun roundedBackground(color: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusPx.toFloat()
        }

    companion object {
        private const val REQUEST_HOME_ROLE = 7001
    }
}
