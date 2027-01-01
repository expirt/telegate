package desu.inugram.proxy

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import dalvik.system.DexClassLoader
import org.json.JSONObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLog
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.Utilities
import org.telegram.tgnet.ConnectionsManager
import org.telegram.utils.proxy.ProxySettings
import java.io.File
import java.lang.reflect.Method
import java.security.SecureRandom

/**
 * Standalone WG+ (Cloudflare WARP / WireGuard / AmneziaWG) userspace SOCKS5 engine
 * powered by libgojni.so + assets/wgbridge_only.dex.
 *
 * Strictly independent & mutually exclusive with TG WS Proxy:
 *  - No VpnService, no TUN, no VPN status bar icon, no conflict with other VPNs.
 *  - Enabling WG+ automatically stops TG WS Proxy.
 *  - Enabling TG WS Proxy automatically stops WG+.
 */
object WgPlusProxyHelper {
    private const val PREFS = "wgplus_proxy_prefs"
    private const val KEY_AUTO_START = "wgplus_auto_start"
    private const val KEY_WARP_JSON = "warp_profile_json"
    private const val KEY_SOCKS_USER = "socks_user"
    private const val KEY_SOCKS_PASS = "socks_pass"
    private const val DEX_ASSET = "wgbridge_only.dex"

    @Volatile private var loaded = false
    @Volatile private var loadError: String? = null
    @Volatile private var running = false
    @Volatile private var starting = false
    @Volatile private var activePort = 0
    @Volatile private var activeUser = ""
    @Volatile private var activePass = ""
    @Volatile private var lastNetworkId: Long = -1L

    private var netCallback: ConnectivityManager.NetworkCallback? = null

    private var clsSeq: Class<*>? = null
    private var clsBridge: Class<*>? = null
    private var mSetSocksAuth: Method? = null
    private var mResetReject: Method? = null
    private var mSetPowerMode: Method? = null
    private var mGenerateWarp: Method? = null
    private var mStartAdvanced: Method? = null
    private var mIsRunning: Method? = null
    private var mGetActivePort: Method? = null
    private var mStopTunnel: Method? = null

    private val lock = Any()

    @JvmStatic
    fun isRunning(): Boolean = running

    @JvmStatic
    fun getActivePort(): Int = activePort

    @JvmStatic
    fun isAutoStartEnabled(context: Context?): Boolean {
        if (context == null) return false
        return context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_START, false)
    }

    @JvmStatic
    fun setAutoStartEnabled(context: Context?, enabled: Boolean) {
        if (context == null) return
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_START, enabled)
            .apply()
    }

    @JvmStatic
    fun setBackgroundPowerMode(idle: Boolean) {
        if (!loaded) return
        runCatching { mSetPowerMode?.invoke(null, idle) }
    }

    private fun ensureLoaded(context: Context): Boolean {
        synchronized(lock) {
            if (loaded) return true
            return try {
                val appCtx = context.applicationContext
                System.loadLibrary("gojni")
                val dexFile = File(appCtx.codeCacheDir, DEX_ASSET)
                if (!dexFile.isFile || dexFile.length() == 0L) {
                    appCtx.assets.open(DEX_ASSET).use { input ->
                        dexFile.outputStream().use { out -> input.copyTo(out) }
                    }
                    dexFile.setReadOnly()
                }
                val loader = DexClassLoader(
                    dexFile.absolutePath,
                    appCtx.codeCacheDir.absolutePath,
                    null,
                    appCtx.classLoader
                )
                val seq = loader.loadClass("go.Seq")
                val bridge = loader.loadClass("wgbridge.Wgbridge")
                seq.getMethod("touch").invoke(null)
                seq.getMethod("setContext", Context::class.java).invoke(null, appCtx)
                bridge.getMethod("touch").invoke(null)

                clsSeq = seq
                clsBridge = bridge
                mSetSocksAuth = bridge.getMethod("setSocksAuth", String::class.java, String::class.java)
                mResetReject = bridge.getMethod("resetSocksAuthRejectCount")
                mSetPowerMode = bridge.getMethod("setBackgroundPowerMode", Boolean::class.javaPrimitiveType)
                mGenerateWarp = bridge.getMethod("generateWarpConfigJSON")
                mStartAdvanced = bridge.getMethod(
                    "startTunnelAdvanced",
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    String::class.java,
                    Long::class.javaPrimitiveType,
                    Long::class.javaPrimitiveType,
                    String::class.java,
                    Boolean::class.javaPrimitiveType
                )
                mIsRunning = bridge.getMethod("isRunning")
                mGetActivePort = bridge.getMethod("getActivePort")
                mStopTunnel = bridge.getMethod("stopTunnel")
                loaded = true
                loadError = null
                true
            } catch (t: Throwable) {
                loadError = t.message ?: t.javaClass.simpleName
                FileLog.e("WgPlusProxyHelper: failed to load wgbridge", t)
                false
            }
        }
    }

    @JvmStatic
    fun maybeAutoStart(context: Context?) {
        if (context == null || !isAutoStartEnabled(context)) return
        if (running) return
        val appCtx = context.applicationContext
        Utilities.globalQueue.postRunnable {
            val res = startInternal(appCtx)
            if (res.first) {
                AndroidUtilities.runOnUIThread {
                    applyProxyToTelegram(activePort, activeUser, activePass)
                }
            }
        }
    }

    @JvmStatic
    fun stopQuietly(context: Context?) {
        if (context != null) {
            setAutoStartEnabled(context, false)
            unregisterNetworkCallback(context)
        }
        synchronized(lock) {
            if (loaded) {
                runCatching { mStopTunnel?.invoke(null) }
            }
            running = false
            starting = false
            activePort = 0
        }
    }

    private fun registerNetworkCallback(context: Context) {
        if (netCallback != null) return
        val appCtx = context.applicationContext
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val id = network.networkHandle
                if (lastNetworkId != -1L && lastNetworkId != id && running && !starting) {
                    lastNetworkId = id
                    FileLog.w("WgPlusProxyHelper: network changed, restarting tunnel to rebind UDP socket")
                    Utilities.globalQueue.postRunnable {
                        restartForNetworkChange(appCtx)
                    }
                } else {
                    lastNetworkId = id
                }
            }
        }
        runCatching {
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, cb)
            netCallback = cb
        }
    }

    private fun unregisterNetworkCallback(context: Context) {
        val cb = netCallback ?: return
        netCallback = null
        lastNetworkId = -1L
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun restartForNetworkChange(context: Context) {
        synchronized(lock) {
            if (!running || starting) return
            runCatching { mStopTunnel?.invoke(null) }
            running = false
            activePort = 0
        }
        val res = startInternal(context)
        if (res.first) {
            AndroidUtilities.runOnUIThread {
                applyProxyToTelegram(activePort, activeUser, activePass)
            }
        }
    }

    @JvmStatic
    fun toggle(context: Context, onDone: ((Boolean, String?) -> Unit)? = null) {
        val appCtx = context.applicationContext
        val enable = !running
        Utilities.globalQueue.postRunnable {
            if (enable) {
                // Mutual exclusion: always stop TG WS Proxy before starting WG+
                TgWsProxyHelper.setAutoStartEnabled(appCtx, false)
                TgWsProxyBridge.stop(appCtx)
                val res = startInternal(appCtx)
                AndroidUtilities.runOnUIThread {
                    if (res.first) {
                        setAutoStartEnabled(appCtx, true)
                        applyProxyToTelegram(activePort, activeUser, activePass)
                        onDone?.invoke(true, "127.0.0.1:$activePort")
                    } else {
                        onDone?.invoke(false, res.second ?: "Failed to start WG+")
                    }
                }
            } else {
                stopQuietly(appCtx)
                AndroidUtilities.runOnUIThread {
                    runCatching {
                        ConnectionsManager.setProxySettings(false, null)
                        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged)
                    }
                    onDone?.invoke(false, null)
                }
            }
        }
    }

    private fun startInternal(context: Context): Pair<Boolean, String?> {
        if (!ensureLoaded(context)) return false to (loadError ?: "libgojni.so unavailable")
        synchronized(lock) {
            if (starting) {
                // Guard against cold-start race: never interrupt an in-progress WARP handshake.
                return false to "Starting…"
            }
            if (running && (mIsRunning?.invoke(null) as? Boolean == true)) {
                val p = (mGetActivePort?.invoke(null) as? Long)?.toInt() ?: activePort
                if (p > 0) {
                    activePort = p
                    registerNetworkCallback(context)
                    return true to null
                }
            }
            starting = true
        }
        return try {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var warpJson = prefs.getString(KEY_WARP_JSON, "").orEmpty()
            var obj = runCatching { if (warpJson.isNotEmpty()) JSONObject(warpJson) else null }.getOrNull()
            if (obj == null || obj.optString("privateKey", "").isEmpty()) {
                warpJson = (mGenerateWarp?.invoke(null) as? String).orEmpty()
                obj = JSONObject(warpJson)
                prefs.edit().putString(KEY_WARP_JSON, warpJson).apply()
            }
            val privKey = obj.optString("privateKey", "")
            val psk = obj.optString("presharedKey", "")
            val address = obj.optString("address", "172.16.0.2/32")
            val dns = obj.optString("dns", "1.1.1.1, 1.0.0.1")
            val pubKey = obj.optString("peerPublicKey", "")
            val endpoint = obj.optString("endpoint", "engage.cloudflareclient.com:2408")
            val keepAlive = obj.optLong("keepAlive", 25L)
            val mtu = obj.optLong("mtu", 1280L)
            val awgParams = obj.optString("awgParams", "")
                .ifEmpty { "jc=4,jmin=40,jmax=120,i1=<b 0xc70000000108><r 8><b 0x0000449e><r 1200>" }

            var user = prefs.getString(KEY_SOCKS_USER, "").orEmpty()
            var pass = prefs.getString(KEY_SOCKS_PASS, "").orEmpty()
            if (user.isEmpty() || pass.isEmpty()) {
                user = "wgplus"
                pass = randomHex(12)
                prefs.edit().putString(KEY_SOCKS_USER, user).putString(KEY_SOCKS_PASS, pass).apply()
            }

            mSetSocksAuth?.invoke(null, user, pass)
            mResetReject?.invoke(null)
            mSetPowerMode?.invoke(null, false)

            val port = (mStartAdvanced?.invoke(
                null,
                privKey, psk, address, dns, pubKey, endpoint, keepAlive, mtu, awgParams, true
            ) as? Long)?.toInt() ?: 0

            if (port <= 0) {
                synchronized(lock) {
                    running = false
                    starting = false
                    activePort = 0
                }
                false to "WG+ returned invalid port ($port)"
            } else {
                synchronized(lock) {
                    activePort = port
                    activeUser = user
                    activePass = pass
                    running = true
                    starting = false
                }
                registerNetworkCallback(context)
                true to null
            }
        } catch (t: Throwable) {
            synchronized(lock) {
                running = false
                starting = false
                activePort = 0
            }
            val cause = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            FileLog.e("WgPlusProxyHelper: start failed", t)
            false to cause
        }
    }

    @JvmStatic
    fun applyProxyToTelegram(port: Int, user: String, pass: String) {
        val uri = android.net.Uri.Builder()
            .scheme("tg")
            .authority("socks")
            .appendQueryParameter("server", "127.0.0.1")
            .appendQueryParameter("port", port.toString())
            .appendQueryParameter("user", user)
            .appendQueryParameter("pass", pass)
            .build()
        val settings = ProxySettings.fromUri(uri) ?: ProxySettings.builder()
            .setType(ProxySettings.Type.SOCKS5)
            .setAddress("127.0.0.1")
            .setPort(port)
            .build()
        ConnectionsManager.setProxySettings(true, settings)
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.proxySettingsChanged)
    }

    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes)
        SecureRandom().nextBytes(b)
        val sb = StringBuilder(bytes * 2)
        for (v in b) sb.append(String.format("%02x", v))
        return sb.toString()
    }
}
