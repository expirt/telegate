package desu.inugram.helpers.telegator

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import desu.inugram.InuConfig
import org.json.JSONArray
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.ui.ActionBar.Theme
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Interactive hold-and-slide reaction picker supporting:
 *  - Mode 1 (Reaction bar): horizontal frosted bar under/above the finger (slide left/right to select).
 *  - Mode 2 (Radial ring): circular frosted ring centered around the finger (slide around to select).
 *
 * Designed to be attached directly over a ChatActivity root container while the user's finger
 * remains down after holding for [InuConfig.TAP_HOLD_REACTION_MS].
 */
@SuppressLint("ViewConstructor")
class RadialReactionOverlay(
    context: Context,
    private val anchorX: Float,
    private val anchorY: Float,
    private val radial: Boolean,
    private val emojis: List<String> = loadPinnedEmojis(),
    private val onPick: (String) -> Unit,
    private val onDismiss: () -> Unit,
) : View(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val barRect = RectF()

    private var selectedIndex: Int = -1
    private var openProgress: Float = 0f
    private var animator: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = false
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 170L
            interpolator = DecelerateInterpolator(2f)
            addUpdateListener {
                openProgress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun updateTouch(x: Float, y: Float) {
        val next = hitTest(x, y)
        if (next != selectedIndex) {
            selectedIndex = next
            if (next >= 0) {
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            }
            invalidate()
        }
    }

    fun releaseAndDismiss(): String? {
        val chosen = emojis.getOrNull(selectedIndex)
        animator?.cancel()
        (parent as? ViewGroup)?.removeView(this)
        if (chosen != null) {
            onPick(chosen)
        }
        onDismiss()
        return chosen
    }

    fun cancelAndDismiss() {
        animator?.cancel()
        (parent as? ViewGroup)?.removeView(this)
        onDismiss()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                updateTouch(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_UP -> {
                releaseAndDismiss()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelAndDismiss()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hitTest(x: Float, y: Float): Int {
        if (emojis.isEmpty()) return -1
        return if (radial) {
            val dx = x - anchorX
            val dy = y - anchorY
            if (hypot(dx, dy) < dp(20f)) return -1
            var angle = atan2(dy.toDouble(), dx.toDouble()) + PI / 2.0
            if (angle < 0.0) angle += 2.0 * PI
            val step = (2.0 * PI) / emojis.size
            (((angle + step / 2.0) / step).toInt()) % emojis.size
        } else {
            val slotW = dp(42f).toFloat()
            val totalW = slotW * emojis.size + dp(16f)
            val left = (anchorX - totalW / 2f).coerceIn(dp(12f).toFloat(), (width - totalW - dp(12f)).coerceAtLeast(dp(12f).toFloat()))
            val top = (anchorY - dp(76f)).coerceAtLeast(dp(48f).toFloat())
            if (y < top - dp(24f) || y > top + dp(88f)) return -1
            val idx = ((x - left - dp(8f)) / slotW).toInt()
            if (idx in emojis.indices) idx else -1
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (emojis.isEmpty()) return
        val p = openProgress
        val night = Theme.isCurrentThemeNight()
        val base = Theme.getColor(Theme.key_actionBarDefaultSubmenuBackground)
        val alpha = ((if (FrostbiteHelper.isEnabled()) FrostbiteHelper.surfaceAlpha() else 235) * p).toInt().coerceIn(0, 255)
        bgPaint.color = Color.argb(alpha, Color.red(base), Color.green(base), Color.blue(base))
        borderPaint.strokeWidth = dp(1.2f).toFloat()
        borderPaint.color = if (night) Color.argb((64 * p).toInt(), 255, 255, 255) else Color.argb((48 * p).toInt(), 0, 0, 0)
        val accent = Theme.getColor(Theme.key_chats_actionBackground)
        highlightPaint.color = Color.argb((110 * p).toInt(), Color.red(accent), Color.green(accent), Color.blue(accent))

        if (radial) {
            drawRadial(canvas, p)
        } else {
            drawBar(canvas, p)
        }
    }

    private fun drawRadial(canvas: Canvas, p: Float) {
        val radius = dp(68f) * p
        val innerR = dp(24f) * p
        val outerR = radius + dp(24f) * p

        canvas.drawCircle(anchorX, anchorY, outerR, bgPaint)
        canvas.drawCircle(anchorX, anchorY, outerR, borderPaint)
        canvas.drawCircle(anchorX, anchorY, innerR, borderPaint)

        val step = (2.0 * PI) / emojis.size
        for (i in emojis.indices) {
            val theta = -PI / 2.0 + i * step
            val cx = anchorX + (radius * cos(theta)).toFloat()
            val cy = anchorY + (radius * sin(theta)).toFloat()
            val selected = i == selectedIndex
            if (selected) {
                canvas.drawCircle(cx, cy, dp(22f) * p, highlightPaint)
            }
            textPaint.textSize = dp(if (selected) 26f else 19f) * p
            val fm = textPaint.fontMetrics
            canvas.drawText(emojis[i], cx, cy - (fm.ascent + fm.descent) / 2f, textPaint)
        }
    }

    private fun drawBar(canvas: Canvas, p: Float) {
        val slotW = dp(42f).toFloat()
        val barH = dp(48f).toFloat()
        val totalW = slotW * emojis.size + dp(16f)
        val left = (anchorX - totalW / 2f).coerceIn(dp(12f).toFloat(), (width - totalW - dp(12f)).coerceAtLeast(dp(12f).toFloat()))
        val top = (anchorY - dp(76f)).coerceAtLeast(dp(48f).toFloat())
        barRect.set(left, top, left + totalW, top + barH)
        val r = barH / 2f
        canvas.save()
        canvas.scale(0.92f + 0.08f * p, 0.92f + 0.08f * p, barRect.centerX(), barRect.centerY())
        canvas.drawRoundRect(barRect, r, r, bgPaint)
        canvas.drawRoundRect(barRect, r, r, borderPaint)
        for (i in emojis.indices) {
            val cx = left + dp(8f) + slotW * (i + 0.5f)
            val cy = top + barH / 2f
            val selected = i == selectedIndex
            if (selected) {
                canvas.drawCircle(cx, cy, dp(20f).toFloat(), highlightPaint)
            }
            textPaint.textSize = dp(if (selected) 26f else 20f).toFloat()
            val fm = textPaint.fontMetrics
            canvas.drawText(emojis[i], cx, cy - (fm.ascent + fm.descent) / 2f, textPaint)
        }
        canvas.restore()
    }

    companion object {
        const val MODE_DEFAULT = 0
        const val MODE_REACTION_BAR = 1
        const val MODE_RADIAL_RING = 2

        private val FALLBACK_EMOJIS = listOf("👍", "❤", "🔥", "😂", "😮", "😢", "👎", "🎉")

        @JvmStatic
        fun isCustomModeEnabled(): Boolean = InuConfig.TAP_HOLD_ACTION.value != MODE_DEFAULT

        @JvmStatic
        fun reactionDelayMs(): Long = InuConfig.TAP_HOLD_REACTION_MS.value.coerceIn(200, 2000).toLong()

        @JvmStatic
        fun selectDelayMs(): Long = InuConfig.TAP_HOLD_SELECT_MS.value.coerceIn(200, 2000).toLong()

        @JvmStatic
        fun loadPinnedEmojis(): List<String> {
            return try {
                val raw = InuConfig.prefs.getString("pinned_reactions", null)
                if (raw.isNullOrBlank()) return FALLBACK_EMOJIS
                val arr = JSONArray(raw)
                val out = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) {
                    val e = arr.optJSONObject(i)?.optString("e").orEmpty()
                    if (e.isNotEmpty()) out.add(e)
                }
                if (out.isEmpty()) FALLBACK_EMOJIS else out.take(8)
            } catch (_: Throwable) {
                FALLBACK_EMOJIS
            }
        }

        @JvmStatic
        fun show(
            container: FrameLayout,
            anchorX: Float,
            anchorY: Float,
            onPick: (String) -> Unit,
            onDismiss: () -> Unit = {},
        ): RadialReactionOverlay? {
            val mode = InuConfig.TAP_HOLD_ACTION.value
            if (mode == MODE_DEFAULT) return null
            val overlay = RadialReactionOverlay(
                context = container.context,
                anchorX = anchorX,
                anchorY = anchorY,
                radial = mode == MODE_RADIAL_RING,
                onPick = onPick,
                onDismiss = onDismiss,
            )
            container.addView(
                overlay,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            return overlay
        }
    }
}
