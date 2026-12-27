package desu.inugram.helpers.telegator

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.util.SparseArray
import androidx.core.content.FileProvider
import desu.inugram.helpers.media.MediaShareHelper
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.R
import org.telegram.ui.ChatActivity
import org.telegram.ui.Components.BulletinFactory
import java.io.File

/**
 * Shares one or multiple selected messages from ChatActivity via Android's share sheet,
 * reusing entinyGram's MediaShareHelper for single items and ACTION_SEND_MULTIPLE for batches.
 */
object ShareSelectedHelper {
    @JvmStatic
    fun shareSelected(
        activity: ChatActivity,
        selectedIds: Array<SparseArray<MessageObject>>,
        messagesDict: Array<SparseArray<MessageObject>>,
    ) {
        val parent = activity.parentActivity ?: return
        val account = activity.currentAccount
        val list = ArrayList<MessageObject>()
        for (a in 1 downTo 0) {
            val map = selectedIds.getOrNull(a) ?: continue
            for (i in 0 until map.size()) {
                val id = map.keyAt(i)
                val msg = map.valueAt(i) ?: messagesDict.getOrNull(a)?.get(id) ?: continue
                list.add(msg)
            }
        }
        if (list.isEmpty()) return
        if (list.size == 1) {
            MediaShareHelper.shareMessage(parent, account, list[0])
            return
        }
        val uris = ArrayList<Uri>()
        val texts = ArrayList<String>()
        val authority = ApplicationLoader.getApplicationId() + ".provider"
        val loader = FileLoader.getInstance(account)
        for (msg in list) {
            var attached = false
            val owner = msg.messageOwner
            if (owner != null) {
                val path = owner.attachPath
                val file = if (!path.isNullOrEmpty() && File(path).exists()) File(path)
                else loader.getPathToMessage(owner)
                if (file != null && file.exists()) {
                    runCatching {
                        uris.add(FileProvider.getUriForFile(parent, authority, file))
                        attached = true
                    }.onFailure { FileLog.e(it) }
                }
            }
            val caption = (msg.caption ?: msg.messageText)?.toString()?.trim()
            if (!caption.isNullOrEmpty() && (!attached || texts.size < 20)) {
                texts.add(caption)
            }
        }
        try {
            val intent = if (uris.isNotEmpty()) {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "*/*"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    if (texts.isNotEmpty()) putExtra(Intent.EXTRA_TEXT, texts.joinToString("\n\n"))
                    val clip = ClipData.newUri(parent.contentResolver, "Shared media", uris[0])
                    for (i in 1 until uris.size) clip.addItem(ClipData.Item(uris[i]))
                    clipData = clip
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            } else {
                if (texts.isEmpty()) {
                    BulletinFactory.of(activity).createSimpleBulletin(R.raw.info, "No downloadable media or text selected").show()
                    return
                }
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, texts.joinToString("\n\n"))
                }
            }
            parent.startActivity(Intent.createChooser(intent, LocaleController.getString(R.string.ShareFile)))
        } catch (e: Exception) {
            FileLog.e(e)
            BulletinFactory.of(activity).createErrorBulletin(LocaleController.getString(R.string.ErrorOccurred)).show()
        }
    }
}
