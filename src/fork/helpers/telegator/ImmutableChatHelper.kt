package desu.inugram.helpers.telegator

import android.content.Context
import desu.inugram.helpers.InuPrefs
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.ui.ActionBar.ActionBarMenuItem
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.BulletinFactory

/**
 * Per-chat immutable lock toggled from ProfileActivity's 3-dot overflow menu.
 * Locked chats cannot be deleted or cleared from chat header, profile, or chat list.
 */
object ImmutableChatHelper {
    const val MENU_ID = 918273
    private const val PREF_NAME = "telegator_immutable_chats"
    private const val KEY_DIALOG_IDS = "dialog_ids"

    private fun prefs() = InuPrefs.of(PREF_NAME)

    @JvmStatic
    fun getLockedIds(): Set<String> =
        prefs().getStringSet(KEY_DIALOG_IDS, emptySet())?.toSet() ?: emptySet()

    @JvmStatic
    fun isLocked(dialogId: Long): Boolean =
        dialogId != 0L && dialogId.toString() in getLockedIds()

    @JvmStatic
    fun setLocked(dialogId: Long, locked: Boolean) {
        if (dialogId == 0L) return
        val next = getLockedIds().toMutableSet()
        val key = dialogId.toString()
        if (locked) next.add(key) else next.remove(key)
        prefs().edit().putStringSet(KEY_DIALOG_IDS, next).apply()
    }

    @JvmStatic
    fun toggle(dialogId: Long): Boolean {
        val next = !isLocked(dialogId)
        setLocked(dialogId, next)
        return next
    }

    @JvmStatic
    fun checkAndWarn(fragment: BaseFragment?, dialogId: Long): Boolean {
        if (!isLocked(dialogId)) return false
        val activity = fragment?.parentActivity
        if (activity != null) {
            AlertDialog.Builder(activity, fragment.resourceProvider)
                .setTitle("Immutable chat")
                .setMessage("This chat is immutable")
                .setPositiveButton("OK", null)
                .show()
        } else if (fragment != null) {
            BulletinFactory.of(fragment)
                .createSimpleBulletin(R.raw.chats_infotip, "This chat is immutable")
                .show()
        }
        return true
    }

    @JvmStatic
    fun maybeAddProfileMenuItem(otherItem: ActionBarMenuItem?, dialogId: Long) {
        if (otherItem == null || dialogId == 0L) return
        val selfId = UserConfig.getInstance(UserConfig.selectedAccount).clientUserId
        if (dialogId == selfId) return
        val locked = isLocked(dialogId)
        val label = if (locked) "Unlock chat (Immutable)" else "Lock chat (Immutable)"
        val icon = if (locked) R.drawable.msg_openprofile else R.drawable.msg_secret
        otherItem.addSubItem(MENU_ID, icon, label)
    }

    @JvmStatic
    fun handleProfileMenuClick(fragment: BaseFragment?, itemId: Int, dialogId: Long): Boolean {
        if (itemId != MENU_ID) return false
        val locked = toggle(dialogId)
        if (fragment != null) {
            val msg = if (locked) "Chat locked — this chat is immutable" else "Chat unlocked"
            BulletinFactory.of(fragment)
                .createSimpleBulletin(R.raw.chats_infotip, msg)
                .show()
        }
        return true
    }

    @JvmStatic
    fun isLockedContext(context: Context?, dialogId: Long): Boolean {
        if (!isLocked(dialogId)) return false
        if (context != null) {
            AlertDialog.Builder(context)
                .setTitle("Immutable chat")
                .setMessage("This chat is immutable")
                .setPositiveButton("OK", null)
                .show()
        }
        return true
    }
}
