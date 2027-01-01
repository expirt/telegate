package desu.inugram.helpers.theme

import android.content.Context
import android.graphics.Color
import android.util.Log
import android.util.SparseIntArray
import androidx.core.graphics.ColorUtils
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.NotificationCenter
import org.telegram.ui.ActionBar.Theme
import java.util.Locale

/**
 * Per-element custom color, dimming (0% = template color -> 100% = pure AMOLED #000000),
 * and transparency (100% = solid -> 0% = transparent) overrides for Material/Expressive UI.
 *
 * Uses compile-time Theme.key_* Int IDs and Theme.setColor(...) — zero reflection, 100% R8-safe.
 */
object MonetColorPaletteOverrides {
    private const val PREFS_NAME = "telegator_color_overrides"
    private const val TRACE_TAG = "ThemeTrace"

    @JvmStatic
    fun trace(msg: String) {
        Log.e(TRACE_TAG, msg)
        FileLog.e("$TRACE_TAG: $msg")
    }

    @JvmStatic
    fun hex(c: Int): String = String.format(Locale.US, "#%08X", c)

    enum class Tab(val label: String) {
        MAIN("Main UI"),
        CHATS("Chats"),
        ACCENTS("Accents"),
    }

    data class Element(
        val id: String,
        val tab: Tab,
        val title: String,
        val themeKeys: Set<String>,
        val keyIds: IntArray,
        val previewKey: Int,
    )

    data class Override(
        val color: Int = 0, // 0 = use active template color
        val dimPercent: Int = 0, // 0 = exact template, 100 = pure #000000 AMOLED
        val alphaPercent: Int = 100, // 100 = opaque, 0 = fully transparent
    ) {
        val isModified: Boolean get() = color != 0 || dimPercent != 0 || alphaPercent != 100
    }

    @JvmField
    val ELEMENTS: List<Element> = listOf(
        // Tab 1: Main UI / Conversation List
        Element(
            "app_bg", Tab.MAIN, "Main background",
            setOf("windowBackgroundWhite", "inu_dialogsBackground", "windowBackgroundGray"),
            intArrayOf(Theme.key_windowBackgroundWhite, Theme.key_inu_dialogsBackground, Theme.key_windowBackgroundGray),
            Theme.key_windowBackgroundWhite,
        ),
        Element(
            "cards_bg", Tab.MAIN, "Cards & sections",
            setOf("dialogBackground", "listSelector"),
            intArrayOf(Theme.key_dialogBackground, Theme.key_listSelector),
            Theme.key_dialogBackground,
        ),
        Element(
            "top_bar", Tab.MAIN, "Top bar / Header",
            setOf("actionBarDefault", "glass_targetMainTopPanel", "actionBarDefaultArchived"),
            intArrayOf(Theme.key_actionBarDefault, Theme.key_glass_targetMainTopPanel, Theme.key_actionBarDefaultArchived),
            Theme.key_actionBarDefault,
        ),
        Element(
            "bottom_bar", Tab.MAIN, "Bottom / Nav bar",
            setOf("glass_targetMainBottomTabs"),
            intArrayOf(Theme.key_glass_targetMainTopPanel),
            Theme.key_actionBarDefault,
        ),
        Element(
            "dividers", Tab.MAIN, "Dividers & borders",
            setOf("divider", "dialogShadowLine"),
            intArrayOf(Theme.key_divider, Theme.key_dialogShadowLine),
            Theme.key_divider,
        ),

        // Tab 2: Chats & Bubbles
        Element(
            "chat_bg", Tab.CHATS, "Chat background",
            setOf("chat_wallpaper", "chat_wallpaper_gradient_to1", "chat_wallpaper_gradient_to2", "chat_wallpaper_gradient_to3"),
            intArrayOf(Theme.key_chat_wallpaper, Theme.key_chat_wallpaper_gradient_to1, Theme.key_chat_wallpaper_gradient_to2, Theme.key_chat_wallpaper_gradient_to3),
            Theme.key_chat_wallpaper,
        ),
        Element(
            "out_bubble", Tab.CHATS, "Outgoing bubble",
            setOf("chat_outBubble", "chat_outBubbleSelected"),
            intArrayOf(Theme.key_chat_outBubble, Theme.key_chat_outBubbleSelected),
            Theme.key_chat_outBubble,
        ),
        Element(
            "in_bubble", Tab.CHATS, "Incoming bubble",
            setOf("chat_inBubble", "chat_inBubbleSelected"),
            intArrayOf(Theme.key_chat_inBubble, Theme.key_chat_inBubbleSelected),
            Theme.key_chat_inBubble,
        ),
        Element(
            "input_bar", Tab.CHATS, "Input bar",
            setOf("chat_messagePanelBackground"),
            intArrayOf(Theme.key_chat_messagePanelBackground),
            Theme.key_chat_messagePanelBackground,
        ),
        Element(
            "chat_top_bar", Tab.CHATS, "Chat header bar",
            setOf("chat_topPanelBackground"),
            intArrayOf(Theme.key_chat_topPanelBackground),
            Theme.key_chat_topPanelBackground,
        ),
        Element(
            "in_time", Tab.CHATS, "Received time",
            setOf("chat_inTimeText", "chat_inTimeSelectedText"),
            intArrayOf(Theme.key_chat_inTimeText, Theme.key_chat_inTimeSelectedText),
            Theme.key_chat_inTimeText,
        ),
        Element(
            "out_time", Tab.CHATS, "Sent time",
            setOf(
                "chat_outTimeText",
                "chat_outTimeSelectedText",
                "chat_outSentCheck",
                "chat_outSentCheckSelected",
                "chat_outSentCheckRead",
                "chat_outSentCheckReadSelected",
            ),
            intArrayOf(
                Theme.key_chat_outTimeText,
                Theme.key_chat_outTimeSelectedText,
                Theme.key_chat_outSentCheck,
                Theme.key_chat_outSentCheckSelected,
                Theme.key_chat_outSentCheckRead,
                Theme.key_chat_outSentCheckReadSelected,
            ),
            Theme.key_chat_outTimeText,
        ),

        // Tab 3: Accents, Counters & Text
        Element(
            "accent", Tab.ACCENTS, "Primary accent",
            setOf(
                "featuredStickers_addButton",
                "switchTrackChecked",
                "windowBackgroundWhiteBlueHeader",
                "checkboxCheck",
                "chats_actionBackground",
                "actionBarActionModeDefaultIcon",
            ),
            intArrayOf(
                Theme.key_featuredStickers_addButton,
                Theme.key_switchTrackChecked,
                Theme.key_windowBackgroundWhiteBlueHeader,
                Theme.key_checkboxCheck,
                Theme.key_chats_actionBackground,
                Theme.key_actionBarActionModeDefaultIcon,
            ),
            Theme.key_featuredStickers_addButton,
        ),
        Element(
            "unread_badge", Tab.ACCENTS, "Unread counter",
            setOf("chats_unreadCounter", "chats_unreadCounterMuted"),
            intArrayOf(Theme.key_chats_unreadCounter, Theme.key_chats_unreadCounterMuted),
            Theme.key_chats_unreadCounter,
        ),
        Element(
            "links", Tab.ACCENTS, "Links & highlights",
            setOf("windowBackgroundWhiteLinkText", "chat_messageLinkIn", "chat_messageLinkOut"),
            intArrayOf(Theme.key_windowBackgroundWhiteLinkText, Theme.key_chat_messageLinkIn, Theme.key_chat_messageLinkOut),
            Theme.key_windowBackgroundWhiteLinkText,
        ),
        Element(
            "text_primary", Tab.ACCENTS, "Primary text",
            setOf("windowBackgroundWhiteBlackText", "chat_messageTextIn", "chat_messageTextOut"),
            intArrayOf(Theme.key_windowBackgroundWhiteBlackText, Theme.key_chat_messageTextIn, Theme.key_chat_messageTextOut),
            Theme.key_windowBackgroundWhiteBlackText,
        ),
        Element(
            "text_secondary", Tab.ACCENTS, "Secondary / Date text",
            setOf("windowBackgroundWhiteGrayText", "chats_date"),
            intArrayOf(Theme.key_windowBackgroundWhiteGrayText, Theme.key_chats_date),
            Theme.key_windowBackgroundWhiteGrayText,
        ),
    )

    private val keyToElement: Map<String, Element> by lazy {
        val map = HashMap<String, Element>()
        for (el in ELEMENTS) {
            for (k in el.themeKeys) {
                if (k !in map) map[k] = el
            }
        }
        map
    }

    @Volatile private var loaded = false
    private val cache = HashMap<String, Override>()
    @Volatile private var hasAny = false
    private val templateSnapshot = SparseIntArray()

    private fun prefs() = ApplicationLoader.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(cache) {
            if (loaded) return
            val p = prefs()
            var any = false
            for (el in ELEMENTS) {
                val color = p.getInt("${el.id}_color", 0)
                val dim = p.getInt("${el.id}_dim", 0).coerceIn(0, 100)
                val alpha = p.getInt("${el.id}_alpha", 100).coerceIn(0, 100)
                val ov = Override(color, dim, alpha)
                cache[el.id] = ov
                if (ov.isModified) any = true
            }
            hasAny = any
            loaded = true
            val modified = cache.entries.filter { it.value.isModified }
                .joinToString(", ") { "${it.key}(c=${hex(it.value.color)},d=${it.value.dimPercent},a=${it.value.alphaPercent})" }
            trace("loaded overrides count=${cache.count { it.value.isModified }} [$modified]")
        }
    }

    @JvmStatic
    fun get(id: String): Override {
        ensureLoaded()
        return synchronized(cache) { cache[id] ?: Override() }
    }

    @JvmStatic
    fun set(id: String, color: Int, dimPercent: Int, alphaPercent: Int) {
        ensureLoaded()
        val dim = dimPercent.coerceIn(0, 100)
        val alpha = alphaPercent.coerceIn(0, 100)
        val ov = Override(color, dim, alpha)
        synchronized(cache) {
            cache[id] = ov
            hasAny = cache.values.any { it.isModified }
        }
        prefs().edit()
            .putInt("${id}_color", color)
            .putInt("${id}_dim", dim)
            .putInt("${id}_alpha", alpha)
            .apply()
        trace("set id=$id color=${hex(color)} dim=$dim alpha=$alpha hasAny=$hasAny")
    }

    @JvmStatic
    fun resetElement(id: String) {
        set(id, 0, 0, 100)
    }

    @JvmStatic
    fun hasAnyOverride(): Boolean {
        ensureLoaded()
        return hasAny
    }

    @JvmStatic
    fun resetAll() {
        ensureLoaded()
        synchronized(cache) {
            for (el in ELEMENTS) cache[el.id] = Override()
            hasAny = false
            templateSnapshot.clear()
        }
        prefs().edit().clear().apply()
        trace("resetAll cleared all overrides")
    }

    /**
     * Directly writes every modified Color Palette Studio override into Telegram's live
     * theme via `Theme.setColor(keyId, color, false)` + `Theme.refreshThemeColors()`.
     * Works on ALL themes (Monet, Material 3, Expressive 3, Dark, Night, AMOLED).
     */
    /**
     * Directly writes every modified Color Palette Studio override into Telegram's live
     * theme via `Theme.setColor(keyId, color, false)`.
     *
     * CRITICAL: Do NOT call `Theme.refreshThemeColors()` AFTER `Theme.setColor(...)`!
     * Live ThemeTrace proved `Theme.refreshThemeColors()` reloads the `.attheme` file
     * and wipes `Theme.currentColors` right back to the template colors.
     */
    @JvmStatic
    fun applyToActiveTheme(notify: Boolean = true): Boolean {
        ensureLoaded()
        val active = Theme.getActiveTheme()
        val isNight = Theme.isCurrentThemeNight()
        trace("applyToActiveTheme START notify=$notify hasAny=$hasAny theme=${active?.name} isNight=$isNight")
        if (!hasAny) {
            templateSnapshot.clear()
            return false
        }
        var changed = 0
        synchronized(cache) {
            for (el in ELEMENTS) {
                val ov = cache[el.id] ?: continue
                if (!ov.isModified && el.keyIds.all { templateSnapshot.indexOfKey(it) < 0 }) continue
                for (keyId in el.keyIds) {
                    val curColor = Theme.getColor(keyId)
                    if (templateSnapshot.indexOfKey(keyId) < 0) {
                        templateSnapshot.put(keyId, curColor)
                    }
                    val baseColor = templateSnapshot.get(keyId)
                    val nextColor = if (ov.isModified) resolveWithOverride(baseColor, ov) else baseColor
                    if (nextColor != curColor) {
                        Theme.setColor(keyId, nextColor, false)
                        val after = Theme.getColor(keyId)
                        trace("  SET ${el.id} key=$keyId cur=${hex(curColor)} base=${hex(baseColor)} next=${hex(nextColor)} after=${hex(after)} match=${after == nextColor}")
                        changed++
                    }
                }
            }
        }
        if (notify) {
            runCatching {
                NotificationCenter.getGlobalInstance().postNotificationName(
                    NotificationCenter.didSetNewTheme, isNight, true
                )
                NotificationCenter.getGlobalInstance().postNotificationName(
                    NotificationCenter.reloadInterface
                )
                trace("posted didSetNewTheme + reloadInterface (outB=${hex(Theme.getColor(Theme.key_chat_outBubble))}, outT=${hex(Theme.getColor(Theme.key_chat_outTimeText))}, inT=${hex(Theme.getColor(Theme.key_chat_inTimeText))})")
            }.onFailure { trace("notify FAILED: ${it.javaClass.simpleName}: ${it.message}") }
        }
        trace("applyToActiveTheme DONE changed=$changed notify=$notify")
        return changed > 0
    }

    @JvmStatic
    fun clearSnapshot() {
        synchronized(cache) {
            templateSnapshot.clear()
        }
        trace("clearSnapshot")
    }

    @JvmStatic
    fun resolveWithOverride(templateColor: Int, ov: Override): Int {
        var c = if (ov.color != 0) ov.color else templateColor
        if (ov.dimPercent > 0) {
            val origAlpha = Color.alpha(c)
            val dimmed = ColorUtils.blendARGB(ColorUtils.setAlphaComponent(c, 255), Color.BLACK, ov.dimPercent / 100f)
            c = ColorUtils.setAlphaComponent(dimmed, origAlpha)
        }
        if (ov.alphaPercent < 100) {
            c = ColorUtils.setAlphaComponent(c, (ov.alphaPercent * 255) / 100)
        }
        return c
    }

    @JvmStatic
    fun applyOverride(key: String?, resolvedColor: Int): Int {
        if (key == null) return resolvedColor
        ensureLoaded()
        if (!hasAny) return resolvedColor
        val el = keyToElement[key] ?: return resolvedColor
        val ov = synchronized(cache) { cache[el.id] } ?: return resolvedColor
        if (!ov.isModified) return resolvedColor
        val out = resolveWithOverride(resolvedColor, ov)
        trace("getColor override key=$key el=${el.id} in=${hex(resolvedColor)} out=${hex(out)}")
        return out
    }
}
