package desu.inugram.helpers.theme

import android.content.Context
import android.graphics.Color
import androidx.core.graphics.ColorUtils
import org.telegram.messenger.ApplicationLoader
import org.telegram.ui.ActionBar.Theme

/**
 * Per-element custom color, dimming (0% = template color -> 100% = pure AMOLED #000000),
 * and transparency (100% = solid -> 0% = transparent) overrides for Material/Expressive UI.
 */
object MonetColorPaletteOverrides {
    private const val PREFS_NAME = "telegator_color_overrides"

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
            Theme.key_windowBackgroundWhite,
        ),
        Element(
            "cards_bg", Tab.MAIN, "Cards & sections",
            setOf("dialogBackground", "windowBackgroundWhite", "listSelector"),
            Theme.key_windowBackgroundWhite,
        ),
        Element(
            "top_bar", Tab.MAIN, "Top bar / Header",
            setOf("actionBarDefault", "glass_targetMainTopPanel", "actionBarDefaultArchived"),
            Theme.key_actionBarDefault,
        ),
        Element(
            "bottom_bar", Tab.MAIN, "Bottom / Nav bar",
            setOf("glass_targetMainBottomPanel"),
            Theme.key_actionBarDefault,
        ),
        Element(
            "dividers", Tab.MAIN, "Dividers & borders",
            setOf("divider", "dialogShadowLine"),
            Theme.key_divider,
        ),

        // Tab 2: Chats & Bubbles
        Element(
            "chat_bg", Tab.CHATS, "Chat background",
            setOf("chat_wallpaper", "chat_wallpaper_gradient_to1", "chat_wallpaper_gradient_to2", "chat_wallpaper_gradient_to3"),
            Theme.key_chat_wallpaper,
        ),
        Element(
            "out_bubble", Tab.CHATS, "Outgoing bubble",
            setOf("chat_outBubble", "chat_outBubbleSelected", "chat_outBubbleGradient"),
            Theme.key_chat_outBubble,
        ),
        Element(
            "in_bubble", Tab.CHATS, "Incoming bubble",
            setOf("chat_inBubble", "chat_inBubbleSelected"),
            Theme.key_chat_inBubble,
        ),
        Element(
            "input_bar", Tab.CHATS, "Input bar",
            setOf("chat_messagePanelBackground"),
            Theme.key_chat_messagePanelBackground,
        ),
        Element(
            "chat_top_bar", Tab.CHATS, "Chat header bar",
            setOf("chat_topPanelBackground"),
            Theme.key_chat_topPanelBackground,
        ),
        Element(
            "in_time", Tab.CHATS, "Received time",
            setOf("chat_inTimeText", "chat_inTimeSelectedText"),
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
            Theme.key_featuredStickers_addButton,
        ),
        Element(
            "unread_badge", Tab.ACCENTS, "Unread counter",
            setOf("chats_unreadCounter", "chats_unreadCounterMuted"),
            Theme.key_chats_unreadCounter,
        ),
        Element(
            "links", Tab.ACCENTS, "Links & highlights",
            setOf("windowBackgroundWhiteLinkText", "chat_messageLinkIn", "chat_messageLinkOut"),
            Theme.key_windowBackgroundWhiteLinkText,
        ),
        Element(
            "text_primary", Tab.ACCENTS, "Primary text",
            setOf("windowBackgroundWhiteBlackText", "chat_messageTextIn", "chat_messageTextOut"),
            Theme.key_windowBackgroundWhiteBlackText,
        ),
        Element(
            "text_secondary", Tab.ACCENTS, "Secondary / Date text",
            setOf("windowBackgroundWhiteGrayText", "chats_date"),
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
    }

    @JvmStatic
    fun resetElement(id: String) {
        set(id, 0, 0, 100)
    }

    @JvmStatic
    fun resetAll() {
        ensureLoaded()
        synchronized(cache) {
            for (el in ELEMENTS) cache[el.id] = Override()
            hasAny = false
        }
        prefs().edit().clear().apply()
    }

    /**
     * Resolves an element's final display color given its template base color.
     * - dimPercent 0% = exact template/custom color
     * - dimPercent 100% = pure AMOLED black (#000000)
     * - alphaPercent 100% = fully opaque (preserves template alpha)
     */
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
        return resolveWithOverride(resolvedColor, ov)
    }
}
