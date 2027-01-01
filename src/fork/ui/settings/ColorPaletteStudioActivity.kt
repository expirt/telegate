package desu.inugram.ui.settings

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import desu.inugram.SearchRegistry
import desu.inugram.helpers.InuUtils
import desu.inugram.helpers.theme.MonetColorPaletteOverrides
import desu.inugram.helpers.theme.MonetColorPaletteOverrides.Element
import desu.inugram.helpers.theme.MonetColorPaletteOverrides.Tab
import desu.inugram.helpers.theme.MonetHelper
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import java.util.Locale

/**
 * Dedicated Material/Expressive Color Palette Studio.
 * - Live interactive preview card on top + pill tabs (Main UI / Chats / Accents).
 * - Uses native MenuElementsHeaderCell smooth collapsible rows (same as Media to include / Design system).
 * - Uses native SliderCell (exact frostbite-blur-intensity design) for Dim-to-AMOLED & Transparency.
 * - 115% sized color template circles (35dp) + inline #RRGGBB hex input right beneath the strip.
 */
class ColorPaletteStudioActivity : SettingsPageActivity() {

    private var activeTab: Tab = Tab.MAIN
    private val expandedIds = HashSet<String>()

    private var previewWrapper: FrameLayout? = null
    private var previewCard: FrameLayout? = null
    private var lastPreviewTab: Tab? = null
    private var tabBarView: LinearLayout? = null
    private val tabPills = HashMap<Tab, TextView>()

    private val headerCells = HashMap<String, MenuElementsHeaderCell>()
    private val swatchStrips = HashMap<String, View>()
    private val swatchDotViews = HashMap<String, List<Pair<Int, TextView>>>()
    private val hexInputs = HashMap<String, EditText>()
    private val hexSwatches = HashMap<String, View>()
    private val dimSliders = HashMap<String, SliderCell>()
    private val alphaSliders = HashMap<String, SliderCell>()

    override fun getTitle(): CharSequence = "Color Palette"

    private fun roundedBg(color: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun effectiveColor(id: String): Int {
        val el = MonetColorPaletteOverrides.ELEMENTS.firstOrNull { it.id == id } ?: return 0
        val base = Theme.getColor(el.previewKey, resourceProvider)
        val ov = MonetColorPaletteOverrides.get(id)
        return MonetColorPaletteOverrides.resolveWithOverride(base, ov)
    }

    private fun hexLabel(color: Int): String = String.format(Locale.US, "#%06X", color and 0xFFFFFF)

    private fun headerSubtitle(el: Element): String = ""

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val ctx = context ?: return
        items.add(UItem.asCustom(ROW_PREVIEW, getOrCreatePreview(ctx)))
        items.add(UItem.asCustom(ROW_TABS, getOrCreateTabBar(ctx)))

        val elements = MonetColorPaletteOverrides.ELEMENTS.filter { it.tab == activeTab }
        for (el in elements) {
            val isExpanded = el.id in expandedIds
            val header = headerCells.getOrPut(el.id) {
                MenuElementsHeaderCell(ctx, resourceProvider)
            }
            header.setState(el.title, headerSubtitle(el), isExpanded, animate = false)
            items.add(UItem.asCustom(rowId("hdr", el.id), header))

            if (isExpanded) {
                items.add(UItem.asCustom(rowId("sw", el.id), buildSwatchesAndHex(ctx, el)))
                items.add(UItem.asCustom(rowId("dim", el.id), getOrCreateDimSlider(ctx, el)))
                items.add(UItem.asCustom(rowId("alp", el.id), getOrCreateAlphaSlider(ctx, el)))
                items.add(UItem.asButton(rowId("rst", el.id), R.drawable.msg_reset, "Reset ${el.title.lowercase(Locale.US)}"))
                items.add(UItem.asShadow(null))
            }
        }

        items.add(UItem.asShadow("0% dim matches your exact template color. 100% dim becomes pure #000000 AMOLED. Tap Apply live to refresh every screen."))
        items.add(UItem.asButton(BUTTON_APPLY_LIVE, R.drawable.msg_retry, "Apply live to Telegram"))
        items.add(UItem.asButton(BUTTON_RESET_ALL, R.drawable.msg_delete, "Reset all colors"))
        items.add(UItem.asShadow(null))
    }

    private fun getOrCreateTabBar(ctx: Context): View {
        tabBarView?.let { existing ->
            updateTabPillStyles()
            return existing
        }
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f), dp(6f), dp(16f), dp(8f))
            isClickable = false
            isFocusable = false
        }
        tabBarView = bar
        for (tab in Tab.entries) {
            val pill = TextView(ctx).apply {
                text = tab.label
                tag = tab
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                gravity = Gravity.CENTER
                setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
                isClickable = true
                isFocusable = false
                setOnClickListener { switchTab(ctx, tab) }
            }
            tabPills[tab] = pill
            bar.addView(pill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(8f)
            })
        }
        updateTabPillStyles()
        return bar
    }

    private fun updateTabPillStyles() {
        val accent = getThemedColor(Theme.key_featuredStickers_addButton)
        val chipBg = ColorUtils.setAlphaComponent(accent, 44)
        val textSub = getThemedColor(Theme.key_windowBackgroundWhiteGrayText)
        for ((tab, pill) in tabPills) {
            val selected = tab == activeTab
            pill.typeface = if (selected) AndroidUtilities.bold() else null
            pill.setTextColor(if (selected) accent else textSub)
            pill.background = if (selected) roundedBg(chipBg, 999f) else null
        }
    }

    private fun switchTab(ctx: Context, tab: Tab) {
        if (activeTab == tab) return
        activeTab = tab
        updateTabPillStyles()
        refreshLivePreviewOnly()
        listView?.adapter?.update(true)
    }

    private fun getOrCreatePreview(ctx: Context): View {
        previewWrapper?.let {
            if (lastPreviewTab != activeTab) refreshLivePreviewOnly()
            return it
        }
        val wrapper = FrameLayout(ctx).apply {
            setPadding(dp(16f), dp(12f), dp(16f), dp(8f))
        }
        val card = FrameLayout(ctx).apply {
            minimumHeight = dp(166f)
        }
        populatePreviewCard(ctx, card)
        lastPreviewTab = activeTab
        wrapper.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        previewWrapper = wrapper
        previewCard = card
        return wrapper
    }

    private fun populatePreviewCard(ctx: Context, card: FrameLayout) {
        card.removeAllViews()
        val mainBg = effectiveColor("app_bg")
        val cardBg = effectiveColor("cards_bg")
        val topBar = effectiveColor("top_bar")
        val bottomBar = effectiveColor("bottom_bar")
        val divider = effectiveColor("dividers")
        val chatBg = effectiveColor("chat_bg")
        val outBubble = effectiveColor("out_bubble")
        val inBubble = effectiveColor("in_bubble")
        val inputBar = effectiveColor("input_bar")
        val chatTopBar = effectiveColor("chat_top_bar")
        val inTime = effectiveColor("in_time")
        val outTime = effectiveColor("out_time")
        val accent = effectiveColor("accent")
        val unread = effectiveColor("unread_badge")
        val link = effectiveColor("links")
        val textPri = effectiveColor("text_primary")
        val textSec = effectiveColor("text_secondary")

        val stageBg = if (activeTab == Tab.CHATS) chatBg else mainBg
        card.background = roundedBg(stageBg, 22f, ColorUtils.setAlphaComponent(divider, 140), 1f)
        card.setPadding(dp(14f), dp(14f), dp(14f), dp(14f))

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        when (activeTab) {
            Tab.MAIN -> {
                val header = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg(topBar, 14f)
                    setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
                }
                header.addView(TextView(ctx).apply {
                    text = "Telegator"
                    setTextColor(textPri)
                    typeface = AndroidUtilities.bold()
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                }, LinearLayout.LayoutParams(0, LayoutHelper.WRAP_CONTENT, 1f))
                header.addView(View(ctx).apply {
                    background = roundedBg(accent, 999f)
                }, LinearLayout.LayoutParams(dp(10f), dp(10f)))
                col.addView(header, LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT).apply { bottomMargin = dp(10f) })

                val rowsCard = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedBg(cardBg, 16f, ColorUtils.setAlphaComponent(divider, 110), 1f)
                    setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
                }
                rowsCard.addView(mockDialogRow(ctx, "Saved Messages", "archive-20270101.t7g", "12:04", 0, accent, unread, textPri, textSec))
                rowsCard.addView(View(ctx).apply { setBackgroundColor(divider) }, LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, dp(0.75f)).apply {
                    topMargin = dp(8f)
                    bottomMargin = dp(8f)
                })
                rowsCard.addView(mockDialogRow(ctx, "alina", "Sticker is too big.", "12:05", 5, accent, unread, textPri, textSec))
                col.addView(rowsCard, LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT).apply { bottomMargin = dp(10f) })

                val nav = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    background = roundedBg(bottomBar, 999f)
                    setPadding(dp(16f), dp(7f), dp(16f), dp(7f))
                }
                nav.addView(TextView(ctx).apply {
                    text = "Chats   •   Contacts   •   Settings"
                    setTextColor(textSec)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                })
                col.addView(nav, LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
            }

            Tab.CHATS -> {
                val header = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg(chatTopBar, 999f)
                    setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
                }
                header.addView(TextView(ctx).apply {
                    text = "‹  alina"
                    setTextColor(textPri)
                    typeface = AndroidUtilities.bold()
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                })
                col.addView(header, LinearLayout.LayoutParams(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT).apply { bottomMargin = dp(10f) })

                val inRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedBg(inBubble, 16f)
                    setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
                }
                inRow.addView(TextView(ctx).apply {
                    text = "Check @Stickers — it's too big."
                    setTextColor(textPri)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                })
                inRow.addView(TextView(ctx).apply {
                    text = "12:04 PM"
                    setTextColor(inTime)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                    gravity = Gravity.END
                })
                col.addView(inRow, LinearLayout.LayoutParams(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT).apply { bottomMargin = dp(8f) })

                val outWrap = FrameLayout(ctx)
                val outRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedBg(outBubble, 16f)
                    setPadding(dp(12f), dp(8f), dp(12f), dp(8f))
                }
                outRow.addView(TextView(ctx).apply {
                    text = "I meant the file. ✎"
                    setTextColor(textPri)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                })
                outRow.addView(TextView(ctx).apply {
                    text = "12:05 PM  ✓✓"
                    setTextColor(outTime)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                    gravity = Gravity.END
                })
                outWrap.addView(outRow, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.END))
                col.addView(outWrap, LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT).apply { bottomMargin = dp(10f) })

                val input = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg(inputBar, 999f, ColorUtils.setAlphaComponent(accent, 90), 1f)
                    setPadding(dp(14f), dp(9f), dp(14f), dp(9f))
                }
                input.addView(TextView(ctx).apply {
                    text = "Message"
                    setTextColor(textSec)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                }, LinearLayout.LayoutParams(0, LayoutHelper.WRAP_CONTENT, 1f))
                input.addView(View(ctx).apply {
                    background = roundedBg(accent, 999f)
                }, LinearLayout.LayoutParams(dp(16f), dp(16f)))
                col.addView(input, LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
            }

            Tab.ACCENTS -> {
                val inner = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedBg(cardBg, 16f, ColorUtils.setAlphaComponent(divider, 110), 1f)
                    setPadding(dp(14f), dp(14f), dp(14f), dp(14f))
                }
                inner.addView(TextView(ctx).apply {
                    text = "Primary heading text"
                    setTextColor(textPri)
                    typeface = AndroidUtilities.bold()
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                })
                inner.addView(TextView(ctx).apply {
                    text = "Secondary text · 12:05 PM"
                    setTextColor(textSec)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                    setPadding(0, dp(3f), 0, dp(6f))
                })
                inner.addView(TextView(ctx).apply {
                    text = "tg://entinySettings/color-palette-studio-open"
                    setTextColor(link)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                    setPadding(0, 0, 0, dp(12f))
                })
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val btnTextColor = if (ColorUtils.calculateLuminance(accent) > 0.5) 0xFF111111.toInt() else 0xFFFFFFFF.toInt()
                row.addView(TextView(ctx).apply {
                    text = "Primary button"
                    setTextColor(btnTextColor)
                    typeface = AndroidUtilities.bold()
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                    background = roundedBg(accent, 999f)
                    setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
                })
                val badgeTextColor = if (ColorUtils.calculateLuminance(unread) > 0.5) 0xFF111111.toInt() else 0xFFFFFFFF.toInt()
                row.addView(TextView(ctx).apply {
                    text = "12"
                    setTextColor(badgeTextColor)
                    typeface = AndroidUtilities.bold()
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
                    background = roundedBg(unread, 999f)
                    setPadding(dp(9f), dp(4f), dp(9f), dp(4f))
                }, LinearLayout.LayoutParams(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT).apply { leftMargin = dp(10f) })
                inner.addView(row)
                col.addView(inner, LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
            }
        }
        card.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun mockDialogRow(
        ctx: Context,
        title: String,
        subtitle: String,
        time: String,
        unreadCount: Int,
        accent: Int,
        unreadBg: Int,
        textPri: Int,
        textSec: Int,
    ): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val avatar = TextView(ctx).apply {
            text = title.first().uppercaseChar().toString()
            setTextColor(Color.WHITE)
            typeface = AndroidUtilities.bold()
            gravity = Gravity.CENTER
            background = roundedBg(accent, 999f)
        }
        row.addView(avatar, LinearLayout.LayoutParams(dp(34f), dp(34f)).apply { rightMargin = dp(10f) })
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(ctx).apply {
            text = title
            setTextColor(textPri)
            typeface = AndroidUtilities.bold()
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
        })
        texts.addView(TextView(ctx).apply {
            text = subtitle
            setTextColor(textSec)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
        })
        row.addView(texts, LinearLayout.LayoutParams(0, LayoutHelper.WRAP_CONTENT, 1f))
        val right = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        right.addView(TextView(ctx).apply {
            text = time
            setTextColor(textSec)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
        })
        if (unreadCount > 0) {
            val bText = if (ColorUtils.calculateLuminance(unreadBg) > 0.5) 0xFF111111.toInt() else 0xFFFFFFFF.toInt()
            right.addView(TextView(ctx).apply {
                text = unreadCount.toString()
                setTextColor(bText)
                typeface = AndroidUtilities.bold()
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                background = roundedBg(unreadBg, 999f)
                setPadding(dp(6f), dp(2f), dp(6f), dp(2f))
            })
        }
        row.addView(right)
        return row
    }

    /**
     * Color template circles at 115% size (35dp vs 30dp) with an inline #RRGGBB hex code input
     * anchored cleanly directly beneath the template strip.
     */
    private fun buildSwatchesAndHex(ctx: Context, el: Element): View {
        swatchStrips[el.id]?.let { existing ->
            updateSwatchSelection(el)
            return existing
        }
        val ov = MonetColorPaletteOverrides.get(el.id)
        val textPri = getThemedColor(Theme.key_windowBackgroundWhiteBlackText)
        val textSec = getThemedColor(Theme.key_windowBackgroundWhiteGrayText)
        val accent = getThemedColor(Theme.key_featuredStickers_addButton)
        val divider = getThemedColor(Theme.key_divider)

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(10f), dp(18f), dp(6f))
        }

        // Horizontal scroll of 115% size (35dp) color template circles
        val scroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
        }
        val strip = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2f), 0, dp(8f))
        }
        val presets = listOf(
            0, 0xFF000000.toInt(), 0xFF121212.toInt(), 0xFF1B1E26.toInt(),
            0xFF2F291D.toInt(), 0xFF2B6CB0.toInt(), 0xFF0F766E.toInt(),
            0xFF7C3AED.toInt(), 0xFFBE185D.toInt(), 0xFFB45309.toInt(),
            0xFF15803D.toInt(), 0xFFDC2626.toInt(), 0xFFFFFFFF.toInt(),
        )
        val circlePx = dp(35f) // 115% of 30dp
        val dotsList = ArrayList<Pair<Int, TextView>>(presets.size)
        for (presetColor in presets) {
            val isSelected = ov.color == presetColor
            val dot = TextView(ctx).apply {
                text = if (presetColor == 0) "T" else ""
                setTextColor(textPri)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                typeface = AndroidUtilities.bold()
                gravity = Gravity.CENTER
                val fill = if (presetColor == 0) Theme.getColor(el.previewKey, resourceProvider) else presetColor
                background = roundedBg(
                    fill, 999f,
                    if (isSelected) accent else ColorUtils.setAlphaComponent(textPri, 75),
                    if (isSelected) 2.5f else 1f,
                )
                isClickable = true
                setOnClickListener {
                    val cur = MonetColorPaletteOverrides.get(el.id)
                    MonetColorPaletteOverrides.set(el.id, presetColor, cur.dimPercent, cur.alphaPercent)
                    updateSwatchSelection(el)
                    syncElementVisuals(el)
                }
            }
            dotsList.add(presetColor to dot)
            strip.addView(dot, LinearLayout.LayoutParams(circlePx, circlePx).apply { rightMargin = dp(10f) })
        }
        swatchDotViews[el.id] = dotsList
        scroll.addView(strip)
        root.addView(scroll)

        // Inline #RRGGBB color code row positioned cleanly at the bottom end of the template strip
        val hexRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(ColorUtils.setAlphaComponent(divider, 38), 12f, ColorUtils.setAlphaComponent(divider, 110), 1f)
            setPadding(dp(10f), dp(6f), dp(8f), dp(6f))
        }
        val hexSwatch = View(ctx).apply {
            background = roundedBg(effectiveColor(el.id), 999f, ColorUtils.setAlphaComponent(textPri, 65), 1f)
        }
        hexSwatches[el.id] = hexSwatch
        hexRow.addView(hexSwatch, LinearLayout.LayoutParams(dp(24f), dp(24f)).apply { rightMargin = dp(10f) })

        val edit = EditText(ctx).apply {
            hint = "#2F291D"
            setHintTextColor(textSec)
            setTextColor(textPri)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            typeface = AndroidUtilities.bold()
            background = null
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(hexLabel(effectiveColor(el.id)))
            setPadding(0, dp(2f), 0, dp(2f))
        }
        hexInputs[el.id] = edit
        val applyHex = {
            val raw = edit.text.toString().trim().removePrefix("#")
            val parsed = runCatching { Color.parseColor("#$raw") }.getOrNull()
            if (parsed != null) {
                val cur = MonetColorPaletteOverrides.get(el.id)
                MonetColorPaletteOverrides.set(el.id, parsed, cur.dimPercent, cur.alphaPercent)
                syncElementVisuals(el)
                AndroidUtilities.hideKeyboard(edit)
            } else {
                BulletinFactory.of(this).createErrorBulletin("Invalid hex code (use e.g. #2F291D)").show()
            }
        }
        edit.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                applyHex()
                true
            } else false
        }
        hexRow.addView(edit, LinearLayout.LayoutParams(0, LayoutHelper.WRAP_CONTENT, 1f))

        val applyBtn = TextView(ctx).apply {
            text = "Apply"
            setTextColor(accent)
            typeface = AndroidUtilities.bold()
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            background = roundedBg(ColorUtils.setAlphaComponent(accent, 36), 999f)
            setPadding(dp(14f), dp(6f), dp(14f), dp(6f))
            isClickable = true
            setOnClickListener { applyHex() }
        }
        hexRow.addView(applyBtn)

        root.addView(hexRow, LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT).apply { topMargin = dp(4f) })
        swatchStrips[el.id] = root
        return root
    }

    private fun getOrCreateDimSlider(ctx: Context, el: Element): SliderCell {
        dimSliders[el.id]?.let {
            it.updateValue(MonetColorPaletteOverrides.get(el.id).dimPercent.toFloat())
            it.updateColors()
            return it
        }
        val cell = SliderCell(
            ctx,
            min = 0f,
            max = 100f,
            defaultValue = 0f,
            initialValue = MonetColorPaletteOverrides.get(el.id).dimPercent.toFloat(),
            step = 5f,
            title = "Dim to AMOLED",
            format = { "${it.toInt()}%" },
            onChanged = { v ->
                val cur = MonetColorPaletteOverrides.get(el.id)
                MonetColorPaletteOverrides.set(el.id, cur.color, v.toInt(), cur.alphaPercent)
                syncElementVisuals(el)
            },
        )
        cell.updateColors()
        dimSliders[el.id] = cell
        return cell
    }

    private fun getOrCreateAlphaSlider(ctx: Context, el: Element): SliderCell {
        alphaSliders[el.id]?.let {
            it.updateValue(MonetColorPaletteOverrides.get(el.id).alphaPercent.toFloat())
            it.updateColors()
            return it
        }
        val cell = SliderCell(
            ctx,
            min = 0f,
            max = 100f,
            defaultValue = 100f,
            initialValue = MonetColorPaletteOverrides.get(el.id).alphaPercent.toFloat(),
            step = 5f,
            title = "Transparency (opacity)",
            format = { "${it.toInt()}%" },
            onChanged = { v ->
                val cur = MonetColorPaletteOverrides.get(el.id)
                MonetColorPaletteOverrides.set(el.id, cur.color, cur.dimPercent, v.toInt())
                syncElementVisuals(el)
            },
        )
        cell.updateColors()
        alphaSliders[el.id] = cell
        return cell
    }

    private fun syncElementVisuals(el: Element) {
        val eff = effectiveColor(el.id)
        val textPri = getThemedColor(Theme.key_windowBackgroundWhiteBlackText)
        headerCells[el.id]?.setState(el.title, headerSubtitle(el), el.id in expandedIds, animate = false)
        hexSwatches[el.id]?.background = roundedBg(eff, 999f, ColorUtils.setAlphaComponent(textPri, 65), 1f)
        hexInputs[el.id]?.let { et ->
            if (!et.hasFocus()) et.setText(hexLabel(eff))
        }
        refreshLivePreviewOnly()
    }

    private fun updateSwatchSelection(el: Element) {
        val ov = MonetColorPaletteOverrides.get(el.id)
        val textPri = getThemedColor(Theme.key_windowBackgroundWhiteBlackText)
        val accent = getThemedColor(Theme.key_featuredStickers_addButton)
        val dots = swatchDotViews[el.id] ?: return
        for ((presetColor, dot) in dots) {
            val isSelected = ov.color == presetColor
            val fill = if (presetColor == 0) Theme.getColor(el.previewKey, resourceProvider) else presetColor
            dot.background = roundedBg(
                fill, 999f,
                if (isSelected) accent else ColorUtils.setAlphaComponent(textPri, 75),
                if (isSelected) 2.5f else 1f,
            )
        }
    }

    private fun refreshLivePreviewOnly() {
        val ctx = context ?: return
        val card = previewCard ?: return
        lastPreviewTab = activeTab
        populatePreviewCard(ctx, card)
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            ROW_TABS -> {
                val bar = tabBarView ?: return
                val ctx = context ?: return
                val localX = x - bar.left
                for (i in 0 until bar.childCount) {
                    val child = bar.getChildAt(i)
                    if (localX >= child.left && localX <= child.right) {
                        val tab = child.tag as? Tab ?: continue
                        switchTab(ctx, tab)
                        return
                    }
                }
            }
            BUTTON_APPLY_LIVE -> {
                MonetColorPaletteOverrides.applyToActiveTheme(notify = true)
                BulletinFactory.of(this).createSimpleBulletin(R.raw.done, "Applied palette live").show()
                refreshLivePreviewOnly()
                listView?.adapter?.update(true)
            }
            BUTTON_RESET_ALL -> {
                MonetColorPaletteOverrides.resetAll()
                dimSliders.values.forEach { it.updateValue(0f) }
                alphaSliders.values.forEach { it.updateValue(100f) }
                MonetHelper.onStyleChanged()
                refreshLivePreviewOnly()
                BulletinFactory.of(this).createSimpleBulletin(R.raw.done, "All color overrides reset").show()
                listView?.adapter?.update(true)
            }
            else -> {
                for (el in MonetColorPaletteOverrides.ELEMENTS) {
                    if (item.id == rowId("hdr", el.id)) {
                        val next = if (el.id in expandedIds) {
                            expandedIds.remove(el.id); false
                        } else {
                            expandedIds.add(el.id); true
                        }
                        headerCells[el.id]?.setState(el.title, headerSubtitle(el), next, animate = true)
                        listView?.adapter?.update(true)
                        return
                    }
                    if (item.id == rowId("rst", el.id)) {
                        MonetColorPaletteOverrides.resetElement(el.id)
                        dimSliders[el.id]?.updateValue(0f)
                        alphaSliders[el.id]?.updateValue(100f)
                        syncElementVisuals(el)
                        listView?.adapter?.update(true)
                        return
                    }
                }
            }
        }
    }

    companion object {
        private val ROW_PREVIEW = InuUtils.generateId()
        private val ROW_TABS = InuUtils.generateId()
        private val BUTTON_APPLY_LIVE = InuUtils.generateId()
        private val BUTTON_RESET_ALL = InuUtils.generateId()
        private val dynamicIds = HashMap<String, Int>()

        private fun rowId(prefix: String, id: String): Int =
            dynamicIds.getOrPut("$prefix:$id") { InuUtils.generateId() }

        @JvmField
        val PAGE = SearchRegistry.Page(
            slug = "color-palette-studio",
            titleRes = R.string.InuMaterial3,
            iconRes = R.drawable.entiny_grid,
            factory = ::ColorPaletteStudioActivity,
            parentTitleRes = R.string.InuRootInterface,
            entries = listOf(
                SearchRegistry.Entry("color-palette-studio-open", R.string.InuMaterial3, ROW_PREVIEW),
            ),
        )
    }
}
