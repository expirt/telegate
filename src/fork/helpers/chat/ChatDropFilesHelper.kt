package desu.inugram.helpers.chat

import android.content.ClipData
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.TypedValue
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import desu.inugram.InuConfig
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.FileLog
import org.telegram.messenger.R
import org.telegram.messenger.SendMessagesHelper
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.ChatActivity
import java.io.File
import java.util.WeakHashMap

/**
 * Interactive glowing drop-to-chat bar supporting two styles:
 *  - 0: Rich Flavor (rounded 26dp dark card + soft multi-layer warm/accent halo)
 *  - 1: Material Design (full-pill bar + luminous accent ring + circular icon badge + "Release" label)
 * Dynamically tracks keyboard/IME height and navigation bar insets; strictly hit-tests the input bar.
 */
object ChatDropFilesHelper {
    private const val TAG = "ChatDropTrace"
    const val STYLE_RICH_FLAVOR = 0
    const val STYLE_MATERIAL = 1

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

    private fun bottomInsetPx(decor: View): Int {
        val insets = ViewCompat.getRootWindowInsets(decor) ?: return dp(18f)
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
        val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
        return maxOf(ime, nav) + dp(8f)
    }

    private fun isOverInputBar(decor: View, y: Float): Boolean {
        val bottomMargin = bottomInsetPx(decor)
        val barBottom = decor.height - bottomMargin
        val barTop = barBottom - dp(60f)
        return y >= (barTop - dp(12f)) && y <= (barBottom + dp(12f))
    }

    private fun handleDrag(chat: ChatActivity, decor: View, event: DragEvent): Boolean {
        return when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> {
                val desc = event.clipDescription
                val accept = desc != null && desc.mimeTypeCount > 0
                Log.i(TAG, "ACTION_DRAG_STARTED accept=$accept")
                accept
            }
            DragEvent.ACTION_DRAG_ENTERED -> {
                showOrUpdateGlow(chat, decor, highlighted = false)
                true
            }
            DragEvent.ACTION_DRAG_LOCATION -> {
                showOrUpdateGlow(chat, decor, highlighted = isOverInputBar(decor, event.y))
                true
            }
            DragEvent.ACTION_DRAG_EXITED,
            DragEvent.ACTION_DRAG_ENDED -> {
                hideOverlay(decor)
                true
            }
            DragEvent.ACTION_DROP -> {
                val overInput = isOverInputBar(decor, event.y)
                hideOverlay(decor)
                Log.i(TAG, "ACTION_DROP y=${event.y} overInput=$overInput dialog=${chat.dialogId}")
                if (!overInput) return false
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

    private fun buildRichFlavorDrawable(accent: Int, cardBg: Int, highlighted: Boolean): LayerDrawable {
        val r = Color.red(accent)
        val g = Color.green(accent)
        val b = Color.blue(accent)
        val glowOuter = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(34f).toFloat()
            setColor(Color.argb(if (highlighted) 76 else 38, r, g, b))
        }
        val glowMid = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(30f).toFloat()
            setColor(Color.argb(if (highlighted) 120 else 60, r, g, b))
        }
        val card = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(26f).toFloat()
            setColor(Color.argb(242, Color.red(cardBg), Color.green(cardBg), Color.blue(cardBg)))
            setStroke(dp(if (highlighted) 1.5f else 1f), Color.argb(if (highlighted) 215 else 110, r, g, b))
        }
        return LayerDrawable(arrayOf(glowOuter, glowMid, card)).apply {
            val padOuter = dp(if (highlighted) 14f else 10f)
            val padMid = dp(if (highlighted) 8f else 5f)
            setLayerInset(0, 0, 0, 0, 0)
            setLayerInset(1, padMid, padMid, padMid, padMid)
            setLayerInset(2, padOuter, padOuter, padOuter, padOuter)
        }
    }

    private fun buildMaterialDrawable(accent: Int, cardBg: Int, highlighted: Boolean): LayerDrawable {
        val r = Color.red(accent)
        val g = Color.green(accent)
        val b = Color.blue(accent)
        val haloOuter = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999f).toFloat()
            setColor(Color.argb(if (highlighted) 64 else 30, r, g, b))
        }
        val haloMid = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999f).toFloat()
            setColor(Color.argb(if (highlighted) 98 else 48, r, g, b))
        }
        val pill = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999f).toFloat()
            setColor(Color.argb(244, Color.red(cardBg), Color.green(cardBg), Color.blue(cardBg)))
            setStroke(dp(if (highlighted) 1.5f else 1f), Color.argb(if (highlighted) 235 else 150, r, g, b))
        }
        return LayerDrawable(arrayOf(haloOuter, haloMid, pill)).apply {
            val padOuter = dp(if (highlighted) 14f else 10f)
            val padMid = dp(if (highlighted) 7f else 5f)
            setLayerInset(0, 0, 0, 0, 0)
            setLayerInset(1, padMid, padMid, padMid, padMid)
            setLayerInset(2, padOuter, padOuter, padOuter, padOuter)
        }
    }

    private fun showOrUpdateGlow(chat: ChatActivity, decor: View, highlighted: Boolean) {
        val root = decor as? ViewGroup ?: return
        val isMaterial = InuConfig.DROP_BAR_STYLE.value == STYLE_MATERIAL
        val accent = Theme.getColor(Theme.key_chats_actionBackground)
        val cardBg = Theme.getColor(Theme.key_chat_messagePanelBackground)
        val bottomMargin = bottomInsetPx(decor)
        val bg = if (isMaterial) {
            buildMaterialDrawable(accent, cardBg, highlighted)
        } else {
            buildRichFlavorDrawable(accent, cardBg, highlighted)
        }

        val existing = overlays[decor] as? FrameLayout
        if (existing != null) {
            existing.background = bg
            val lp = existing.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && lp.bottomMargin != bottomMargin - dp(10f)) {
                lp.bottomMargin = bottomMargin - dp(10f)
                existing.layoutParams = lp
            }
            return
        }

        val ctx = chat.parentActivity ?: return
        val container = FrameLayout(ctx).apply {
            isClickable = false
            isFocusable = false
            background = bg
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                if (isMaterial) {
                    val badge = FrameLayout(ctx).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.argb(42, Color.red(accent), Color.green(accent), Color.blue(accent)))
                        }
                        val icon = ImageView(ctx).apply {
                            setImageResource(R.drawable.msg_download)
                            setColorFilter(accent)
                        }
                        addView(icon, FrameLayout.LayoutParams(dp(18f), dp(18f), Gravity.CENTER))
                    }
                    addView(badge, LinearLayout.LayoutParams(dp(34f), dp(34f)).apply {
                        rightMargin = dp(10f)
                    })
                } else {
                    val icon = ImageView(ctx).apply {
                        setImageResource(R.drawable.msg_download)
                        setColorFilter(Color.WHITE)
                    }
                    addView(icon, LinearLayout.LayoutParams(dp(22f), dp(22f)).apply {
                        rightMargin = dp(12f)
                    })
                }
                val label = TextView(ctx).apply {
                    text = "Drop to send to this chat"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (isMaterial) 14f else 15f)
                }
                addView(label, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ))
            }
            addView(row, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_VERTICAL or Gravity.START
            ).apply {
                leftMargin = dp(if (isMaterial) 26f else 32f)
            })
            if (isMaterial) {
                val hint = TextView(ctx).apply {
                    text = "Release"
                    setTextColor(accent)
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                }
                addView(hint, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL or Gravity.END
                ).apply {
                    rightMargin = dp(30f)
                })
            }
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(80f),
            Gravity.BOTTOM
        ).apply {
            leftMargin = dp(2f)
            rightMargin = dp(2f)
            this.bottomMargin = bottomMargin - dp(10f)
        }
        root.addView(container, lp)
        overlays[decor] = container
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
