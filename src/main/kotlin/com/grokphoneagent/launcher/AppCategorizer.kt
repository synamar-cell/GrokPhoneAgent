package com.grokphoneagent.launcher

/**
 * Step 7/7.1 Launcher Mode — pure-Kotlin app categorization.
 *
 * Every launcher app is placed in exactly one named usage folder;
 * no app is ever dropped. Priority (Step 7.1):
 *   1. manual override (user moved the app; persisted in shared
 *      storage, see [FolderOverrideStore])
 *   2. exact package dictionary (known apps, browsers, own app)
 *   3. label keyword rules (specific phrases before generic words)
 *   4. package keyword rules (same dictionary on package tokens)
 *   5. Android app category (ApplicationInfo.category, every
 *      constant mapped; CATEGORY_UNDEFINED falls through)
 *   6. system apps with no other signal -> System Apps
 *   7. fallback -> Other Apps - Check & Move (count shown)
 *
 * Keyword matching is token based to avoid substring false
 * positives that inflated folders on device ("pay" inside other
 * words, "share" inside ShareChat, "tv"/"mx"/"x" fragments):
 * short/ambiguous keywords match whole tokens only, longer ones
 * also match token prefixes (bank -> banking) and, for distinctive
 * words of 7+ letters, substrings of a package segment
 * (incredibleindia -> incredible).
 *
 * Canonical folder names are the stored identity (overrides file);
 * [displayName] gives the short card label. Overrides written with
 * either name are honoured.
 *
 * No Android dependency: unit-testable with kotlinc alone. Android
 * category ints mirror ApplicationInfo: UNDEFINED=-1, GAME=0,
 * AUDIO=1, VIDEO=2, IMAGE=3, SOCIAL=4, NEWS=5, MAPS=6,
 * PRODUCTIVITY=7, ACCESSIBILITY=8.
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

    /** Short card labels (Step 7.1): full name visible, never cut. */
    private val DISPLAY_NAMES: Map<String, String> = mapOf(
        COMMUNICATION to "Communication",
        FINANCE to "Finance & UPI",
        TRADING to "Trading",
        ASTROLOGY to "Astrology & Vedic",
        SOCIAL to "Social Media",
        AUDIO to "Audio & Bhajan",
        VIDEO to "Video & OTT",
        AI to "AI Apps",
        SHOPPING to "Shopping & Food",
        TRAVEL to "Travel & Maps",
        PHOTOS to "Photos",
        DOCUMENTS to "Documents & PDF",
        NEWS to "News",
        HEALTH to "Health",
        EDUCATION to "Education",
        UTILITIES to "Utilities",
        DEVELOPMENT to "Development",
        GAMES to "Games",
        SYSTEM to "System",
        OTHER to "Other Apps"
    )

    fun displayName(folder: String): String = DISPLAY_NAMES[folder] ?: folder

    /** Canonical folder for a stored name (canonical or display). */
    fun canonicalFolder(name: String): String? = when {
        name in FOLDERS -> name
        else -> DISPLAY_NAMES.entries.firstOrNull { it.value == name }?.key
    }

    /**
     * 3 columns x 3 rows = 9 bigger folder cards per page
     * (Step 7.1 final layout): Page 0 News, Page 1 daily folders
     * (Home), Page 2, Page 3 remaining + System + Other.
     */
    const val FOLDERS_PER_PAGE = 9

    fun pageCount(nonEmptyFolderCount: Int): Int =
        if (nonEmptyFolderCount <= 0) 1
        else (nonEmptyFolderCount + FOLDERS_PER_PAGE - 1) / FOLDERS_PER_PAGE

    /**
     * Exact packages we are sure of. Browsers are Utilities, never
     * Social, whatever their declared category says.
     */
    private val EXACT_PACKAGES: Map<String, String> = mapOf(
        "com.grokphoneagent" to UTILITIES,
        "com.whatsapp" to COMMUNICATION,
        "com.whatsapp.w4b" to COMMUNICATION,
        "org.telegram.messenger" to COMMUNICATION,
        "org.thoughtcrime.securesms" to COMMUNICATION,
        "com.google.android.gm" to COMMUNICATION,
        "com.google.android.apps.messaging" to COMMUNICATION,
        "com.google.android.dialer" to COMMUNICATION,
        "com.google.android.contacts" to COMMUNICATION,
        "com.truecaller" to COMMUNICATION,
        "us.zoom.videomeetings" to COMMUNICATION,
        "com.google.android.apps.meetings" to COMMUNICATION,
        "com.microsoft.teams" to COMMUNICATION,
        "com.facebook.katana" to SOCIAL,
        "com.instagram.android" to SOCIAL,
        "com.instagram.barcelona" to SOCIAL,
        "com.twitter.android" to SOCIAL,
        "com.linkedin.android" to SOCIAL,
        "com.snapchat.android" to SOCIAL,
        "com.reddit.frontpage" to SOCIAL,
        "com.pinterest" to SOCIAL,
        "com.android.chrome" to UTILITIES,
        "org.mozilla.firefox" to UTILITIES,
        "com.brave.browser" to UTILITIES,
        "com.opera.browser" to UTILITIES,
        "com.opera.mini.native" to UTILITIES,
        "com.microsoft.emmx" to UTILITIES,
        "com.google.android.youtube" to VIDEO,
        "com.google.android.apps.youtube.music" to AUDIO,
        "com.spotify.music" to AUDIO,
        "com.netflix.mediaclient" to VIDEO,
        "in.startv.hotstar" to VIDEO,
        "com.amazon.avod.thirdpartyclient" to VIDEO,
        "com.google.android.apps.maps" to TRAVEL,
        "com.google.android.apps.photos" to PHOTOS,
        "com.google.android.apps.docs" to DOCUMENTS,
        "com.google.android.apps.docs.editors.docs" to DOCUMENTS,
        "com.google.android.apps.docs.editors.sheets" to DOCUMENTS,
        "com.google.android.apps.nbu.paisa.user" to FINANCE,
        "net.one97.paytm" to FINANCE,
        "com.paytmmall" to SHOPPING,
        "com.phonepe.app" to FINANCE,
        "in.org.npci.upiapp" to FINANCE,
        "com.zerodha.kite3" to TRADING,
        "com.amazon.mshop.android.shopping" to SHOPPING,
        "com.flipkart.android" to SHOPPING,
        "in.swiggy.android" to SHOPPING,
        "com.application.zomato" to SHOPPING,
        "com.ubercab" to TRAVEL,
        "com.olacabs.customer" to TRAVEL,
        "cris.org.in.prs.ima" to TRAVEL,
        "com.openai.chatgpt" to AI,
        "com.google.android.apps.bard" to AI,
        "com.anthropic.claude" to AI,
        "ai.perplexity.app.android" to AI,
        "com.microsoft.copilot" to AI,
        "com.digilocker.android" to DOCUMENTS,
        "in.gov.uidai.mAadhaarPlus" to DOCUMENTS,
        "com.github.android" to DEVELOPMENT
    )

    /**
     * Specific phrases first, before any generic keyword: Paytm
     * Mall is Shopping (not Finance), YouTube Music is Audio (not
     * Video), Google Pay is Finance, Incredible India is Travel,
     * Plantix is Health, bhajan-with-audio-words is Audio while
     * mantra/sadhana/temple practice is Astrology.
     * Matched against the normalized label, then package text.
     */
    private val SPECIFIC_PHRASES: List<Pair<String, List<String>>> = listOf(
        SHOPPING to listOf("paytm mall", "amazon shopping", "tata neu"),
        AUDIO to listOf(
            "youtube music", "amazon music", "jio saavn", "jiosaavn",
            "bhajan audio", "devotional songs", "bhajan songs",
            "hanuman chalisa", "aarti", "chalisa", "stotra",
            "devotional music", "bhakti songs"
        ),
        FINANCE to listOf(
            "google pay", "amazon pay", "paytm bank", "paytm upi",
            "bhim upi", "sbi yono", "yono sbi", "income tax", "itr filing"
        ),
        TRADING to listOf(
            "paytm money", "icici direct", "hdfc securities",
            "axis direct", "kotak securities", "share market",
            "stock market",         ),
        VIDEO to listOf(
            "prime video", "amazon prime", "jio cinema", "jiocinema",
            "mx player", "video editor", "airtel xstream", "tata play"
        ),
        TRAVEL to listOf(
            "incredible india", "google maps", "make my trip",
            "makemytrip", "train booking", "flight booking",
            "hotel booking", "bus booking"
        ),
        HEALTH to listOf(
            "plantix", "apollo pharmacy", "apollo 24", "tata 1mg",
            "crop doctor", "plant doctor", "agriculture"
        ),
        DOCUMENTS to listOf(
            "google drive", "google docs", "google sheets",
            "google slides", "digi locker", "digilocker", "m aadhaar",
            "maadhaar", "aadhaar", "aadhar"
        ),
        PHOTOS to listOf("google photos", "photo editor", "video to photo"),
        NEWS to listOf("google news", "aaj tak", "tv9", "etv", "abp news"),
        COMMUNICATION to listOf(
            "google meet", "video call", "whatsapp business"
        ),
        AI to listOf(
            "meta ai", "ai chat", "ai photo", "ai video", "ai image",
            "chat gpt", "chatgpt"
        ),
        ASTROLOGY to listOf(
            "daily panchang", "hindu calendar", "panchang calendar",
            "kundli matching", "janam kundli", "birth chart"
        )
    )

    /**
     * Generic keyword dictionary in folder-priority order. Applied
     * to label tokens first, then package tokens. Ambiguous short
     * words are in [EXACT_ONLY] and match whole tokens only.
     */
    private val RULES: List<Pair<String, List<String>>> = listOf(
        ASTROLOGY to listOf(
            "astrotalk", "astrology", "astro", "jyotish", "kundli",
            "panchang", "horoscope", "vedic", "vastu", "tarot",
            "numerology", "rashifal", "muhurta", "sadhana", "mantra",
            "temple", "devotional", "bhajan", "drik", "nakshatra",
            "tithi", "zodiac", "palmistry", "feng", "shubh", "graha",
            "navagraha", "remedies", "jyotirlinga", "darshan", "puja",
            "pooja", "aarti", "chalisa", "stotra", "satsang", "gita",
            "ramayana", "mahabharata", "upanishad", "shloka", "sloka",
            "vishnu", "shiva", "hanuman", "ganesh", "lakshmi", "durga",
            "krishna", "sai baba", "iskcon", "sadhguru", "isha"
        ),
        TRADING to listOf(
            "zerodha", "kite", "groww", "upstox", "angelone", "angel",
            "dhan", "demat", "nse", "bse", "stock", "stocks", "share",
            "shares", "trading", "chart", "charts", "option", "options",
            "commodity", "motilal", "oswal", "fyers", "5paisa",
            "aliceblue", "icicidirect", "securities", "broker", "nifty",
            "sensex", "intraday", "futures", "portfolio", "invest",
            "investment", "ipo", "dividend", "forex",
            "crypto", "bitcoin", "coinswitch", "wazirx", "coindcx",
            "smallcase", "tickertape", "trendlyne", "moneycontrol",
            "etmarkets", "markets"
        ),
        AI to listOf(
            "chatgpt", "openai", "gemini", "claude", "copilot",
            "perplexity", "grok", "chatbot", "deepseek", "bard",
            "midjourney", "stable diffusion", "ai assistant",
            "ai writer", "ai generator", "photo ai", "face swap",
            "faceswap", "remini", "lensa", "character ai", "poe"
        ),
        SHOPPING to listOf(
            "amazon", "flipkart", "meesho", "myntra", "ajio",
            "bigbasket", "blinkit", "zepto", "swiggy", "zomato",
            "dunzo", "mall", "store", "shop", "shopping", "mart",
            "jiomart", "instamart", "snapdeal", "nykaa", "grocery",
            "groceries", "food delivery", "ecommerce", "lenskart",
            "firstcry", "purplle", "tata cliq", "tatacliq", "croma",
            "reliance digital", "vijay sales", "decathlon", "ikea",
            "urban company", "urbanclap", "eatsure", "dominos",
            "mcdonalds", "kfc", "pizza", "restaurant", "cafe",
            "blinkit", "milkbasket", "country delight", "licious",
            "freshmenu", "box8", "faasos", "behrouz", "oven story"
        ),
        FINANCE to listOf(
            "bank", "banking", "upi", "pay", "payments", "wallet",
            "loan", "loans", "credit", "debit", "insurance", "mutual",
            "nps", "epf", "itr", "tax", "gst", "invoice", "accounting",
            "hdfc", "icici", "sbi", "axis", "kotak", "idfc", "canara",
            "pnb", "bob", "union bank", "indian bank", "yes bank",
            "federal bank", "bandhan", "rbl", "indusind", "au bank",
            "bhim", "phonepe", "paytm", "gpay", "cred", "mobikwik",
            "freecharge", "payzapp", "slice", "jupiter", "fi money",
            "niyo", "razorpay", "cashfree", "bajaj finserv",
            "bajaj finance", "tata capital", "lic", "policybazaar",
            "acko", "digit insurance", "groww pay", "navi", "kreditbee",
            "moneyview", "earlysalary", "paisabazaar", "bankbazaar",
            "clear tax", "cleartax", "tally", "zoho books", "khata",
            "khatabook", "okcredit", "vyapar", "billing", "finance",
            "financial", "emi", "interest", "fd", "rd", "ppf",
            "pension", "provident", "salary", "expense", "budget",
            "money manager", "splitwise", "famPay", "fampay"
        ),
        HEALTH to listOf(
            "doctor", "hospital", "pharmacy", "medicine", "medicines",
            "fitness", "yoga", "meditation", "health", "ayush", "abha",
            "plantix", "agriculture", "apollo", "practo", "pharmeasy",
            "1mg", "netmeds", "medplus", "wellness", "workout",
            "aarogya", "ayurveda", "ayurvedic", "homeopathy", "clinic",
            "diagnostic", "lab test", "blood", "sugar", "bp monitor",
            "step counter", "pedometer", "sleep", "calorie", "diet",
            "nutrition", "weight loss", "gym", "running", "cycling",
            "strava", "cure fit", "curefit", "cult fit", "healthifyme",
            "mindfulness", "calm", "headspace", "pranayama", "surya",
            "farmer", "farming", "crop", "kisan", "mandi", "agri"
        ),
        EDUCATION to listOf(
            "course", "courses", "learn", "learning", "school", "exam",
            "exams", "tutorial", "academy", "class", "classes",
            "education", "udemy", "coursera", "duolingo", "byjus",
            "byju", "unacademy", "khan", "classroom", "dictionary",
            "wikipedia", "study", "student", "college", "university",
            "coaching", "tuition", "physics", "chemistry", "maths",
            "math", "english speaking", "spoken", "vocabulary",
            "grammar", "quiz", "gk", "current affairs", "upsc", "ssc",
            "neet", "jee", "gate exam", "ias", "ips", "bank exam",
            "railway exam", "testbook", "gradeup", "adda247", "pw",
            "physics wallah", "vedantu", "toppr", "extramarks",
            "skillshare", "edx", "nptel", "swayam", "diksha"
        ),
        NEWS to listOf(
            "news", "newspaper", "samachar", "etv", "tv9", "aaj tak",
            "reading", "inshorts", "dailyhunt", "kindle", "ebook",
            "ebooks", "books", "pocket", "magazine", "hindu newspaper",
            "times of india", "toi", "ndtv", "zee news", "abp",
            "india today", "indiatoday", "bbc", "cnn", "republic",
            "news18", "tv18", "sakshi", "eenadu", "andhra jyothy",
            "telugu news", "hindi news", "live news", "breaking news",
            "editorial", "articles", "blog", "medium"
        ),
        VIDEO to listOf(
            "ott", "tv", "movies", "movie", "cinema", "hotstar",
            "zee5", "sonyliv", "aha", "mx", "prime video", "netflix",
            "youtube", "reels", "shorts", "video", "videos", "vlc",
            "voot", "jiocinema", "jio cinema", "disney", "hulu",
            "hbo", "apple tv", "vimeo", "dailymotion", "player",
            "web series", "series", "serial", "episodes", "streaming",
            "live tv", "dish tv", "tata sky", "d2h", "sun nxt",
            "sunnxt", "hoichoi", "altbalaji", "erosnow", "shemaroo",
            "hungama play", "mxplayer", "kmplayer", "bsplayer",
            "capcut", "kinemaster", "inshot", "vn editor", "filmora"
        ),
        AUDIO to listOf(
            "music", "songs", "song", "radio", "podcast", "podcasts",
            "bhajan", "devotional audio", "spotify", "gaana",
            "jiosaavn", "saavn", "wynk", "hungama", "audible",
            "audiobook", "audiobooks", "stotra", "aarti", "chalisa",
            "mp3", "audio player", "equalizer", "ringtone", "ringtones",
            "kuku fm", "kukufm", "pocket fm", "pocketfm", "storytel",
            "amazon audible", "apple music", "tidal", "deezer",
            "soundcloud", "shazam", "voice recorder", "recorder"
        ),
        COMMUNICATION to listOf(
            "whatsapp", "telegram", "signal", "gmail", "outlook",
            "mail", "email", "messages", "message", "messaging",
            "truecaller", "contacts", "contact", "dialer", "phone",
            "video call", "meet", "zoom", "messenger", "skype",
            "teams", "slack", "discord", "imo", "viber", "jiochat",
            "call recorder", "calls", "caller", "sms", "inbox",
            "yahoo mail", "proton mail", "zoho mail", "spark mail",
            "google voice", "duo", "facetime", "wechat", "line app",
            "hike", "arattai", "kavach", "sanchar"
        ),
        SOCIAL to listOf(
            "facebook", "instagram", "threads", "twitter", "linkedin",
            "snapchat", "sharechat", "moj", "josh", "reddit",
            "pinterest", "tiktok", "social", "dating", "tinder",
            "bumble", "hinge", "quora", "tumblr", "mastodon",
            "clubhouse", "koo", "chingari", "roposo", "trell",
            "public app", "lokal", "apnamart social", "community",
            "matrimony", "shaadi", "bharat matrimony", "jeevansathi"
        ),
        TRAVEL to listOf(
            "irctc", "train", "trains", "flight", "flights", "hotel",
            "hotels", "booking", "maps", "map", "navigation", "bus",
            "cab", "ola", "uber", "rapido", "yatra", "makemytrip",
            "goibibo", "redbus", "incredible india", "travel",
            "expedia", "agoda", "oyo", "treebo", "fabhotels",
            "cleartrip", "ixigo", "confirmtkt", "railyatri",
            "where is my train", "metro", "delhi metro", "hyderabad metro",
            "tsrtc", "apsrtc", "ksrtc", "msrtc", "fastag", "toll",
            "petrol", "fuel", "ev charging", "parking", "compass gps",
            "gps", "location", "weather travel", "airbnb", "hostel",
            "tourism", "tourist", "holiday", "vacation", "trip"
        ),
        DOCUMENTS to listOf(
            "pdf", "scanner", "scan", "drive", "docs", "sheets",
            "slides", "office", "aadhaar", "aadhar", "digilocker",
            "umang", "govt", "government", "passport", "voter",
            "rta", "parivahan", "dropbox", "notion", "evernote",
            "acrobat", "wps", "camscanner", "documents", "document",
            "files", "file manager", "keep notes", "notes", "note",
            "word", "excel", "powerpoint", "ppt", "onedrive",
            "zoho writer", "libreoffice", "ilovepdf", "pdf reader",
            "epfo", "esic", "passport seva", "mparivahan", "digiyatra",
            "cowin", "setu", "aarogya setu", "mygov", "india gov",
            "election", "eci", "pan card", "pan", "driving licence",
            "driving license", "vehicle", "challan", "court", "legal"
        ),
        PHOTOS to listOf(
            "camera", "photos", "photo", "gallery", "picsart", "canva",
            "snapseed", "lightroom", "photo editor", "image", "images", "collage", "filter", "filters",
            "beauty camera", "selfie", "portrait", "photography",
            "gcam", "open camera", "proshot", "facetune", "airbrush",
            "pixlr", "photopea", "background eraser", "bg remover",
            "remove bg", "poster maker", "banner maker", "logo maker",
            "thumbnail maker"
        ),
        DEVELOPMENT to listOf(
            "github", "gitlab", "coding", "code", "termux",
            "stackoverflow", "developer", "vscode", "replit",
            "supabase", "vercel", "programming", "compiler", "python",
            "java", "kotlin", "javascript", "flutter", "android studio",
            "api", "json", "terminal", "ssh", "linux", "ubuntu",
            "docker", "kubernetes", "aws", "azure", "firebase",
            "code editor", "ide", "git", "devops", "sql", "database",
            "postman", "figma", "canva design"
        ),
        GAMES to listOf(
            "game", "games", "ludo", "candy crush", "pubg", "bgmi",
            "free fire", "chess", "rummy", "dream11", "carrom",
            "puzzle", "racing", "cricket game", "football game",
            "teen patti", "poker", "slot", "casino", "mpl", "winzo",
            "zupee", "fantasy", "my11circle", "howzat", "batball11",
            "8 ball pool", "subway surfers", "temple run", "hill climb",
            "clash", "coc", "roblox", "minecraft", "gta", "asphalt",
            "real racing", "car racing", "bike racing", "shooting",
            "sniper", "zombie", "candy", "bubble", "solitaire",
            "sudoku", "crossword", "word game", "quiz game"
        ),
        UTILITIES to listOf(
            "chrome", "brave", "firefox", "opera", "browser", "edge",
            "samsung internet", "duckduckgo", "file manager", "cleaner",
            "vpn", "keyboard", "wallpaper", "launcher", "backup",
            "antivirus", "calculator", "calendar", "clock", "weather",
            "settings", "tools", "toolbox", "torch", "flashlight",
            "compass", "translate", "translator", "qr", "barcode",
            "qr scanner", "speed test", "speedtest", "wifi", "hotspot",
            "data usage", "battery", "storage", "ram", "booster",
            "junk", "cache cleaner", "app lock", "applock", "locker",
            "password manager", "authenticator", "2fa", "otp",
            "alarm", "timer", "stopwatch", "unit converter",
            "converter", "currency converter", "voice recorder",
            "screen recorder", "screenshot", "shareit", "xender",
            "nearby share", "files by google", "gboard", "swiftkey",
            "fancy keyboard", "theme", "themes", "icon pack",
            "widget", "widgets", "live wallpaper", "ringtone maker",
            "caller tune", "truecaller blocker", "spam blocker",
            "saarthi", "grokphoneagent", "phone tools"
        )
    )

    /** Whole-token only: substring/prefix matching would misfire. */
    private val EXACT_ONLY: Set<String> = setOf(
        "pay", "tv", "mx", "x", "ola", "aha", "share", "shares",
        "chart", "charts", "dhan", "kite", "angel", "meet", "mail",
        "phone", "call", "calls", "map", "maps", "bus", "cab",
        "pan", "lic", "sip", "ipo", "fd", "rd", "nps", "epf",
        "itr", "gst", "tax", "upi", "ott", "ai", "gk", "pw",
        "moj", "josh", "koo", "imo", "sms", "gps", "vpn", "qr",
        "bgmi", "pubg", "coc", "gta", "mpl", "toi", "abp", "bbc",
        "cnn", "etv", "tv9", "1mg", "5paisa", "surya", "isha",
        "gita", "puja", "pooja", "note", "notes", "word", "code",
        "git", "api", "sql", "aws", "ide", "trip", "tour", "cafe",
        "pizza", "kfc", "oyo", "zoom", "line", "hike", "calm",
        "sleep", "diet", "gym", "crop", "mandi", "agri", "exam",
        "class", "math", "quiz", "book", "books", "song", "songs",
        "radio", "video", "photo", "image", "scan", "docs",
        "drive", "files", "store", "shop", "mart", "mall", "game",
        "slot", "poker", "chess", "ludo", "news", "blog", "medium"
    )

    private fun tokens(text: String): List<String> =
        text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }

    private fun normalized(text: String): String =
        " " + tokens(text).joinToString(" ") + " "

    private fun keywordMatches(
        keyword: String,
        tokens: List<String>,
        normalizedText: String,
        segments: List<String>
    ): Boolean {
        if (keyword.contains(' ')) {
            return normalizedText.contains(" $keyword ")
        }
        if (keyword in EXACT_ONLY || keyword.length <= 3) {
            return keyword in tokens
        }
        if (tokens.any { it == keyword || it.startsWith(keyword) }) return true
        // Distinctive long words inside a glued package segment,
        // e.g. com.incredibleindia.app, com.paytmmall.app (mall is
        // exact-only, paytm prefix-matches its segment token start).
        if (keyword.length >= 7 && segments.any { it.contains(keyword) }) {
            return true
        }
        return false
    }

    private fun matchRules(
        text: String,
        segments: List<String>
    ): String? {
        val toks = tokens(text)
        val norm = normalized(text)
        // Specific phrases before generic keywords.
        for ((folder, phrases) in SPECIFIC_PHRASES) {
            if (phrases.any { keywordMatches(it, toks, norm, segments) }) {
                return folder
            }
        }
        for ((folder, keywords) in RULES) {
            if (keywords.any { keywordMatches(it, toks, norm, segments) }) {
                return folder
            }
        }
        return null
    }

    /** Every ApplicationInfo.category constant mapped. */
    private fun folderForAndroidCategory(category: Int): String? = when (category) {
        0 -> GAMES          // CATEGORY_GAME
        1 -> AUDIO          // CATEGORY_AUDIO
        2 -> VIDEO          // CATEGORY_VIDEO
        3 -> PHOTOS         // CATEGORY_IMAGE
        4 -> SOCIAL         // CATEGORY_SOCIAL
        5 -> NEWS           // CATEGORY_NEWS
        6 -> TRAVEL         // CATEGORY_MAPS
        7 -> DOCUMENTS      // CATEGORY_PRODUCTIVITY
        8 -> UTILITIES      // CATEGORY_ACCESSIBILITY
        else -> null        // CATEGORY_UNDEFINED (-1): fall through
    }

    /** Folder for one app. Never null: fallback guarantees placement. */
    fun categorize(
        app: LauncherAppInfo,
        overrides: Map<String, String> = emptyMap()
    ): String {
        // 1. Manual override (canonical or display name stored).
        overrides[app.packageName]?.let { override ->
            canonicalFolder(override)?.let { return it }
        }
        // 2. Exact package dictionary (incl. own app, browsers).
        EXACT_PACKAGES[app.packageName]?.let { return it }
        // Label exactly "X" is the social app; a stray x token in
        // other labels must not pull apps into Social.
        if (app.label.trim().equals("X", ignoreCase = true)) return SOCIAL
        // 3. Label keyword rules.
        matchRules(app.label, emptyList())?.let { return it }
        // 4. Package keyword rules.
        val segments = app.packageName.lowercase()
            .split('.').filter { it.isNotEmpty() }
        matchRules(segments.joinToString(" "), segments)?.let { return it }
        // 5. Android category (undefined falls through).
        folderForAndroidCategory(app.androidCategory)?.let { return it }
        // 6/7. System, then fallback.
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

    /**
     * Full audit export text (Step 7.1): every folder with count,
     * app label + package name, Other Apps list complete. Shared
     * by Saarthi Tools export and the launcher long-press export.
     */
    fun auditText(
        apps: List<LauncherAppInfo>,
        overrides: Map<String, String> = emptyMap()
    ): String {
        val grouped = categorizeAll(apps, overrides)
        val audit = audit(apps, overrides)
        return buildString {
            appendLine("Saarthi Phone Agent — app folders audit")
            appendLine(audit.line())
            appendLine()
            for (folder in FOLDERS) {
                val inFolder = grouped[folder].orEmpty()
                appendLine("${displayName(folder)} ($folder) — ${inFolder.size} apps")
                for (app in inFolder) {
                    appendLine("  ${app.label}  [${app.packageName}]")
                }
                appendLine()
            }
        }
    }
}
