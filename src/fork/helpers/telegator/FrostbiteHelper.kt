package desu.inugram.helpers.telegator

import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.PopupWindow
import desu.inugram.InuConfig
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.FileLog
import org.telegram.ui.ActionBar.Theme
import kotlin.math.roundToInt

/**
 * Global frosted translucent glass blur ("Frostbite transparency") for Telegram popup menus,
 * overflow menus, dropdowns, and dialogs. Uses Android 12+ hardware window blur behind when
 * available, paired with a translucent tinted rounded surface and hairline specular border.
 */
object FrostbiteHelper {
    @JvmStatic
    fun isEnabled(): Boolean = InuConfig.FROSTBITE_TRANSPARENCY.value

    @JvmStatic
    fun intensity(): Int = InuConfig.FROSTBITE_BLUR_INTENSITY.value.coerceIn(10, 100)

    @JvmStatic
    fun blurRadiusPx(): Int {
        val pct = intensity() / 100f
        return dp(8f + 48f * pct)
    }

    @JvmStatic
    fun surfaceAlpha(): Int {
        // Higher blur intensity -> slightly frostier, still clearly translucent (55%..78%).
        val pct = intensity() / 100f
        return ((0.55f + 0.23f * pct) * 255f).roundToInt().coerceIn(120, 210)
    }

    @JvmStatic
    fun frostedCardColor(): Int {
        val base = Theme.getColor(Theme.key_actionBarDefaultSubmenuBackground)
        return Color.argb(surfaceAlpha(), Color.red(base), Color.green(base), Color.blue(base))
    }

    @JvmStatic
    fun frostedBorderColor(): Int {
        val night = Theme.isCurrentThemeNight()
        return if (night) Color.argb(46, 255, 255, 255) else Color.argb(38, 0, 0, 0)
    }

    @JvmStatic
    fun createFrostedDrawable(paddingSource: Drawable? = null): Drawable {
        val pad = Rect()
        paddingSource?.getPadding(pad)
        val radius = dp(16f).toFloat()
        val gd = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(frostedCardColor())
            setStroke(dp(1f), frostedBorderColor())
        }
        return object : LayerDrawable(arrayOf(gd)) {
            override fun getPadding(padding: Rect): Boolean {
                if (pad.left == 0 && pad.top == 0 && pad.right == 0 && pad.bottom == 0) {
                    val p = dp(6f)
                    padding.set(p, p, p, p)
                    return true
                }
                padding.set(pad)
                return true
            }
        }
    }

    @JvmStatic
    fun wrapPopupDrawable(view: View?, drawable: Drawable?): Drawable? {
        if (!isEnabled() || drawable == null) return drawable
        return try {
            createFrostedDrawable(drawable)
        } catch (t: Throwable) {
            FileLog.e("FrostbiteHelper: wrapPopupDrawable failed", t)
            drawable
        }
    }

    private fun isChatMessageScrimPopup(content: View?): Boolean {
        if (content == null) return false
        val cls = content.javaClass.name
        if (cls.endsWith("ChatScrimPopupContainerLayout") ||
            cls.contains("MessageMenu") ||
            cls.contains("ScrimPopup")
        ) return true
        if (content is android.view.ViewGroup) {
            for (i in 0 until content.childCount) {
                val childCls = content.getChildAt(i)?.javaClass?.name ?: continue
                if (childCls.endsWith("ChatScrimPopupContainerLayout") ||
                    childCls.contains("MessageMenu") ||
                    childCls.contains("ScrimPopup")
                ) return true
            }
        }
        return false
    }

    @JvmStatic
    fun applyToPopup(window: PopupWindow?, content: View?) {
        if (!isEnabled() || window == null) return
        val target = content ?: window.contentView ?: return
        // Chat message scrim popups already blur everything EXCEPT the tapped message (text/media/GIF/sticker/emoji).
        // Adding window-level FLAG_BLUR_BEHIND would blur the crisp tapped message itself too.
        if (isChatMessageScrimPopup(target)) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                target.post {
                    try {
                        val root = target.rootView ?: return@post
                        val lp = root.layoutParams as? WindowManager.LayoutParams ?: return@post
                        val radius = blurRadiusPx()
                        if (radius <= 0) return@post
                        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                        lp.blurBehindRadius = radius
                        val wm = root.context.getSystemService(WindowManager::class.java) ?: return@post
                        wm.updateViewLayout(root, lp)
                    } catch (_: Throwable) {
                        // Some OEM windows reject live flag updates after dismiss.
                    }
                }
            }
        } catch (t: Throwable) {
            FileLog.e("FrostbiteHelper: applyToPopup failed", t)
        }
    }

    @JvmStatic
    fun applyToWindow(window: Window?) {
        if (!isEnabled() || window == null) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val radius = blurRadiusPx()
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.setBackgroundBlurRadius(radius)
                val lp = window.attributes
                if (lp != null) {
                    lp.blurBehindRadius = radius
                    window.attributes = lp
                }
            }
        } catch (t: Throwable) {
            FileLog.e("FrostbiteHelper: applyToWindow failed", t)
        }
    }
}
