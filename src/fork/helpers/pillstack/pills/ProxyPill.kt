package desu.inugram.helpers.pillstack.pills

import android.annotation.SuppressLint
import android.content.Context
import desu.inugram.helpers.pillstack.PillType
import desu.inugram.proxy.WgPlusProxyHelper
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.SharedConfig
import org.telegram.messenger.UserConfig
import org.telegram.messenger.Utilities
import org.telegram.tgnet.ConnectionsManager
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.LaunchActivity
import org.telegram.ui.ProxyListActivity

// entiny: proxy state -- off / connecting / ping, ported from exteraGram/exteraless's ProxyPill.
@SuppressLint("ViewConstructor")
class ProxyPill(context: Context, resourcesProvider: Theme.ResourcesProvider?) :
    BasePill(context, resourcesProvider), NotificationCenter.NotificationCenterDelegate {

    private var lastAccount = 0
    @Volatile private var cachedWgPlusPingMs: Long = -1L
    @Volatile private var lastWgPlusPingAtMs: Long = 0L
    @Volatile private var wgPlusPingInFlight: Boolean = false

    init {
        setupPill(startPaddingDp = 8f, endPaddingDp = 10f, iconGapDp = 2f)
        onUpdateData(false)
    }

    override fun getPillId(): Int = PillType.PROXY.id

    override fun getRefreshInterval(): Long = 0

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        onUpdateData(true)
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxySettingsChanged)
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.proxyCheckDone)
        lastAccount = UserConfig.selectedAccount
        NotificationCenter.getInstance(lastAccount).addObserver(this, NotificationCenter.didUpdateConnectionState)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxySettingsChanged)
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.proxyCheckDone)
        NotificationCenter.getInstance(lastAccount).removeObserver(this, NotificationCenter.didUpdateConnectionState)
    }

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (id == NotificationCenter.proxySettingsChanged || id == NotificationCenter.proxyCheckDone || id == NotificationCenter.didUpdateConnectionState) {
            onUpdateData(true)
        }
    }

    override fun onUpdateData(force: Boolean) {
        val enabled = SharedConfig.isProxyEnabled()
        val wgPlusRunning = WgPlusProxyHelper.isRunning()
        val state = ConnectionsManager.getInstance(UserConfig.selectedAccount).connectionState
        val connected = state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating
        val previous = textView.text?.toString().orEmpty()

        val text: String
        if (wgPlusRunning && (!enabled || SharedConfig.currentProxy == null)) {
            maybeMeasureWgPlusPing(force)
            if (connected) {
                val ping = cachedWgPlusPingMs
                iconView.setImageResource(R.drawable.proxy_on_solar)
                text = if (ping > 0) LocaleController.formatString(R.string.InuPillStackProxyPing, ping)
                else LocaleController.getString(R.string.MenuProxyConnected)
                stopLoading()
            } else {
                iconView.setImageResource(R.drawable.proxy_off_solar)
                text = LocaleController.getString(R.string.MenuProxyConnecting)
                startLoading()
            }
        } else if (!enabled || SharedConfig.currentProxy == null) {
            iconView.setImageResource(R.drawable.proxy_off_solar)
            text = LocaleController.getString(R.string.Proxy)
            stopLoading()
        } else if (connected) {
            val ping = Utilities.clamp(SharedConfig.currentProxy.ping, 9999L, 0L)
            iconView.setImageResource(R.drawable.proxy_on_solar)
            text = if (ping > 0) LocaleController.formatString(R.string.InuPillStackProxyPing, ping)
            else LocaleController.getString(R.string.MenuProxyConnected)
            stopLoading()
        } else {
            iconView.setImageResource(R.drawable.proxy_off_solar)
            text = LocaleController.getString(R.string.MenuProxyConnecting)
            startLoading()
        }

        if (force || previous != text) {
            if (force) animateSizeChange()
            textView.setText(text, force)
        }
        updateColors()
    }

    private fun maybeMeasureWgPlusPing(force: Boolean) {
        val port = WgPlusProxyHelper.getActivePort()
        if (port <= 0 || wgPlusPingInFlight) return
        val now = System.currentTimeMillis()
        if (!force && lastWgPlusPingAtMs != 0L && now - lastWgPlusPingAtMs < 5_000L) return
        wgPlusPingInFlight = true
        Utilities.globalQueue.postRunnable {
            var measured = -1L
            try {
                val startNs = System.nanoTime()
                java.net.Socket().use { s ->
                    s.connect(java.net.InetSocketAddress("127.0.0.1", port), 1_500)
                }
                measured = ((System.nanoTime() - startNs) / 1_000_000L).coerceIn(1L, 9999L)
            } catch (_: Throwable) {
                measured = -1L
            } finally {
                cachedWgPlusPingMs = measured
                lastWgPlusPingAtMs = System.currentTimeMillis()
                wgPlusPingInFlight = false
                AndroidUtilities.runOnUIThread {
                    if (isAttachedToWindow) onUpdateData(false)
                }
            }
        }
    }

    override fun onPillClicked() {
        val fragment = LaunchActivity.getSafeLastFragment()
        fragment?.presentFragment(ProxyListActivity())
    }

    override fun onPillLongClicked(): Boolean = showPillMenu {
        add(R.drawable.msg_retry, LocaleController.getString(R.string.Refresh)) { onUpdateData(true) }
        addSettingsEntry()
    }

    override fun updateColors(): Unit = applyPillColors(if (isProxyConnected()) activeAccent() else defaultAccent())

    private fun isProxyConnected(): Boolean {
        val state = ConnectionsManager.getInstance(UserConfig.selectedAccount).connectionState
        val connected = state == ConnectionsManager.ConnectionStateConnected || state == ConnectionsManager.ConnectionStateUpdating
        if (!connected) return false
        if (WgPlusProxyHelper.isRunning()) return true
        return SharedConfig.isProxyEnabled() && SharedConfig.currentProxy != null
    }
}
