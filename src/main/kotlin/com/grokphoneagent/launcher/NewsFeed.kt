package com.grokphoneagent.launcher

import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Step 7.1 Page 0 live news: public RSS only, no login, no
 * paywall scraping, no ads/autoplay/notifications.
 *
 * Feed URLs below were verified live (HTTP 200 + RSS XML) from
 * the build environment on 2026-12-27. Eenadu, ABN Andhra Jyothy
 * and Way2News had no verifiable public RSS at their obvious
 * URLs (HTML/404), so they are omitted rather than invented.
 * A failed feed is hidden; it never crashes or blanks the page.
 *
 * Pure Kotlin (parser/cache/time-ago) so it unit-tests with
 * kotlinc alone; Android does the HTTP + image loading.
 */
data class NewsItem(
    val title: String,
    val link: String,
    val source: String,
    val category: String,
    val publishedMillis: Long,
    val imageUrl: String = ""
)

data class NewsFeedDef(
    val source: String,
    val category: String,
    val url: String
)

object NewsFeeds {
    const val ALL = "All"
    const val TELUGU = "Telugu"
    const val ENGLISH = "English"
    const val BUSINESS = "Business"
    const val SPORTS = "Sports"

    val CHIPS: List<String> = listOf(ALL, TELUGU, ENGLISH, BUSINESS, SPORTS)

    /** Verified public RSS feeds only. */
    val FEEDS: List<NewsFeedDef> = listOf(
        NewsFeedDef("Sakshi", TELUGU, "https://www.sakshi.com/rss.xml"),
        NewsFeedDef("TV9 Telugu", TELUGU, "https://tv9telugu.com/feed"),
        NewsFeedDef(
            "The Hindu", ENGLISH,
            "https://www.thehindu.com/news/national/feeder/default.rss"
        ),
        NewsFeedDef(
            "NDTV", ENGLISH,
            "https://feeds.feedburner.com/ndtvnews-top-stories"
        ),
        NewsFeedDef(
            "Times of India", ENGLISH,
            "https://timesofindia.indiatimes.com/rssfeedstopstories.cms"
        ),
        NewsFeedDef(
            "BusinessLine", BUSINESS,
            "https://www.thehindubusinessline.com/feeder/default.rss"
        ),
        NewsFeedDef(
            "Times of India Business", BUSINESS,
            "https://timesofindia.indiatimes.com/rssfeeds/1898055.cms"
        ),
        NewsFeedDef(
            "The Hindu Sport", SPORTS,
            "https://www.thehindu.com/sport/feeder/default.rss"
        ),
        NewsFeedDef(
            "Times of India Sports", SPORTS,
            "https://timesofindia.indiatimes.com/rssfeeds/4719148.cms"
        )
    )

    fun filterByChip(items: List<NewsItem>, chip: String): List<NewsItem> =
        if (chip == ALL) items else items.filter { it.category == chip }

    /** Chips that have at least one feed (hide chip if no feed). */
    fun availableChips(): List<String> =
        CHIPS.filter { chip ->
            chip == ALL || FEEDS.any { it.category == chip }
        }

    fun timeAgo(publishedMillis: Long, nowMillis: Long): String {
        if (publishedMillis <= 0L) return ""
        val diff = nowMillis - publishedMillis
        if (diff < 60_000L) return "just now"
        val minutes = diff / 60_000L
        if (minutes < 60) return "${minutes}m ago"
        val hours = minutes / 60
        if (hours < 24) return "${hours}h ago"
        val days = hours / 24
        return if (days == 1L) "1d ago" else "${days}d ago"
    }
}

object RssParser {

    /**
     * Parse one RSS document. Malformed/empty input returns an
     * empty list (failed feed hidden, never crash).
     */
    fun parse(xml: String, feed: NewsFeedDef, maxItems: Int = 25): List<NewsItem> {
        if (xml.isBlank() || !xml.contains("<item")) return emptyList()
        val items = mutableListOf<NewsItem>()
        val itemRegex = Regex("(?is)<item[\\s>].*?</item>")
        for (match in itemRegex.findAll(xml)) {
            if (items.size >= maxItems) break
            val block = match.value
            val title = clean(tagText(block, "title"))
            val link = clean(tagText(block, "link"))
            if (title.isBlank() || link.isBlank()) continue
            items += NewsItem(
                title = title,
                link = link,
                source = feed.source,
                category = feed.category,
                publishedMillis = parseDate(
                    tagText(block, "pubDate").ifBlank {
                        tagText(block, "dc:date")
                    }
                ),
                imageUrl = imageUrl(block)
            )
        }
        return items
    }

    private fun tagText(block: String, tag: String): String {
        val regex = Regex(
            "(?is)<" + Regex.escape(tag) + "(?:\\s[^>]*)?>(.*?)</" +
                Regex.escape(tag) + ">"
        )
        return regex.find(block)?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun imageUrl(block: String): String {
        val patterns = listOf(
            Regex("(?is)<media:content[^>]+url\\s*=\\s*\"([^\"]+)\""),
            Regex("(?is)<media:thumbnail[^>]+url\\s*=\\s*\"([^\"]+)\""),
            Regex("(?is)<enclosure[^>]+url\\s*=\\s*\"([^\"]+)\""),
            Regex("(?is)<img[^>]+src\\s*=\\s*\"([^\"]+)\""),
            Regex("(?is)<img[^>]+src\\s*=\\s*'([^']+)'")
        )
        for (pattern in patterns) {
            val url = pattern.find(block)?.groupValues?.getOrNull(1)
                ?.let { clean(it) }.orEmpty()
            if (url.startsWith("http")) return url
        }
        return ""
    }

    fun clean(raw: String): String {
        var text = raw.trim()
        text = text.replace(Regex("(?is)<!\\[CDATA\\[(.*?)\\]\\]>"), "$1")
        text = text.replace(Regex("(?is)<[^>]+>"), " ")
        text = text
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
        text = Regex("&#(\\d+);").replace(text) { m ->
            m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: " "
        }
        return text.replace(Regex("\\s+"), " ").trim()
    }

    fun parseDate(raw: String): Long {
        val value = clean(raw)
        if (value.isBlank()) return 0L
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm Z",
            "yyyy-MM-dd'T'HH:mm:ssZ",
            "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
            "yyyy-MM-dd HH:mm:ss"
        )
        // ISO offsets like +05:30 -> +0530 for SimpleDateFormat.
        val normalized = value.replace(
            Regex("([+-]\\d{2}):(\\d{2})$"), "$1$2"
        )
        for (format in formats) {
            try {
                val parsed = SimpleDateFormat(format, Locale.US)
                    .apply { isLenient = true }
                    .parse(normalized)
                if (parsed != null) return parsed.time
            } catch (e: Exception) {
                // Try the next format; bad dates become 0, not a crash.
            }
        }
        return 0L
    }
}

/**
 * Headline + image-metadata cache in shared storage
 * (Download/saarthi-news-cache.json): offline page shows cached
 * cards with their updated time. Survives uninstall/reinstall.
 */
class NewsCacheStore(private val file: File) {

    data class Cache(
        val updatedMillis: Long,
        val items: List<NewsItem>
    )

    fun load(): Cache {
        val text = try {
            if (file.isFile) file.readText() else return Cache(0L, emptyList())
        } catch (e: Exception) {
            return Cache(0L, emptyList())
        }
        val updated = Regex("\"updatedMillis\"\\s*:\\s*(\\d+)")
            .find(text)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val items = mutableListOf<NewsItem>()
        val objectRegex = Regex("\\{[^{}]*\"title\"[^{}]*\\}")
        for (match in objectRegex.findAll(text)) {
            val obj = match.value
            fun field(name: String): String =
                Regex("\"$name\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                    .find(obj)?.groupValues?.getOrNull(1)
                    ?.let { unescape(it) }.orEmpty()
            val title = field("title")
            val link = field("link")
            if (title.isBlank() || link.isBlank()) continue
            items += NewsItem(
                title = title,
                link = link,
                source = field("source"),
                category = field("category"),
                publishedMillis = Regex(
                    "\"publishedMillis\"\\s*:\\s*(\\d+)"
                ).find(obj)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L,
                imageUrl = field("imageUrl")
            )
        }
        return Cache(updated, items)
    }

    fun save(items: List<NewsItem>, updatedMillis: Long): Boolean {
        return try {
            file.parentFile?.mkdirs()
            val body = items.joinToString(",\n") { item ->
                "{\"title\":\"${escape(item.title)}\"," +
                    "\"link\":\"${escape(item.link)}\"," +
                    "\"source\":\"${escape(item.source)}\"," +
                    "\"category\":\"${escape(item.category)}\"," +
                    "\"publishedMillis\":${item.publishedMillis}," +
                    "\"imageUrl\":\"${escape(item.imageUrl)}\"}"
            }
            file.writeText(
                "{\"version\":1,\"updatedMillis\":$updatedMillis," +
                    "\"items\":[\n$body\n]}\n"
            )
            true
        } catch (e: Exception) {
            false
        }
    }

    fun isStale(nowMillis: Long, maxAgeMillis: Long = 30 * 60_000L): Boolean {
        val cache = load()
        return cache.items.isEmpty() ||
            nowMillis - cache.updatedMillis > maxAgeMillis
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t")

    private fun unescape(value: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    else -> out.append(value[i + 1])
                }
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    companion object {
        const val FILE_NAME = "saarthi-news-cache.json"
    }
}
