package desu.inugram.helpers.chat

import android.content.ClipData
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import desu.inugram.InuConfig
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.FileLog
import org.telegram.messenger.SendMessagesHelper
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.ChatActivity
import java.io.File
import java.util.WeakHashMap

/**
 * Highlights the real chat input message bar with a transparent-center glowing outline
 * (never draws an opaque card or replaces the input bar).
 *  - 0: Rich Flavor (rounded 26dp multi-layer soft accent halo)
 *  - 1: Material Design (full-pill crisp luminous outline ring)
 * Tracks exact chatActivityEnterView screen bounds (with IME/nav inset fallback).
 */
object ChatDropFilesHelper {
    private const val TAG = "ChatDropTrace"
    const val STYLE_RICH_FLAVOR = 0
    const val STYLE_MATERIAL = 1

    private val attached = WeakHashMap<View, Boolean>()
    private val overlays = WeakHashMap<View, View>()
    private val pendingHide = WeakHashMap<View, Runnable>()
    private val childTargets = WeakHashMap<View, List<View>>()
    private var lastLocLogAt = 0L

    private fun trace(msg: String) {
        Log.e(TAG, msg)
        FileLog.e("$TAG: $msg")
    }

    @JvmStatic
    fun onFragmentResume(fragment: BaseFragment) {
        if (fragment !is ChatActivity) return
        val activity = fragment.parentActivity ?: return
        val decor = activity.window?.decorView ?: return

        decor.setOnDragListener { v, event ->
            handleDrag(fragment, decor, v, event, forceOverInput = false)
        }
        attached[decor] = true

        // Attach the same drag listener directly to the input bar and its EditText children
        // so Android never steals the drag onto EditText (which hides decor's glow and shows
        // "Unsupported attachment" on drop).
        decor.post { attachInputBarListeners(fragment, decor) }
    }

    private fun collectDescendants(root: View, out: MutableSet<View>) {
        out.add(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                collectDescendants(root.getChildAt(i), out)
            }
        }
    }

    private fun attachInputBarListeners(chat: ChatActivity, decor: View) {
        val enterView = runCatching { chat.chatActivityEnterView }.getOrNull() ?: return
        val targets = LinkedHashSet<View>()
        targets.add(enterView)
        runCatching { enterView.messageEditTextContainer }.getOrNull()?.let { collectDescendants(it, targets) }
        val editTexts = LinkedHashSet<View>()
        runCatching { enterView.messageEditText }.getOrNull()?.let {
            targets.add(it)
            editTexts.add(it)
        }
        runCatching { enterView.editField }.getOrNull()?.let {
            targets.add(it)
            editTexts.add(it)
        }
        val list = targets.toList()
        for (t in list) {
            t.setOnDragListener { v, event ->
                handleDrag(chat, decor, v, event, forceOverInput = true)
            }
        }
        val receiveMimeTypes = arrayOf("image/*", "video/*", "audio/*", "application/*", "text/*")
        for (et in editTexts) {
            runCatching {
                ViewCompat.setOnReceiveContentListener(et, receiveMimeTypes) { v, payload ->
                    val clip = payload.clip
                    val uris = if (clip != null) extractUris(clip) else emptyList()
                    trace("onReceiveContent v=${v.javaClass.simpleName} src=${payload.source} items=${clip?.itemCount ?: 0} uris=${uris.size} desc=${describeClip(clip)}")
                    if (uris.isNotEmpty()) {
                        sendDroppedUris(chat, uris)
                        null
                    } else {
                        payload
                    }
                }
            }.onFailure { t ->
                trace("setOnReceiveContentListener FAILED: ${t.message}")
            }
        }
        trace("attached listeners=${list.size} editTexts=${editTexts.size} dialog=${chat.dialogId}")
        childTargets[decor] = list
    }

    @JvmStatic
    fun onFragmentPause(fragment: BaseFragment) {
        if (fragment !is ChatActivity) return
        val decor = fragment.parentActivity?.window?.decorView ?: return
        cancelPendingHide(decor)
        hideOverlay(decor)
        childTargets.remove(decor)?.forEach {
            it.setOnDragListener(null)
            runCatching { ViewCompat.setOnReceiveContentListener(it, null, null) }
        }
        if (attached.remove(decor) != null) {
            decor.setOnDragListener(null)
        }
    }

    private fun cancelPendingHide(decor: View) {
        pendingHide.remove(decor)?.let { decor.removeCallbacks(it) }
    }

    private fun scheduleHideOverlay(decor: View) {
        cancelPendingHide(decor)
        val r = Runnable {
            pendingHide.remove(decor)
            hideOverlay(decor)
        }
        pendingHide[decor] = r
        decor.postDelayed(r, 90L)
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

    private fun bottomInsetPx(decor: View): Int {
        val insets = ViewCompat.getRootWindowInsets(decor) ?: return dp(18f)
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
        return maxOf(ime, nav) + dp(8f)
    }

    private fun inputBarBounds(chat: ChatActivity, decor: View): Rect {
        val enterView = runCatching { chat.chatActivityEnterView }.getOrNull()
        val container = enterView?.let { runCatching { it.messageEditTextContainer }.getOrNull() }
            ?.takeIf { v -> v.isShown && v.width > 0 && v.height > 0 }
        val edit = enterView?.let {
            runCatching { it.messageEditText }.getOrNull()?.takeIf { v -> v.isShown && v.width > 0 && v.height > 0 }
                ?: runCatching { it.editField }.getOrNull()?.takeIf { v -> v.isShown && v.width > 0 && v.height > 0 }
        }
        val dLoc = IntArray(2)
        decor.getLocationOnScreen(dLoc)
        if (container != null) {
            val cLoc = IntArray(2)
            container.getLocationOnScreen(cLoc)
            val top = cLoc[1] - dLoc[1]
            val bottom = top + container.height
            val right = (cLoc[0] - dLoc[0]) + container.width
            // Exclude the left emoji button: start highlight at the Message EditText left edge.
            val left = if (edit != null) {
                val eLoc = IntArray(2)
                edit.getLocationOnScreen(eLoc)
                (eLoc[0] - dLoc[0] - dp(6f)).coerceAtLeast(cLoc[0] - dLoc[0])
            } else {
                (cLoc[0] - dLoc[0]) + dp(44f)
            }
            return Rect(left, top, right, bottom)
        }
        if (edit != null) {
            val eLoc = IntArray(2)
            edit.getLocationOnScreen(eLoc)
            val left = eLoc[0] - dLoc[0] - dp(6f)
            val top = eLoc[1] - dLoc[1]
            return Rect(left, top, left + edit.width + dp(48f), top + edit.height)
        }
        val bottomMargin = bottomInsetPx(decor)
        val barBottom = decor.height - bottomMargin
        val barTop = barBottom - dp(56f)
        return Rect(dp(56f), barTop, decor.width - dp(56f), barBottom)
    }

    private fun isOverInputBar(chat: ChatActivity, decor: View, source: View, event: DragEvent, forceOverInput: Boolean): Boolean {
        if (forceOverInput) return true
        val r = inputBarBounds(chat, decor)
        val sLoc = IntArray(2)
        val dLoc = IntArray(2)
        source.getLocationOnScreen(sLoc)
        decor.getLocationOnScreen(dLoc)
        val xInDecor = event.x + (sLoc[0] - dLoc[0])
        val yInDecor = event.y + (sLoc[1] - dLoc[1])
        val pad = dp(24f)
        return xInDecor >= (r.left - pad) &&
            xInDecor <= (r.right + pad) &&
            yInDecor >= (r.top - pad) &&
            yInDecor <= (r.bottom + pad)
    }

    private fun isFileDrag(event: DragEvent): Boolean {
        val desc = event.clipDescription ?: return false
        return desc.mimeTypeCount > 0
    }

    private fun describeClip(clip: ClipData?): String {
        if (clip == null) return "null"
        val desc = clip.description
        val mimes = if (desc != null) (0 until desc.mimeTypeCount).map { desc.getMimeType(it) }.joinToString(",") else "none"
        val items = (0 until clip.itemCount).joinToString(" | ") { i ->
            val it = clip.getItemAt(i)
            "uri=${it?.uri} text=${it?.text?.toString()?.take(40)} intent=${it?.intent?.action}"
        }
        return "mimes=[$mimes] count=${clip.itemCount} [$items]"
    }

    private fun handleDrag(chat: ChatActivity, decor: View, source: View, event: DragEvent, forceOverInput: Boolean): Boolean {
        return when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> {
                val accept = isFileDrag(event)
                if (!forceOverInput) {
                    val desc = event.clipDescription
                    val mimes = if (desc != null) (0 until desc.mimeTypeCount).map { desc.getMimeType(it) }.joinToString(",") else "none"
                    trace("ACTION_DRAG_STARTED accept=$accept mimes=[$mimes] dialog=${chat.dialogId}")
                    if (accept) attachInputBarListeners(chat, decor)
                }
                accept
            }
            DragEvent.ACTION_DRAG_ENTERED -> {
                cancelPendingHide(decor)
                val over = isOverInputBar(chat, decor, source, event, forceOverInput)
                trace("ACTION_DRAG_ENTERED src=${source.javaClass.simpleName} over=$over force=$forceOverInput xy=(${event.x.toInt()},${event.y.toInt()})")
                showOrUpdateGlow(chat, decor, highlighted = over)
                true
            }
            DragEvent.ACTION_DRAG_LOCATION -> {
                cancelPendingHide(decor)
                val over = isOverInputBar(chat, decor, source, event, forceOverInput)
                val now = System.currentTimeMillis()
                if (now - lastLocLogAt >= 250L) {
                    lastLocLogAt = now
                    val r = inputBarBounds(chat, decor)
                    trace("ACTION_DRAG_LOCATION src=${source.javaClass.simpleName} over=$over xy=(${event.x.toInt()},${event.y.toInt()}) bar=$r")
                }
                showOrUpdateGlow(chat, decor, highlighted = over)
                true
            }
            DragEvent.ACTION_DRAG_EXITED -> {
                trace("ACTION_DRAG_EXITED src=${source.javaClass.simpleName} force=$forceOverInput")
                // Delay briefly so transitioning between decorView and child EditText never flickers/hides the glow.
                scheduleHideOverlay(decor)
                true
            }
            DragEvent.ACTION_DRAG_ENDED -> {
                trace("ACTION_DRAG_ENDED src=${source.javaClass.simpleName} result=${event.result}")
                cancelPendingHide(decor)
                hideOverlay(decor)
                true
            }
            DragEvent.ACTION_DROP -> {
                cancelPendingHide(decor)
                val overInput = isOverInputBar(chat, decor, source, event, forceOverInput)
                hideOverlay(decor)
                val clip = event.clipData
                val uris = if (clip != null) extractUris(clip) else emptyList()
                trace("ACTION_DROP src=${source.javaClass.simpleName} over=$overInput force=$forceOverInput uris=${uris.size} ${describeClip(clip)}")
                if (!overInput || uris.isEmpty()) return false
                val activity = chat.parentActivity ?: return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    runCatching { activity.requestDragAndDropPermissions(event) }
                        .onFailure { trace("requestDragAndDropPermissions FAILED: ${it.message}") }
                        .onSuccess { trace("requestDragAndDropPermissions ok=$it") }
                }
                sendDroppedUris(chat, uris)
                true
            }
            else -> false
        }
    }

    private fun buildRichFlavorOutline(accent: Int, highlighted: Boolean): LayerDrawable {
        val r = Color.red(accent)
        val g = Color.green(accent)
        val b = Color.blue(accent)
        val outerHalo = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(32f).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dp(if (highlighted) 4f else 3f), Color.argb(if (highlighted) 68 else 34, r, g, b))
        }
        val midHalo = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(29f).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dp(if (highlighted) 3f else 2f), Color.argb(if (highlighted) 128 else 64, r, g, b))
        }
        val crispRing = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(26f).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dp(if (highlighted) 2f else 1.5f), Color.argb(if (highlighted) 245 else 150, r, g, b))
        }
        return LayerDrawable(arrayOf(outerHalo, midHalo, crispRing)).apply {
            setLayerInset(0, 0, 0, 0, 0)
            setLayerInset(1, dp(3f), dp(3f), dp(3f), dp(3f))
            setLayerInset(2, dp(6f), dp(6f), dp(6f), dp(6f))
        }
    }

    private fun buildMaterialOutline(accent: Int, highlighted: Boolean): LayerDrawable {
        val r = Color.red(accent)
        val g = Color.green(accent)
        val b = Color.blue(accent)
        val outerHalo = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999f).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dp(if (highlighted) 3.5f else 2.5f), Color.argb(if (highlighted) 60 else 28, r, g, b))
        }
        val crispRing = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999f).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dp(if (highlighted) 2f else 1.5f), Color.argb(if (highlighted) 250 else 160, r, g, b))
        }
        return LayerDrawable(arrayOf(outerHalo, crispRing)).apply {
            setLayerInset(0, 0, 0, 0, 0)
            setLayerInset(1, dp(4f), dp(4f), dp(4f), dp(4f))
        }
    }

    private fun showOrUpdateGlow(chat: ChatActivity, decor: View, highlighted: Boolean) {
        val root = decor as? ViewGroup ?: return
        val isMaterial = InuConfig.DROP_BAR_STYLE.value == STYLE_MATERIAL
        val accent = Theme.getColor(Theme.key_chats_actionBackground)
        val bounds = inputBarBounds(chat, decor)
        val pad = dp(6f)
        val left = (bounds.left - pad).coerceAtLeast(0)
        val top = (bounds.top - pad).coerceAtLeast(0)
        val width = (bounds.width() + pad * 2).coerceAtMost(decor.width - left)
        val height = bounds.height() + pad * 2
        val bg = if (isMaterial) {
            buildMaterialOutline(accent, highlighted)
        } else {
            buildRichFlavorOutline(accent, highlighted)
        }

        val existing = overlays[decor] as? FrameLayout
        if (existing != null) {
            existing.background = bg
            val lp = existing.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && (lp.leftMargin != left || lp.topMargin != top || lp.width != width || lp.height != height)) {
                lp.leftMargin = left
                lp.topMargin = top
                lp.width = width
                lp.height = height
                existing.layoutParams = lp
            }
            return
        }

        val ctx = chat.parentActivity ?: return
        val ring = FrameLayout(ctx).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = bg
        }
        val lp = FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.START).apply {
            leftMargin = left
            topMargin = top
        }
        root.addView(ring, lp)
        overlays[decor] = ring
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
        val directUris = ArrayList<Uri>()
        for ((idx, uri) in uris.withIndex()) {
            val copied = copyUriToCache(activity, uri, idx)
            if (copied != null && !org.telegram.messenger.AndroidUtilities.isInternalUri(Uri.fromFile(copied))) {
                paths.add(copied.absolutePath)
            } else {
                trace("copyUriToCache fallback to direct uri=$uri copied=$copied")
                directUris.add(uri)
            }
        }
        if (paths.isEmpty() && directUris.isEmpty()) {
            trace("sendDroppedUris ABORT: no valid paths or uris for $uris")
            return
        }
        trace("sendDroppedUris SENDING paths=${paths.size} directUris=${directUris.size} dialog=$dialogId")
        try {
            val instance = org.telegram.messenger.AccountInstance.getInstance(account)
            for (path in paths) {
                val ext = path.substringAfterLast('.', "").lowercase()
                val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: "application/octet-stream"
                trace("prepareSendingDocument path=$path mime=$mime dialog=$dialogId")
                SendMessagesHelper.prepareSendingDocument(
                    instance,
                    path,
                    path,
                    null,
                    null,
                    mime,
                    dialogId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    true,
                    0,
                    null,
                    null,
                    false,
                )
            }
            for (uri in directUris) {
                val mime = runCatching { activity.contentResolver.getType(uri) }.getOrNull()
                    ?: "application/octet-stream"
                trace("prepareSendingDocument directUri=$uri mime=$mime dialog=$dialogId")
                SendMessagesHelper.prepareSendingDocument(
                    instance,
                    null,
                    null,
                    uri,
                    null,
                    mime,
                    dialogId,
                    null,
                    null,
                    null,
                    null,
                    null,
                    true,
                    0,
                    null,
                    null,
                    false,
                )
            }
            trace("prepareSendingDocument DISPATCHED paths=${paths.size} directUris=${directUris.size}")
        } catch (t: Throwable) {
            trace("sendDroppedUris FAILED: ${t.javaClass.simpleName}: ${t.message}")
            FileLog.e("ChatDropFilesHelper: sendDroppedUris failed", t)
        }
    }

    private fun resolveExternalDropCacheDir(context: Context): File {
        val ext = context.externalCacheDir ?: org.telegram.messenger.AndroidUtilities.getCacheDir()
        if (ext != null && !org.telegram.messenger.AndroidUtilities.isInternalUri(Uri.fromFile(ext))) {
            val dir = File(ext, "dropped_files")
            if (dir.isDirectory || dir.mkdirs()) return dir
            return ext
        }
        return context.cacheDir
    }

    private fun copyUriToCache(context: Context, uri: Uri, index: Int): File? {
        return try {
            val name = queryDisplayName(context, uri) ?: "dropped_${System.currentTimeMillis()}_$index"
            val safeName = name.replace(Regex("[/\\\\:*?\"<>|]"), "_")
            val dest = File(resolveExternalDropCacheDir(context), safeName)
            val stream = context.contentResolver.openInputStream(uri)
            if (stream == null) {
                trace("copyUriToCache NULL stream for $uri")
                return null
            }
            stream.use { input ->
                dest.outputStream().use { out -> input.copyTo(out) }
            }
            trace("copyUriToCache ok=${dest.absolutePath} bytes=${dest.length()} uri=$uri")
            if (dest.isFile && dest.length() > 0L) dest else null
        } catch (t: Throwable) {
            trace("copyUriToCache FAILED for $uri: ${t.javaClass.simpleName}: ${t.message}")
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
