package org.agentos.live.handoff

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import javax.net.SocketFactory
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.decodeBase64

/** Only numeric RFC1918 LAN endpoints. The QR binds the exact certificate before
 * OkHttp sends the secret. Discovery is untrusted and cannot replace either. */
internal class Wire private constructor(
    val address: String,
    val port: Int,
    private val pin: String,
    private val secret: String,
) {
    val service = "Taku-" + pin.take(12)

    companion object {
        fun local(ip: String): Boolean {
            val parts = ip.split('.')
            if (parts.size != 4 || parts.any { it.toIntOrNull()?.let { n -> n in 0..255 && n.toString() == it } != true }) return false
            return parts[0] == "10" || (parts[0] == "192" && parts[1] == "168") ||
                (parts[0] == "172" && parts[1].toInt() in 16..31)
        }

        fun parse(code: String): Wire? {
            if (code.length !in 85..128) return null
            val fields = code.trim().split(':')
            if (fields.size != 5 || fields[0] != "taku1" || !local(fields[1])) return null
            val port = fields[2].toIntOrNull()?.takeIf { it in 1024..65535 } ?: return null
            if (!fields[3].matches(Regex("[A-Za-z0-9_-]{43}")) ||
                !fields[4].matches(Regex("[A-Za-z0-9_-]{32}"))) return null
            return Wire(fields[1], port, fields[3], fields[4])
        }
    }

    private val trust = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val leaf = chain.firstOrNull() ?: throw CertificateException()
            leaf.checkValidity()
            val digest = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
            if (!MessageDigest.isEqual(digest, pin.decodeBase64()?.toByteArray())) throw CertificateException("Unpaired device")
        }
    }

    private val client by lazy {
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(DirectSocketFactory).followRedirects(false).followSslRedirects(false)
            .sslSocketFactory(tls.socketFactory, trust)
            .hostnameVerifier { _, session ->
                // Self-signed device identities are addressed by certificate hash, not DNS name.
                val cert = session.peerCertificates.firstOrNull() as? X509Certificate
                cert != null && runCatching { trust.checkServerTrusted(arrayOf(cert), "") }.isSuccess
            }
            .connectTimeout(4, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS)
            .pingInterval(4, TimeUnit.SECONDS).build()
    }

    fun connect(listener: WebSocketListener, ip: String = address, endpoint: Int = port): WebSocket {
        require(local(ip) && endpoint in 1024..65535)
        val request = Request.Builder().url("wss://$ip:$endpoint/handoff/v1")
            .header("Authorization", "Bearer $secret").build()
        return client.newWebSocket(request, listener)
    }
}

// OkHttp's HTTP proxy selector and the JVM's default SOCKS socket are independent.
// Connect directly to the validated LAN endpoint, including on hosts with a SOCKS proxy.
private object DirectSocketFactory : SocketFactory() {
    override fun createSocket() = Socket(Proxy.NO_PROXY)
    override fun createSocket(host: String, port: Int) = direct(InetSocketAddress(host, port))
    override fun createSocket(host: InetAddress, port: Int) = direct(InetSocketAddress(host, port))
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) =
        direct(InetSocketAddress(host, port), InetSocketAddress(local, localPort))
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) =
        direct(InetSocketAddress(host, port), InetSocketAddress(local, localPort))

    private fun direct(target: InetSocketAddress, source: InetSocketAddress? = null) = createSocket().apply {
        if (source != null) bind(source)
        connect(target, 4000)
    }
}
