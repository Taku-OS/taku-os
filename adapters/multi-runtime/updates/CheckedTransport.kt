package org.taku.acphost

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** An HTTP response: its status, lower-case headers and a body bounded by its Content-Length. */
internal class Response(val code: Int, private val headers: Map<String, String>, val body: InputStream, private val release: () -> Unit) : Closeable {
    fun header(name: String): String? = headers[name.lowercase()]
    override fun close() = release()
}

/** One GET of [url], from byte [offset] when it is above 0. Redirects are never followed. */
internal fun interface Transport {
    fun get(url: URL, offset: Long): Response
}

/**
 * Where a runtime download may connect: public unicast only, the Assistant's outbound rule
 * (ShortcutNetGuard.isPublic): no unspecified, loopback, private, link-local, carrier-grade NAT,
 * benchmarking, documentation, multicast or reserved address, including IPv4 inside IPv4-mapped
 * or NAT64 IPv6.
 */
internal object AddressPolicy {
    fun isPublic(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress) return false
        val b = address.address.map { it.toInt() and 0xff }
        return when (address) {
            is Inet4Address -> publicV4(b)
            is Inet6Address -> publicV6(b)
            else -> false
        }
    }

    private fun publicV4(b: List<Int>): Boolean {
        val (a, c, d) = Triple(b[0], b[1], b[2])
        return !(a == 0 || a == 10 || a == 127 || a >= 224 || (a == 100 && c in 64..127) || (a == 169 && c == 254) ||
            (a == 172 && c in 16..31) || (a == 192 && c == 168) || (a == 192 && c == 0 && (d == 0 || d == 2)) ||
            (a == 198 && c in 18..19) || (a == 198 && c == 51 && d == 100) || (a == 203 && c == 0 && d == 113))
    }

    private fun publicV6(b: List<Int>): Boolean {
        val mapped = (0..9).all { b[it] == 0 } && b[10] == 0xff && b[11] == 0xff
        val nat64 = b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xff && b[3] == 0x9b && (4..11).all { b[it] == 0 }
        if (mapped || nat64) return publicV4(b.subList(12, 16))
        if ((0..11).all { b[it] == 0 }) return false
        if ((b[0] and 0xfe) == 0xfc) return false
        if (b[0] == 0xfe && (b[1] and 0xc0) in setOf(0x80, 0xc0)) return false
        if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0d && b[3] == 0xb8) return false
        return b[0] != 0xff
    }
}

/**
 * HTTPS to an address this class checked. All destination addresses must be public.
 * Only an entirely synthetic answer for a known runtime host can trigger a separate
 * HTTPS lookup. A mixed answer is refused before connecting. The socket connects to
 * one of those checked addresses, and TLS still verifies the certificate against the host name
 * (SNI, HTTPS endpoint identification and the platform hostname verifier), so no later lookup
 * can move the connection elsewhere.
 */
internal class CheckedTransport(
    private val resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val connect: (InetAddress, Int) -> Socket = { address, port ->
        Socket().apply { connect(InetSocketAddress(address, port), 15000) }
    },
    private val secure: (Socket, String, Int) -> Socket = ::tls,
    private val dnsFallback: (String) -> List<InetAddress> = RuntimeDns::lookup,
) : Transport {
    override fun get(url: URL, offset: Long): Response {
        if (url.protocol != "https" || url.userInfo != null || url.host.isNullOrEmpty()) throw IOException("RUNTIME_DOWNLOAD_FAILED")
        val host = url.host
        val port = if (url.port == -1) 443 else url.port
        val addresses = try {
            val system = resolve(host)
            if (RuntimeDns.needsLookup(host, port, system)) dnsFallback(host) else system
        } catch (e: IOException) {
            if (e.message == "RUNTIME_ADDRESS_REFUSED") throw e
            throw IOException("RUNTIME_DOWNLOAD_FAILED")
        }
        if (addresses.isEmpty() || addresses.any { !AddressPolicy.isPublic(it) }) throw IOException("RUNTIME_ADDRESS_REFUSED")
        var raw: Socket? = null
        for (address in addresses) {
            raw = runCatching { connect(address, port) }.getOrNull()
            if (raw != null) break
        }
        val socket = try {
            val connected = raw ?: throw IOException("RUNTIME_DOWNLOAD_FAILED")
            connected.soTimeout = 20000
            secure(connected, host, port).apply { soTimeout = 20000 }
        } catch (_: Exception) {
            runCatching { raw?.close() }
            throw IOException("RUNTIME_DOWNLOAD_FAILED")
        }
        try {
            val target = url.path.ifEmpty { "/" } + (url.query?.let { "?$it" } ?: "")
            val request = buildString {
                append("GET $target HTTP/1.1\r\nHost: $host\r\nUser-Agent: TakuRuntimeHost\r\nAccept-Encoding: identity\r\nConnection: close\r\n")
                if (offset > 0) append("Range: bytes=$offset-\r\n")
                append("\r\n")
            }
            socket.getOutputStream().apply { write(request.toByteArray(Charsets.US_ASCII)); flush() }
            val input = socket.getInputStream().buffered()
            val status = line(input).split(' ', limit = 3)
            if (status.size < 2 || !status[0].startsWith("HTTP/1.")) throw IOException("RUNTIME_DOWNLOAD_FAILED")
            val code = status[1].toIntOrNull() ?: throw IOException("RUNTIME_DOWNLOAD_FAILED")
            val headers = mutableMapOf<String, String>()
            while (true) {
                val header = line(input)
                if (header.isEmpty()) break
                if (headers.size >= 100) throw IOException("RUNTIME_DOWNLOAD_FAILED")
                val colon = header.indexOf(':')
                if (colon > 0) headers[header.substring(0, colon).trim().lowercase()] = header.substring(colon + 1).trim()
            }
            // Pinned objects are static and carry their length; a chunked or unlengthed body is refused.
            val length = headers["content-length"]?.toLongOrNull()
            if (headers.containsKey("transfer-encoding") || (code in 200..299 && length == null)) throw IOException("RUNTIME_DOWNLOAD_FAILED")
            return Response(code, headers, Bounded(input, length ?: 0L)) { runCatching { socket.close() } }
        } catch (_: Exception) {
            runCatching { socket.close() }
            throw IOException("RUNTIME_DOWNLOAD_FAILED")
        }
    }

    private fun line(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) throw IOException("RUNTIME_DOWNLOAD_FAILED")
            if (c == '\n'.code) break
            if (c != '\r'.code) bytes.write(c)
            if (bytes.size() > 8192) throw IOException("RUNTIME_DOWNLOAD_FAILED")
        }
        return bytes.toString(Charsets.ISO_8859_1.name())
    }

    private class Bounded(input: InputStream, private var left: Long) : FilterInputStream(input) {
        override fun read(): Int = if (left <= 0) -1 else super.read().also { if (it >= 0) left-- }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = super.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }
    }

    private companion object {
        fun tls(socket: Socket, host: String, port: Int): Socket {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, host, port, true) as SSLSocket
            ssl.sslParameters = ssl.sslParameters.apply {
                serverNames = listOf(SNIHostName(host))
                endpointIdentificationAlgorithm = "HTTPS"
            }
            ssl.soTimeout = 20000
            ssl.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                ssl.close()
                throw IOException("RUNTIME_DOWNLOAD_FAILED")
            }
            return ssl
        }
    }
}
