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
            date = "Features",
            lang = "en",
            lines = listOf(
                "Live Preview Studio (all Telegator & entinyGram UI) — tg://entinySettings/ui-studio-open",
                "Database Backup (.sqlite / .sqlite.gz / .json) — tg://entinySettings/database-backup-open",
                "Restore archive from file (auto-detects .sqlite / .sqlite.gz / .json) — tg://entinySettings/restore-from-file",
                "Drop-to-chat bar (Rich Flavor / Material Design) — tg://entinySettings/drop-bar-style",
                "No DNS-over-HTTPS proxy lookup — tg://entinySettings/no-doh-proxy-lookup",
                "Strip metadata from outgoing JPEG/PNG files — tg://entinySettings/strip-media-metadata",
                "Panic / Camouflage Code mode (4–16 digit codes) — tg://entinySettings/paranoia-panic-code",
                "Altergator effect menus — tg://entinySettings/ios-message-menu",
                "Altergator effect menu animation slider — tg://entinySettings/ios-message-menu-anim-ms",
                "Frostbite transparency (hardware glass blur) — tg://entinySettings/frostbite-transparency",
                "Frostbite blur intensity slider — tg://entinySettings/frostbite-blur-intensity",
                "Settings Backup & Reset — tg://entinySettings/backup-settings-open",
                "Material 3 Expressive & online dot controls — tg://entinySettings/material3-open"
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
        return BUILTIN_HISTORY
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
