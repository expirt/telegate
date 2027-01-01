package desu.inugram.ui.settings

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.annotation.RequiresApi
import desu.inugram.InuConfig
import desu.inugram.SearchRegistry
import desu.inugram.helpers.InuUtils
import desu.inugram.helpers.dialogs.DialogsM3SectionsHelper
import desu.inugram.helpers.theme.MonetHelper
import desu.inugram.helpers.theme.MonetStyle
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Cells.TextCheckCell
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter

class Material3SettingsActivity : SettingsPageActivity() {

    override fun getTitle(): CharSequence = LocaleController.getString(R.string.InuMaterial3)

    private var designExpanded = false
    private var designHeader: MenuElementsHeaderCell? = null
    private var presetsExpanded = false
    private var presetsHeader: MenuElementsHeaderCell? = null
    private var presetsStrip: HorizontalScrollView? = null

    private val m3Group by lazy {
        ExpandableBoolGroup(
            LocaleController.getString(R.string.InuMaterial3),
            listOf(
                ExpandableBoolGroup.Option(R.string.InuMaterial3Switches, InuConfig.MATERIAL3_SWITCHES, TOGGLE_MATERIAL3_SWITCHES),
                ExpandableBoolGroup.Option(R.string.InuMaterial3Sliders, InuConfig.MATERIAL3_SLIDERS, TOGGLE_MATERIAL3_SLIDERS),
                ExpandableBoolGroup.Option(R.string.InuMaterial3Fabs, InuConfig.MATERIAL3_FABS, TOGGLE_MATERIAL3_FABS),
                ExpandableBoolGroup.Option(R.string.InuMaterial3Sections, InuConfig.M3_SECTIONS_STYLE, TOGGLE_M3_SECTIONS_STYLE),
                ExpandableBoolGroup.Option(R.string.InuMaterial3Avatars, InuConfig.MATERIAL3_AVATARS, TOGGLE_MATERIAL3_AVATARS),
                ExpandableBoolGroup.Option(R.string.InuMaterialProfileActions, InuConfig.MATERIAL_PROFILE_ACTIONS, TOGGLE_MATERIAL_PROFILE_ACTIONS),
                ExpandableBoolGroup.Option(R.string.InuMaterial3NavigationAnimation, InuConfig.M3_NAVIGATION_ANIMATION, TOGGLE_M3_NAVIGATION_ANIMATION),
                ExpandableBoolGroup.Option(R.string.InuMaterial3Player, InuConfig.MD3_PLAYER, TOGGLE_MD3_PLAYER),
                ExpandableBoolGroup.Option(R.string.TelegatorMaterial3OnlineDots, InuConfig.MATERIAL3_ONLINE_DOTS, TOGGLE_MATERIAL3_ONLINE_DOTS),
            ),
            sectionId = SECTION_MATERIAL3,
        ).also { it.expanded = true }
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        val expressive = InuConfig.M3_EXPRESSIVE_CORNERS.value
        val dHeader = designHeader ?: MenuElementsHeaderCell(context, resourceProvider).also {
            designHeader = it
        }
        dHeader.setState(
            "Design system",
            if (expressive) "Expressive 3" else "Material Design 3",
            designExpanded,
            animate = false,
        )
        items.add(UItem.asCustom(ROW_DESIGN_SYSTEM_HEADER, dHeader))
        if (designExpanded) {
            items.add(WrapCheckCell.Factory.of(CHECK_DESIGN_M3, "Material Design 3", !expressive, true))
            items.add(WrapCheckCell.Factory.of(CHECK_DESIGN_EXPRESSIVE, "Expressive 3", expressive, true))
        }
        items.add(UItem.asShadow(null))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            items.add(
                UItem.asButton(
                    BUTTON_MONET_THEME,
                    LocaleController.getString(R.string.InuMonetTheme),
                    monetThemeModeLabel(MonetHelper.getThemeMode()),
                )
            )
            val header = presetsHeader ?: MenuElementsHeaderCell(context, resourceProvider).also {
                presetsHeader = it
            }
            header.setState(
                LocaleController.getString(R.string.TelegatorMonetPresetColors),
                MonetHelper.presetColorLabel(InuConfig.MONET_PRESET_COLOR.value),
                presetsExpanded,
                animate = false,
            )
            items.add(UItem.asCustom(ROW_MONET_PRESETS_HEADER, header))
            if (presetsExpanded) {
                items.add(UItem.asCustom(ROW_MONET_PRESETS_STRIP, buildPresetsStrip()))
            }
            items.add(
                UItem.asButton(
                    BUTTON_MONET_STYLE,
                    LocaleController.getString(R.string.InuMonetStyle),
                    monetStyleLabel(InuConfig.MONET_STYLE.value),
                )
            )
            items.add(
                UItem.asButton(
                    BUTTON_COLOR_PALETTE_STUDIO,
                    R.drawable.msg_theme,
                    "Color palette studio",
                    "Live",
                )
            )
            items.add(UItem.asShadow(null))
        }

        m3Group.addTo(items) { changed ->
            if (changed.any { it.id == TOGGLE_M3_SECTIONS_STYLE }) rebuildAll()
            invalidateVisibleRows()
            softRebuild()
            listView.adapter.update(true)
        }
        if (InuConfig.M3_SECTIONS_STYLE.value) {
            items.add(
                UItem.asCheck(
                    TOGGLE_M3_HEADERS_IN_CARD,
                    LocaleController.getString(R.string.InuMaterial3HeadersInCard),
                ).setChecked(InuConfig.M3_HEADERS_IN_CARD.value)
            )
        }
        items.add(UItem.asShadow(null))
        items.add(UItem.asHeader(LocaleController.getString(R.string.InuDialogsSections)))
        items.add(
            UItem.asCheck(
                TOGGLE_DIALOGS_SECTIONS,
                LocaleController.getString(R.string.InuDialogsSectionsCards),
            ).setChecked(InuConfig.DIALOGS_M3_SECTIONS.value)
        )
        if (InuConfig.DIALOGS_M3_SECTIONS.value) {
            items.add(
                UItem.asButton(
                    BUTTON_DIALOGS_MARGIN,
                    LocaleController.getString(R.string.InuDialogsSectionsMargin),
                    LocaleController.getString(
                        when (InuConfig.DIALOGS_M3_MARGIN.value) {
                            0 -> R.string.InuDialogsSectionsMarginNone
                            2 -> R.string.InuDialogsSectionsMarginLarge
                            else -> R.string.InuDialogsSectionsMarginMedium
                        }
                    ),
                )
            )
            items.add(
                mkTwoLineCheckItem(
                    TOGGLE_DIALOGS_SEPARATE_PINNED,
                    R.string.InuDialogsSectionsSeparatePinned,
                    R.string.InuDialogsSectionsSeparatePinnedInfo,
                    InuConfig.DIALOGS_M3_SEPARATE_PINNED.value
                )
            )
        }
        items.add(
            UItem.asCheck(
                TOGGLE_FORUM_SECTIONS,
                LocaleController.getString(R.string.InuForumSectionsCards),
            ).setChecked(InuConfig.FORUM_M3_SECTIONS.value)
        )
        items.add(UItem.asShadow(null))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        if (m3Group.handleClick(item, view) { changed ->
            when (changed?.id) {
                TOGGLE_MATERIAL3_SWITCHES -> invalidateVisibleRows()
                TOGGLE_M3_SECTIONS_STYLE -> rebuildAll()
            }
            if (changed?.id in setOf(TOGGLE_MATERIAL3_SWITCHES, TOGGLE_MATERIAL3_FABS, TOGGLE_M3_SECTIONS_STYLE, TOGGLE_MATERIAL_PROFILE_ACTIONS)) {
                softRebuild()
            }
            listView.adapter.update(true)
        }) return

        when (item.id) {
            ROW_DESIGN_SYSTEM_HEADER -> {
                designExpanded = !designExpanded
                val exp = InuConfig.M3_EXPRESSIVE_CORNERS.value
                designHeader?.setState("Design system", if (exp) "Expressive 3" else "Material Design 3", designExpanded, animate = true)
                listView.adapter.update(true)
            }

            BUTTON_COLOR_PALETTE_STUDIO -> presentFragment(ColorPaletteStudioActivity())

            CHECK_DESIGN_M3, CHECK_DESIGN_EXPRESSIVE -> {
                val wantExpressive = item.id == CHECK_DESIGN_EXPRESSIVE
                if (InuConfig.M3_EXPRESSIVE_CORNERS.value != wantExpressive) {
                    InuConfig.M3_EXPRESSIVE_CORNERS.value = wantExpressive
                    designHeader?.setState("Design system", if (wantExpressive) "Expressive 3" else "Material Design 3", designExpanded, animate = false)
                    DialogsM3SectionsHelper.refresh()
                    rebuildAll()
                    invalidateVisibleRows()
                    softRebuild()
                    listView.adapter.update(true)
                }
            }

            TOGGLE_DIALOGS_SECTIONS -> {
                (view as? TextCheckCell)?.isChecked = InuConfig.DIALOGS_M3_SECTIONS.toggle()
                DialogsM3SectionsHelper.refresh()
                softRebuild()
                listView.adapter.update(true)
            }

            BUTTON_DIALOGS_MARGIN -> RadioItemOptions.show(
                this, view,
                listOf(
                    LocaleController.getString(R.string.InuDialogsSectionsMarginNone),
                    LocaleController.getString(R.string.InuDialogsSectionsMarginMedium),
                    LocaleController.getString(R.string.InuDialogsSectionsMarginLarge),
                ),
                InuConfig.DIALOGS_M3_MARGIN.value,
            ) { which ->
                InuConfig.DIALOGS_M3_MARGIN.value = which
                DialogsM3SectionsHelper.refresh()
                softRebuild()
                listView.adapter.update(true)
            }

            TOGGLE_DIALOGS_SEPARATE_PINNED -> {
                view.updateSettingsCheck(InuConfig.DIALOGS_M3_SEPARATE_PINNED.toggle())
                DialogsM3SectionsHelper.refresh()
            }

            TOGGLE_FORUM_SECTIONS -> (view as? TextCheckCell)?.isChecked = InuConfig.FORUM_M3_SECTIONS.toggle()

            TOGGLE_M3_HEADERS_IN_CARD -> {
                val new = InuConfig.M3_HEADERS_IN_CARD.toggle()
                (view as? TextCheckCell)?.isChecked = new
                invalidateVisibleRows()
                softRebuild()
                listView.adapter.update(true)
            }

            BUTTON_MONET_THEME -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val context = context ?: return
                showDialog(
                    RadioDialogBuilder(context, getResourceProvider())
                        .setTitle(LocaleController.getString(R.string.InuMonetTheme))
                        .setItems(
                            arrayOf(
                                LocaleController.getString(R.string.InuMonetThemeDisabled),
                                LocaleController.getString(R.string.InuMonetThemeLight),
                                LocaleController.getString(R.string.InuMonetThemeDark),
                                LocaleController.getString(R.string.InuMonetThemeAmoled),
                                LocaleController.getString(R.string.InuMonetThemeAuto),
                                LocaleController.getString(R.string.InuMonetThemeAutoAmoled),
                            ),
                            MonetHelper.getThemeMode().ordinal,
                        ) { _, which ->
                            MonetHelper.setThemeMode(MonetHelper.ThemeMode.entries[which])
                            listView.adapter.update(true)
                        }.create()
                )
            }

            BUTTON_MONET_STYLE -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                RadioItemOptions.show(
                    this, view,
                    listOf(
                        LocaleController.getString(R.string.InuMonetStyleClassic),
                        LocaleController.getString(R.string.InuMonetStyleMaterial3),
                        LocaleController.getString(R.string.InuMonetStyleExpressive),
                    ),
                    InuConfig.MONET_STYLE.value,
                ) { which ->
                    InuConfig.MONET_STYLE.value = which
                    MonetHelper.onStyleChanged()
                    listView.adapter.update(true)
                }
            }

            ROW_MONET_PRESETS_HEADER -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                presetsExpanded = !presetsExpanded
                presetsHeader?.setState(
                    LocaleController.getString(R.string.TelegatorMonetPresetColors),
                    MonetHelper.presetColorLabel(InuConfig.MONET_PRESET_COLOR.value),
                    presetsExpanded,
                    animate = true,
                )
                listView.adapter.update(true)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun buildPresetsStrip(): HorizontalScrollView {
        val ctx = context ?: parentActivity!!
        val selected = InuConfig.MONET_PRESET_COLOR.value
        val scroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            setPadding(dp(16f), dp(10f), dp(16f), dp(12f))
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (preset in MonetHelper.PRESET_COLORS) {
            val isSelected = preset.id == selected
            val cell = FrameLayout(ctx).apply {
                contentDescription = preset.name
                val ring = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    val fill = if (preset.id == 0) {
                        Theme.getColor(Theme.key_windowBackgroundWhiteBlueButton, resourceProvider)
                    } else preset.color
                    setColor(fill)
                    if (isSelected) {
                        setStroke(dp(3f), Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider))
                    } else {
                        setStroke(dp(1f), Color.argb(40, 255, 255, 255))
                    }
                }
                background = ring
                if (isSelected) {
                    val check = ImageView(ctx).apply {
                        setImageResource(R.drawable.ic_ab_done)
                        setColorFilter(Color.WHITE)
                    }
                    addView(check, LayoutHelper.createFrame(20, 20, Gravity.CENTER))
                } else if (preset.id == 0) {
                    val icon = ImageView(ctx).apply {
                        setImageResource(R.drawable.msg_palette)
                        setColorFilter(Color.WHITE)
                    }
                    addView(icon, LayoutHelper.createFrame(20, 20, Gravity.CENTER))
                }
                setOnClickListener {
                    if (InuConfig.MONET_PRESET_COLOR.value == preset.id) return@setOnClickListener
                    InuConfig.MONET_PRESET_COLOR.value = preset.id
                    MonetHelper.onPresetColorChanged()
                    presetsHeader?.setState(
                        LocaleController.getString(R.string.TelegatorMonetPresetColors),
                        preset.name,
                        presetsExpanded,
                        animate = false,
                    )
                    listView.adapter.update(true)
                }
            }
            val lp = LinearLayout.LayoutParams(dp(42f), dp(42f)).apply {
                marginEnd = dp(10f)
            }
            row.addView(cell, lp)
        }
        scroll.addView(row)
        presetsStrip = scroll
        return scroll
    }

    companion object {
        private val ROW_DESIGN_SYSTEM_HEADER = InuUtils.generateId()
        private val CHECK_DESIGN_M3 = InuUtils.generateId()
        private val CHECK_DESIGN_EXPRESSIVE = InuUtils.generateId()
        private val BUTTON_MONET_THEME = InuUtils.generateId()
        private val BUTTON_MONET_STYLE = InuUtils.generateId()
        private val BUTTON_COLOR_PALETTE_STUDIO = InuUtils.generateId()
        private val ROW_MONET_PRESETS_HEADER = InuUtils.generateId()
        private val ROW_MONET_PRESETS_STRIP = InuUtils.generateId()
        private val SECTION_MATERIAL3 = InuUtils.generateId()
        private val TOGGLE_MATERIAL3_SWITCHES = InuUtils.generateId()
        private val TOGGLE_MATERIAL3_SLIDERS = InuUtils.generateId()
        private val TOGGLE_MATERIAL3_FABS = InuUtils.generateId()
        private val TOGGLE_M3_SECTIONS_STYLE = InuUtils.generateId()
        private val TOGGLE_M3_HEADERS_IN_CARD = InuUtils.generateId()
        private val TOGGLE_FORUM_SECTIONS = InuUtils.generateId()
        private val TOGGLE_DIALOGS_SECTIONS = InuUtils.generateId()
        private val BUTTON_DIALOGS_MARGIN = InuUtils.generateId()
        private val TOGGLE_DIALOGS_SEPARATE_PINNED = InuUtils.generateId()
        private val TOGGLE_MATERIAL3_AVATARS = InuUtils.generateId()
        private val TOGGLE_MATERIAL_PROFILE_ACTIONS = InuUtils.generateId()
        private val TOGGLE_M3_NAVIGATION_ANIMATION = InuUtils.generateId()
        private val TOGGLE_MD3_PLAYER = InuUtils.generateId()
        private val TOGGLE_MATERIAL3_ONLINE_DOTS = InuUtils.generateId()

        @RequiresApi(Build.VERSION_CODES.S)
        private fun monetThemeModeLabel(mode: MonetHelper.ThemeMode): String = when (mode) {
            MonetHelper.ThemeMode.LIGHT -> LocaleController.getString(R.string.InuMonetThemeLight)
            MonetHelper.ThemeMode.DARK -> LocaleController.getString(R.string.InuMonetThemeDark)
            MonetHelper.ThemeMode.AMOLED -> LocaleController.getString(R.string.InuMonetThemeAmoled)
            MonetHelper.ThemeMode.AUTO -> LocaleController.getString(R.string.InuMonetThemeAuto)
            MonetHelper.ThemeMode.AUTO_AMOLED -> LocaleController.getString(R.string.InuMonetThemeAutoAmoled)
            else -> LocaleController.getString(R.string.InuMonetThemeDisabled)
        }

        private fun monetStyleLabel(style: Int): String = LocaleController.getString(
            when (style) {
                MonetStyle.MATERIAL3 -> R.string.InuMonetStyleMaterial3
                MonetStyle.EXPRESSIVE -> R.string.InuMonetStyleExpressive
                else -> R.string.InuMonetStyleClassic
            }
        )

        @JvmField
        val PAGE = SearchRegistry.Page(
            slug = "material3",
            titleRes = R.string.InuMaterial3,
            iconRes = R.drawable.entiny_grid,
            factory = ::Material3SettingsActivity,
            parentTitleRes = R.string.InuRootInterface,
            entries = listOf(
                SearchRegistry.Entry("dialogs-m3-margin", R.string.InuDialogsSectionsMargin, BUTTON_DIALOGS_MARGIN,
                    visible = { InuConfig.DIALOGS_M3_SECTIONS.value },
                ),
                SearchRegistry.Entry("dialogs-m3-separate-pinned", R.string.InuDialogsSectionsSeparatePinned, TOGGLE_DIALOGS_SEPARATE_PINNED,
                    visible = { InuConfig.DIALOGS_M3_SECTIONS.value },
                ),
                SearchRegistry.Entry("m3-design-system", R.string.InuMaterial3, ROW_DESIGN_SYSTEM_HEADER),
                SearchRegistry.Entry("m3-design-classic", R.string.InuMaterial3, CHECK_DESIGN_M3),
                SearchRegistry.Entry("m3-design-expressive", R.string.InuMaterial3, CHECK_DESIGN_EXPRESSIVE),
                SearchRegistry.Entry("md3-player", R.string.InuMaterial3Player, TOGGLE_MD3_PLAYER),
                SearchRegistry.Entry("material3-online-dots", R.string.TelegatorMaterial3OnlineDots, TOGGLE_MATERIAL3_ONLINE_DOTS),
                // entiny: slugs kept verbatim from AppearanceSettingsActivity so old deeplinks keep resolving
                SearchRegistry.Entry("monet-theme", R.string.InuMonetTheme, BUTTON_MONET_THEME),
                SearchRegistry.Entry("monet-preset-colors", R.string.TelegatorMonetPresetColors, ROW_MONET_PRESETS_HEADER),
                SearchRegistry.Entry("monet-style", R.string.InuMonetStyle, BUTTON_MONET_STYLE),
                SearchRegistry.Entry("material3-switches", R.string.InuMaterial3Switches, TOGGLE_MATERIAL3_SWITCHES),
                SearchRegistry.Entry("material3-sliders", R.string.InuMaterial3Sliders, TOGGLE_MATERIAL3_SLIDERS),
                SearchRegistry.Entry("material3-fabs", R.string.InuMaterial3Fabs, TOGGLE_MATERIAL3_FABS),
                SearchRegistry.Entry("material3-sections", R.string.InuMaterial3Sections, TOGGLE_M3_SECTIONS_STYLE),
                SearchRegistry.Entry("material3-headers-in-card", R.string.InuMaterial3HeadersInCard, TOGGLE_M3_HEADERS_IN_CARD),
                SearchRegistry.Entry("forum-m3-sections", R.string.InuForumSectionsCards, TOGGLE_FORUM_SECTIONS),
                SearchRegistry.Entry("dialogs-m3-sections", R.string.InuDialogsSectionsCards, TOGGLE_DIALOGS_SECTIONS),
                SearchRegistry.Entry("material3-avatars", R.string.InuMaterial3Avatars, TOGGLE_MATERIAL3_AVATARS),
                SearchRegistry.Entry("material-profile-actions", R.string.InuMaterialProfileActions, TOGGLE_MATERIAL_PROFILE_ACTIONS),
                SearchRegistry.Entry("material3-navigation-animation", R.string.InuMaterial3NavigationAnimation, TOGGLE_M3_NAVIGATION_ANIMATION),
            ),
        )
    }
}
