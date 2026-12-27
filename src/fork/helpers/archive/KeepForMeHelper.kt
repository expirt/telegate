package desu.inugram.helpers.archive

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import desu.inugram.helpers.useCursor
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.DialogObject
import org.telegram.messenger.FileLog
import org.telegram.messenger.MessagesController
import org.telegram.messenger.MessagesStorage
import org.telegram.messenger.R
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.Cells.CheckBoxCell
import org.telegram.ui.Components.BulletinFactory
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Supports deleting messages or entire private conversations for the other user
 * while force-archiving and keeping them locally on this device (even when
 * Save Deleted Messages is turned off).
 */
object KeepForMeHelper {
    private const val PREFS_NAME = "keep_for_me"
    private const val KEY_MESSAGES = "msgs"
    private const val DIALOG_GRACE_MS = 120_000L

    private val forcedMessages: MutableSet<String> by lazy {
        val set = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
        prefs()?.getStringSet(KEY_MESSAGES, null)?.let { set.addAll(it) }
        set
    }
    private val forcedDialogs = ConcurrentHashMap<String, Long>()
    private val pendingDialogKeep = ConcurrentHashMap<String, Boolean>()

    private fun prefs(): SharedPreferences? {
        val ctx: Context = ApplicationLoader.applicationContext ?: return null
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun msgKey(account: Int, dialogId: Long, msgId: Int) = "${account}_${dialogId}_$msgId"
    private fun dlgKey(account: Int, dialogId: Long) = "${account}_$dialogId"

    private fun persistForced() {
        runCatching {
            prefs()?.edit()?.putStringSet(KEY_MESSAGES, HashSet(forcedMessages))?.apply()
        }
    }

    @JvmStatic
    fun setPendingDialog(account: Int, dialogId: Long, keep: Boolean) {
        if (dialogId == 0L) return
        val k = dlgKey(account, dialogId)
        if (keep) pendingDialogKeep[k] = true else pendingDialogKeep.remove(k)
    }

    @JvmStatic
    fun consumePendingDialog(account: Int, dialogId: Long): Boolean {
        if (dialogId == 0L) return false
        return pendingDialogKeep.remove(dlgKey(account, dialogId)) == true
    }

    @JvmStatic
    fun isForced(account: Int, dialogId: Long, msgId: Int): Boolean {
        if (msgId == 0 || dialogId == 0L) return false
        if (forcedMessages.contains(msgKey(account, dialogId, msgId))) return true
        val expiry = forcedDialogs[dlgKey(account, dialogId)]
        if (expiry != null) {
            if (System.currentTimeMillis() < expiry) return true
            forcedDialogs.remove(dlgKey(account, dialogId))
        }
        return false
    }

    @JvmStatic
    fun anyForced(account: Int, dialogId: Long, ids: List<Int>): Boolean {
        val expiry = forcedDialogs[dlgKey(account, dialogId)]
        if (expiry != null && System.currentTimeMillis() < expiry) return true
        for (id in ids) {
            if (forcedMessages.contains(msgKey(account, dialogId, id))) return true
        }
        return false
    }

    @JvmStatic
    fun markForced(account: Int, dialogId: Long, ids: Collection<Int>) {
        if (ids.isEmpty() || dialogId == 0L) return
        val now = System.currentTimeMillis() / 1000L
        for (id in ids) {
            if (id == 0) continue
            forcedMessages.add(msgKey(account, dialogId, id))
            ArchiveCache.rememberKept(account, dialogId, id, now)
        }
        persistForced()
    }

    @JvmStatic
    fun forget(account: Int, dialogId: Long, msgId: Int) {
        if (forcedMessages.remove(msgKey(account, dialogId, msgId))) {
            persistForced()
        }
    }

    @JvmStatic
    fun exportJson(): org.json.JSONArray {
        val arr = org.json.JSONArray()
        for (k in forcedMessages) arr.put(k)
        return arr
    }

    @JvmStatic
    fun importJson(arr: org.json.JSONArray?) {
        if (arr == null || arr.length() == 0) return
        var changed = false
        for (i in 0 until arr.length()) {
            val k = arr.optString(i, "")
            if (k.isNotEmpty() && forcedMessages.add(k)) changed = true
        }
        if (changed) persistForced()
    }

    @JvmStatic
    fun bindToggle(deleteForAllCell: CheckBoxCell, keepCell: CheckBoxCell, initialForAll: Boolean) {
        keepCell.visibility = if (initialForAll) View.VISIBLE else View.GONE
        if (!initialForAll) keepCell.setChecked(false, false)
        deleteForAllCell.postInvalidate()
    }

    @JvmStatic
    fun updateKeepVisibility(keepCell: CheckBoxCell?, forAll: Boolean, keepState: BooleanArray) {
        if (keepCell == null) return
        if (forAll) {
            keepCell.visibility = View.VISIBLE
        } else {
            keepState[0] = false
            keepCell.setChecked(false, false)
            keepCell.visibility = View.GONE
        }
    }

    /**
     * Deletes selected messages for the other user (revoke = true) while force-archiving
     * and keeping them visible locally in chat marked as deleted.
     */
    @JvmStatic
    fun deleteMessagesKeepForMe(
        account: Int,
        ids: ArrayList<Int>,
        randoms: ArrayList<Long>?,
        encryptedChat: TLRPC.EncryptedChat?,
        dialogId: Long,
        topicId: Int,
        mode: Int,
    ) {
        if (ids.isEmpty()) return
        markForced(account, dialogId, ids)
        // Use deleteMessages (userInitiated = false) so DeletedMessagesHelper archives & keeps rows locally
        MessagesController.getInstance(account).deleteMessages(ids, randoms, encryptedChat, dialogId, topicId, true, mode)
    }

    /**
     * Archives every locally cached message of a dialog into archive.db, keeps them visible
     * locally, and sends TL_messages_deleteHistory(revoke = true) to wipe the other user's copy.
     */
    @JvmStatic
    fun deleteDialogKeepForMe(fragment: BaseFragment, account: Int, dialogId: Long, clear: Boolean) {
        if (dialogId == 0L) return
        val storage = MessagesStorage.getInstance(account) ?: return
        val mc = MessagesController.getInstance(account)
        forcedDialogs[dlgKey(account, dialogId)] = System.currentTimeMillis() + DIALOG_GRACE_MS

        storage.storageQueue.postRunnable {
            val archived = ArrayList<Pair<Int, TLRPC.Message>>()
            val db = storage.database
            if (db != null) {
                runCatching {
                    db.queryFinalized("SELECT mid, data, date FROM messages_v2 WHERE uid = ? AND mid > 0 ORDER BY mid ASC", dialogId).useCursor { c ->
                        while (c.next()) {
                            val mid = c.intValue(0)
                            val buf = c.byteBufferValue(1) ?: continue
                            val msg = try {
                                TLRPC.Message.TLdeserialize(buf, buf.readInt32(false), false)?.also {
                                    it.readAttachPath(buf, 0)
                                    it.id = mid
                                    it.dialog_id = dialogId
                                    if (it.date == 0) it.date = c.intValue(2)
                                }
                            } catch (e: Throwable) {
                                null
                            } finally {
                                buf.reuse()
                            } ?: continue
                            archived.add(mid to msg)
                        }
                    }
                }.onFailure { FileLog.e("KeepForMeHelper.readDialog", it) }
            }

            if (archived.isNotEmpty()) {
                val ids = archived.map { it.first }
                markForced(account, dialogId, ids)
                val nowSec = (System.currentTimeMillis() / 1000L).toInt()
                for (batch in archived.chunked(200)) {
                    runCatching {
                        ArchiveDatabase.write(account) { archive ->
                            for ((mid, msg) in batch) {
                                val fromId = msg.from_id?.let { DialogObject.getPeerDialogId(it) } ?: 0L
                                val text = DeletedMessagesHelper.archiveText(msg.message, msg)
                                val storedKey = ArchiveStore.deletedFileKey(archive, dialogId, mid)
                                ArchiveStore.saveDeletedMessage(
                                    archive, dialogId, mid, fromId, text,
                                    if (msg.date > 0) msg.date else nowSec, nowSec, storedKey, msg,
                                )
                            }
                        }
                    }.onFailure { FileLog.e("KeepForMeHelper.archiveBatch", it) }
                }
            }

            AndroidUtilities.runOnUIThread {
                val inputPeer = mc.getInputPeer(dialogId)
                if (inputPeer == null) {
                    BulletinFactory.of(fragment).createErrorBulletin("Cannot resolve chat peer").show()
                    return@runOnUIThread
                }
                sendDeleteHistoryRemote(fragment, account, dialogId, inputPeer, clear, 0)
            }
        }
    }

    private fun sendDeleteHistoryRemote(
        fragment: BaseFragment,
        account: Int,
        dialogId: Long,
        inputPeer: TLRPC.InputPeer,
        clear: Boolean,
        iterations: Int,
    ) {
        if (iterations > 50) {
            finishKeepDialog(fragment, clear)
            return
        }
        val req = TLRPC.TL_messages_deleteHistory().apply {
            just_clear = clear
            revoke = true
            peer = inputPeer
            max_id = 0
        }
        ConnectionsManager.getInstance(account).sendRequest(req) { response, error ->
            AndroidUtilities.runOnUIThread {
                if (error != null) {
                    FileLog.e("KeepForMeHelper.deleteHistory: ${error.code} ${error.text}")
                    if (!fragment.isFinished) {
                        BulletinFactory.of(fragment).createErrorBulletin("Delete failed: ${error.text}").show()
                    }
                    return@runOnUIThread
                }
                // Refresh grace period while echoes arrive
                forcedDialogs[dlgKey(account, dialogId)] = System.currentTimeMillis() + DIALOG_GRACE_MS
                if (response is TLRPC.TL_messages_affectedHistory && response.offset > 0) {
                    sendDeleteHistoryRemote(fragment, account, dialogId, inputPeer, clear, iterations + 1)
                } else {
                    finishKeepDialog(fragment, clear)
                }
            }
        }
    }

    private fun finishKeepDialog(fragment: BaseFragment, clear: Boolean) {
        if (fragment.isFinished) return
        val msg = if (clear) "History cleared for them — kept for you" else "Chat deleted for them — kept for you"
        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.done, msg).show()
    }
}
