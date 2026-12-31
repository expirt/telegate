package desu.inugram.helpers.chat

import android.content.ClipData
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.TypedValue
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.FileLog
import org.telegram.messenger.SendMessagesHelper
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.ChatActivity
import java.io.File
import java.util.WeakHashMap

/**
 * Allows dragging and dropping files/media directly onto an open ChatActivity
 * with a glowing drop-zone highlight over the bottom message input bar,
 * plus an ACTION_SEND fallback for ColorOS/OplusGlobalDragAndDropCallback.
 */
object ChatDropFilesHelper {
    private const val TAG = "ChatDropTrace"
    private val attached = WeakHashMap<View, Boolean>()
    private val overlays = WeakHashMap<View, View>()

    @JvmStatic
    fun onFragmentResume(fragment: BaseFragment) {
        if (fragment !is ChatActivity) return
        val activity = fragment.parentActivity ?: return
        val decor = activity.window?.decorView ?: return
        decor.setOnDragListener { _, event ->
            handleDrag(fragment, decor, event)
        }
        attached[decor] = true
    }

    @JvmStatic
    fun onFragmentPause(fragment: BaseFragment) {
        if (fragment !is ChatActivity) return
        val decor = fragment.parentActivity?.window?.decorView ?: return
        hideOverlay(decor)
        if (attached.remove(decor) != null) {
            decor.setOnDragListener(null)
        }
    }

    @JvmStatic
    fun tryHandleSendIntent(activity: org.telegram.ui.LaunchActivity, intent: android.content.Intent?): Boolean {
        if (intent == null) return false
        val action = intent.action
        if (action != android.content.Intent.ACTION_SEND && action != android.content.Intent.ACTION_SEND_MULTIPLE) {
            return false
        }
        val chat = activity.actionBarLayout?.lastFragment as? ChatActivity ?: return false
        val uris = ArrayList<Uri>()
        if (action == android.content.Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            val single = intent.getParcelableExtra<Uri>(android.content.Intent.EXTRA_STREAM)
            if (single != null) uris.add(single)
        } else {
            @Suppress("DEPRECATION")
            val multi = intent.getParcelableArrayListExtra<Uri>(android.content.Intent.EXTRA_STREAM)
            if (multi != null) uris.addAll(multi)
        }
        Log.i(TAG, "tryHandleSendIntent action=$action uris=${uris.size} dialog=${chat.dialogId}")
        if (uris.isEmpty()) return false
        sendDroppedUris(chat, uris)
        return true
    }

    private fun handleDrag(chat: ChatActivity, decor: View, event: DragEvent): Boolean {
        return when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> {
                val desc = event.clipDescription
                val accept = desc != null && desc.mimeTypeCount > 0
                Log.i(TAG, "ACTION_DRAG_STARTED accept=$accept mimes=${desc?.mimeTypeCount ?: 0}")
                accept
            }
            DragEvent.ACTION_DRAG_ENTERED -> {
                Log.i(TAG, "ACTION_DRAG_ENTERED")
                showOverlay(chat, decor, highlighted = false)
                true
            }
            DragEvent.ACTION_DRAG_LOCATION -> {
                val nearInput = event.y > decor.height * 0.68f
                showOverlay(chat, decor, highlighted = nearInput)
                true
            }
            DragEvent.ACTION_DRAG_EXITED -> {
                Log.i(TAG, "ACTION_DRAG_EXITED")
                hideOverlay(decor)
                true
            }
            DragEvent.ACTION_DRAG_ENDED -> {
                Log.i(TAG, "ACTION_DRAG_ENDED result=${event.result}")
                hideOverlay(decor)
                true
            }
            DragEvent.ACTION_DROP -> {
                hideOverlay(decor)
                val clip = event.clipData ?: return false
                val activity = chat.parentActivity ?: return false
                val uris = extractUris(clip)
                Log.i(TAG, "ACTION_DROP uris=${uris.size} dialog=${chat.dialogId}")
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

    private fun showOverlay(chat: ChatActivity, decor: View, highlighted: Boolean) {
        val root = decor as? ViewGroup ?: return
        val accent = Theme.getColor(Theme.key_chats_actionBackground)
        val existing = overlays[decor] as? FrameLayout
        if (existing != null) {
            updateOverlayStyle(existing, accent, highlighted)
            return
        }
        val bar = FrameLayout(chat.parentActivity ?: return).apply {
            isClickable = false
            isFocusable = false
            val label = TextView(context).apply {
                text = "Drop to send to this chat"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
                gravity = Gravity.CENTER
            }
            addView(
                label,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }
        updateOverlayStyle(bar, accent, highlighted)
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(64f),
            Gravity.BOTTOM
        ).apply {
            leftMargin = dp(12f)
            rightMargin = dp(12f)
            bottomMargin = dp(18f)
        }
        root.addView(bar, lp)
        overlays[decor] = bar
    }

    private fun updateOverlayStyle(view: View, accent: Int, highlighted: Boolean) {
        val fillAlpha = if (highlighted) 215 else 150
        val strokeWidth = dp(if (highlighted) 2.5f else 1.5f)
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24f).toFloat()
            setColor(Color.argb(fillAlpha, Color.red(accent), Color.green(accent), Color.blue(accent)))
            setStroke(strokeWidth, Color.WHITE)
        }
        view.elevation = dp(12f).toFloat()
    }

    private fun hideOverlay(decor: View) {
        val existing = overlays.remove(decor) ?: return
        (existing.parent as? ViewGroup)?.removeView(existing)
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

    private fun copyUriToCache(context: Context, uri: Uri, index: Int): File? {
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

    private fun queryDisplayName(context: Context, uri: Uri): String? {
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
