package desu.inugram.ui.settings

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import desu.inugram.InuConfig
import desu.inugram.SearchRegistry
import desu.inugram.helpers.InuUtils
import desu.inugram.helpers.chat.ChatDropFilesHelper
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.LaunchActivity

/**
 * Live Preview Studio: single visual hub gathering BOTH Telegator's custom live UI
 * previews (with collapsible inline controls) and entinyGram's original visual groups.
 */
class UiStudioActivity : SettingsPageActivity() {

    private var expandedCard: Int = -1
    private var dotAnimator: ValueAnimator? = null
    private var onlineDotView: View? = null

    override fun getTitle(): CharSequence = "Live Preview Studio"

    override fun onResume() {
        super.onResume()
        startDotPulse()
    }

    override fun onPause() {
        stopDotPulse()
        super.onPause()
    }

    override fun onFragmentDestroy() {
        stopDotPulse()
        onlineDotView = null
        super.onFragmentDestroy()
    }

    private fun startDotPulse() {
        stopDotPulse()
        val dot = onlineDotView ?: return
        val dur = InuConfig.ONLINE_DOT_ANIM_MS.value.coerceIn(150, 1200).toLong()
        dotAnimator = ValueAnimator.ofFloat(0.45f, 1f).apply {
            duration = dur
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                dot.alpha = v
                val s = 0.88f + 0.16f * ((v - 0.45f) / 0.55f)
                dot.scaleX = s
                dot.scaleY = s
            }
            start()
        }
    }

    private fun stopDotPulse() {
        dotAnimator?.cancel()
        dotAnimator = null
    }

    private fun openSlug(slug: String) {
        val act = parentActivity as? LaunchActivity
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("tg://entinySettings/$slug"))
        if (act != null && SearchRegistry.tryHandleDeepLink(act, intent)) return
        listView?.adapter?.update(true)
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val ctx = context ?: return
        val accent = Theme.getColor(Theme.key_chats_actionBackground, resourceProvider)
        val surface = Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider)
        val bg = Theme.getColor(Theme.key_windowBackgroundGray, resourceProvider)
        val textMain = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider)
        val textSub = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourceProvider)

        items.add(UItem.asHeader("Telegator Live Previews"))

        // 1. Menu & Glass Card (Frostbite + Altergator effect menu)
        items.add(UItem.asCustom(CARD_MENU_GLASS, buildMenuGlassCard(ctx, accent, surface, bg, textMain, textSub)))
        if (expandedCard == CARD_MENU_GLASS) {
            items.add(UItem.asCheck(TOGGLE_FROSTBITE, "Frostbite transparency (glass blur)").setChecked(InuConfig.FROSTBITE_TRANSPARENCY.value))
            items.add(UItem.asButton(CYCLE_BLUR, R.drawable.entiny_appearance, "Blur intensity", "${InuConfig.FROSTBITE_BLUR_INTENSITY.value}%"))
            items.add(UItem.asCheck(TOGGLE_ALTERGATOR_MENU, LocaleController.getString(R.string.InuIosMessageMenu)).setChecked(InuConfig.IOS_MESSAGE_MENU.value))
            items.add(UItem.asButton(CYCLE_MENU_ANIM, R.drawable.entiny_activity, "Menu animation speed", "${InuConfig.IOS_MESSAGE_MENU_ANIM_MS.value} ms"))
            items.add(UItem.asButton(OPEN_GESTURES_FULL, R.drawable.msg_arrowright, "Open full Gestures & Menus"))
        }

        // 2. Corners & Online Dot Card (Material 3 / Expressive 3)
        items.add(UItem.asCustom(CARD_M3, buildM3Card(ctx, accent, surface, bg, textMain, textSub)))
        if (expandedCard == CARD_M3) {
            val expr = InuConfig.M3_EXPRESSIVE_CORNERS.value
            items.add(UItem.asButton(TOGGLE_M3_STYLE, R.drawable.entiny_material_three, "Corner style", if (expr) "Expressive 3" else "Material Design 3"))
            items.add(UItem.asCheck(TOGGLE_ONLINE_DOTS, "Online dots (Material 3 accent)").setChecked(InuConfig.MATERIAL3_ONLINE_DOTS.value))
            items.add(UItem.asButton(OPEN_M3_FULL, R.drawable.msg_arrowright, "Open full Material 3 settings"))
        }

        // 3. Drop-to-Chat Bar Card (Transparent glowing outline)
        items.add(UItem.asCustom(CARD_DROP_BAR, buildDropBarCard(ctx, accent, surface, bg, textMain, textSub)))
        if (expandedCard == CARD_DROP_BAR) {
            val isMat = InuConfig.DROP_BAR_STYLE.value == ChatDropFilesHelper.STYLE_MATERIAL
            items.add(UItem.asButton(SET_DROP_RICH, R.drawable.entiny_sparkles, "Rich Flavor (rounded halo)", if (!isMat) "Active" else ""))
            items.add(UItem.asButton(SET_DROP_MATERIAL, R.drawable.entiny_material_three, "Material Design (pill ring)", if (isMat) "Active" else ""))
        }

        // 4. Status Pill Card (TG-WS ping pill)
        items.add(UItem.asCustom(CARD_PILL, buildPillCard(ctx, accent, surface, bg, textMain, textSub)))
        if (expandedCard == CARD_PILL) {
            items.add(UItem.asCheck(TOGGLE_NO_DOH, "No DNS-over-HTTPS proxy lookup").setChecked(InuConfig.NO_DOH_PROXY_LOOKUP.value))
            items.add(UItem.asButton(OPEN_PILL_STACK, R.drawable.msg_arrowright, "Open Pill Stack settings"))
            items.add(UItem.asButton(OPEN_PROXY, R.drawable.msg_arrowright, "Open Proxy settings"))
        }

        // 5. Theme & Monet Palette Strip
        items.add(UItem.asCustom(CARD_PALETTE, buildPaletteCard(ctx, accent, surface, textMain, textSub)))

        items.add(UItem.asShadow(null))
        items.add(UItem.asHeader("entinyGram UI"))

        for (entry in ORIGINALS) {
            items.add(mkSubPageButton(entry.id, entry.iconRes, entry.title))
        }
        items.add(UItem.asShadow("Tap any live card above to tweak inline, or any row below to jump to its original page."))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            CARD_MENU_GLASS, CARD_M3, CARD_DROP_BAR, CARD_PILL -> {
                expandedCard = if (expandedCard == item.id) -1 else item.id
                listView?.adapter?.update(true)
            }
            CARD_PALETTE -> openSlug("style")
            TOGGLE_FROSTBITE -> {
                InuConfig.FROSTBITE_TRANSPARENCY.toggle()
                listView?.adapter?.update(true)
            }
            CYCLE_BLUR -> {
                val cur = InuConfig.FROSTBITE_BLUR_INTENSITY.value
                InuConfig.FROSTBITE_BLUR_INTENSITY.value = when {
                    cur < 45 -> 60
                    cur < 80 -> 90
                    else -> 30
                }
                listView?.adapter?.update(true)
            }
            TOGGLE_ALTERGATOR_MENU -> {
                InuConfig.IOS_MESSAGE_MENU.toggle()
                listView?.adapter?.update(true)
            }
            CYCLE_MENU_ANIM -> {
                val cur = InuConfig.IOS_MESSAGE_MENU_ANIM_MS.value
                InuConfig.IOS_MESSAGE_MENU_ANIM_MS.value = when {
                    cur < 200 -> 260
                    cur < 360 -> 420
                    else -> 140
                }
                listView?.adapter?.update(true)
            }
            TOGGLE_M3_STYLE -> {
                InuConfig.M3_EXPRESSIVE_CORNERS.value = !InuConfig.M3_EXPRESSIVE_CORNERS.value
                listView?.adapter?.update(true)
            }
            TOGGLE_ONLINE_DOTS -> {
                InuConfig.MATERIAL3_ONLINE_DOTS.toggle()
                startDotPulse()
                listView?.adapter?.update(true)
            }
            SET_DROP_RICH -> {
                InuConfig.DROP_BAR_STYLE.value = ChatDropFilesHelper.STYLE_RICH_FLAVOR
                listView?.adapter?.update(true)
            }
            SET_DROP_MATERIAL -> {
                InuConfig.DROP_BAR_STYLE.value = ChatDropFilesHelper.STYLE_MATERIAL
                listView?.adapter?.update(true)
            }
            TOGGLE_NO_DOH -> {
                InuConfig.NO_DOH_PROXY_LOOKUP.toggle()
                listView?.adapter?.update(true)
            }
            OPEN_GESTURES_FULL -> openSlug("chat-gestures")
            OPEN_M3_FULL -> openSlug("material3")
            OPEN_PILL_STACK -> openSlug("pill-stack")
            OPEN_PROXY -> openSlug("proxy")
            else -> {
                ORIGINALS.firstOrNull { it.id == item.id }?.let { openSlug(it.slug) }
            }
        }
    }

    private fun cardShell(ctx: Context, surface: Int, title: String, subtitle: String, textMain: Int, textSub: Int, preview: View, expanded: Boolean): View {
        val outer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16f), dp(10f), dp(16f), dp(6f))
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18f).toFloat()
                setColor(surface)
            }
            val header = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val texts = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(ctx).apply {
                        text = title
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                        setTextColor(textMain)
                    })
                    addView(TextView(ctx).apply {
                        text = subtitle
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                        setTextColor(textSub)
                    })
                }
                addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(TextView(ctx).apply {
                    text = if (expanded) "▲" else "▼"
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    setTextColor(textSub)
                })
            }
            addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(10f)
            })
        }
        outer.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return outer
    }

    private fun buildMenuGlassCard(ctx: Context, accent: Int, surface: Int, bg: Int, textMain: Int, textSub: Int): View {
        val frost = InuConfig.FROSTBITE_TRANSPARENCY.value
        val blur = InuConfig.FROSTBITE_BLUR_INTENSITY.value
        val alter = InuConfig.IOS_MESSAGE_MENU.value
        val animMs = InuConfig.IOS_MESSAGE_MENU_ANIM_MS.value
        val stage = FrameLayout(ctx).apply {
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
            background = GradientDrawable().apply {
                cornerRadius = dp(12f).toFloat()
                setColor(bg)
            }
            val menu = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
                val alpha = if (frost) (220 - (blur * 1.1f).toInt()).coerceIn(95, 225) else 255
                background = GradientDrawable().apply {
                    cornerRadius = dp(if (alter) 18f else 8f).toFloat()
                    setColor(Color.argb(alpha, Color.red(surface), Color.green(surface), Color.blue(surface)))
                    if (frost) setStroke(dp(1f), Color.argb(90, Color.red(accent), Color.green(accent), Color.blue(accent)))
                }
                addView(TextView(ctx).apply {
                    text = "Reply   •   Copy   •   Forward"
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                    setTextColor(textMain)
                })
                addView(TextView(ctx).apply {
                    text = if (alter) "Altergator · ${animMs}ms" else "Classic menu"
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    setTextColor(accent)
                })
                scaleX = 0.94f
                scaleY = 0.94f
                animate().scaleX(1f).scaleY(1f).setDuration(animMs.coerceIn(80, 600).toLong()).setInterpolator(DecelerateInterpolator()).start()
            }
            addView(menu, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER))
        }
        val sub = "Frostbite: ${if (frost) "$blur%" else "Off"} · Menu: ${if (alter) "Altergator" else "Classic"}"
        return cardShell(ctx, surface, "Menu & Glass", sub, textMain, textSub, stage, expandedCard == CARD_MENU_GLASS)
    }

    private fun buildM3Card(ctx: Context, accent: Int, surface: Int, bg: Int, textMain: Int, textSub: Int): View {
        val expressive = InuConfig.M3_EXPRESSIVE_CORNERS.value
        val showDots = InuConfig.MATERIAL3_ONLINE_DOTS.value
        val radius = dp(if (expressive) 20f else 10f).toFloat()
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            background = GradientDrawable().apply {
                cornerRadius = radius
                setColor(bg)
            }
            val avatarWrap = FrameLayout(ctx).apply {
                val av = View(ctx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.argb(110, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    }
                }
                addView(av, FrameLayout.LayoutParams(dp(34f), dp(34f)))
                val dot = View(ctx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(accent)
                        setStroke(dp(1.5f), surface)
                    }
                    visibility = if (showDots) View.VISIBLE else View.GONE
                }
                onlineDotView = dot
                addView(dot, FrameLayout.LayoutParams(dp(11f), dp(11f), Gravity.BOTTOM or Gravity.END))
            }
            addView(avatarWrap, LinearLayout.LayoutParams(dp(36f), dp(36f)).apply { rightMargin = dp(10f) })
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(TextView(ctx).apply {
                    text = if (expressive) "Expressive 3 Corners" else "Material Design 3 Corners"
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                    setTextColor(textMain)
                })
                addView(TextView(ctx).apply {
                    text = if (showDots) "Live pulsing online dot" else "Online dots hidden"
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    setTextColor(textSub)
                })
            }
            addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        startDotPulse()
        val sub = "${if (expressive) "Expressive 3" else "Material Design 3"} · Dots: ${if (showDots) "On" else "Off"}"
        return cardShell(ctx, surface, "Corners & Online Dot", sub, textMain, textSub, row, expandedCard == CARD_M3)
    }

    private fun buildDropBarCard(ctx: Context, accent: Int, surface: Int, bg: Int, textMain: Int, textSub: Int): View {
        val isMat = InuConfig.DROP_BAR_STYLE.value == ChatDropFilesHelper.STYLE_MATERIAL
        val r = Color.red(accent)
        val g = Color.green(accent)
        val b = Color.blue(accent)
        val wrap = FrameLayout(ctx).apply {
            val cr = dp(if (isMat) 999f else 24f).toFloat()
            val outer = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cr
                setColor(Color.TRANSPARENT)
                setStroke(dp(3f), Color.argb(65, r, g, b))
            }
            val inner = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = cr
                setColor(bg)
                setStroke(dp(1.8f), Color.argb(235, r, g, b))
            }
            background = LayerDrawable(arrayOf(outer, inner)).apply {
                setLayerInset(1, dp(3f), dp(3f), dp(3f), dp(3f))
            }
            setPadding(dp(16f), dp(11f), dp(16f), dp(11f))
            addView(TextView(ctx).apply {
                text = "Message"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                setTextColor(textSub)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START))
            addView(TextView(ctx).apply {
                text = if (isMat) "Material ring" else "Rich halo"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                setTextColor(accent)
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.END))
        }
        val sub = "Active: ${if (isMat) "Material Design" else "Rich Flavor"} (transparent outline)"
        return cardShell(ctx, surface, "Drop-to-Chat Bar", sub, textMain, textSub, wrap, expandedCard == CARD_DROP_BAR)
    }

    private fun buildPillCard(ctx: Context, accent: Int, surface: Int, bg: Int, textMain: Int, textSub: Int): View {
        val stage = FrameLayout(ctx).apply {
            setPadding(dp(10f), dp(10f), dp(10f), dp(10f))
            background = GradientDrawable().apply {
                cornerRadius = dp(12f).toFloat()
                setColor(bg)
            }
            val pill = TextView(ctx).apply {
                text = "42 ms"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setTextColor(accent)
                setPadding(dp(14f), dp(5f), dp(14f), dp(5f))
                background = GradientDrawable().apply {
                    cornerRadius = dp(999f).toFloat()
                    setColor(surface)
                    setStroke(dp(1f), Color.argb(120, Color.red(accent), Color.green(accent), Color.blue(accent)))
                }
            }
            addView(pill, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER))
        }
        val noDoh = InuConfig.NO_DOH_PROXY_LOOKUP.value
        return cardShell(ctx, surface, "Status Pill (TG-WS)", "Ping-only · No-DoH: ${if (noDoh) "On" else "Off"}", textMain, textSub, stage, expandedCard == CARD_PILL)
    }

    private fun buildPaletteCard(ctx: Context, accent: Int, surface: Int, textMain: Int, textSub: Int): View {
        val strip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val colors = listOf(
                accent,
                Theme.getColor(Theme.key_windowBackgroundWhiteLinkText, resourceProvider),
                Theme.getColor(Theme.key_chat_outBubble, resourceProvider),
                Theme.getColor(Theme.key_chat_inBubble, resourceProvider),
                Theme.getColor(Theme.key_windowBackgroundGray, resourceProvider),
            )
            for (c in colors) {
                val swatch = View(ctx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(c)
                        setStroke(dp(1f), Color.argb(60, 128, 128, 128))
                    }
                }
                addView(swatch, LinearLayout.LayoutParams(dp(24f), dp(24f)).apply { rightMargin = dp(8f) })
            }
        }
        return cardShell(ctx, surface, "Theme & Monet Palette", "Tap to open Style, Fonts, Icons & Liquid Glass", textMain, textSub, strip, false)
    }

    private data class OriginalLink(val id: Int, val slug: String, val title: String, val iconRes: Int)

    companion object {
        private val CARD_MENU_GLASS = InuUtils.generateId()
        private val CARD_M3 = InuUtils.generateId()
        private val CARD_DROP_BAR = InuUtils.generateId()
        private val CARD_PILL = InuUtils.generateId()
        private val CARD_PALETTE = InuUtils.generateId()
        private val TOGGLE_FROSTBITE = InuUtils.generateId()
        private val CYCLE_BLUR = InuUtils.generateId()
        private val TOGGLE_ALTERGATOR_MENU = InuUtils.generateId()
        private val CYCLE_MENU_ANIM = InuUtils.generateId()
        private val TOGGLE_M3_STYLE = InuUtils.generateId()
        private val TOGGLE_ONLINE_DOTS = InuUtils.generateId()
        private val SET_DROP_RICH = InuUtils.generateId()
        private val SET_DROP_MATERIAL = InuUtils.generateId()
        private val TOGGLE_NO_DOH = InuUtils.generateId()
        private val OPEN_GESTURES_FULL = InuUtils.generateId()
        private val OPEN_M3_FULL = InuUtils.generateId()
        private val OPEN_PILL_STACK = InuUtils.generateId()
        private val OPEN_PROXY = InuUtils.generateId()

        private val ORIGINALS = listOf(
            OriginalLink(InuUtils.generateId(), "message-design", "Chat Bubbles & Message Design", R.drawable.entiny_message_design),
            OriginalLink(InuUtils.generateId(), "chat-input", "Chat Input Bar", R.drawable.entiny_message_input),
            OriginalLink(InuUtils.generateId(), "chat-gestures", "Chat Gestures & Menus", R.drawable.entiny_chat_gestures),
            OriginalLink(InuUtils.generateId(), "chat-header", "Chat Header & Action Bar", R.drawable.entiny_appearance),
            OriginalLink(InuUtils.generateId(), "pill-stack", "Pill Stack", R.drawable.entiny_sparkles),
            OriginalLink(InuUtils.generateId(), "bottom-tabs", "Bottom Navigation Bar", R.drawable.entiny_dock_bottom),
            OriginalLink(InuUtils.generateId(), "side-menu", "Drawer & Side Menu", R.drawable.entiny_side_menu),
            OriginalLink(InuUtils.generateId(), "dialogs", "Dialogs & Chat List", R.drawable.entiny_chat_list),
            OriginalLink(InuUtils.generateId(), "folders", "Folders Bar", R.drawable.entiny_folder),
            OriginalLink(InuUtils.generateId(), "profile", "Profile Appearance", R.drawable.entiny_profile_accounts),
            OriginalLink(InuUtils.generateId(), "style", "Fonts, Icons & Liquid Glass", R.drawable.entiny_style_palette),
            OriginalLink(InuUtils.generateId(), "cleanup", "Menu Cleanup & Visibility", R.drawable.entiny_hide_clutter),
            OriginalLink(InuUtils.generateId(), "performance-animations", "Animations & Performance", R.drawable.entiny_activity),
        )

        @JvmField
        val PAGE = SearchRegistry.Page(
            slug = "ui-studio-open",
            titleRes = R.string.InuStylePage,
            iconRes = R.drawable.entiny_style_palette,
            factory = ::UiStudioActivity,
            parentTitleRes = R.string.InuRootInterface,
            entries = listOf(
                SearchRegistry.Entry("ui-studio", R.string.InuStylePage, CARD_MENU_GLASS),
            ),
        )
    }
}
