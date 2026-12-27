package desu.inugram.proxy

import android.content.Context
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.Utilities
import org.telegram.tgnet.ConnectionsManager
import org.telegram.utils.proxy.ProxySettings

object TgWsProxyHelper {
    private const val KEY_AUTO_START = "tgws_auto_start"

    @JvmStatic
    fun isAutoStartEnabled(context: Context?): Boolean {
        if (context == null) return false
        return context.applicationContext
            .getSharedPreferences("mainconfig", Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_START, false)
    }

    @JvmStatic
    fun setAutoStartEnabled(context: Context?, enabled: Boolean) {
        if (context == null) return
        context.applicationContext
            .getSharedPreferences("mainconfig", Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_START, enabled)
            .apply()
    }

    @JvmStatic
    fun maybeAutoStart(context: Context?) {
        if (context == null || !isAutoStartEnabled(context)) return
        if (TgWsProxyBridge.getState() == TgWsProxyBridge.State.RUNNING) return
        val appCtx = context.applicationContext
        Utilities.globalQueue.postRunnable {
            try {
                val cfg = TgWsProxyConfig.load(appCtx)
                val res = TgWsProxyBridge.ensureStarted(appCtx, cfg, startService = true)
                if (res.ok) {
                    AndroidUtilities.runOnUIThread {
                        applyProxyToTelegram(appCtx, cfg.bindIp, res.boundPort, res.secretWithPrefix)
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    @JvmStatic
    fun toggle(context: Context, onDone: ((Boolean, String?) -> Unit)? = null) {
        val appCtx = context.applicationContext
        val enable = TgWsProxyBridge.getState() != TgWsProxyBridge.State.RUNNING
        Utilities.globalQueue.postRunnable {
            if (enable) {
                val cfg = TgWsProxyConfig.load(appCtx)
                val res = TgWsProxyBridge.ensureStarted(appCtx, cfg, startService = true)
                AndroidUtilities.runOnUIThread {
                    if (res.ok) {
                        setAutoStartEnabled(appCtx, true)
                        applyProxyToTelegram(appCtx, cfg.bindIp, res.boundPort, res.secretWithPrefix)
                        onDone?.invoke(true, "${cfg.bindIp}:${res.boundPort}")
                    } else {
                        onDone?.invoke(false, res.error ?: "Failed to start libtgwsproxy")
                    }
                }
            } else {
                setAutoStartEnabled(appCtx, false)
                TgWsProxyBridge.stop(appCtx)
                AndroidUtilities.runOnUIThread {
                    try {
                        purgeInjectedProxy(appCtx)
                        ConnectionsManager.setProxySettings(false, null)
                        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged)
                    } catch (_: Throwable) {}
                    onDone?.invoke(false, null)
                }
            }
        }
    }

    @JvmStatic
    fun purgeInjectedProxy(context: Context, host: String = "127.0.0.1", port: Int = 0) {
        try {
            val prefs = context.applicationContext.getSharedPreferences("mainconfig", Context.MODE_PRIVATE)
            val savedIp = prefs.getString("proxy_ip", "")
            val savedPort = prefs.getInt("proxy_port", 0)
            if (savedIp == host && (port == 0 || savedPort == port)) {
                prefs.edit()
                    .remove("proxy_enabled")
                    .remove("proxy_ip")
                    .remove("proxy_port")
                    .remove("proxy_user")
                    .remove("proxy_pass")
                    .remove("proxy_secret")
                    .apply()
            }
            val list = org.telegram.messenger.SharedConfig.proxyList
            val stale = list.filter { it.address == host && (port == 0 || it.port == port) }
            if (stale.isNotEmpty()) {
                for (p in stale) org.telegram.messenger.SharedConfig.deleteProxy(p)
            }
        } catch (_: Throwable) {}
    }

    @JvmStatic
    fun applyProxyToTelegram(context: Context, host: String, port: Int, secretWithPrefix: String?) {
        val appCtx = context.applicationContext
        val secret = secretWithPrefix ?: ""
        // Keep TG WS Proxy purely in-memory so it never pollutes Telegram's proxy server list
        purgeInjectedProxy(appCtx, host, port)
        val settings = buildMtprotoSettings(host, port, secret)
        if (settings != null) {
            ConnectionsManager.setProxySettings(true, settings)
        }
    }

    private fun buildMtprotoSettings(
        host: String,
        port: Int,
        secret: String,
    ): ProxySettings? {
        runCatching {
            val c = ProxySettings::class.java.getConstructor(
                String::class.java, Int::class.javaPrimitiveType,
                String::class.java, String::class.java, String::class.java,
            )
            return c.newInstance(host, port, "", "", secret)
        }
        return runCatching {
            val c = ProxySettings::class.java.getConstructor(
                String::class.java, Int::class.javaPrimitiveType, String::class.java,
            )
            c.newInstance(host, port, secret)
        }.getOrNull()
    }
}
