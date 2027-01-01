package desu.inugram.ui.settings

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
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
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import java.util.Locale

/**
 * Dedicated Material/Expressive Color Palette Studio.
 * Shows a live interactive preview card on top + pill tabs (Main UI / Chats / Accents),
 * where every element has a custom color picker, a Transparency slider (0-100%),
 * and a Dimming slider (0% = exact template color -> 100% = pure #000000 AMOLED).
 */
class ColorPaletteStudioActivity : SettingsPageActivity() {

    private var activeTab: Tab = Tab.MAIN
    private var expandedId: String? = null
    private var livePreviewCard: FrameLayout? = null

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

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val ctx = context ?: return
        items.add(UItem.asCustom(ROW_PREVIEW, buildLivePreview(ctx)))
        items.add(UItem.asCustom(ROW_TABS, buildTabBar(ctx)))

        val elements = MonetColorPaletteOverrides.ELEMENTS.filter { it.tab == activeTab }
        for (el in elements) {
            items.add(UItem.asCustom(elementRowId(el.id), buildElementCard(ctx, el)))
        }

        items.add(UItem.asShadow("0% dim matches your exact template color. 100% dim becomes pure #000000 AMOLED. Tap Apply live to refresh every screen."))
        items.add(UItem.asButton(BUTTON_APPLY_LIVE, R.drawable.msg_retry, "Apply live to Telegram"))
        items.add(UItem.asButton(BUTTON_RESET_ALL, R.drawable.msg_delete, "Reset all colors"))
        items.add(UItem.asShadow(null))
    }

    private fun buildTabBar(ctx: Context): View {
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16f), dp(6f), dp(16f), dp(8f))
        }
        val accent = getThemedColor(Theme.key_featuredStickers_addButton)
        val chipBg = ColorUtils.setAlphaComponent(accent, 44)
        val textSub = getThemedColor(Theme.key_windowBackgroundWhiteGrayText)

        for (tab in Tab.entries) {
            val selected = tab == activeTab
            val pill = TextView(ctx).apply {
                text = tab.label
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                typeface = if (selected) AndroidUtilities.bold() else null
                setTextColor(if (selected) accent else textSub)
                gravity = Gravity.CENTER
                setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
                background = if (selected) roundedBg(chipBg, 999f) else null
                isClickable = true
                setOnClickListener {
                    if (activeTab != tab) {
                        activeTab = tab
                        expandedId = null
                        refreshAll()
                    }
                }
            }
            bar.addView(pill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(8f)
            })
        }
        return bar
    }

    private fun buildLivePreview(ctx: Context): View {
        val wrapper = FrameLayout(ctx).apply {
            setPadding(dp(16f), dp(12f), dp(16f), dp(8f))
        }
        val card = FrameLayout(ctx).apply {
            minimumHeight = dp(170f)
        }
        populatePreviewCard(ctx, card)
        wrapper.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        livePreviewCard = card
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
                // Header pill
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

                // Conversation card rows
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

                // Bottom nav bar preview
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
                // Chat header pill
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

                // Incoming bubble
                val inRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedBg(inBubble, 16f)
                    setPadding(dp(12f), dp(8f), dp(12f), dp(7f))
                }
                inRow.addView(TextView(ctx).apply {
                    text = "Check @Stickers — it's too big."
                    setTextColor(textPri)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                })
                inRow.addView(TextView(ctx).apply {
                    text = "12:04 PM"
                    setTextColor(textSec)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                    gravity = Gravity.END
                })
                col.addView(inRow, LinearLayout.LayoutParams(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT).apply { bottomMargin = dp(8f) })

                // Outgoing bubble
                val outWrap = FrameLayout(ctx)
                val outRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = roundedBg(outBubble, 16f)
                    setPadding(dp(12f), dp(8f), dp(12f), dp(7f))
                }
                outRow.addView(TextView(ctx).apply {
                    text = "I meant the file. ✎"
                    setTextColor(textPri)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                })
                outRow.addView(TextView(ctx).apply {
                    text = "12:05 PM  ✓✓"
                    setTextColor(textSec)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                    gravity = Gravity.END
                })
                outWrap.addView(outRow, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.END))
                col.addView(outWrap, LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT).apply { bottomMargin = dp(10f) })

                // Input bar pill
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

    private fun buildElementCard(ctx: Context, el: Element): View {
        val ov = MonetColorPaletteOverrides.get(el.id)
        val effective = effectiveColor(el.id)
        val cardColor = getThemedColor(Theme.key_windowBackgroundWhite)
        val divider = getThemedColor(Theme.key_divider)
        val textPri = getThemedColor(Theme.key_windowBackgroundWhiteBlackText)
        val textSec = getThemedColor(Theme.key_windowBackgroundWhiteGrayText)
        val accent = getThemedColor(Theme.key_featuredStickers_addButton)
        val expanded = expandedId == el.id

        val outer = FrameLayout(ctx).apply {
            setPadding(dp(16f), dp(4f), dp(16f), dp(4f))
        }
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(cardColor, 18f, if (expanded) ColorUtils.setAlphaComponent(accent, 140) else ColorUtils.setAlphaComponent(divider, 80), 1f)
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
        }

        // Header row
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener {
                expandedId = if (expanded) null else el.id
                refreshAll()
            }
        }
        val swatch = View(ctx).apply {
            background = roundedBg(effective, 999f, ColorUtils.setAlphaComponent(textPri, 60), 1f)
        }
        header.addView(swatch, LinearLayout.LayoutParams(dp(26f), dp(26f)).apply { rightMargin = dp(12f) })
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(ctx).apply {
            text = el.title
            setTextColor(textPri)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            typeface = AndroidUtilities.bold()
        })
        val statusText = TextView(ctx).apply {
            text = buildStatusLine(ov, effective)
            setTextColor(textSec)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
        }
        texts.addView(statusText)
        header.addView(texts, LinearLayout.LayoutParams(0, LayoutHelper.WRAP_CONTENT, 1f))
        header.addView(TextView(ctx).apply {
            text = if (expanded) "▲" else "▼"
            setTextColor(textSec)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            setPadding(dp(8f), 0, dp(2f), 0)
        })
        card.addView(header)

        if (expanded) {
            // Color swatch strip + Custom hex
            val stripScroll = HorizontalScrollView(ctx).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, dp(12f), 0, dp(6f))
            }
            val strip = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val presets = listOf(
                0, 0xFF000000.toInt(), 0xFF121212.toInt(), 0xFF1B1E26.toInt(),
                0xFF2B6CB0.toInt(), 0xFF0F766E.toInt(), 0xFF7C3AED.toInt(),
                0xFFBE185D.toInt(), 0xFFB45309.toInt(), 0xFF15803D.toInt(),
                0xFFDC2626.toInt(), 0xFFFFFFFF.toInt(),
            )
            for (presetColor in presets) {
                val isSelected = ov.color == presetColor
                val dot = TextView(ctx).apply {
                    text = if (presetColor == 0) "T" else ""
                    setTextColor(textPri)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11f)
                    typeface = AndroidUtilities.bold()
                    gravity = Gravity.CENTER
                    val fill = if (presetColor == 0) Theme.getColor(el.previewKey, resourceProvider) else presetColor
                    background = roundedBg(
                        fill, 999f,
                        if (isSelected) accent else ColorUtils.setAlphaComponent(textPri, 65),
                        if (isSelected) 2.5f else 1f,
                    )
                    isClickable = true
                    setOnClickListener {
                        val cur = MonetColorPaletteOverrides.get(el.id)
                        MonetColorPaletteOverrides.set(el.id, presetColor, cur.dimPercent, cur.alphaPercent)
                        refreshLivePreviewOnly()
                        refreshAll()
                    }
                }
                strip.addView(dot, LinearLayout.LayoutParams(dp(30f), dp(30f)).apply { rightMargin = dp(8f) })
            }
            val hexBtn = TextView(ctx).apply {
                text = "Hex"
                setTextColor(accent)
                typeface = AndroidUtilities.bold()
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                background = roundedBg(ColorUtils.setAlphaComponent(accent, 34), 999f)
                setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                isClickable = true
                setOnClickListener { promptCustomHex(el) }
            }
            strip.addView(hexBtn)
            stripScroll.addView(strip)
            card.addView(stripScroll)

            // Dimming slider (0% = template color -> 100% = pure AMOLED #000000)
            card.addView(buildSliderRow(ctx, "Dim to AMOLED", ov.dimPercent, textPri, accent) { value ->
                val cur = MonetColorPaletteOverrides.get(el.id)
                MonetColorPaletteOverrides.set(el.id, cur.color, value, cur.alphaPercent)
                val updated = effectiveColor(el.id)
                swatch.background = roundedBg(updated, 999f, ColorUtils.setAlphaComponent(textPri, 60), 1f)
                statusText.text = buildStatusLine(MonetColorPaletteOverrides.get(el.id), updated)
                refreshLivePreviewOnly()
            })

            // Transparency slider (100% = opaque -> 0% = transparent)
            card.addView(buildSliderRow(ctx, "Transparency (opacity)", ov.alphaPercent, textPri, accent) { value ->
                val cur = MonetColorPaletteOverrides.get(el.id)
                MonetColorPaletteOverrides.set(el.id, cur.color, cur.dimPercent, value)
                val updated = effectiveColor(el.id)
                swatch.background = roundedBg(updated, 999f, ColorUtils.setAlphaComponent(textPri, 60), 1f)
                statusText.text = buildStatusLine(MonetColorPaletteOverrides.get(el.id), updated)
                refreshLivePreviewOnly()
            })

            // Reset single element
            card.addView(TextView(ctx).apply {
                text = "Reset to template"
                setTextColor(accent)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                typeface = AndroidUtilities.bold()
                gravity = Gravity.END
                setPadding(0, dp(8f), 0, dp(2f))
                isClickable = true
                setOnClickListener {
                    MonetColorPaletteOverrides.resetElement(el.id)
                    refreshLivePreviewOnly()
                    refreshAll()
                }
            })
        }

        outer.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        return outer
    }

    private fun buildStatusLine(ov: MonetColorPaletteOverrides.Override, effective: Int): String {
        val src = if (ov.color == 0) "Template" else hexLabel(ov.color)
        return "$src (${hexLabel(effective)}) · Dim ${ov.dimPercent}% · Opacity ${ov.alphaPercent}%"
    }

    private fun buildSliderRow(
        ctx: Context,
        label: String,
        initial: Int,
        textPri: Int,
        accent: Int,
        onChange: (Int) -> Unit,
    ): View {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8f), 0, dp(2f))
        }
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val lbl = TextView(ctx).apply {
            text = label
            setTextColor(textPri)
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
        }
        val pct = TextView(ctx).apply {
            text = "$initial%"
            setTextColor(accent)
            typeface = AndroidUtilities.bold()
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
        }
        top.addView(lbl, LinearLayout.LayoutParams(0, LayoutHelper.WRAP_CONTENT, 1f))
        top.addView(pct)
        box.addView(top)
        val seek = SeekBar(ctx).apply {
            max = 100
            progress = initial.coerceIn(0, 100)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    pct.text = "$progress%"
                    onChange(progress)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        box.addView(seek, LinearLayout.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT))
        return box
    }

    private fun promptCustomHex(el: Element) {
        val ctx = parentActivity ?: return
        val cur = MonetColorPaletteOverrides.get(el.id)
        val input = EditText(ctx).apply {
            hint = "#RRGGBB"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(if (cur.color != 0) hexLabel(cur.color) else hexLabel(Theme.getColor(el.previewKey, resourceProvider)))
        }
        showDialog(
            AlertDialog.Builder(ctx, resourceProvider)
                .setTitle("Custom color — ${el.title}")
                .setView(input)
                .setPositiveButton("Apply") { _, _ ->
                    val raw = input.text.toString().trim().removePrefix("#")
                    val parsed = runCatching { Color.parseColor("#$raw") }.getOrNull()
                    if (parsed != null) {
                        MonetColorPaletteOverrides.set(el.id, parsed, cur.dimPercent, cur.alphaPercent)
                        refreshLivePreviewOnly()
                        refreshAll()
                    } else {
                        BulletinFactory.of(this).createErrorBulletin("Invalid hex color (use #RRGGBB)").show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .create()
        )
    }

    private fun refreshLivePreviewOnly() {
        val ctx = context ?: return
        val card = livePreviewCard ?: return
        populatePreviewCard(ctx, card)
    }

    private fun refreshAll() {
        listView?.adapter?.update(true)
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            BUTTON_APPLY_LIVE -> {
                MonetHelper.onStyleChanged()
                BulletinFactory.of(this).createSimpleBulletin(R.raw.done, "Applied palette live").show()
                refreshAll()
            }
            BUTTON_RESET_ALL -> {
                MonetColorPaletteOverrides.resetAll()
                MonetHelper.onStyleChanged()
                BulletinFactory.of(this).createSimpleBulletin(R.raw.done, "All color overrides reset").show()
                refreshAll()
            }
        }
    }

    companion object {
        private val ROW_PREVIEW = InuUtils.generateId()
        private val ROW_TABS = InuUtils.generateId()
        private val BUTTON_APPLY_LIVE = InuUtils.generateId()
        private val BUTTON_RESET_ALL = InuUtils.generateId()
        private val elementRowIds = HashMap<String, Int>()

        private fun elementRowId(id: String): Int =
            elementRowIds.getOrPut(id) { InuUtils.generateId() }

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
