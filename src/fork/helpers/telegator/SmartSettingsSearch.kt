package desu.inugram.helpers.telegator

import desu.inugram.helpers.ai.AiComposeHelper
import desu.inugram.helpers.ai.AiEndpoint
import desu.inugram.helpers.ai.AiProviderStore
import org.json.JSONArray
import java.util.Locale

/**
 * Predictive synonym/concept dictionary + optional AI fallback for natural-language settings search.
 * Instant offline matching runs in <5 ms; "Ask AI" sends only the top pre-filtered candidates
 * to the user's already-configured AI provider (zero new API key setup needed).
 */
object SmartSettingsSearch {
    data class Entry(
        val slug: String,
        val title: String,
        val description: String,
        val keywords: List<String>,
    )

    data class Match(
        val entry: Entry,
        val score: Int,
        val aiReason: String? = null,
    )

    val DICTIONARY: List<Entry> = listOf(
        Entry(
            "chat-views-bottom",
            "Reachable views list",
            "Move the \"Seen by\" / read receipts row between the top and bottom of the message menu in groups.",
            listOf("seen by", "who saw", "saw my message", "read by", "read receipt", "read at", "views bottom", "views top", "seen bottom", "seen top", "reachable views", "message menu"),
        ),
        Entry(
            "message-menu-order",
            "Message menu items",
            "Reorder, hide, or move Reply, Copy, Forward, Save, Pin, Edit, Delete, and Hide inside the message context menu.",
            listOf("message menu", "context menu", "popup menu", "long press message", "reorder menu", "hide reply", "edit menu", "bottom row"),
        ),
        Entry(
            "side-menu-open",
            "Side menu",
            "Configure the hamburger navigation drawer, accounts at bottom, floating style, and back gesture.",
            listOf("hamburger", "side menu", "drawer", "navigation menu", "left menu", "side drawer"),
        ),
        Entry(
            "side-menu-elements",
            "Menu elements",
            "Collapsible list toggling all 18 hamburger drawer elements plus reorder & dividers.",
            listOf("menu elements", "drawer elements", "hamburger items", "customize drawer", "hide drawer items", "side menu items"),
        ),
        Entry(
            "side-menu-reorder",
            "Side menu reorder & dividers",
            "Drag to reorder hamburger menu items and add or remove section dividers.",
            listOf("reorder drawer", "dividers", "side menu order", "hamburger order"),
        ),
        Entry(
            "backup-settings-open",
            "Backup & reset",
            "Sync settings and database to cloud, export Takeout zips, choose Backup vault channel, or restore from file.",
            listOf("backup", "restore", "reset", "export", "import", "cloud", "sync", "takeout"),
        ),
        Entry(
            "cloud-sync-database",
            "Sync database",
            "Syncs deleted/edited message archive to hidden Bot CloudStorage (<=2.8 MB) or your Backup vault channel (up to 2 GB).",
            listOf("sync database", "database backup", "deleted messages backup", "cloud database", "save archive"),
        ),
        Entry(
            "db-backup-vault",
            "Backup vault channel",
            "Choose a private channel from recent chats to store large database backups up to 2 GB (never Saved Messages).",
            listOf("vault", "backup channel", "private channel", "large backup", "2gb backup", "saved messages", "where backup"),
        ),
        Entry(
            "db-takeout",
            "Takeout",
            "Export your full Telegator archive, contact custom emojis, and Keep-for-me records as a portable .zip file.",
            listOf("takeout", "export database", "zip backup", "save archive file", "download backup"),
        ),
        Entry(
            "restore-from-file",
            "Restore from file",
            "Import a Telegator Takeout .zip (including converted AyuGram archives) or a settings JSON backup.",
            listOf("restore from file", "import database", "ayugram", "ayu", "load zip", "restore takeout"),
        ),
        Entry(
            "backup-export",
            "Export settings",
            "Exports every non-secret Telegator setting (inugram.xml, extra_prefs feature XMLs, themeconfig, Monet style/preset color) plus Telegram Background Connection only. Excludes other stock settings, tokens, API keys, sessions, and databases.",
            listOf("export settings", "share settings", "copy settings", "theme backup", "send settings", "full backup", "extra prefs"),
        ),
        Entry(
            "background-connection",
            "Background connection",
            "Telegram Notifications & Sounds background connection flags (pushConnection, pushService) included in full settings backup/restore.",
            listOf("background connection", "push service", "keep alive", "push connection", "notifications background"),
        ),
        Entry(
            "extra-debug-logs",
            "Extended feature tracing",
            "Log folders/filters, online status, proxy, connection, Ghost Mode, and theme changes to diagnose bugs live via FileLog/logcat.",
            listOf("debug logs", "extended logs", "trace", "folders log", "diagnostics", "snapshot"),
        ),
        Entry(
            "immutable-chat",
            "Lock chat (Immutable)",
            "Toggle from Profile 3-dot menu to block a chat from being deleted or cleared, showing 'This chat is immutable'.",
            listOf("immutable", "lock chat", "prevent delete", "protect chat", "cannot delete"),
        ),
        Entry(
            "frostbite-transparency",
            "Frostbite transparency",
            "Apply frosted translucent glass blur behind popup menus, dropdowns, and dialogs with a collapsible blur intensity slider.",
            listOf("frostbite", "glass blur", "frosted blur", "menu blur", "transparency", "popup blur", "blur intensity"),
        ),
        Entry(
            "tap-hold-action",
            "Tap and hold action",
            "Choose Default, Reaction bar (slide left/right), or Radial reaction ring around your finger with customizable 200-2000ms hold duration sliders.",
            listOf("tap and hold", "long press", "reaction bar", "radial reaction", "circle reaction", "hold duration", "select delay"),
        ),
        Entry(
            "m3-design-system",
            "Design system (Expressive 3 / Material Design 3)",
            "Collapsible selector in Material 3 settings to switch between classic Material Design 3 (20dp/4dp corners) and Expressive 3 connected sculpted corners (26dp/6dp, wider gap).",
            listOf("expressive 3", "material design 3", "design system", "connected corners", "bento corners", "sculpted corners", "rounded tiles"),
        ),
        Entry(
            "material3-online-dots",
            "Online dots (Material 3)",
            "Match online indicator dots across chat headers, group message avatars, and chat list to Material 3 accent colors.",
            listOf("online dot", "online dots", "green dot", "status dot", "presence dot", "material 3 dot"),
        ),
        Entry(
            "online-dot-animation",
            "Online dot animation",
            "Adjust the fade/scale animation duration of the chat header online dot from 0ms (instant) to 1000ms using a Material 3 Expressive slider.",
            listOf("online dot animation", "dot animation", "dot speed", "online dot duration", "ms slider"),
        ),
        Entry(
            "menu-items-visibility",
            "Menu item visibility",
            "Hide or reorder items across chat, message, dialogs, drawer, profile info, profile settings, and Profile 3-dot overflow menu.",
            listOf("menu visibility", "profile menu", "3 dots menu", "hide menu items", "cleanup menu", "profile overflow"),
        ),
        Entry(
            "db-auto-backup",
            "Automatic backups",
            "Inline schedule menu below Export settings to automatically back up your database in the background (Off, Hourly, Every 6 hours, Daily, Weekly).",
            listOf("automatic backup", "auto backup", "schedule backup", "daily backup", "weekly backup", "hourly backup", "background backup"),
        ),
        Entry(
            "tgws-proxy",
            "TG WS Proxy",
            "Built-in native Rust WebSocket-to-MTProto proxy running in-memory with shield icon and check/X status.",
            listOf("tgws", "ws proxy", "websocket", "proxy", "shield", "mtproto", "cloudflare", "fake tls", "in-memory proxy"),
        ),
        Entry(
            "proxy-open",
            "Proxy settings",
            "Open Telegram proxy menu options, TG WS Proxy shortcut, and auto-disable proxy on VPN.",
            listOf("proxy", "vpn", "auto disable proxy", "proxy list"),
        ),
        Entry(
            "monet-theme",
            "Monet theme",
            "Enable dynamic Material You theming (Light, Dark, AMOLED, Auto, or Auto AMOLED).",
            listOf("monet", "material you", "theme", "amoled", "dark mode", "auto theme", "dynamic color"),
        ),
        Entry(
            "monet-style",
            "Monet style",
            "Switch between Classic, Material 3, and Expressive (higher chroma + shifted accent hues).",
            listOf("monet style", "expressive", "material 3", "classic", "palette style", "color style"),
        ),
        Entry(
            "monet-preset-colors",
            "Preset colors",
            "Collapsible horizontal strip of 14 Monet color seeds (System wallpaper + 13 colors).",
            listOf("preset colors", "color picker", "accent color", "swatch", "wallpaper color", "blue", "teal", "purple", "red", "pink"),
        ),
        Entry(
            "plugins",
            "Plugins",
            "Manage installed JS/exteraGram plugins (loaded 100 per chunk with Show more) and external engines.",
            listOf("plugins", "extensions", "scripts", "chunk", "show more", "python"),
        ),
        Entry(
            "plugins-extera",
            "exteraGram plugin engine",
            "Enable, download, update, or open settings for the external exteraGram Python plugin engine.",
            listOf("extera", "exteragram", "python engine", "compatible engine", "plugin engine", "py plugin"),
        ),
        Entry(
            "verify-functionality",
            "Verify functionality",
            "Runs self-tests on enabled Telegator features, skips disabled ones, and saves a .txt report to Downloads.",
            listOf("verify", "self test", "diagnostics", "check features", "report", "health check", "debug report"),
        ),
        Entry(
            "privacy-anonymity-open",
            "Privacy & anonymity",
            "Hide chats, ghost mode exclusions, and anonymity controls (also ideal for hiding your Backup vault channel).",
            listOf("hide chat", "privacy", "anonymity", "hidden chats", "ghost", "hide vault"),
        ),
        Entry(
            "ghost-mode-open",
            "Ghost mode",
            "Read messages, listen to voice messages, or view stories without sending read receipts or typing status.",
            listOf("ghost", "ghost mode", "hide read", "hide online", "hide typing", "stealth", "invisible"),
        ),
        Entry(
            "anti-deletion-open",
            "Deleted & edited messages",
            "Save deleted messages, edit history, keep removed chats, and control archive media retention.",
            listOf("deleted", "anti delete", "edited", "history", "archive", "save deleted", "keep deleted"),
        ),
        Entry(
            "restricted-open",
            "Restrictions bypass",
            "Bypass content protection, FLAG_SECURE screenshots, save restricted stories/GIFs, and remove local limits.",
            listOf("restrictions", "bypass", "screenshot", "flag secure", "protected chat", "no forward", "save story"),
        ),
        Entry(
            "strict-downloads",
            "Strict downloads",
            "Prevents the app from stopping active downloads until they finish completely.",
            listOf("strict download", "keep downloading", "background download", "stop download"),
        ),
        Entry(
            "debug-open",
            "Logs & debug",
            "Inspect live app logs, crash details, and diagnostic tools.",
            listOf("logs", "debug", "crash", "error log", "diagnostics"),
        ),
        Entry(
            "message-design-open",
            "Messages appearance",
            "Customize bubble tails, wide channel posts, spoilers, sticker size, and Reachable views list.",
            listOf("messages", "message design", "bubbles", "wide posts", "spoiler", "sticker size", "font size"),
        ),
        Entry(
            "ai-settings-open",
            "AI providers & settings",
            "Configure Gemini, OpenAI, Groq, OpenRouter, Cloudflare, or custom OpenAI-compatible AI providers.",
            listOf("ai", "api key", "gemini", "openai", "groq", "provider", "model", "llm"),
        ),
    )

    fun searchLocal(rawQuery: String, limit: Int = 10): List<Match> {
        val q = rawQuery.trim().lowercase(Locale.getDefault())
        if (q.isEmpty()) return DICTIONARY.take(limit).map { Match(it, 1) }
        val tokens = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val scored = ArrayList<Match>()
        for (entry in DICTIONARY) {
            val title = entry.title.lowercase(Locale.getDefault())
            val desc = entry.description.lowercase(Locale.getDefault())
            val slug = entry.slug.lowercase(Locale.getDefault())
            var score = 0
            if (slug == q || title == q) score += 100
            if (title.contains(q)) score += 45
            if (slug.contains(q)) score += 35
            if (desc.contains(q)) score += 20
            for (kw in entry.keywords) {
                if (kw == q) score += 60
                else if (kw.contains(q) || q.contains(kw)) score += 28
            }
            for (tok in tokens) {
                if (tok.length < 2) continue
                if (title.contains(tok)) score += 14
                if (desc.contains(tok)) score += 8
                if (slug.contains(tok)) score += 10
                if (entry.keywords.any { it.contains(tok) }) score += 12
            }
            if (score > 0) scored.add(Match(entry, score))
        }
        return scored.sortedByDescending { it.score }.take(limit)
    }

    fun hasAiProvider(): Boolean = AiProviderStore.chatProvider()?.let { AiProviderStore.isReady(it) } == true

    fun askAi(
        query: String,
        onResult: (matches: List<Match>?, error: String?) -> Unit,
    ) {
        val p = AiProviderStore.chatProvider()
        if (p == null || !AiProviderStore.isReady(p)) {
            onResult(null, "No AI provider configured — set one in AI & Translator")
            return
        }
        val baseUrl = AiProviderStore.baseUrl(p)
        val url = if (baseUrl.endsWith("/chat/completions")) baseUrl else "$baseUrl/chat/completions"
        val endpoint = AiEndpoint(p.id, p.name, url, p.key, p.chatModel.ifBlank { AiProviderStore.defaultChatModel(p.kind) })
        val prefiltered = searchLocal(query, limit = 16).map { it.entry }.ifEmpty { DICTIONARY }
        val catalog = prefiltered.joinToString("\n") { "- ${it.slug} | ${it.title}: ${it.description}" }
        val system = """You are a fast settings finder for Telegator (an entinyGram Android fork).
Return ONLY a raw JSON array (no markdown fences) of up to 4 best matching slugs from the catalog below, formatted as:
[{"slug":"...","reason":"short 1-line explanation"}]
Catalog:
$catalog"""
        AiComposeHelper.request(endpoint, system, query, answerOnly = true, temperature = 0.1f) { raw, err ->
            if (err != null || raw.isNullOrBlank()) {
                onResult(null, err ?: "Empty AI response")
                return@request
            }
            val parsed = runCatching {
                val cleaned = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
                val arr = JSONArray(cleaned)
                val bySlug = DICTIONARY.associateBy { it.slug }
                val out = ArrayList<Match>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val slug = o.optString("slug", "")
                    val entry = bySlug[slug] ?: continue
                    out.add(Match(entry, 100 - i, o.optString("reason", "").takeIf { it.isNotEmpty() }))
                }
                out
            }.getOrElse {
                onResult(null, "AI returned unexpected format")
                return@request
            }
            onResult(parsed, null)
        }
    }
}
