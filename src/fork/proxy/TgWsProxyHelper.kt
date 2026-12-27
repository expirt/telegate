package com.exteragram.messenger.proxy

import android.content.Context
import android.content.SharedPreferences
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
                        val prefs = appCtx.getSharedPreferences("mainconfig", Context.MODE_PRIVATE)
                        prefs.edit().putBoolean("proxy_enabled", false).apply()
                        ConnectionsManager.setProxySettings(false, null)
                        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged)
                    } catch (_: Throwable) {}
                    onDone?.invoke(false, null)
                }
            }
        }
    }

    @JvmStatic
    fun applyProxyToTelegram(context: Context, host: String, port: Int, secretWithPrefix: String?) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences("mainconfig", Context.MODE_PRIVATE)
        val secret = secretWithPrefix ?: ""
        prefs.edit()
            .putBoolean("proxy_enabled", true)
            .putString("proxy_ip", host)
            .putInt("proxy_port", port)
            .putString("proxy_user", "")
            .putString("proxy_pass", "")
            .putString("proxy_secret", secret)
            .commit()
        val settings = buildMtprotoSettings(prefs, host, port, secret)
        if (settings != null) {
            ConnectionsManager.setProxySettings(true, settings)
        }
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged)
    }

    private fun buildMtprotoSettings(
        prefs: SharedPreferences,
        host: String,
        port: Int,
        secret: String,
    ): ProxySettings? {
        runCatching {
            val m = ProxySettings::class.java.getMethod("fromSharedPreferences", SharedPreferences::class.java)
            return m.invoke(null, prefs) as? ProxySettings
        }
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
