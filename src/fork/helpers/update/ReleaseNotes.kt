package desu.inugram.helpers.update

import desu.inugram.helpers.Http
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.Utilities

/**
 * Release notes & What's New wired to expirt/telegate GitHub Releases
 * (with curated built-in Telegator major-feature history as fallback).
 */
object ReleaseNotes {
    private const val RELEASES_API = "https://api.github.com/repos/expirt/telegate/releases?per_page=15"
    private const val LIMIT = 15
    private const val TIMEOUT_MS = 6000
    private const val UPDATE_TIMEOUT_MS = 3500
    private const val TTL_MS = 10L * 60 * 1000

    data class Release(val date: String, val lines: List<String>, val lang: String)

    private val DATE_RE = Regex("""^(\d{4})-(\d{2})-(\d{2})""")
    private val VER_RE = Regex("""v?(\d+(?:\.\d+)+)""", RegexOption.IGNORE_CASE)
    private val HEADING_RE = Regex("""^(?:#{1,4}\s+.+|\*\*[^*]+\*\*:?|full changelog.*)$""", RegexOption.IGNORE_CASE)
    private val BULLET_RE = Regex("""^\s*[-*•–]\s+(.*\S)\s*$""")
    private val LINK_RE = Regex("""\[([^\]]+)]\([^)]*\)""")
    private val INLINE_MD_RE = Regex("""\*\*([^*]+)\*\*|\*([^*]+)\*|`([^`]+)`""")
    private val PRE_RE = Regex("""canary|beta|alpha|pre|rc|nightly""", RegexOption.IGNORE_CASE)

    private val BUILTIN_HISTORY: List<Release> = listOf(
        Release(
            date = "13.4.2",
            lang = "en",
            lines = listOf(
                "No DNS-over-HTTPS proxy lookup toggle (leaves local TG-WS untouched)",
                "Archive DB export/import translator compatible with Telegator & AyuGram/NigramX with strict deduplication",
                "Outgoing media lossless metadata stripper (JPEG EXIF/XMP/IPTC/COM & PNG text/eXIf)",
                "Enhanced Panic/Camouflage Code mode (4–16 digit panic & safe codes, single decoy account, allowed chats whitelist)",
                "What's New wired directly to expirt/telegate GitHub Releases"
            )
        ),
        Release(
            date = "13.4.1",
            lang = "en",
            lines = listOf(
                "Sequential versionName scheme (13.4.1 → 13.4.99 → 13.5.0) while keeping versionCode unchanged"
            )
        ),
        Release(
            date = "13.4.0",
            lang = "en",
            lines = listOf(
                "GitHub Releases in-app updater (stable releases only, in-app APK download, unknown-apps prompt + auto-resume)",
                "Low-power TG-WS Proxy service (removed permanent WakeLock & 3s hidden notification polling)",
                "Exported TgWsProxyService & UnifiedPushService for Dhizuku Service Watchdog binding",
                "Seamless forwarding of kept deleted messages via rich re-send pipeline"
            )
        ),
        Release(
            date = "13.3.0",
            lang = "en",
            lines = listOf(
                "Altergator effect menus (3-case smart placement, bubble snapshot shift, customizable animation slider)",
                "Frostbite transparency (hardware glass blur on menus with collapsible blur intensity slider)",
                "TG-WS live ping pill in Pill Stack"
            )
        ),
        Release(
            date = "13.2.0",
            lang = "en",
            lines = listOf(
                "Immutable chat lock in Profile 3-dot menu (blocks delete & clear)",
                "Full non-secret Settings Backup & instant Material 3/Monet restore",
                "Extended feature diagnostic tracing & full snapshot dump"
            )
        ),
        Release(
            date = "13.1.0",
            lang = "en",
            lines = listOf(
                "Material 3 Expressive corners selector (Expressive 3 / Material Design 3)",
                "Rewritten live online dot indicator with customizable animation speed slider",
                "Profile 3-dot menu item visibility controls"
            )
        )
    )

    @Volatile
    private var cache: List<Release>? = null

    @Volatile
    private var cacheAt = 0L

    fun load(callback: (List<Release>?) -> Unit) {
        val cached = cache
        if (cached != null && System.currentTimeMillis() - cacheAt < TTL_MS) {
            callback(cached)
            return
        }
        Utilities.globalQueue.postRunnable {
            val fetched = runCatching { fetch() }.getOrNull().orEmpty()
            val merged = mergeWithBuiltin(fetched)
            AndroidUtilities.runOnUIThread {
                cache = merged
                cacheAt = System.currentTimeMillis()
                callback(merged)
            }
        }
    }

    fun fetchForUpdate(appVerName: String, verCode: Int): String? {
        val entries = fetchJson(UPDATE_TIMEOUT_MS) ?: return null
        for (i in 0 until entries.length()) {
            val obj = entries.optJSONObject(i) ?: continue
            if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) continue
            val tag = obj.optString("tag_name")
            if (PRE_RE.containsMatchIn(tag)) continue
            if (appVerName.isNotEmpty() && tag.contains(appVerName)) {
                return formatForDialog(parseMarkdown(obj.optString("body")))
            }
        }
        return null
    }

    fun currentLang(): String = "en"

    private fun fetchJson(timeoutMs: Int): JSONArray? {
        val response = Http.request(
            RELEASES_API,
            headers = mapOf(
                "Accept" to "application/vnd.github+json",
                "User-Agent" to "Telegator-Android",
            ),
            connectTimeout = timeoutMs,
            readTimeout = timeoutMs,
        )
        if (response.code != 200) return null
        return JSONArray(response.body)
    }

    private fun fetch(): List<Release> {
        val entries = fetchJson(TIMEOUT_MS) ?: return emptyList()
        val releases = ArrayList<Release>(minOf(entries.length(), LIMIT))
        for (i in 0 until entries.length()) {
            if (releases.size >= LIMIT) break
            val obj = entries.optJSONObject(i) ?: continue
            if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) continue
            val tag = obj.optString("tag_name")
            if (PRE_RE.containsMatchIn(tag)) continue
            val lines = parseMarkdown(obj.optString("body"))
            if (lines.isEmpty()) continue
            val label = formatHeader(tag, obj.optString("published_at"))
            if (label.isEmpty()) continue
            releases.add(Release(date = label, lines = lines, lang = "en"))
        }
        return releases
    }

    private fun mergeWithBuiltin(remote: List<Release>): List<Release> {
        if (remote.isEmpty()) return BUILTIN_HISTORY
        val seen = remote.mapNotNull { VER_RE.find(it.date)?.groupValues?.get(1) }.toHashSet()
        val out = ArrayList<Release>(remote)
        for (b in BUILTIN_HISTORY) {
            val v = VER_RE.find(b.date)?.groupValues?.get(1)
            if (v == null || v !in seen) out.add(b)
        }
        return out
    }

    private fun formatHeader(version: String, publishedAt: String): String {
        val ver = VER_RE.find(version)?.groupValues?.get(1).orEmpty()
        val date = DATE_RE.find(publishedAt)?.let { m ->
            "${m.groupValues[3]}.${m.groupValues[2]}.${m.groupValues[1]}"
        }.orEmpty()
        return when {
            ver.isNotEmpty() && date.isNotEmpty() -> "$ver · $date"
            ver.isNotEmpty() -> ver
            else -> date
        }
    }

    private fun parseMarkdown(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        val lines = ArrayList<String>()
        for (line in raw.lines()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || HEADING_RE.matches(trimmed)) continue
            val bullet = BULLET_RE.find(trimmed)?.groupValues?.get(1) ?: trimmed
            val cleaned = cleanInline(bullet)
            if (cleaned.isNotEmpty()) lines.add(cleaned)
        }
        return lines
    }

    private fun cleanInline(raw: String): String = raw
        .replace(LINK_RE, "$1")
        .replace(INLINE_MD_RE) { m -> m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } } }
        .trim()

    private fun formatForDialog(lines: List<String>): String? {
        if (lines.isEmpty()) return null
        return lines.joinToString("\n") { "• $it" }
    }
}
