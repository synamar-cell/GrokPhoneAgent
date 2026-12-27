package com.grokphoneagent.launcher

/**
 * Step 7.2 regroup — pure-Kotlin app categorization into 27 close
 * usage groups on three group pages (Daily / Life / Work), 3x3
 * cards each, stable positions (empty groups keep their card).
 *
 * Priority: manual override > exact package > specific label
 * phrases > label keywords > package keywords > Android category
 * > system > Other fallback. Every launchable app appears exactly
 * once in the group pages; System & Other combines system apps and
 * the Other fallback, and the audit lists Other separately.
 *
 * Step 7.2 close-examination fix: the broad Android category
 * fallback that put 152 apps in Documents is removed.
 * CATEGORY_PRODUCTIVITY alone NEVER means Documents (it maps to
 * nothing and falls through). Documents is narrow only: PDF,
 * scanner, Drive, Dropbox, Docs, Sheets, Slides, Word, Files,
 * File Manager, RAR/ZIP, TurboScan.
 *
 * Keyword matching is token based (short/ambiguous words whole
 * token only; longer words prefix; distinctive 7+ letter words
 * may match inside a glued token/segment, e.g. ttdevasthanams).
 * Old (Step 7/7.1) folder names in the overrides file are mapped
 * to the new groups by [canonicalFolder].
 *
 * No Android dependency. Category ints mirror ApplicationInfo:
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

    // Page 2 — Daily Groups
    const val COMMUNICATION = "Communication"
    const val BANKS = "Banks"
    const val UPI_CARDS = "UPI & Cards"
    const val TRADING = "Trading"
    const val ASTROLOGY = "Astrology & Vedic"
    const val SOCIAL = "Social Media"
    const val AUDIO = "Audio & Bhajan"
    const val VIDEO = "Video & OTT"
    const val SHOPPING = "Shopping & Food"

    // Page 3 — Life Groups
    const val TRAVEL_HOTELS = "Travel & Hotels"
    const val CAB = "Cab & Transport"
    const val HEALTH = "Health & Medicine"
    const val NEWS_APPS = "News Apps"
    const val PHOTOS = "Photos & Camera"
    const val AI = "AI Apps"
    const val EDUCATION = "Education & Reading"
    const val GOVT = "Govt & ID"
    const val BROWSERS_UTILITIES = "Browsers & Utilities"

    // Page 4 — Work Groups
    const val DOCUMENTS = "Documents & PDF"
    const val NOTES = "Notes & Office"
    const val WORK = "Work & Business"
    const val LOANS = "Loans & Insurance"
    const val HOME_SERVICES = "Home & Services"
    const val RECIPES = "Recipes & Kitchen"
    const val GAMES = "Games"
    const val DEVELOPMENT = "Development"
    const val SYSTEM_OTHER = "System & Other"

    /** Internal fallback identity; shown inside System & Other. */
    const val OTHER = "Other Apps - Check & Move"
    const val SYSTEM = SYSTEM_OTHER

    // Back-compat aliases for older callers/tests.
    const val TRAVEL = TRAVEL_HOTELS
    const val NEWS = NEWS_APPS
    const val UTILITIES = BROWSERS_UTILITIES

    /** Three group pages, 3x3, exact user order (Step 7.2). */
    val PAGE_GROUPS: List<List<String>> = listOf(
        listOf(
            COMMUNICATION, BANKS, UPI_CARDS,
            TRADING, ASTROLOGY, SOCIAL,
            AUDIO, VIDEO, SHOPPING
        ),
        listOf(
            TRAVEL_HOTELS, CAB, HEALTH,
            NEWS_APPS, PHOTOS, AI,
            EDUCATION, GOVT, BROWSERS_UTILITIES
        ),
        listOf(
            DOCUMENTS, NOTES, WORK,
            LOANS, HOME_SERVICES, RECIPES,
            GAMES, DEVELOPMENT, SYSTEM_OTHER
        )
    )

    /** All 27 groups in page order. */
    val FOLDERS: List<String> = PAGE_GROUPS.flatten()

    const val FOLDERS_PER_PAGE = 9

    fun pageCount(nonEmptyFolderCount: Int): Int =
        if (nonEmptyFolderCount <= 0) 1
        else (nonEmptyFolderCount + FOLDERS_PER_PAGE - 1) / FOLDERS_PER_PAGE

    /** Group names are already short/full: display = canonical. */
    fun displayName(folder: String): String =
        if (folder == OTHER) "Other Apps" else folder

    /** Old Step 7/7.1 stored names -> Step 7.2 groups. */
    private val LEGACY_NAMES: Map<String, String> = mapOf(
        "Communication & Calls" to COMMUNICATION,
        "Finance, Bank & UPI" to UPI_CARDS,
        "Finance & UPI" to UPI_CARDS,
        "Trading & Stocks" to TRADING,
        "Astrology, Panchang & Vedic" to ASTROLOGY,
        "Audio, Music & Bhajan" to AUDIO,
        "Video, OTT & Movies" to VIDEO,
        "Shopping & Food Delivery" to SHOPPING,
        "Travel, Maps & Transport" to TRAVEL_HOTELS,
        "Travel & Maps" to TRAVEL_HOTELS,
        "Photos" to PHOTOS,
        "Documents, PDF & Files" to DOCUMENTS,
        "News & Reading" to NEWS_APPS,
        "News" to NEWS_APPS,
        "Health & Fitness" to HEALTH,
        "Health" to HEALTH,
        "Education & Learning" to EDUCATION,
        "Education" to EDUCATION,
        "Utilities & Phone Tools" to BROWSERS_UTILITIES,
        "Utilities" to BROWSERS_UTILITIES,
        "Development, GitHub & Coding" to DEVELOPMENT,
        "System Apps" to SYSTEM_OTHER,
        "System" to SYSTEM_OTHER,
        "Other Apps" to OTHER
    )

    /** Canonical group for a stored name (new, legacy, or Other). */
    fun canonicalFolder(name: String): String? = when {
        name in FOLDERS || name == OTHER -> name
        else -> LEGACY_NAMES[name]
    }

    private val EXACT_PACKAGES: Map<String, String> = mapOf(
        "com.grokphoneagent" to BROWSERS_UTILITIES,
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
        "com.android.chrome" to BROWSERS_UTILITIES,
        "org.mozilla.firefox" to BROWSERS_UTILITIES,
        "com.brave.browser" to BROWSERS_UTILITIES,
        "com.opera.browser" to BROWSERS_UTILITIES,
        "com.opera.mini.native" to BROWSERS_UTILITIES,
        "com.microsoft.emmx" to BROWSERS_UTILITIES,
        "com.google.android.youtube" to VIDEO,
        "com.google.android.apps.youtube.music" to AUDIO,
        "com.spotify.music" to AUDIO,
        "com.netflix.mediaclient" to VIDEO,
        "in.startv.hotstar" to VIDEO,
        "com.amazon.avod.thirdpartyclient" to VIDEO,
        "com.google.android.apps.maps" to CAB,
        "com.google.android.apps.photos" to PHOTOS,
        "com.google.android.apps.docs" to DOCUMENTS,
        "com.google.android.apps.docs.editors.docs" to DOCUMENTS,
        "com.google.android.apps.docs.editors.sheets" to DOCUMENTS,
        "com.google.android.apps.docs.editors.slides" to DOCUMENTS,
        "com.google.android.apps.nbu.paisa.user" to UPI_CARDS,
        "net.one97.paytm" to UPI_CARDS,
        "com.paytmmall" to SHOPPING,
        "com.phonepe.app" to UPI_CARDS,
        "in.org.npci.upiapp" to UPI_CARDS,
        "com.zerodha.kite3" to TRADING,
        "com.amazon.mshop.android.shopping" to SHOPPING,
        "com.flipkart.android" to SHOPPING,
        "in.swiggy.android" to SHOPPING,
        "com.application.zomato" to SHOPPING,
        "com.ubercab" to CAB,
        "com.olacabs.customer" to CAB,
        "cris.org.in.prs.ima" to CAB,
        "com.openai.chatgpt" to AI,
        "com.google.android.apps.bard" to AI,
        "com.anthropic.claude" to AI,
        "ai.perplexity.app.android" to AI,
        "com.microsoft.copilot" to AI,
        "com.digilocker.android" to GOVT,
        "in.gov.uidai.mAadhaarPlus" to GOVT,
        "in.gov.umang.negd.g2c" to GOVT,
        "com.github.android" to DEVELOPMENT,
        "com.android.vending" to BROWSERS_UTILITIES
    )

    /**
     * Specific phrases / named apps first (Step 7.2 video-proof
     * examples), before generic keywords. Matched on label, then
     * package text.
     */
    private val SPECIFIC_PHRASES: List<Pair<String, List<String>>> = listOf(
        SHOPPING to listOf("paytm mall", "amazon shopping", "tata neu"),
        AUDIO to listOf(
            "youtube music", "amazon music", "jio saavn", "jiosaavn",
            "bhajan audio", "devotional songs", "bhajan songs",
            "hanuman chalisa", "devotional music", "bhakti songs"
        ),
        UPI_CARDS to listOf(
            "google pay", "amazon pay", "bhim upi", "credit card",
            "debit card", "paytm upi", "paytm wallet"
        ),
        BANKS to listOf(
            "paytm bank", "sbi yono", "yono sbi", "hdfc bank",
            "icici bank", "axis bank", "kotak bank", "canara bank",
            "union bank", "indian bank", "yes bank", "federal bank",
            "bandhan bank", "idfc first", "au small finance"
        ),
        LOANS to listOf(
            "hdfc life", "icici prudential", "sbi life", "max life",
            "bajaj finance", "bajaj finserv", "tata capital",
            "personal loan", "home loan", "gold loan", "car loan",
            "life insurance", "health insurance", "motor insurance"
        ),
        TRADING to listOf(
            "paytm money", "icici direct", "hdfc securities",
            "axis direct", "kotak securities", "share market",
            "stock market", "trade bazaar", "wint wealth"
        ),
        VIDEO to listOf(
            "prime video", "amazon prime", "jio cinema", "jiocinema",
            "mx player", "video editor", "airtel xstream", "tata play",
            "lionsgate play", "discovery plus"
        ),
        TRAVEL_HOTELS to listOf(
            "incredible india", "make my trip", "makemytrip",
            "flight booking", "hotel booking", "long drive cars",
            "packing list", "bookmyshow", "book my show"
        ),
        CAB to listOf(
            "google maps", "train booking", "bus booking",
            "bharat taxi", "tora cabs", "rail madad", "where is my train"
        ),
        HEALTH to listOf(
            "plantix", "apollo pharmacy", "apollo 24", "tata 1mg",
            "crop doctor", "plant doctor", "heart rate", "ok life care",
            "jan aushadhi", "indian jadibooti", "my cure"
        ),
        GOVT to listOf(
            "digi locker", "digilocker", "m aadhaar", "maadhaar",
            "nextgen parivahan", "voter helpline", "my gov", "mygov",
            "my pan", "mypan"
        ),
        NOTES to listOf("keep notes", "google keep"),
        DOCUMENTS to listOf(
            "google drive", "google docs", "google sheets",
            "google slides", "file manager", "files by google"
        ),
        RECIPES to listOf(
            "hebbars kitchen", "hindi recipes", "kannamma cooks",
            "rajshri food", "yum recipes", "sk recipes"
        ),
        HOME_SERVICES to listOf(
            "tcl home", "urban company", "smart home", "home services"
        ),
        ASTROLOGY to listOf(
            "daily panchang", "hindu calendar", "panchang calendar",
            "kundli matching", "janam kundli", "birth chart",
            "shanti club"
        ),
        PHOTOS to listOf("google photos", "photo editor"),
        NEWS_APPS to listOf("google news", "aaj tak"),
        COMMUNICATION to listOf("google meet", "video call", "whatsapp business"),
        AI to listOf(
            "meta ai", "ai chat", "ai photo", "ai video", "ai image",
            "chat gpt", "mivi ai"
        )
    )

    /** Generic dictionary in priority order. */
    private val RULES: List<Pair<String, List<String>>> = listOf(
        ASTROLOGY to listOf(
            "astrotalk", "astrology", "astro", "jyotish", "kundli",
            "panchang", "horoscope", "vedic", "vastu", "tarot",
            "numerology", "rashifal", "muhurta", "sadhana", "mantra",
            "temple", "devasthanam", "ttdevasthanams", "rajved",
            "devotional", "bhajan", "drik", "nakshatra", "tithi",
            "zodiac", "palmistry", "navagraha", "darshan", "puja",
            "pooja", "aarti", "chalisa", "stotra", "satsang", "gita",
            "ramayana", "mahabharata", "upanishad", "shloka", "sloka",
            "vishnu", "shiva", "hanuman", "ganesh", "lakshmi", "durga",
            "krishna", "sai baba", "iskcon", "sadhguru", "isha",
            "shubh", "graha", "remedies", "jyotirlinga", "feng"
        ),
        RECIPES to listOf(
            "recipes", "recipe", "kitchen", "cooking", "cookbook",
            "hebbars", "kannamma", "rajshri", "tadka", "wonderchef",
            "chef", "baking", "veg recipes", "food recipes",
            "indian recipes", "cookpad", "tarla", "sanjeev kapoor",
            "vahchef", "ranveer brar", "kunal kapur"
        ),
        AI to listOf(
            "chatgpt", "openai", "gemini", "claude", "copilot",
            "perplexity", "grok", "chatbot", "deepseek", "bard",
            "genspark", "gamma", "kimi", "manus", "mivi", "qwen",
            "roar", "midjourney", "stable diffusion", "ai assistant",
            "ai writer", "ai generator", "photo ai", "face swap",
            "faceswap", "remini", "lensa", "character ai", "poe",
            "huggingface", "ollama", "mistral", "llama", "grok ai"
        ),
        TRADING to listOf(
            "zerodha", "kite", "groww", "upstox", "angelone", "angel",
            "dhan", "demat", "nse", "bse", "stock", "stocks", "share",
            "shares", "trading", "chart", "charts", "option", "options",
            "commodity", "motilal", "oswal", "fyers", "5paisa",
            "aliceblue", "icicidirect", "securities", "broker", "nifty",
            "sensex", "intraday", "futures", "portfolio", "invest",
            "investment", "ipo", "dividend", "forex", "crypto",
            "bitcoin", "coinswitch", "wazirx", "coindcx", "smallcase",
            "tickertape", "trendlyne", "moneycontrol", "etmarkets",
            "markets", "stoxkart", "tradetron", "tribe", "univest",
            "wint", "wealth", "small case", "mutual fund", "sip",
            "kuvera", "et money", "paytm money"
        ),
        LOANS to listOf(
            "loan", "loans", "insurance", "credit", "zavo", "navi",
            "kreditbee", "moneyview", "earlysalary", "paisabazaar",
            "bankbazaar", "policybazaar", "acko", "lic", "emi",
            "bajaj", "fincorp", "finserv", "lending", "borrow",
            "kredit", "slice credit", "mpokket", "fibe", "kissht",
            "stashfin", "moneytap", "flexmoney", "pay later",
            "bnpl", "gold loan", "instant loan", "cash loan",
            "digit insurance", "go digit", "tata aig", "hdfc ergo",
            "icici lombard", "star health", "niva bupa", "care health"
        ),
        BANKS to listOf(
            "bank", "banking", "hdfc", "icici", "sbi", "axis", "kotak",
            "idfc", "canara", "pnb", "bob", "bandhan", "rbl",
            "indusind", "federal", "yono", "imobile", "bob world",
            "union", "baroda", "punjab national", "central bank",
            "indian overseas", "uco", "bank of india", "bank of maharashtra",
            "karnataka bank", "karur", "city union", "dhanlaxmi",
            "south indian bank", "tamilnad mercantile", "jammu kashmir",
            "jk bank", "ausmall", "equitas", "ujjivan", "suryoday",
            "fincare", "jana", "esaf", "nainital", "cosmos", "saraswat"
        ),
        UPI_CARDS to listOf(
            "upi", "pay", "payments", "wallet", "bhim", "phonepe",
            "paytm", "gpay", "cred", "mobikwik", "freecharge",
            "payzapp", "slice", "jupiter", "fi money", "niyo",
            "razorpay", "cashfree", "famPay", "fampay", "cards",
            "card", "prepaid", "fastag recharge", "bill pay",
            "bill payment", "recharge", "dth recharge", "money transfer",
            "send money", "rupee", "rupees", "paisa", "cashback",
            "rewards", "points", "amazon pay", "airtel money",
            "jio pay", "jiopay", "whatsapp pay", "samsung pay"
        ),
        GOVT to listOf(
            "aadhaar", "aadhar", "digilocker", "umang", "govt",
            "government", "passport", "voter", "rta", "parivahan",
            "mparivahan", "meeseva", "tgspdcl", "ecourts", "ecourt",
            "mygov", "mypan", "maadhaar", "epfo", "esic", "cowin",
            "aarogya setu", "setu", "digiyatra", "election", "eci",
            "pan card", "driving licence", "driving license",
            "challan", "court", "legal", "india gov", "pm kisan",
            "pmkisan", "jan dhan", "ration", "pds", "electricity board",
            "water board", "municipal", "ghmdc", "ghmc", "bbmp",
            "property tax", "birth certificate", "income certificate",
            "caste certificate", "domicile", "land records", "dharani",
            "bhoomi", "bhulekh", "khasra", "khatauni", "7/12",
            "spdcl", "discom", "bijli", "vidyut", "mseb", "tneb",
            "kseb", "bescom", "tsspdcl", "apspdcl", "apepdcl"
        ),
        NOTES to listOf(
            "todoist", "notion", "obsidian", "keep notes", "notebook",
            "notes", "note", "evernote", "onenote", "bear notes",
            "joplin", "simplenote", "color note", "colornote",
            "note taking", "diary", "journal", "todo", "to do",
            "task", "tasks", "checklist", "reminders", "reminder",
            "planner", "organizer", "evernote", "zoho notebook",
            "microsoft to do", "google tasks", "ticktick", "any do",
            "anydo", "wunderlist", "habit tracker", "habits"
        ),
        DOCUMENTS to listOf(
            "pdf", "scanner", "turboscan", "drive", "dropbox",
            "docs", "sheets", "slides", "word", "files",
            "file manager", "rar", "zip", "acrobat", "ilovepdf",
            "pdf reader", "camscanner", "adobe scan", "microsoft lens",
            "office lens", "scanbot", "genius scan", "vflat",
            "onedrive", "box drive", "mega drive", "terabox"
        ),
        WORK to listOf(
            "fedex", "delhivery", "courier", "logistics", "shipping",
            "parcel", "business", "work", "invoice", "accounting",
            "gst", "tally", "vyapar", "khatabook", "okcredit",
            "billing", "zoho books", "khata", "itr", "tax", "cleartax",
            "clear tax", "income tax", "epf", "nps", "pension",
            "provident", "salary", "hrms", "attendance", "payroll",
            "crm", "salesforce", "hubspot", "zoho", "freshworks",
            "shopify", "seller", "seller central", "amazon seller",
            "flipkart seller", "meesho supplier", "indiamart",
            "tradeindia", "justdial business", "google business",
            "linkedin jobs", "naukri", "indeed", "shine jobs",
            "monster jobs", "foundit", "apna jobs", "workindia",
            "internshala", "jobs", "job search", "career", "resume",
            "cv maker", "dtdc", "bluedart", "blue dart", "ecom express",
            "xpressbees", "shadowfax", "porter", "borzo", "shiprocket"
        ),
        HOME_SERVICES to listOf(
            "tcl", "miracast", "urban company", "urbanclap", "home",
            "appliance", "smart home", "tv remote", "remote control",
            "chromecast", "fire tv", "android tv", "google home",
            "alexa", "echo", "smart bulb", "smart plug", "cctv",
            "security camera", "doorbell", "intercom", "society",
            "apartment", "nobroker", "magicbricks", "99acres",
            "housing", "square yards", "property", "real estate",
            "rent", "rental", "pg", "hostel booking", "coliving",
            "cleaning service", "plumber", "electrician", "carpenter",
            "painter", "pest control", "salon at home", "yes madam",
            "housejoy", "bro4u", "snabbit", "pronto"
        ),
        CAB to listOf(
            "cab", "cabs", "taxi", "uber", "ola", "rapido", "ather",
            "bharat taxi", "cardekho", "bikedekho", "driveu",
            "gomechanic", "park", "parkplus", "railone", "rail",
            "tsavaari", "tora", "revv", "savaari", "irctc", "train",
            "trains", "bus", "metro", "maps", "map", "navigation",
            "gps", "fastag", "toll", "petrol", "fuel", "ev charging",
            "parking", "car", "bike", "vehicle service", "mechanic",
            "zoomcar", "self drive", "car rental", "bike rental",
            "bounce", "yulu", "vogo", "drivezy", "mychoize",
            "indrive", "in drive", "blusmart", "blu smart",
            "namma yatri", "yatri", "auto rickshaw", "rickshaw",
            "confirmtkt", "railyatri", "ixigo trains", "redbus",
            "abhibus", "tsrtc", "apsrtc", "ksrtc", "msrtc",
            "delhi metro", "hyderabad metro", "bmrcl", "dmrc",
            "compass", "location", "ola electric", "ather energy",
            "tvs iqube", "bajaj chetak", "hero vida", "revolt",
            "okinawa", "ampere", "pure ev", "komaki", "lectrix"
        ),
        TRAVEL_HOTELS to listOf(
            "travel", "hotel", "hotels", "flight", "flights",
            "skyscanner", "spicejet", "trivago", "easemytrip",
            "bharatyatra", "bookmyshow", "justickets", "pvr",
            "inox", "ticketnew", "makemytrip", "goibibo", "yatra",
            "expedia", "agoda", "oyo", "treebo", "fabhotels",
            "cleartrip", "ixigo", "airbnb", "hostel", "tourism",
            "tourist", "holiday", "vacation", "trip", "booking",
            "indigo", "air india", "vistara", "akasa", "emirates",
            "qatar airways", "singapore airlines", "lufthansa",
            "british airways", "cathay", "thai airways", "malaysia airlines",
            "airasia", "air asia", "go first", "goair", "alliance air",
            "star air", "flybig", "ticket booking", "movie tickets",
            "event tickets", "district by zomato", "insider",
            "paytm insider", "holidify", "thrillophilia", "klook",
            "viator", "getyourguide", "headout", "wanderon",
            "incredible india", "packing", "long drive"
        ),
        VIDEO to listOf(
            "ott", "tv", "movies", "movie", "cinema", "hotstar",
            "zee5", "sonyliv", "aha", "mx", "netflix", "youtube",
            "reels", "shorts", "video", "videos", "vlc", "voot",
            "jiocinema", "disney", "hulu", "hbo", "vimeo",
            "dailymotion", "player", "web series", "series", "serial",
            "episodes", "streaming", "live tv", "dish tv", "tata sky",
            "d2h", "sun nxt", "sunnxt", "hoichoi", "altbalaji",
            "erosnow", "shemaroo", "hungama play", "mxplayer",
            "capcut", "kinemaster", "inshot", "filmora", "discovery",
            "dramabox", "flixfox", "jojo", "lionsgate", "livmobile",
            "ottplay", "quicktv", "vanced", "vega", "reelshort",
            "dramawave", "shortmax", "flextv", "minitv", "amazon mini",
            "stage app", "ullu", "prime video", "apple tv",
            "jio tv", "jiotv", "airtel xstream", "xstream",
            "watcho", "distrotv", "plex", "kodi", "stremio"
        ),
        AUDIO to listOf(
            "music", "songs", "song", "radio", "podcast", "podcasts",
            "bhajan", "spotify", "gaana", "jiosaavn", "saavn", "wynk",
            "hungama", "audible", "audiobook", "audiobooks", "mp3",
            "audio player", "equalizer", "ringtone", "ringtones",
            "kuku fm", "kukufm", "pocket fm", "pocketfm", "storytel",
            "apple music", "tidal", "deezer", "soundcloud", "shazam",
            "voice recorder", "recorder", "fm radio", "air radio",
            "prasar bharati", "newsonair", "spotify lite"
        ),
        HEALTH to listOf(
            "doctor", "hospital", "pharmacy", "medicine", "medicines",
            "fitness", "yoga", "meditation", "health", "ayush", "abha",
            "plantix", "agriculture", "patanjali", "apollo", "practo",
            "pharmeasy", "1mg", "netmeds", "medplus", "wellness",
            "workout", "aarogya", "ayurveda", "ayurvedic", "homeo",
            "homeopathy", "clinic", "diagnostic", "lab test", "blood",
            "sugar", "bp monitor", "step counter", "pedometer", "sleep",
            "calorie", "diet", "nutrition", "weight loss", "gym",
            "running", "cycling", "strava", "curefit", "cult fit",
            "healthifyme", "mindfulness", "calm", "headspace",
            "pranayama", "farmer", "farming", "crop", "kisan", "mandi",
            "agri", "fitelo", "heart rate", "hqr", "jadibooti",
            "aushadhi", "medlife", "cure", "noisefit", "peaklife",
            "fitbit", "google fit", "samsung health", "mi fit",
            "zepp", "noisefit", "boat wave", "fastrack reflex",
            "goqii", "healthians", "thyrocare", "lal pathlabs",
            "dr lal", "srl diagnostics", "metropolis", "orange health",
            "mfine", "docprime", "lybrate", "eka care", "ekacare",
            "tata health", "mediassist", "insurance health"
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
            "neet", "jee", "ias", "ips", "testbook", "adda247",
            "physics wallah", "vedantu", "toppr", "extramarks",
            "skillshare", "edx", "nptel", "swayam", "diksha",
            "pratilipi", "kindle", "ebook", "ebooks", "books",
            "reading", "pocket", "magazine", "audiobook reading",
            "story", "stories", "novel", "comics", "manga", "webtoon",
            "wattpad", "inkitt", "dreame", "goodnovel", "pocket novel",
            "kuku", "matrubharti", "storymirror", "juggernaut"
        ),
        NEWS_APPS to listOf(
            "news", "newspaper", "samachar", "etv", "tv9", "aaj tak",
            "inshorts", "dailyhunt", "hindu newspaper", "times of india",
            "toi", "ndtv", "zee news", "abp", "india today",
            "indiatoday", "bbc", "cnn", "republic", "news18", "sakshi",
            "eenadu", "andhra jyothy", "telugu news", "hindi news",
            "live news", "breaking news", "editorial", "articles",
            "blog", "medium", "way2news", "public app", "lokal",
            "josh talks", "the print", "theprint", "scroll",
            "the wire", "quint", "newslaundry", "alt news", "boom",
            "deccan herald", "deccan chronicle", "the tribune",
            "hindustan times", "indian express", "business standard",
            "economic times", "mint", "livemint", "moneycontrol news"
        ),
        SHOPPING to listOf(
            "amazon", "flipkart", "meesho", "myntra", "ajio",
            "bigbasket", "blinkit", "zepto", "swiggy", "zomato",
            "dunzo", "mall", "store", "shop", "shopping", "mart",
            "jiomart", "instamart", "snapdeal", "nykaa", "grocery",
            "groceries", "food delivery", "ecommerce", "lenskart",
            "firstcry", "purplle", "tata cliq", "tatacliq", "croma",
            "reliance digital", "vijay sales", "decathlon", "ikea",
            "eatsure", "dominos", "mcdonalds", "kfc", "pizza",
            "restaurant", "cafe", "milkbasket", "country delight",
            "licious", "freshmenu", "box8", "faasos", "behrouz",
            "oven story", "play store", "google play", "app store",
            "galaxy store", "getapps", "apkpure", "apkmirror",
            "fdroid", "f droid", "aurora store", "huawei appgallery"
        ),
        COMMUNICATION to listOf(
            "whatsapp", "telegram", "signal", "gmail", "outlook",
            "mail", "email", "messages", "message", "messaging",
            "truecaller", "contacts", "contact", "dialer", "phone",
            "video call", "meet", "zoom", "messenger", "skype",
            "teams", "slack", "discord", "imo", "viber", "jiochat",
            "call recorder", "calls", "caller", "sms", "inbox",
            "yahoo mail", "proton mail", "zoho mail", "spark mail",
            "google voice", "duo", "wechat", "line app", "hike",
            "arattai", "sanchar", "mails", "e mail"
        ),
        SOCIAL to listOf(
            "facebook", "instagram", "threads", "twitter", "linkedin",
            "snapchat", "sharechat", "moj", "josh", "reddit",
            "pinterest", "tiktok", "social", "dating", "tinder",
            "bumble", "hinge", "quora", "tumblr", "mastodon",
            "clubhouse", "koo", "chingari", "roposo", "trell",
            "community", "matrimony", "shaadi", "bharat matrimony",
            "jeevansathi", "public", "lokal app"
        ),
        PHOTOS to listOf(
            "camera", "photos", "photo", "gallery", "albums", "album",
            "picsart", "canva", "snapseed", "lightroom", "image",
            "images", "collage", "filter", "filters", "beauty camera",
            "selfie", "portrait", "photography", "gcam", "open camera",
            "hidden camera", "proshot", "facetune", "airbrush", "pixlr",
            "background eraser", "bg remover", "remove bg",
            "poster maker", "banner maker", "logo maker",
            "thumbnail maker", "google photos", "mi gallery",
            "samsung gallery", "oneplus gallery", "vivo gallery"
        ),
        DEVELOPMENT to listOf(
            "github", "gitlab", "coding", "code", "termux",
            "stackoverflow", "developer", "vscode", "replit",
            "supabase", "vercel", "programming", "compiler", "python",
            "java", "kotlin", "javascript", "flutter", "android studio",
            "api", "json", "terminal", "ssh", "linux", "ubuntu",
            "docker", "kubernetes", "aws", "azure", "firebase",
            "code editor", "ide", "git", "devops", "sql", "database",
            "postman", "figma"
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
            "sudoku", "crossword", "word game", "quiz game",
            "cricbuzz", "espncricinfo", "hotstar cricket", "ipl",
            "cricket", "football", "sports", "sport"
        ),
        BROWSERS_UTILITIES to listOf(
            "chrome", "brave", "firefox", "opera", "browser",
            "browsers", "edge", "samsung internet", "duckduckgo",
            "twilight", "cleaner", "vpn", "keyboard", "wallpaper",
            "launcher", "backup", "antivirus", "calculator",
            "calendar", "clock", "weather", "settings", "themes",
            "theme", "tools", "toolbox", "torch", "flashlight",
            "compass", "translate", "translator", "qr", "barcode",
            "qr scanner", "speed test", "speedtest", "wifi", "hotspot",
            "data usage", "battery", "storage", "ram", "booster",
            "junk", "cache cleaner", "app lock", "applock", "locker",
            "password manager", "authenticator", "2fa", "otp",
            "alarm", "timer", "stopwatch", "unit converter",
            "converter", "currency converter", "screen recorder",
            "screenshot", "shareit", "xender", "nearby share",
            "gboard", "swiftkey", "icon pack", "widget", "widgets",
            "live wallpaper", "ringtone maker", "imanager",
            "phone manager", "device care", "security", "optimizer",
            "saarthi", "grokphoneagent", "phone tools", "blue light",
            "night mode", "eye care", "reading mode"
        )
    )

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
        "git", "api", "sql", "aws", "ide", "trip", "cafe",
        "pizza", "kfc", "oyo", "zoom", "line", "hike", "calm",
        "sleep", "diet", "gym", "crop", "mandi", "agri", "exam",
        "class", "math", "quiz", "book", "books", "song", "songs",
        "radio", "video", "photo", "image", "scan", "docs",
        "drive", "files", "store", "shop", "mart", "mall", "game",
        "slot", "poker", "chess", "ludo", "news", "blog", "medium",
        "home", "car", "bike", "rail", "cure", "work", "jobs",
        "card", "cards", "bank", "loan", "roar", "vega", "jojo",
        "hqr", "fit", "zip", "rar", "pdf", "tcl", "pvr", "inox",
        "park", "scanner", "railone", "zavo", "tribe", "wint", "gamma", "kimi"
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
        if (keyword.length >= 7 &&
            (segments + tokens).any { it.contains(keyword) }
        ) {
            return true
        }
        return false
    }

    private fun matchRules(text: String, segments: List<String>): String? {
        val toks = tokens(text)
        val norm = normalized(text)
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

    /**
     * Android category fallback, narrowed (Step 7.2):
     * PRODUCTIVITY (7) maps to NOTHING — it alone never means
     * Documents (that caused Documents = 152 on device).
     */
    private fun folderForAndroidCategory(category: Int): String? = when (category) {
        0 -> GAMES
        1 -> AUDIO
        2 -> VIDEO
        3 -> PHOTOS
        4 -> SOCIAL
        5 -> NEWS_APPS
        6 -> CAB
        7 -> null // PRODUCTIVITY: never Documents on its own
        8 -> BROWSERS_UTILITIES
        else -> null
    }

    /** Group for one app; OTHER is the internal fallback. */
    fun categorize(
        app: LauncherAppInfo,
        overrides: Map<String, String> = emptyMap()
    ): String {
        overrides[app.packageName]?.let { override ->
            canonicalFolder(override)?.let { return it }
        }
        EXACT_PACKAGES[app.packageName]?.let { return it }
        if (app.label.trim().equals("X", ignoreCase = true)) return SOCIAL
        matchRules(app.label, emptyList())?.let { return it }
        val segments = app.packageName.lowercase()
            .split('.').filter { it.isNotEmpty() }
        matchRules(segments.joinToString(" "), segments)?.let { return it }
        folderForAndroidCategory(app.androidCategory)?.let { return it }
        if (app.isSystem) return SYSTEM_OTHER
        return OTHER
    }

    /**
     * All 27 groups in page order, including empty groups (stable
     * card positions). System + Other fallback merge into
     * System & Other. Every app appears exactly once.
     */
    fun categorizeAll(
        apps: List<LauncherAppInfo>,
        overrides: Map<String, String> = emptyMap()
    ): LinkedHashMap<String, List<LauncherAppInfo>> {
        val grouped = apps.groupBy {
            val folder = categorize(it, overrides)
            if (folder == OTHER) SYSTEM_OTHER else folder
        }
        val result = LinkedHashMap<String, List<LauncherAppInfo>>()
        for (folder in FOLDERS) {
            result[folder] = grouped[folder].orEmpty()
                .sortedBy { it.label.lowercase() }
        }
        return result
    }

    /** Apps that fell back to Other (audit list, separately). */
    fun otherApps(
        apps: List<LauncherAppInfo>,
        overrides: Map<String, String> = emptyMap()
    ): List<LauncherAppInfo> = apps
        .filter { categorize(it, overrides) == OTHER }
        .sortedBy { it.label.lowercase() }

    data class Audit(val total: Int, val placed: Int, val missing: Int) {
        fun line(): String = "Total apps $total | Placed $placed | Missing $missing"
    }

    fun audit(
        apps: List<LauncherAppInfo>,
        overrides: Map<String, String> = emptyMap()
    ): Audit {
        val placed = categorizeAll(apps, overrides).values.sumOf { it.size }
        return Audit(total = apps.size, placed = placed, missing = apps.size - placed)
    }

    /**
     * Audit export: folder counts, label + package per app, and
     * the complete Other list separately (Step 7.2).
     */
    fun auditText(
        apps: List<LauncherAppInfo>,
        overrides: Map<String, String> = emptyMap()
    ): String {
        val grouped = categorizeAll(apps, overrides)
        val other = otherApps(apps, overrides)
        val audit = audit(apps, overrides)
        return buildString {
            appendLine("Saarthi Phone Agent — app folders audit")
            appendLine(audit.line())
            appendLine(
                "Documents & PDF: ${grouped[DOCUMENTS].orEmpty().size} | " +
                    "Other (inside System & Other): ${other.size}"
            )
            appendLine()
            for (folder in FOLDERS) {
                val inFolder = grouped[folder].orEmpty()
                appendLine("$folder — ${inFolder.size} apps")
                for (app in inFolder) {
                    appendLine("  ${app.label}  [${app.packageName}]")
                }
                appendLine()
            }
            appendLine("Other Apps - Check & Move (complete list) — ${other.size} apps")
            for (app in other) {
                appendLine("  ${app.label}  [${app.packageName}]")
            }
        }
    }
}
