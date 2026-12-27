package com.grokphoneagent.app

import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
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
import android.widget.ScrollView
import android.widget.Toast
import android.widget.BaseAdapter
import com.grokphoneagent.launcher.AppCategorizer
import com.grokphoneagent.launcher.FolderOverrideStore
import com.grokphoneagent.launcher.CardOpacity
import com.grokphoneagent.launcher.LauncherAppInfo
import com.grokphoneagent.launcher.NewsCacheStore
import com.grokphoneagent.launcher.NewsFeedDef
import com.grokphoneagent.launcher.NewsFeeds
import com.grokphoneagent.launcher.NewsItem
import com.grokphoneagent.launcher.RssParser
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
    private lateinit var pageDots: LinearLayout
    private var cardOpacity: CardOpacity = CardOpacity.SOLID
    private lateinit var overlay: FrameLayout

    private var apps: List<AppEntry> = emptyList()
    private var folders: LinkedHashMap<String, List<AppEntry>> = linkedMapOf()
    @Volatile private var cacheDirty = true
    @Volatile private var loading = false
    private var newsItems: List<NewsItem> = emptyList()
    private var newsUpdatedMillis: Long = 0L
    private var newsChip: String = NewsFeeds.ALL
    @Volatile private var newsLoading = false
    private val imageCache = mutableMapOf<String, android.graphics.Bitmap>()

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
            hint = "\uD83D\uDD0D  Search apps"
            setSingleLine(true)
            textSize = 16f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.argb(220, 255, 255, 255))
            background = cardBackground(CardOpacity.SOLID, dp(28))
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
            background = cardBackground(CardOpacity.SOLID, dp(20))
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

        pageDots = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(2))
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
            setBackgroundColor(Color.argb(215, 0, 0, 0))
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
        // Pressing Home always returns to Page 1 (daily folders),
        // the second of four dots; News is one swipe left.
        scrollToHomePage()
        val opacity = LauncherAppLoader.settingsStore().loadOpacity()
        if (opacity != cardOpacity) {
            cardOpacity = opacity
            if (apps.isNotEmpty()) renderFolderPages()
        }
        loadAppsIfNeeded()
        maybeRefreshNews()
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

    private fun queryLauncherApps(): List<AppEntry> =
        LauncherAppLoader.load(this, withIcons = true).map { loaded ->
            AppEntry(
                info = loaded.info,
                icon = loaded.icon,
                folder = AppCategorizer.OTHER
            )
        }

    private fun overrideStore(): FolderOverrideStore =
        LauncherAppLoader.overrideStore()

    // ---------------------------------------------------------------
    // Folder pages
    // ---------------------------------------------------------------

    /**
     * Four pages total: Page 0 News only (left), Page 1 daily
     * folders (centre/Home), Page 2, Page 3 remaining + System +
     * Other. Folder pages are 3 cols x 3 rows of bigger cards in
     * canonical order, empty folders hidden, pages rebalanced.
     */
    private fun renderFolderPages() {
        pagerContent.removeAllViews()
        val folderNames = folders.keys.toList()
        val pageWidth = resources.displayMetrics.widthPixels - dp(24)
        pagerContent.addView(
            buildNewsPage(),
            LinearLayout.LayoutParams(
                pageWidth, ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        val pages = folderNames.chunked(AppCategorizer.FOLDERS_PER_PAGE)
            .ifEmpty { listOf(emptyList()) }
        for (pageFolders in pages) {
            val grid = GridView(this).apply {
                numColumns = 3
                horizontalSpacing = dp(10)
                verticalSpacing = dp(10)
                setPadding(dp(2), dp(10), dp(2), dp(6))
                clipToPadding = false
                adapter = FolderAdapter(pageFolders, folderCellHeight())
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
        scrollToHomePage()
        updatePageDots(pager.scrollX)
    }

    /** Total dots: News page + folder pages. */
    private fun totalPageCount(): Int =
        1 + maxOf(1, AppCategorizer.pageCount(folders.size))

    private fun scrollToHomePage() {
        val pageWidth = resources.displayMetrics.widthPixels - dp(24)
        pager.post {
            pager.scrollTo(pageWidth, 0)
            updatePageDots(pageWidth)
        }
    }

    /**
     * Page 0: LIVE NEWS FEED (Google Discover style cards), not an
     * apps grid. Public RSS only; cached cards show offline with
     * their updated time; a failed feed is hidden, never blank.
     * News Apps folder stays separately on Folder Page 2.
     */
    private fun buildNewsPage(): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(CardOpacity.SOLID, dp(24))
            elevation = dp(6).toFloat()
            setPadding(dp(14), dp(12), dp(14), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply { setMargins(dp(2), dp(10), dp(2), dp(6)) }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = "Saarthi News"
            setTextColor(Color.WHITE)
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(TextView(this).apply {
            text = "\u21BB Refresh"
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = roundedBackground(ACCENT, dp(18))
            setPadding(dp(14), dp(7), dp(14), dp(7))
            setOnClickListener { refreshNews(force = true) }
        })
        panel.addView(header, matchWrap())
        panel.addView(TextView(this).apply {
            text = when {
                newsLoading && newsItems.isEmpty() -> "Loading news\u2026"
                newsUpdatedMillis > 0L ->
                    "Updated " + NewsFeeds.timeAgo(
                        newsUpdatedMillis, System.currentTimeMillis()
                    ) + " \u00B7 swipe right for folders"
                else -> "Swipe right for folders"
            }
            setTextColor(Color.argb(210, 255, 255, 255))
            textSize = 12f
        }, matchWrap(topMargin = dp(3)))

        // Category chips; a chip with no feed is hidden.
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, dp(4))
        }
        for (chip in NewsFeeds.availableChips()) {
            val selected = chip == newsChip
            chips.addView(TextView(this).apply {
                text = chip
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(if (selected) Color.BLACK else Color.WHITE)
                background = roundedBackground(
                    if (selected) ACCENT
                    else Color.argb(70, 255, 255, 255),
                    dp(16)
                )
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setOnClickListener {
                    newsChip = chip
                    renderFolderPages()
                    // Stay on the News page after chip tap.
                    pager.post { pager.scrollTo(0, 0); updatePageDots(0) }
                }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, dp(8), 0) })
        }
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }
        panel.addView(chipScroll, matchWrap())

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val visible = NewsFeeds.filterByChip(newsItems, newsChip)
        if (visible.isEmpty()) {
            list.addView(TextView(this).apply {
                text = if (newsLoading) {
                    "Loading latest headlines\u2026"
                } else {
                    "No headlines yet. Tap Refresh when you are " +
                        "online; cached news will show here offline."
                }
                setTextColor(Color.WHITE)
                textSize = 15f
                setPadding(dp(6), dp(18), dp(6), dp(18))
            }, matchWrap())
        }
        for (item in visible) {
            list.addView(
                buildNewsCard(item),
                matchWrap(topMargin = dp(10))
            )
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }
        panel.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        )
        val wrapper = FrameLayout(this)
        wrapper.addView(panel)
        return wrapper
    }

    private fun buildNewsCard(item: NewsItem): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBackground(
                Color.argb(255, 38, 38, 42), dp(18)
            )
            elevation = dp(4).toFloat()
            setPadding(dp(12), dp(10), dp(12), dp(10))
            contentDescription = "${item.title}, ${item.source}"
            setOnClickListener { openArticle(item) }
        }
        if (item.imageUrl.isNotBlank()) {
            val image = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = roundedBackground(
                    Color.argb(80, 255, 255, 255), dp(14)
                )
                contentDescription = item.title
            }
            card.addView(
                image,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(180)
                )
            )
            loadNewsImage(item.imageUrl, image)
        }
        card.addView(TextView(this).apply {
            text = item.title
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.12f)
        }, matchWrap(topMargin = dp(8)))
        val meta = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val ago = NewsFeeds.timeAgo(
            item.publishedMillis, System.currentTimeMillis()
        )
        meta.addView(TextView(this).apply {
            text = item.source + if (ago.isNotEmpty()) " \u00B7 $ago" else ""
            setTextColor(Color.argb(215, 255, 255, 255))
            textSize = 13f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        meta.addView(TextView(this).apply {
            text = "\u2197 Share"
            setTextColor(ACCENT)
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(4), dp(6))
            setOnClickListener { shareArticle(item) }
        })
        card.addView(meta, matchWrap(topMargin = dp(5)))
        return card
    }

    private fun openArticle(item: NewsItem) {
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(item.link))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Toast.makeText(
                this, "Could not open article", Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun shareArticle(item: NewsItem) {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, item.title)
                putExtra(
                    Intent.EXTRA_TEXT,
                    item.title + "\n" + item.link
                )
            }
            startActivity(Intent.createChooser(send, "Share news"))
        } catch (e: Exception) {
            Toast.makeText(this, "Share unavailable", Toast.LENGTH_SHORT)
                .show()
        }
    }

    private fun newsCacheStore(): NewsCacheStore = NewsCacheStore(
        File(LauncherAppLoader.downloadDir(), NewsCacheStore.FILE_NAME)
    )

    /** Show cache instantly; refresh in background if stale. */
    private fun maybeRefreshNews() {
        if (newsItems.isEmpty()) {
            val cache = newsCacheStore().load()
            if (cache.items.isNotEmpty()) {
                newsItems = cache.items
                newsUpdatedMillis = cache.updatedMillis
                if (apps.isNotEmpty()) {
                    renderFolderPages()
                }
            }
        }
        if (newsCacheStore().isStale(System.currentTimeMillis())) {
            refreshNews(force = false)
        }
    }

    private fun refreshNews(force: Boolean) {
        if (newsLoading) return
        if (!force && !newsCacheStore()
                .isStale(System.currentTimeMillis())
        ) {
            return
        }
        newsLoading = true
        Thread {
            val merged = mutableListOf<NewsItem>()
            for (feed in NewsFeeds.FEEDS) {
                // Failed feed hidden: skip, never crash/blank.
                val xml = fetchFeed(feed) ?: continue
                merged += RssParser.parse(xml, feed)
            }
            val sorted = merged
                .distinctBy { it.link }
                .sortedByDescending { it.publishedMillis }
                .take(80)
            val now = System.currentTimeMillis()
            if (sorted.isNotEmpty()) {
                newsCacheStore().save(sorted, now)
            }
            runOnUiThread {
                newsLoading = false
                if (sorted.isNotEmpty()) {
                    val wasOnNewsPage = pager.scrollX <
                        (resources.displayMetrics.widthPixels - dp(24)) / 2
                    newsItems = sorted
                    newsUpdatedMillis = now
                    renderFolderPages()
                    if (wasOnNewsPage) {
                        pager.post {
                            pager.scrollTo(0, 0)
                            updatePageDots(0)
                        }
                    }
                } else if (newsItems.isEmpty()) {
                    renderFolderPages()
                    pager.post { pager.scrollTo(0, 0); updatePageDots(0) }
                    Toast.makeText(
                        this,
                        "News feeds unavailable; showing cached news",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }.start()
    }

    private fun fetchFeed(feed: NewsFeedDef): String? {
        var connection: java.net.HttpURLConnection? = null
        return try {
            connection = (
                java.net.URL(feed.url).openConnection()
                    as java.net.HttpURLConnection
                ).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "SaarthiPhoneAgent/0.7.1")
            }
            if (connection.responseCode !in 200..299) {
                null
            } else {
                connection.inputStream.bufferedReader(
                    Charsets.UTF_8
                ).use { it.readText() }
            }
        } catch (e: Exception) {
            null
        } finally {
            connection?.disconnect()
        }
    }

    /** Simple async image load + memory cache; placeholder on fail. */
    private fun loadNewsImage(url: String, target: ImageView) {
        imageCache[url]?.let {
            target.setImageBitmap(it)
            return
        }
        Thread {
            val bitmap = try {
                val connection = (
                    java.net.URL(url).openConnection()
                        as java.net.HttpURLConnection
                    ).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty(
                        "User-Agent", "SaarthiPhoneAgent/0.7.1"
                    )
                }
                connection.inputStream.use {
                    android.graphics.BitmapFactory.decodeStream(it)
                }
            } catch (e: Exception) {
                null
            }
            if (bitmap != null) {
                synchronized(imageCache) { imageCache[url] = bitmap }
                runOnUiThread { target.setImageBitmap(bitmap) }
            }
        }.start()
    }

    private fun updatePageDots(scrollX: Int) {
        val pageCount = totalPageCount()
        pageDots.removeAllViews()
        val pageWidth = maxOf(1, resources.displayMetrics.widthPixels - dp(24))
        val current = ((scrollX + pageWidth / 2) / pageWidth)
            .coerceIn(0, pageCount - 1)
        for (i in 0 until pageCount) {
            val active = i == current
            pageDots.addView(
                View(this).apply {
                    background = roundedBackground(
                        if (active) ACCENT else Color.argb(160, 255, 255, 255),
                        dp(6)
                    )
                },
                LinearLayout.LayoutParams(
                    if (active) dp(22) else dp(10), dp(10)
                ).apply { setMargins(dp(4), 0, dp(4), 0) }
            )
        }
    }

    /** Equal card height: 3 bigger rows + count pill fit the page. */
    private fun folderCellHeight(): Int {
        val available = if (pager.height > 0) pager.height
        else resources.displayMetrics.heightPixels - dp(260)
        val cell = (available - dp(16) - 2 * dp(10)) / 3
        return cell.coerceIn(dp(150), dp(210))
    }

    private fun folderAccent(folder: String): Int = when (folder) {
        AppCategorizer.COMMUNICATION -> Color.rgb(46, 204, 113)
        AppCategorizer.FINANCE -> Color.rgb(39, 174, 96)
        AppCategorizer.TRADING -> Color.rgb(22, 160, 133)
        AppCategorizer.ASTROLOGY -> Color.rgb(243, 156, 18)
        AppCategorizer.SOCIAL -> Color.rgb(52, 152, 219)
        AppCategorizer.AUDIO -> Color.rgb(155, 89, 182)
        AppCategorizer.VIDEO -> Color.rgb(231, 76, 60)
        AppCategorizer.AI -> Color.rgb(0, 188, 212)
        AppCategorizer.SHOPPING -> Color.rgb(255, 112, 67)
        AppCategorizer.TRAVEL -> Color.rgb(41, 182, 246)
        AppCategorizer.PHOTOS -> Color.rgb(236, 64, 122)
        AppCategorizer.DOCUMENTS -> Color.rgb(255, 193, 7)
        AppCategorizer.NEWS -> Color.rgb(120, 144, 156)
        AppCategorizer.HEALTH -> Color.rgb(102, 187, 106)
        AppCategorizer.EDUCATION -> Color.rgb(92, 107, 192)
        AppCategorizer.UTILITIES -> Color.rgb(158, 158, 158)
        AppCategorizer.DEVELOPMENT -> Color.rgb(38, 198, 218)
        AppCategorizer.GAMES -> Color.rgb(171, 71, 188)
        AppCategorizer.SYSTEM -> Color.rgb(117, 117, 117)
        else -> Color.rgb(255, 87, 34)
    }

    /** Solid dark card (#1C1C1E) with subtle border + shadow. */
    private fun cardBackground(
        opacity: CardOpacity,
        radiusPx: Int
    ): GradientDrawable = GradientDrawable().apply {
        setColor(Color.argb(opacity.alpha, 28, 28, 30))
        cornerRadius = radiusPx.toFloat()
        setStroke(dp(1), Color.argb(70, 255, 255, 255))
    }

    private inner class FolderAdapter(
        private val folderNames: List<String>,
        private val cellHeight: Int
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
                background = cardBackground(cardOpacity, dp(24))
                elevation = dp(6).toFloat()
                setPadding(dp(8), dp(10), dp(8), dp(8))
                layoutParams = android.widget.AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, cellHeight
                )
                contentDescription =
                    "${AppCategorizer.displayName(folder)}, ${inFolder.size} apps"
            }
            // Larger 2x2 mini icons of the first apps inside.
            val miniGrid = LinearLayout(this@LauncherActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = roundedBackground(Color.argb(45, 255, 255, 255), dp(14))
                setPadding(dp(5), dp(5), dp(5), dp(5))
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
                    }, LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                        setMargins(dp(2), dp(2), dp(2), dp(2))
                    })
                }
                miniGrid.addView(rowLayout)
            }
            cell.addView(miniGrid)
            cell.addView(TextView(this@LauncherActivity).apply {
                text = AppCategorizer.displayName(folder)
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.05f)
            }, matchWrap(topMargin = dp(6)))
            // Count pill INSIDE the card, high-contrast accent.
            cell.addView(TextView(this@LauncherActivity).apply {
                text = "${inFolder.size} apps"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                background = roundedBackground(folderAccent(folder), dp(12))
                setPadding(dp(12), dp(3), dp(12), dp(3))
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) })
            return cell
        }
    }

    // ---------------------------------------------------------------
    // Folder contents / search results overlay
    // ---------------------------------------------------------------

    private fun showFolderContents(folder: String) {
        val inFolder = folders[folder].orEmpty()
        showAppGrid(
            title = AppCategorizer.displayName(folder) +
                " \u00B7 ${inFolder.size} apps",
            entries = inFolder,
            showFolderName = false
        )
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
            background = cardBackground(CardOpacity.SOLID, dp(24))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            // Taps inside the panel must not close the overlay.
            setOnClickListener { }
        }
        panel.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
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
            }, LinearLayout.LayoutParams(dp(56), dp(56)))
            cell.addView(TextView(this@LauncherActivity).apply {
                text = entry.info.label
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                textSize = 13f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, matchWrap(topMargin = dp(4)))
            if (showFolderName) {
                cell.addView(TextView(this@LauncherActivity).apply {
                    text = AppCategorizer.displayName(entry.folder)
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
        val displayNames = folderNames
            .map { AppCategorizer.displayName(it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Move ${entry.info.label} to")
            .setItems(displayNames) { _, which ->
                val target = folderNames[which]
                Thread {
                    val saved = overrideStore().move(entry.info.packageName, target)
                    runOnUiThread {
                        if (saved) {
                            Toast.makeText(
                                this,
                                "${entry.info.label} moved to ${AppCategorizer.displayName(target)}",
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
            background = cardBackground(CardOpacity.SOLID, dp(26))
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
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 1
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
                        "${AppCategorizer.displayName(folder)}: ${inFolder.size}"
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
            val download = LauncherAppLoader.downloadDir()
            val file = File(download, AUDIT_FILE_NAME)
            val text = AppCategorizer.auditText(
                apps.map { it.info }, overrideStore().load()
            )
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
        const val AUDIT_FILE_NAME = "saarthi-app-folders-audit.txt"
        private val ACCENT: Int = Color.rgb(255, 193, 7)
    }
}
