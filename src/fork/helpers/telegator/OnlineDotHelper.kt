package desu.inugram.helpers.telegator

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import desu.inugram.InuConfig
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.ImageReceiver
import org.telegram.messenger.LocaleController
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserObject
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.ChatActivity
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.min

/**
 * Online status dot manager used across chat headers, group message avatars, and dialog cells.
 *
 * In chat headers, attaches a real hardware-accelerated [ChatOnlineDotView] directly to the
 * `ChatAvatarContainer` (instead of drawing inside `dispatchDraw`), listens to
 * [NotificationCenter.updateInterfaces], and schedules an exact expiry timer so the dot animates
 * smoothly (configurable duration) even on a completely static conversation screen.
 */
object OnlineDotHelper {
    private const val VIEW_TAG = "telegator_online_dot_view"

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val headerViews = WeakHashMap<ViewGroup, ChatOnlineDotView>()
    private val onlineFlagBuffer = object : ThreadLocal<BooleanArray>() {
        override fun initialValue(): BooleanArray = BooleanArray(1)
    }

    @JvmStatic
    fun getDotColor(resourcesProvider: Theme.ResourcesProvider?): Int {
        if (InuConfig.MATERIAL3_ONLINE_DOTS.value) {
            val action = Theme.getColor(Theme.key_chats_actionBackground, resourcesProvider)
            if (Color.alpha(action) != 0) return action
            val accent = Theme.getColor(Theme.key_windowBackgroundWhiteBlueButton, resourcesProvider)
            if (Color.alpha(accent) != 0) return accent
        }
        return Theme.getColor(Theme.key_chats_onlineCircle, resourcesProvider)
    }

    @JvmStatic
    fun isUserOnline(account: Int, user: TLRPC.User?): Boolean {
        if (!InuConfig.SHOW_ONLINE_INDICATOR.value) return false
        if (user == null || user.bot || user.self || UserObject.isDeleted(user)) return false
        if (user.status is TLRPC.TL_userStatusOffline) return false
        val isOnline = onlineFlagBuffer.get() ?: BooleanArray(1)
        isOnline[0] = false
        LocaleController.formatUserStatus(account, user, isOnline, null)
        return isOnline[0]
    }

    private fun resolveUser(account: Int, fragment: ChatActivity?): TLRPC.User? {
        val current = fragment?.currentUser ?: return null
        if (account < 0) return current
        return MessagesController.getInstance(account).getUser(current.id) ?: current
    }

    @JvmStatic
    fun isMessageSenderOnline(account: Int, message: MessageObject?): Boolean {
        if (!InuConfig.SHOW_ONLINE_INDICATOR.value || message == null || message.isOutOwner) return false
        val fromId = message.fromChatId
        if (fromId <= 0L) return false
        val user = MessagesController.getInstance(account).getUser(fromId) ?: return false
        return isUserOnline(account, user)
    }

    @JvmStatic
    fun syncHeader(
        container: FrameLayout?,
        avatarView: View?,
        parentFragment: ChatActivity?,
        account: Int,
        resourcesProvider: Theme.ResourcesProvider?,
    ) {
        if (container == null || avatarView == null || parentFragment == null) return
        val existing = headerViews[container] ?: (container.findViewWithTag(VIEW_TAG) as? ChatOnlineDotView)
        val dot = existing ?: ChatOnlineDotView(container.context).also { v ->
            v.tag = VIEW_TAG
            val size = dp(14f)
            container.addView(v, FrameLayout.LayoutParams(size, size))
            headerViews[container] = v
        }
        dot.bind(container, avatarView, parentFragment, account, resourcesProvider)
        dot.updateStatus(animated = true)
    }

    @JvmStatic
    fun drawOnImageReceiver(
        canvas: Canvas,
        receiver: ImageReceiver?,
        message: MessageObject?,
        account: Int,
        resourcesProvider: Theme.ResourcesProvider?,
    ) {
        if (receiver == null || !receiver.visible || message == null) return
        if (!isMessageSenderOnline(account, message)) return
        val alpha = receiver.alpha
        if (alpha <= 0.01f) return
        val r = dp(4.0f).toFloat()
        val border = dp(1.5f).toFloat()
        val cx = receiver.imageX2 - r * 0.65f
        val cy = receiver.imageY2 - r * 0.65f
        val bg = Theme.getColor(Theme.key_windowBackgroundWhite, resourcesProvider)
        val fg = getDotColor(resourcesProvider)
        borderPaint.color = Theme.multAlpha(bg, alpha)
        dotPaint.color = Theme.multAlpha(fg, alpha)
        canvas.drawCircle(cx, cy, r + border, borderPaint)
        canvas.drawCircle(cx, cy, r, dotPaint)
    }

    private class ChatOnlineDotView(context: Context) : View(context), NotificationCenter.NotificationCenterDelegate {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        private var containerRef: WeakReference<FrameLayout>? = null
        private var avatarRef: WeakReference<View>? = null
        private var fragmentRef: WeakReference<ChatActivity>? = null
        private var resourcesProvider: Theme.ResourcesProvider? = null
        private var account: Int = -1
        private var boundUserId: Long = 0L
        private var currentOnline: Boolean = false
        private var animator: ValueAnimator? = null
        private var observerAttached: Boolean = false
        private var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null

        private val expiryRunnable = Runnable { updateStatus(animated = true) }

        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            isClickable = false
            isFocusable = false
            scaleX = 0f
            scaleY = 0f
            alpha = 0f
        }

        fun bind(
            container: FrameLayout,
            avatar: View,
            fragment: ChatActivity,
            acc: Int,
            rp: Theme.ResourcesProvider?,
        ) {
            val user = resolveUser(acc, fragment)
            val uid = user?.id ?: 0L
            val changedUser = uid != boundUserId || acc != account
            if (account != acc && observerAttached) detachObserver()

            containerRef = WeakReference(container)
            avatarRef = WeakReference(avatar)
            fragmentRef = WeakReference(fragment)
            resourcesProvider = rp
            account = acc
            boundUserId = uid

            attachObserver()
            ensurePreDraw(container)
            positionOverAvatar()

            if (changedUser) {
                animator?.cancel()
                val onlineNow = avatar.visibility == VISIBLE && isUserOnline(account, user)
                currentOnline = onlineNow
                val s = if (onlineNow) 1f else 0f
                scaleX = s
                scaleY = s
                alpha = s
                visibility = if (onlineNow) VISIBLE else INVISIBLE
                invalidate()
            }
            scheduleExpiryCheck(user)
        }

        private fun attachObserver() {
            if (observerAttached || account < 0) return
            NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.updateInterfaces)
            observerAttached = true
        }

        private fun detachObserver() {
            if (!observerAttached || account < 0) return
            NotificationCenter.getInstance(account).removeObserver(this, NotificationCenter.updateInterfaces)
            observerAttached = false
        }

        private fun ensurePreDraw(container: FrameLayout) {
            if (preDrawListener != null) return
            val listener = ViewTreeObserver.OnPreDrawListener {
                positionOverAvatar()
                true
            }
            preDrawListener = listener
            container.viewTreeObserver.addOnPreDrawListener(listener)
        }

        private fun positionOverAvatar() {
            val avatar = avatarRef?.get() ?: return
            if (avatar.visibility != VISIBLE || avatar.width <= 0 || avatar.height <= 0) {
                if (visibility == VISIBLE) visibility = INVISIBLE
                return
            }
            val sx = avatar.scaleX
            val sy = avatar.scaleY
            val right = avatar.left + avatar.translationX + avatar.pivotX + (avatar.width - avatar.pivotX) * sx
            val bottom = avatar.top + avatar.translationY + avatar.pivotY + (avatar.height - avatar.pivotY) * sy
            val size = width.takeIf { it > 0 } ?: dp(14f)
            val s = min(sx, sy)
            val inset = dp(3.5f) * s
            translationX = right - size + inset
            translationY = bottom - size + inset
            if (currentOnline && animator?.isRunning != true && visibility != VISIBLE) {
                visibility = VISIBLE
            }
        }

        override fun didReceivedNotification(id: Int, acc: Int, vararg args: Any?) {
            if (id != NotificationCenter.updateInterfaces || acc != account) return
            val mask = (args.getOrNull(0) as? Int) ?: 0
            if ((mask and MessagesController.UPDATE_MASK_STATUS) != 0) {
                updateStatus(animated = true)
            }
        }

        fun updateStatus(animated: Boolean) {
            val fragment = fragmentRef?.get() ?: return
            val avatar = avatarRef?.get() ?: return
            val user = resolveUser(account, fragment)
            val onlineNow = avatar.visibility == VISIBLE && isUserOnline(account, user)
            scheduleExpiryCheck(user)
            positionOverAvatar()

            if (onlineNow == currentOnline) {
                invalidate()
                return
            }
            currentOnline = onlineNow
            animator?.cancel()
            val target = if (onlineNow) 1f else 0f
            val animMs = InuConfig.ONLINE_DOT_ANIM_MS.value.coerceIn(0, 1000).toLong()
            if (!animated || animMs <= 0L) {
                scaleX = target
                scaleY = target
                alpha = target
                visibility = if (onlineNow) VISIBLE else INVISIBLE
                invalidate()
                return
            }
            visibility = VISIBLE
            val start = scaleX
            animator = ValueAnimator.ofFloat(start, target).apply {
                duration = animMs
                interpolator = DecelerateInterpolator(2f)
                addUpdateListener { anim ->
                    val v = anim.animatedValue as Float
                    scaleX = v
                    scaleY = v
                    alpha = v
                    if (!onlineNow && v <= 0.001f) {
                        visibility = INVISIBLE
                    }
                }
                start()
            }
        }

        private fun scheduleExpiryCheck(user: TLRPC.User?) {
            removeCallbacks(expiryRunnable)
            if (user == null || account < 0) return
            val now = ConnectionsManager.getInstance(account).currentTime
            var soonestDiffSec = Int.MAX_VALUE
            val statusExpires = user.status?.expires ?: 0
            if (statusExpires > now) {
                val d = statusExpires - now
                if (d in 1..600 && d < soonestDiffSec) soonestDiffSec = d
            }
            val privacyExpires = MessagesController.getInstance(account).onlinePrivacy[user.id] ?: 0
            if (privacyExpires > now) {
                val d = privacyExpires - now
                if (d in 1..600 && d < soonestDiffSec) soonestDiffSec = d
            }
            if (soonestDiffSec != Int.MAX_VALUE) {
                postDelayed(expiryRunnable, soonestDiffSec * 1000L + 250L)
            }
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = dp(5f).toFloat()
            val border = dp(2f).toFloat()
            bgPaint.color = Theme.getColor(Theme.key_actionBarDefault, resourcesProvider)
            fgPaint.color = getDotColor(resourcesProvider)
            canvas.drawCircle(cx, cy, r + border, bgPaint)
            canvas.drawCircle(cx, cy, r, fgPaint)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            attachObserver()
            containerRef?.get()?.let { ensurePreDraw(it) }
            updateStatus(animated = false)
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            animator?.cancel()
            removeCallbacks(expiryRunnable)
            detachObserver()
            val container = containerRef?.get()
            val listener = preDrawListener
            if (container != null && listener != null && container.viewTreeObserver.isAlive) {
                container.viewTreeObserver.removeOnPreDrawListener(listener)
            }
            preDrawListener = null
        }
    }
}
