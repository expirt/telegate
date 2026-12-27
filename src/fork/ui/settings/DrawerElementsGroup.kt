package desu.inugram.ui.settings

import android.content.Context
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import desu.inugram.InuConfig
import desu.inugram.SearchRegistry
import desu.inugram.helpers.InuUtils
import desu.inugram.helpers.dialogs.DrawerHelper
import desu.inugram.helpers.menu.DrawerMenuConfig
import desu.inugram.helpers.menu.MenuOrderEntry
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.LayoutHelper
import org.telegram.ui.Components.UItem

internal object DrawerElementsGroup {
    private val items: List<DrawerMenuConfig.Item> =
        DrawerMenuConfig.Item.entries.filterNot { it.isDivider }

    private val itemIds: Map<DrawerMenuConfig.Item, Int> =
        items.associateWith { InuUtils.generateId() }

    private val idToItem: Map<Int, DrawerMenuConfig.Item> =
        itemIds.entries.associate { (k, v) -> v to k }

    private val reorderId: Int = InuUtils.generateId()

    val childEntries: List<SearchRegistry.Entry> = buildList {
        for (item in items) {
            add(
                SearchRegistry.Entry(
                    slug = "side-menu-item-${item.key.replace('_', '-')}",
                    titleRes = item.labelRes,
                    itemId = itemIds.getValue(item),
                )
            )
        }
        add(
            SearchRegistry.Entry(
                slug = "side-menu-reorder",
                titleRes = R.string.InuDrawerMenuOrder,
                itemId = reorderId,
            )
        )
    }

    fun containsId(id: Int): Boolean = id == reorderId || idToItem.containsKey(id)

    fun summary(): CharSequence {
        val current = InuConfig.DRAWER_MENU_ITEMS.value
        val enabled = current.count { !it.item.isDivider && it.enabled }
        return "$enabled/${items.size}"
    }

    fun fillChildren(page: SchemaPageActivity, out: ArrayList<UItem>) {
        val current = InuConfig.DRAWER_MENU_ITEMS.value.associateBy { it.item }
        for (item in items) {
            val id = itemIds.getValue(item)
            val checked = current[item]?.enabled ?: false
            val title = SettingsBadge.title(
                LocaleController.getString(item.labelRes),
                slug = "side-menu-item-${item.key.replace('_', '-')}",
            )
            out.add(WrapCheckCell.Factory.of(id, title, checked, true))
        }
        out.add(
            UItem.asButton(
                reorderId,
                R.drawable.entiny_side_menu,
                LocaleController.getString(R.string.TelegatorMenuElementsReorder),
            )
        )
    }

    fun onChildClick(page: SchemaPageActivity, uItem: UItem, view: View): Boolean {
        if (uItem.id == reorderId) {
            page.presentFragment(DrawerMenuOrderActivity())
            return true
        }
        val target = idToItem[uItem.id] ?: return false
        val current = InuConfig.DRAWER_MENU_ITEMS.value.toMutableList()
        val idx = current.indexOfFirst { it.item == target }
        val newChecked = if (idx >= 0) {
            val next = !current[idx].enabled
            current[idx] = current[idx].copy(enabled = next)
            next
        } else {
            current.add(MenuOrderEntry(target, enabled = true))
            true
        }
        InuConfig.DRAWER_MENU_ITEMS.value = current
        (view as? WrapCheckCell)?.setChecked(newChecked, true)
        DrawerHelper.reloadItems()
        page.refresh()
        return true
    }

    fun buildHeader(
        context: Context,
        resourceProvider: Theme.ResourcesProvider?,
        title: CharSequence,
        value: CharSequence?,
        expanded: Boolean,
    ): MenuElementsHeaderCell = MenuElementsHeaderCell(context, resourceProvider).apply {
        setState(title, value, expanded, animate = false)
    }
}

internal class MenuElementsHeaderCell(
    context: Context,
    private val resourceProvider: Theme.ResourcesProvider?,
) : LinearLayout(context) {
    private val iconView = ImageView(context)
    private val titleView = TextView(context)
    private val valueView = TextView(context)
    private val arrowView = ImageView(context)
    private var lastExpanded = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(50f)
        setPadding(dp(20f), dp(8f), dp(18f), dp(8f))
        layoutParams = RecyclerView.LayoutParams(
            RecyclerView.LayoutParams.MATCH_PARENT,
            RecyclerView.LayoutParams.WRAP_CONTENT,
        )

        iconView.scaleType = ImageView.ScaleType.CENTER_INSIDE
        iconView.setImageResource(R.drawable.entiny_side_menu)
        addView(iconView, LayoutHelper.createLinear(24, 24, Gravity.CENTER_VERTICAL, 0, 0, 20, 0))

        titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16f)
        titleView.maxLines = 1
        titleView.ellipsize = android.text.TextUtils.TruncateAt.END
        addView(titleView, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL))

        valueView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
        valueView.maxLines = 1
        addView(valueView, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL, 8, 0, 6, 0))

        arrowView.scaleType = ImageView.ScaleType.CENTER_INSIDE
        arrowView.setImageResource(R.drawable.arrow_more)
        addView(arrowView, LayoutHelper.createLinear(20, 20, Gravity.CENTER_VERTICAL))

        updateColors()
    }

    fun updateColors() {
        val iconColor = Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon, resourceProvider)
        iconView.colorFilter = PorterDuffColorFilter(iconColor, PorterDuff.Mode.SRC_IN)
        arrowView.colorFilter = PorterDuffColorFilter(iconColor, PorterDuff.Mode.SRC_IN)
        titleView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider))
        valueView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteValueText, resourceProvider))
    }

    fun setState(title: CharSequence, value: CharSequence?, expanded: Boolean, animate: Boolean) {
        updateColors()
        titleView.text = title
        valueView.text = value ?: ""
        valueView.visibility = if (value.isNullOrEmpty()) GONE else VISIBLE
        val targetRot = if (expanded) 180f else 0f
        if (animate && lastExpanded != expanded) {
            arrowView.animate().cancel()
            arrowView.animate().rotation(targetRot).setDuration(180L).start()
        } else if (!animate) {
            arrowView.animate().cancel()
            arrowView.rotation = targetRot
        }
        lastExpanded = expanded
    }
}
