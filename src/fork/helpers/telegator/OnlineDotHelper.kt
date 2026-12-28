package desu.inugram.helpers.telegator

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import desu.inugram.InuConfig
import org.telegram.messenger.AndroidUtilities.dp
import org.telegram.messenger.ImageReceiver
import org.telegram.messenger.MessageObject
import org.telegram.messenger.MessagesController
import org.telegram.messenger.UserObject
import org.telegram.tgnet.ConnectionsManager
import org.telegram.tgnet.TLRPC
import org.telegram.ui.ActionBar.BaseFragment
import org.telegram.ui.ActionBar.Theme
import kotlin.math.min

/**
 * Single source of truth for online status dots across chat headers, group message avatars,
 * and dialog list cells. Honors [InuConfig.SHOW_ONLINE_INDICATOR] and [InuConfig.MATERIAL3_ONLINE_DOTS].
 */
object OnlineDotHelper {
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG)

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
        val now = ConnectionsManager.getInstance(account).currentTime
        if (user.status != null && user.status.expires > now) return true
        return MessagesController.getInstance(account).onlinePrivacy.containsKey(user.id)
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
    fun drawOnChatHeader(
        canvas: Canvas,
        avatarView: View?,
        parentFragment: BaseFragment?,
        account: Int,
        resourcesProvider: Theme.ResourcesProvider?,
    ) {
        if (avatarView == null || avatarView.visibility != View.VISIBLE || parentFragment == null) return
        val user = parentFragment.currentUser ?: return
        if (!isUserOnline(account, user)) return
        val alpha = avatarView.alpha
        if (alpha <= 0.01f) return
        val sx = avatarView.scaleX
        val sy = avatarView.scaleY
        val scale = min(sx, sy)
        val r = dp(5.0f) * scale
        val border = dp(2.0f) * scale
        val right = avatarView.left + avatarView.translationX + avatarView.pivotX +
            (avatarView.width - avatarView.pivotX) * sx
        val bottom = avatarView.top + avatarView.translationY + avatarView.pivotY +
            (avatarView.height - avatarView.pivotY) * sy
        val cx = right - r * 0.7f
        val cy = bottom - r * 0.7f
        val bg = Theme.getColor(Theme.key_actionBarDefault, resourcesProvider)
        val fg = getDotColor(resourcesProvider)
        borderPaint.color = Theme.multAlpha(bg, alpha)
        dotPaint.color = Theme.multAlpha(fg, alpha)
        canvas.drawCircle(cx, cy, r + border, borderPaint)
        canvas.drawCircle(cx, cy, r, dotPaint)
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
}
