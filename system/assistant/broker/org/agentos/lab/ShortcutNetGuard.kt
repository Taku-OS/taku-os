package org.agentos.lab

import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale

/**
 * Where a Shortcut HTTP request may connect. Before every hop (the first request and each
 * redirect) the host is resolved and every address it resolves to must be public unicast:
 * no loopback, private, link-local, carrier-grade NAT, documentation, multicast or reserved
 * range, including IPv4 carried in IPv4-mapped or NAT64 IPv6 addresses. Otherwise the request
 * fails with `ADDRESS_NOT_ALLOWED` before it connects.
 *
 * The only exception is the loopback names [ShortcutFlow.isAllowedHttpUrl] admits for local
 * development (`127.0.0.1`, `localhost`), and never for a request carrying Vault secrets.
 *
 * Every other request is HTTPS. Its handshake checks the server certificate against the host
 * name before any request byte is sent, so if the connection's own lookup were answered with an
 * address that was not checked here (DNS rebinding), the handshake fails instead of the request
 * reaching that address.
 */
object ShortcutNetGuard {
    @JvmStatic
    @Throws(IOException::class)
    fun check(
        url: String,
        allowLoopback: Boolean,
        resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    ) {
        val uri = try { java.net.URI(url.trim()) } catch (_: Exception) { throw IOException("INVALID_ARGUMENT") }
        val host = uri.host?.lowercase(Locale.US)?.removePrefix("[")?.removeSuffix("]")
            ?: throw IOException("INVALID_ARGUMENT")
        if (host == "localhost" || host == "127.0.0.1") {
            if (!allowLoopback) throw IOException("ADDRESS_NOT_ALLOWED")
            return
        }
        val addresses = try { resolve(host) } catch (_: UnknownHostException) { throw IOException("HTTP_FAILED") }
        if (addresses.isEmpty() || addresses.any { !isPublic(it) }) throw IOException("ADDRESS_NOT_ALLOWED")
    }

    @JvmStatic
    fun isPublic(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        val b = address.address.map { it.toInt() and 0xff }
        return when (address) {
            is Inet4Address -> publicV4(b)
            is Inet6Address -> publicV6(b)
            else -> false
        }
    }

    private fun publicV4(b: List<Int>): Boolean {
        val (a, c, d) = Triple(b[0], b[1], b[2])
        return !(a == 0 || a == 10 || a == 127 || a >= 224 ||
            (a == 100 && c in 64..127) ||          // carrier-grade NAT
            (a == 169 && c == 254) ||
            (a == 172 && c in 16..31) ||
            (a == 192 && c == 168) ||
            (a == 192 && c == 0 && (d == 0 || d == 2)) ||
            (a == 198 && c in 18..19) ||            // benchmarking
            (a == 198 && c == 51 && d == 100) ||
            (a == 203 && c == 0 && d == 113))
    }

    private fun publicV6(b: List<Int>): Boolean {
        val mapped = (0..9).all { b[it] == 0 } && b[10] == 0xff && b[11] == 0xff
        val nat64 = b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xff && b[3] == 0x9b && (4..11).all { b[it] == 0 }
        if (mapped || nat64) return publicV4(b.subList(12, 16))
        if ((0..11).all { b[it] == 0 }) return false                 // ::, ::1, IPv4-compatible
        if ((b[0] and 0xfe) == 0xfc) return false                      // fc00::/7 unique local
        if (b[0] == 0xfe && (b[1] and 0xc0) in setOf(0x80, 0xc0)) return false // fe80::/10, fec0::/10
        if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0d && b[3] == 0xb8) return false // 2001:db8::/32
        return b[0] != 0xff                                          // multicast
    }
}
