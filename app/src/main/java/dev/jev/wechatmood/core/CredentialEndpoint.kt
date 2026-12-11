package dev.jev.wechatmood.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.InetAddress

/** No DNS lookup for arbitrary names: only localhost or literal local/private addresses allow HTTP. */
object CredentialEndpoint {
    fun requireAllowed(address: String) = requireAllowed(address.toHttpUrl())

    fun requireAllowed(url: HttpUrl) {
        require(url.isHttps || localHost(url.host)) { "公网地址请用 HTTPS" }
    }

    internal fun localHost(host: String): Boolean {
        if (host.equals("localhost", ignoreCase = true) || host.equals("localhost.", ignoreCase = true)) return true
        val parts = host.split('.')
        val ipv4 = parts.mapNotNull { it.toIntOrNull()?.takeIf { n -> n in 0..255 } }
        if (parts.size == 4 && ipv4.size == 4) return ipv4[0] == 127 || ipv4[0] == 10 ||
            ipv4[0] == 172 && ipv4[1] in 16..31 || ipv4[0] == 192 && ipv4[1] == 168 ||
            ipv4[0] == 169 && ipv4[1] == 254 || ipv4.all { it == 0 }
        if (':' !in host || host.any { it !in "0123456789abcdefABCDEF:." }) return false
        val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return address.isLoopbackAddress || address.isAnyLocalAddress || address.isSiteLocalAddress ||
            address.isLinkLocalAddress || address.address.size == 16 && (address.address[0].toInt() and 0xfe) == 0xfc
    }
}
