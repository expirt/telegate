package desu.inugram.ui.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import desu.inugram.SearchRegistry
import desu.inugram.helpers.InuUtils
import desu.inugram.helpers.SafeModeHelper
import desu.inugram.helpers.telegator.SmartSettingsSearch
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import org.telegram.ui.LaunchActivity
import org.telegram.ui.ProfileActivity
import java.util.Locale

class InuSettingsActivity : SettingsPageActivity() {
    override fun getTitle(): CharSequence = LocaleController.getString(R.string.InuSettings)

    private var searchAdapter: ProfileActivity.SearchAdapter? = null
    private var isSearchOpen = false
    private var safeModeBanner: WarningBanner? = null
    private var aiBarOpen = false
    private var aiQuery = ""
    private var aiBusy = false
    private var aiMatches: List<SmartSettingsSearch.Match> = emptyList()
    private var aiBarView: LinearLayout? = null
    private var aiInput: EditText? = null

    override fun createView(context: Context): View {
        safeModeBanner = null
        return super.createView(context).also {
            listView.overScrollMode = View.OVER_SCROLL_NEVER
            listView.isVerticalScrollBarEnabled = false

            val sAdapter = object : ProfileActivity.SearchAdapter(this, context) {
                override fun notifyDataSetChanged() {
                    if (isSearchOpen) {
                        listView.adapter.update(true)
                    }
                }
            }
            searchAdapter = sAdapter
            val menu = simpleActionBar.createMenu()
            val searchItem = menu.addItem(0, R.drawable.outline_header_search)
                .setIsSearchField(true)
            searchItem.setSearchFieldHint(LocaleController.getString(R.string.Search))
            searchItem.setActionBarMenuItemSearchListener(object : ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                override fun onSearchExpand() {
                    isSearchOpen = true
                    sAdapter.search("")
                    listView.adapter.update(false)
                }

                override fun onSearchCollapse() {
                    isSearchOpen = false
                    sAdapter.search(null)
                    listView.adapter.update(false)
                }

                override fun onTextChanged(searchField: EditText) {
                    // entiny: lowercase query to match SearchAdapter lowercased entry titles
                    sAdapter.search(searchField.text.toString().lowercase(Locale.getDefault()))
                }
            })
        }
    }

    private fun createHeaderView(): View {
        val context = context ?: return View(ApplicationLoader.applicationContext)
        return InuSettingsHeader(context) { toggleAiSearchBar() }
    }

    private fun toggleAiSearchBar() {
        aiBarOpen = !aiBarOpen
        if (!aiBarOpen) {
            aiQuery = ""
            aiMatches = emptyList()
            aiBusy = false
        } else {
            aiMatches = SmartSettingsSearch.searchLocal(aiQuery)
        }
        listView?.adapter?.update(true)
        if (aiBarOpen) {
            listView?.postDelayed({
                aiInput?.requestFocus()
                AndroidUtilities.showKeyboard(aiInput)
            }, 120L)
        }
    }

    private fun getOrCreateAiBar(): LinearLayout {
        aiBarView?.let { return it }
        val ctx = context ?: ApplicationLoader.applicationContext
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(AndroidUtilities.dp(16f), AndroidUtilities.dp(6f), AndroidUtilities.dp(12f), AndroidUtilities.dp(6f))
            background = Theme.createRoundRectDrawable(
                AndroidUtilities.dp(14f),
                Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider),
            )
        }
        val input = EditText(ctx).apply {
            hint = "Ask about a setting… (e.g. seen by top)"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider))
            setHintTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteHintText, resourceProvider))
            background = null
            isSingleLine = true
            setText(aiQuery)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    aiQuery = s?.toString().orEmpty()
                    aiMatches = SmartSettingsSearch.searchLocal(aiQuery)
                    listView?.adapter?.update(true)
                }
            })
        }
        aiInput = input
        bar.addView(input, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL))

        val askBtn = TextView(ctx).apply {
            text = "Ask AI"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            setTypeface(AndroidUtilities.bold())
            setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueButton, resourceProvider))
            setPadding(AndroidUtilities.dp(10f), AndroidUtilities.dp(6f), AndroidUtilities.dp(10f), AndroidUtilities.dp(6f))
            setOnClickListener { runAiSearch() }
        }
        bar.addView(askBtn, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL))

        val closeBtn = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_close_white)
            setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon, resourceProvider))
            setPadding(AndroidUtilities.dp(6f), AndroidUtilities.dp(6f), AndroidUtilities.dp(6f), AndroidUtilities.dp(6f))
            setOnClickListener { toggleAiSearchBar() }
        }
        bar.addView(closeBtn, LayoutHelper.createLinear(32, 32, Gravity.CENTER_VERTICAL))

        aiBarView = bar
        return bar
    }

    private fun runAiSearch() {
        val q = aiQuery.trim()
        if (q.isEmpty() || aiBusy) return
        if (!SmartSettingsSearch.hasAiProvider()) {
            BulletinFactory.of(this).createSimpleBulletin(
                R.raw.info, "No AI provider set — showing instant dictionary matches"
            ).show()
            return
        }
        aiBusy = true
        listView?.adapter?.update(true)
        SmartSettingsSearch.askAi(q) { matches, error ->
            if (isFinished) return@askAi
            aiBusy = false
            if (error != null || matches == null) {
                BulletinFactory.of(this).createErrorBulletin(error ?: "AI search failed").show()
            } else {
                aiMatches = matches
            }
            listView?.adapter?.update(true)
        }
    }

    private fun openSlug(slug: String) {
        val act = parentActivity as? LaunchActivity
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("tg://entinySettings/$slug"))
        if (act != null && SearchRegistry.tryHandleDeepLink(act, intent)) {
            return
        }
        BulletinFactory.of(this).createSimpleBulletin(R.raw.info, "tg://entinySettings/$slug").show()
    }

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        if (isSearchOpen) {
            searchAdapter?.fillItems(items)
            return
        }

        SafeModeHelper.getNotice()?.let { notice ->
            val banner = safeModeBanner ?: SafeModeHelper.createBanner(this).also { safeModeBanner = it }
            banner.setText(notice)
            items.add(UItem.asCustomShadow(SAFE_MODE_BANNER, banner))
        }
        items.add(UItem.asCustomShadow(createHeaderView()))
        if (aiBarOpen) {
            items.add(UItem.asCustom(AI_SEARCH_BAR, getOrCreateAiBar()))
            if (aiBusy) {
                items.add(UItem.asShadow("Asking AI…"))
            } else if (aiMatches.isEmpty()) {
                items.add(UItem.asShadow("No instant matches — tap Ask AI to search with your AI provider."))
            } else {
                aiMatches.forEachIndexed { idx, match ->
                    val sub = match.aiReason ?: match.entry.description
                    items.add(
                        mkTwoLineEntry(
                            AI_MATCH_BASE + idx,
                            R.drawable.entiny_sparkles,
                            match.entry.title,
                            sub,
                            chevron = true,
                        )
                    )
                }
            }
        }
        items.add(UItem.asShadow(null))

        val whatsNewTitle = LocaleController.getString(R.string.InuWhatsNew)
        items.add(mkSubPageButton(BUTTON_WHATS_NEW, R.drawable.entiny_sparkles, SettingsBadge.title(whatsNewTitle, isNew = NewFeatureBadges.active)))
        items.add(mkSubPageButton(BUTTON_UI_STUDIO, R.drawable.entiny_style_palette, "Live Preview Studio"))
        items.add(UItem.asShadow(null))

        items.add(mkSubPageButton(CAT_INTERFACE, R.drawable.entiny_appearance, LocaleController.getString(R.string.InuRootInterface)))
        items.add(mkSubPageButton(CAT_CHATS, R.drawable.entiny_message_menu, LocaleController.getString(R.string.InuRootChats)))
        items.add(mkSubPageButton(CAT_MEDIA, R.drawable.entiny_media_hub, LocaleController.getString(R.string.InuMediaAndCalls)))
        items.add(mkSubPageButton(CAT_AI_TRANSLATOR, R.drawable.entiny_ai_translation, LocaleController.getString(R.string.InuAiAndTranslator)))
        items.add(mkSubPageButton(CAT_PRIVACY, R.drawable.entiny_privacy, LocaleController.getString(R.string.InuRootPrivacy)))
        items.add(mkSubPageButton(CAT_RESTRICTED, R.drawable.entiny_permissions, LocaleController.getString(R.string.InuRestrictedFeatures)))
        items.add(mkSubPageButton(CAT_SYSTEM, R.drawable.entiny_app_controls, LocaleController.getString(R.string.InuRootSystem)))
        // #if PLUGINS
        items.add(mkSubPageButton(BUTTON_PLUGINS, R.drawable.entiny_plugins, SettingsBadge.title(LocaleController.getString(R.string.InuPlugins), experimental = true)))
        // #endif
        items.add(mkSubPageButton(CAT_ABOUT, R.drawable.entiny_about, LocaleController.getString(R.string.InuAbout)))
        items.add(UItem.asShadow(null))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        if (item.instanceOf(org.telegram.ui.Cells.SettingsSearchCell.Factory::class.java)) {
            val result = item.`object` as? ProfileActivity.SearchAdapter.SearchResult
            if (result != null) {
                result.open(parentLayout)
                searchAdapter?.addRecent(result)
            }
            return
        }
        if (item.id in AI_MATCH_BASE until AI_MATCH_BASE + 50) {
            val match = aiMatches.getOrNull(item.id - AI_MATCH_BASE) ?: return
            openSlug(match.entry.slug)
            return
        }
        val ctx = context ?: return
        when (item.id) {
            CAT_INTERFACE -> presentFragment(SchemaPageActivity(Schemas.INTERFACE))
            CAT_CHATS -> presentFragment(SchemaPageActivity(Schemas.CHATS))
            CAT_MEDIA -> presentFragment(SchemaPageActivity(Schemas.MEDIA))
            CAT_PRIVACY -> presentFragment(SchemaPageActivity(Schemas.PRIVACY))
            CAT_RESTRICTED -> presentFragment(SchemaPageActivity(Schemas.RESTRICTED))
            CAT_AI_TRANSLATOR -> presentFragment(SchemaPageActivity(Schemas.AI_TRANSLATOR))
            CAT_SYSTEM -> presentFragment(SchemaPageActivity(Schemas.SYSTEM))
            BUTTON_WHATS_NEW -> presentFragment(WhatsNewActivity())
            BUTTON_UI_STUDIO -> presentFragment(UiStudioActivity())
            CAT_ABOUT -> presentFragment(AdditionalSettingsActivity())
            // #if PLUGINS
            BUTTON_PLUGINS -> presentFragment(PluginsActivity())
            // #endif
        }
    }

    companion object {
        private val SAFE_MODE_BANNER = InuUtils.generateId()
        private val CAT_INTERFACE = InuUtils.generateId()
        private val CAT_CHATS = InuUtils.generateId()
        private val CAT_MEDIA = InuUtils.generateId()
        private val CAT_PRIVACY = InuUtils.generateId()
        private val CAT_RESTRICTED = InuUtils.generateId()
        private val CAT_AI_TRANSLATOR = InuUtils.generateId()
        private val CAT_SYSTEM = InuUtils.generateId()
        private val BUTTON_PLUGINS = InuUtils.generateId()
        private val CAT_ABOUT = InuUtils.generateId()
        private val BUTTON_WHATS_NEW = InuUtils.generateId()
        private val BUTTON_UI_STUDIO = InuUtils.generateId()
        private val AI_SEARCH_BAR = InuUtils.generateId()
        private const val AI_MATCH_BASE = 88000

        @JvmField
        val PAGE = SearchRegistry.Page(
            slug = "root",
            titleRes = R.string.InuSettings,
            iconRes = R.drawable.icon_settings_inu,
            factory = ::InuSettingsActivity,
            entries = listOf(
                SearchRegistry.Entry("plugins-open", R.string.InuPlugins, BUTTON_PLUGINS),
                SearchRegistry.Entry("whats-new", R.string.InuWhatsNew, BUTTON_WHATS_NEW),
            ),
        )
    }
}
