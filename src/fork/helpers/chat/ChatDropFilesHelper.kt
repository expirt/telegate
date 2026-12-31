package desu.inugram.helpers.chat

import android.content.ClipData
import android.net.Uri
import android.os.Build
import android.view.DragEvent
import android.view.View
import org.telegram.messenger.FileLog
import org.telegram.messenger.SendMessagesHelper
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ChatActivity
import java.io.File
import java.util.WeakHashMap

/**
 * Allows dragging and dropping files/media directly onto an open ChatActivity
 * instead of redirecting to the global chat-list chooser.
 */
object ChatDropFilesHelper {
    private val attached = WeakHashMap<View, Boolean>()

    @JvmStatic
    fun onFragmentResume(fragment: BaseFragment) {
        if (fragment !is ChatActivity) return
        val root = fragment.fragmentView ?: return
        if (attached.containsKey(root)) return
        root.setOnDragListener { _, event ->
            handleDrag(fragment, event)
        }
        attached[root] = true
    }

    @JvmStatic
    fun onFragmentPause(fragment: BaseFragment) {
        if (fragment !is ChatActivity) return
        val root = fragment.fragmentView ?: return
        if (attached.remove(root) != null) {
            root.setOnDragListener(null)
        }
    }

    private fun handleDrag(chat: ChatActivity, event: DragEvent): Boolean {
        return when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> {
                val desc = event.clipDescription ?: return false
                desc.mimeTypeCount > 0
            }
            DragEvent.ACTION_DRAG_ENTERED,
            DragEvent.ACTION_DRAG_LOCATION,
            DragEvent.ACTION_DRAG_EXITED,
            DragEvent.ACTION_DRAG_ENDED -> true
            DragEvent.ACTION_DROP -> {
                val clip = event.clipData ?: return false
                val activity = chat.parentActivity ?: return false
                val uris = extractUris(clip)
                if (uris.isEmpty()) return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    runCatching { activity.requestDragAndDropPermissions(event) }
                }
                sendDroppedUris(chat, uris)
                true
            }
            else -> false
        }
    }

    private fun extractUris(clip: ClipData): List<Uri> {
        val out = ArrayList<Uri>(clip.itemCount)
        for (i in 0 until clip.itemCount) {
            val uri = clip.getItemAt(i)?.uri ?: continue
            out.add(uri)
        }
        return out
    }

    private fun sendDroppedUris(chat: ChatActivity, uris: List<Uri>) {
        val activity = chat.parentActivity ?: return
        val account = chat.currentAccount
        val dialogId = chat.dialogId
        val paths = ArrayList<String>(uris.size)
        for ((idx, uri) in uris.withIndex()) {
            val copied = copyUriToCache(activity, uri, idx)
            if (copied != null) paths.add(copied.absolutePath)
        }
        if (paths.isEmpty()) return
        try {
            val instance = org.telegram.messenger.AccountInstance.getInstance(account)
            SendMessagesHelper.prepareSendingDocuments(
                instance,
                paths,
                ArrayList(paths),
                null,
                null,
                null,
                null,
                dialogId,
                null,
                null,
                null,
                null,
                null,
                true,
                0,
                0,
                null,
                null,
                0,
                false,
                0,
                0,
                null,
                null,
                null,
                null,
                false,
            )
        } catch (t: Throwable) {
            FileLog.e("ChatDropFilesHelper: sendDroppedUris failed", t)
        }
    }

    private fun copyUriToCache(context: android.content.Context, uri: Uri, index: Int): File? {
        return try {
            val name = queryDisplayName(context, uri) ?: "dropped_${System.currentTimeMillis()}_$index"
            val safeName = name.replace(Regex("[/\\\\:*?\"<>|]"), "_")
            val dest = File(context.cacheDir, "drop_$safeName")
            context.contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { out -> input.copyTo(out) }
            } ?: return null
            if (dest.isFile && dest.length() > 0L) dest else null
        } catch (t: Throwable) {
            FileLog.w("ChatDropFilesHelper: copy failed for $uri: ${t.message}")
            null
        }
    }

    private fun queryDisplayName(context: android.content.Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment
    }
}
