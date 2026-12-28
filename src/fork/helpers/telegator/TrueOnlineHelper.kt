package desu.inugram.helpers.telegator

import android.content.Context
import desu.inugram.helpers.security.GhostHelper
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.MessagesController
import org.telegram.messenger.R
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.tgnet.tl.TL_account
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Components.BulletinFactory

/**
 * Per-user "Share true online" toggle inside Ghost Mode's exclusion menu.
 *
 * When enabled for at least one user:
 *  - Ghost Mode lets `account.updateStatus(offline=false)` pass whenever Telegram is in foreground
 *    (even while browsing other chats or settings), and Telegram sends `offline=true` once you
 *    leave the app.
 *  - Read receipts, typing, story views, and post views remain ghosted as configured.
 *  - Automatically adds the user to Telegram's `Always Share With` Last Seen privacy rule so
 *    combining with `Last Seen: Nobody` keeps your online status visible only to them.
 */
object TrueOnlineHelper {
    private const val PREFS_NAME = "telegator_true_online"
    private const val KEY_USERS = "dialog_ids"

    private fun prefs() = ApplicationLoader.applicationContext
        ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @JvmStatic
    fun getEnabledIds(): Set<String> =
        prefs()?.getStringSet(KEY_USERS, emptySet())?.toSet() ?: emptySet()

    @JvmStatic
    fun isEnabled(dialogId: Long): Boolean =
        dialogId > 0L && dialogId.toString() in getEnabledIds()

    @JvmStatic
    fun hasAny(): Boolean = getEnabledIds().isNotEmpty()

    @JvmStatic
    fun setEnabled(account: Int, dialogId: Long, enabled: Boolean, fragment: BaseFragment? = null) {
        if (dialogId <= 0L) return
        val current = getEnabledIds().toMutableSet()
        val key = dialogId.toString()
        if (enabled) current.add(key) else current.remove(key)
        prefs()?.edit()?.putStringSet(KEY_USERS, current)?.apply()

        GhostHelper.syncPresence(account)

        if (enabled) {
            addToAlwaysShareWith(account, dialogId) { added ->
                AndroidUtilities.runOnUIThread {
                    val msg = if (added) {
                        "True online ON · added to Always Share With"
                    } else {
                        "True online ON (stays online while Telegram is open)"
                    }
                    showToast(fragment, R.raw.contact_check, msg)
                }
            }
        } else {
            val msg = if (hasAny()) {
                "Removed from true online"
            } else {
                "True online OFF · Ghost Mode hides presence again"
            }
            showToast(fragment, R.raw.info, msg)
        }
    }

    private fun showToast(fragment: BaseFragment?, icon: Int, text: String) {
        if (fragment != null && !fragment.isFinished) {
            BulletinFactory.of(fragment).createSimpleBulletin(icon, text).show()
        } else {
            runCatching { BulletinFactory.global().createSimpleBulletin(icon, text).show() }
        }
    }

    private fun addToAlwaysShareWith(account: Int, userId: Long, onDone: (Boolean) -> Unit) {
        val mc = MessagesController.getInstance(account)
        val user = mc.getUser(userId) ?: return onDone(false)
        val inputUser = mc.getInputUser(user) ?: return onDone(false)
        val cm = ConnectionsManager.getInstance(account)
        val getReq = TL_account.getPrivacy().apply {
            key = TLRPC.TL_inputPrivacyKeyStatusTimestamp()
        }
        cm.sendRequest(getReq) { res, err ->
            if (err != null || res !is TL_account.privacyRules) {
                onDone(false)
                return@sendRequest
            }
            val newRules = ArrayList<TLRPC.InputPrivacyRule>()
            var allowRule: TLRPC.TL_inputPrivacyValueAllowUsers? = null
            var alreadyAllowed = false
            for (rule in res.rules) {
                when (rule) {
                    is TLRPC.TL_privacyValueAllowContacts -> newRules.add(TLRPC.TL_inputPrivacyValueAllowContacts())
                    is TLRPC.TL_privacyValueAllowAll -> newRules.add(TLRPC.TL_inputPrivacyValueAllowAll())
                    is TLRPC.TL_privacyValueDisallowContacts -> newRules.add(TLRPC.TL_inputPrivacyValueDisallowContacts())
                    is TLRPC.TL_privacyValueDisallowAll -> newRules.add(TLRPC.TL_inputPrivacyValueDisallowAll())
                    is TLRPC.TL_privacyValueAllowUsers -> {
                        val r = TLRPC.TL_inputPrivacyValueAllowUsers()
                        for (uid in rule.users) {
                            if (uid == userId) alreadyAllowed = true
                            val u = mc.getUser(uid) ?: continue
                            val iu = mc.getInputUser(u) ?: continue
                            r.users.add(iu)
                        }
                        allowRule = r
                        newRules.add(r)
                    }
                    is TLRPC.TL_privacyValueDisallowUsers -> {
                        val r = TLRPC.TL_inputPrivacyValueDisallowUsers()
                        for (uid in rule.users) {
                            if (uid == userId) continue // remove from Never Share With
                            val u = mc.getUser(uid) ?: continue
                            val iu = mc.getInputUser(u) ?: continue
                            r.users.add(iu)
                        }
                        if (r.users.isNotEmpty()) newRules.add(r)
                    }
                }
            }
            if (!alreadyAllowed) {
                if (allowRule == null) {
                    allowRule = TLRPC.TL_inputPrivacyValueAllowUsers()
                    newRules.add(0, allowRule)
                }
                allowRule.users.add(inputUser)
            }
            val setReq = TL_account.setPrivacy().apply {
                key = TLRPC.TL_inputPrivacyKeyStatusTimestamp()
                rules = newRules
            }
            cm.sendRequest(setReq) { _, setErr -> onDone(setErr == null) }
        }
    }
}
