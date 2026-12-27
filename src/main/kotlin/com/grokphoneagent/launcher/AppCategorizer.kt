package com.grokphoneagent.launcher

/**
 * Step 7 Launcher Mode — pure-Kotlin app categorization.
 *
 * Every launcher app is placed in exactly one named usage folder;
 * no app is ever dropped. Priority:
 *   1. manual override (user moved the app; persisted in shared
 *      storage, see [FolderOverrideStore])
 *   2. package/label keyword rules below
 *   3. Android app category (ApplicationInfo.category)
 *   4. system apps with no other signal -> System Apps
 *   5. fallback -> Other Apps - Check & Move (only when nothing
 *      above matched; its count is shown so the user can move them)
 *
 * No Android dependency here so the rules are unit-testable with
 * kotlinc alone. Android category ints mirror ApplicationInfo:
 * UNDEFINED=-1, GAME=0, AUDIO=1, VIDEO=2, IMAGE=3, SOCIAL=4,
 * NEWS=5, MAPS=6, PRODUCTIVITY=7, ACCESSIBILITY=8.
 */
data class LauncherAppInfo(
    val packageName: String,
    val label: String,
    val activityName: String = "",
    val androidCategory: Int = -1,
    val isSystem: Boolean = false
)

object AppCategorizer {

    const val COMMUNICATION = "Communication & Calls"
    const val FINANCE = "Finance, Bank & UPI"
    const val TRADING = "Trading & Stocks"
    const val ASTROLOGY = "Astrology, Panchang & Vedic"
    const val SOCIAL = "Social Media"
    const val AUDIO = "Audio, Music & Bhajan"
    const val VIDEO = "Video, OTT & Movies"
    const val AI = "AI Apps"
    const val SHOPPING = "Shopping & Food Delivery"
    const val TRAVEL = "Travel, Maps & Transport"
    const val PHOTOS = "Photos & Camera"
    const val DOCUMENTS = "Documents, PDF & Files"
    const val NEWS = "News & Reading"
    const val HEALTH = "Health & Fitness"
    const val EDUCATION = "Education & Learning"
    const val UTILITIES = "Utilities & Phone Tools"
    const val DEVELOPMENT = "Development, GitHub & Coding"
    const val GAMES = "Games"
    const val SYSTEM = "System Apps"
    const val OTHER = "Other Apps - Check & Move"

    /** Display order on the launcher pages. Empty folders are hidden. */
    val FOLDERS: List<String> = listOf(
        COMMUNICATION, FINANCE, TRADING, ASTROLOGY,
        SOCIAL, AUDIO, VIDEO, AI,
        SHOPPING, TRAVEL, PHOTOS, DOCUMENTS,
        NEWS, HEALTH, EDUCATION, UTILITIES,
        DEVELOPMENT, GAMES, SYSTEM, OTHER
    )

    /** 3 columns x 4 rows; 20 folders fit on at most 2 pages. */
    const val FOLDERS_PER_PAGE = 12

    fun pageCount(nonEmptyFolderCount: Int): Int =
        if (nonEmptyFolderCount <= 0) 1
        else (nonEmptyFolderCount + FOLDERS_PER_PAGE - 1) / FOLDERS_PER_PAGE

    /**
     * Keyword rules in priority order: specific usage first so e.g.
     * ICICI Direct is Trading (not Finance), Astrotalk is Astrology
     * (not Social), and YouTube is Video (not generic Google).
     * Matched as substrings of "package label" lower-cased.
     */
    private val RULES: List<Pair<String, List<String>>> = listOf(
        ASTROLOGY to listOf(
            "astrotalk", "astrology", "astro", "panchang", "kundli",
            "jyotish", "horoscope", "vedic", "muhurta", "drik", "rashifal"
        ),
        TRADING to listOf(
            "zerodha", "kite", "upstox", "groww", "angelone", "angel one",
            "icicidirect", "icici direct", "motilal", "demat", "trading",
            "stocks", "share market", "nse", "bse", "aliceblue", "dhan",
            "fyers", "5paisa", "paytm money"
        ),
        FINANCE to listOf(
            "hdfc", "icici", "sbi", "axis bank", "kotak", "idfc", "canara",
            "bank", "upi", "bhim", "phonepe", "paytm", "googlepay",
            "google pay", "gpay", "cred", "wallet", "finance", "loan",
            "insurance", "mutual fund", "amazon pay", "mobikwik", "freecharge"
        ),
        AI to listOf(
            "chatgpt", "openai", "gemini", "claude", "copilot",
            "perplexity", "deepseek", "meta ai", "meta.ai", "grok",
            "poe.com", "ai chat", "chatbot", "bard"
        ),
        COMMUNICATION to listOf(
            "whatsapp", "telegram", "signal", "messenger", "truecaller",
            "dialer", "phone", "contacts", "messages", "messaging", "sms",
            "gmail", "outlook mail", "skype", "zoom", "google meet",
            "call recorder", "jiochat", "imo", "viber"
        ),
        SOCIAL to listOf(
            "instagram", "facebook", "twitter", "threads", "linkedin",
            "snapchat", "reddit", "pinterest", "sharechat", "moj",
            "tiktok", "social"
        ),
        VIDEO to listOf(
            "youtube", "netflix", "prime video", "hotstar", "jiocinema",
            "jio cinema", "zee5", "sonyliv", "mx player", "vlc", "ott",
            "movies", "video player", "mxplayer", "voot", "aha"
        ),
        AUDIO to listOf(
            "spotify", "gaana", "jiosaavn", "saavn", "wynk", "hungama",
            "bhajan", "music", "podcast", "audible", "radio", "stotra",
            "mantra", "aarti", "songs"
        ),
        SHOPPING to listOf(
            "amazon", "flipkart", "meesho", "myntra", "swiggy", "zomato",
            "blinkit", "zepto", "bigbasket", "ajio", "shopping", "dunzo",
            "instamart", "jiomart", "snapdeal", "nykaa", "food delivery",
            "grocery"
        ),
        TRAVEL to listOf(
            "maps", "uber", "olacabs", "ola cabs", "rapido", "irctc", "makemytrip",
            "goibibo", "booking", "expedia", "redbus", "flight", "train",
            "navigation", "travel", "hotel", "cab", "metro", "yatra"
        ),
        PHOTOS to listOf(
            "camera", "photos", "gallery", "picsart", "canva", "snapseed",
            "lightroom", "photo editor", "wallpaper", "image"
        ),
        DOCUMENTS to listOf(
            "drive", "docs", "sheets", "slides", "pdf", "dropbox",
            "notion", "evernote", "acrobat", "wps", "office", "scanner",
            "camscanner", "file manager", "files", "documents", "keep notes"
        ),
        NEWS to listOf(
            "news", "inshorts", "dailyhunt", "newspaper", "kindle",
            "pocket", "reading", "ebook", "books"
        ),
        HEALTH to listOf(
            "health", "fitness", "apollo", "practo", "pharmeasy", "1mg",
            "yoga", "meditation", "aarogya", "workout", "step counter",
            "pharmacy", "doctor"
        ),
        EDUCATION to listOf(
            "learn", "education", "course", "udemy", "coursera",
            "duolingo", "byju", "unacademy", "khan academy", "classroom",
            "dictionary", "wikipedia", "study", " exam", "exams"
        ),
        DEVELOPMENT to listOf(
            "github", "gitlab", "coding", "code editor", "termux",
            "stackoverflow", "developer", "vscode", "replit", "supabase",
            "vercel", "programming", "compiler"
        ),
        GAMES to listOf(
            "game", "ludo", "candy crush", "pubg", "bgmi", "free fire",
            "chess", "rummy", "dream11", "carrom", "puzzle"
        ),
        UTILITIES to listOf(
            "grokphoneagent", "settings", "clock", "calculator",
            "calendar", "weather", "cleaner", "antivirus", "vpn",
            "translate", "keyboard", "launcher", "tools", "torch",
            "compass", "recorder", "backup"
        )
    )

    private fun folderForAndroidCategory(category: Int): String? = when (category) {
        0 -> GAMES
        1 -> AUDIO
        2 -> VIDEO
        3 -> PHOTOS
        4 -> SOCIAL
        5 -> NEWS
        6 -> TRAVEL
        7 -> DOCUMENTS
        else -> null
    }

    /** Folder for one app. Never null: fallback guarantees placement. */
    fun categorize(
        app: LauncherAppInfo,
        overrides: Map<String, String> = emptyMap()
    ): String {
        overrides[app.packageName]?.let { override ->
            if (override in FOLDERS) return override
        }
        // Our own app is the phone-tools/launcher, not an AI chat app,
        // even though its name contains "Grok".
        if (app.packageName == "com.grokphoneagent") return UTILITIES
        val haystack = (app.packageName + " " + app.label).lowercase()
        for ((folder, keywords) in RULES) {
            if (keywords.any { haystack.contains(it) }) return folder
        }
        folderForAndroidCategory(app.androidCategory)?.let { return it }
        if (app.isSystem) return SYSTEM
        return OTHER
    }

    /**
     * All apps grouped by folder, in [FOLDERS] display order, apps
     * sorted by label inside each folder. Empty folders are omitted.
     */
    fun categorizeAll(
        apps: List<LauncherAppInfo>,
        overrides: Map<String, String> = emptyMap()
    ): LinkedHashMap<String, List<LauncherAppInfo>> {
        val grouped = apps.groupBy { categorize(it, overrides) }
        val result = LinkedHashMap<String, List<LauncherAppInfo>>()
        for (folder in FOLDERS) {
            val inFolder = grouped[folder].orEmpty()
                .sortedBy { it.label.lowercase() }
            if (inFolder.isNotEmpty()) result[folder] = inFolder
        }
        return result
    }

    data class Audit(val total: Int, val placed: Int, val missing: Int) {
        fun line(): String = "Total apps $total | Placed $placed | Missing $missing"
    }

    /** Missing must always be 0: categorize() never drops an app. */
    fun audit(
        apps: List<LauncherAppInfo>,
        overrides: Map<String, String> = emptyMap()
    ): Audit {
        val placed = categorizeAll(apps, overrides).values.sumOf { it.size }
        return Audit(total = apps.size, placed = placed, missing = apps.size - placed)
    }
}
