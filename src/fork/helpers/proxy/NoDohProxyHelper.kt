package desu.inugram.helpers.proxy

import desu.inugram.InuConfig

/**
 * Prevents DNS-over-HTTPS (DoH) resolution leaks when checking or resolving external proxies.
 * Always leaves local loopback proxy traffic (127.0.0.1 / localhost) completely unaffected.
 */
object NoDohProxyHelper {
    @JvmStatic
    fun isEnabled(): Boolean = InuConfig.NO_DOH_PROXY_LOOKUP.value

    @JvmStatic
    fun shouldSkipDoh(host: String?): Boolean {
        if (!isEnabled()) return false
        if (host.isNullOrBlank()) return true
        val h = host.trim().lowercase()
        if (h == "127.0.0.1" || h == "localhost" || h == "::1") return false
        return true
    }
}
