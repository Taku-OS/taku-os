package org.agentos.live.handoff

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString

/**
 * One ephemeral Android-to-Android TLS connection. "taku2" is distinct from
 * Mac's "taku1" HTTPS upgrade. Frame lengths are signed, big-endian Ints.
 * The first two frames are the scanned secret and its acknowledgment.
 * Subsequent frames carry UTF-8 JSON, or zero bytes for a heartbeat.
 *
 * Callbacks run on the reader thread. The coordinator must also check that
 * this instance is still current when it processes a queued callback.
 */
internal class PhoneListener(
    private val events: Events,
    private val platform: Platform = AndroidPhonePlatform,
    /** The largest frame either side may send. Above [MAX_FRAME] this is a data stream, see [offerLatest]. */
    private val maxFrame: Int = MAX_FRAME,
) : Closeable {
    interface Events {
        fun onInvitation(code: String)
        fun onOpen()
        fun onText(text: String)
        fun onClosed(reason: String)
        /** One frame as it came. A control link only ever carries text. */
        fun onBytes(bytes: ByteArray) = onText(Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString())
    }

    interface Platform {
        fun address(): String
        fun resolve(ip: String): InetAddress
        fun allowed(remote: InetAddress): Boolean
        fun identity(): Identity
    }

    class Identity(val context: SSLContext, val certificate: X509Certificate, val remove: () -> Unit = {})

    private class Invitation(val ip: String, val port: Int, val pin: ByteArray, val secret: ByteArray)

    companion object {
        private const val AUTH_MS = 5_000
        private const val IDLE_MS = 10_000
        private const val MAX_FRAME = 20_000
        private const val INVITE_MS = 120_000
        private val heartbeat = ByteArray(0)
        private val accepted = "ok".toByteArray(Charsets.US_ASCII)
        private val timers = ScheduledThreadPoolExecutor(1) { job ->
            Thread(job, "Handoff deadlines").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        private fun encoded(bytes: ByteArray) = bytes.toByteString().base64Url().trimEnd('=')
        private fun fingerprint(cert: X509Certificate) = MessageDigest.getInstance("SHA-256").digest(cert.encoded)

        fun accepts(code: String): Boolean = parse(code) != null

        private fun parse(code: String): Invitation? {
            if (code.length !in 85..128) return null
            val parts = code.split(':')
            if (parts.size != 5 || parts[0] != "taku2" || !Wire.local(parts[1])) return null
            val port = parts[2].toIntOrNull()?.takeIf { it in 1024..65535 && it.toString() == parts[2] } ?: return null
            val pin = parts[3].decodeBase64()?.toByteArray() ?: return null
            val secret = parts[4].decodeBase64()?.toByteArray() ?: return null
            if (pin.size != 32 || encoded(pin) != parts[3] || secret.size != 24 || encoded(secret) != parts[4]) return null
            return Invitation(parts[1], port, pin, parts[4].toByteArray(Charsets.US_ASCII))
        }

        private fun clientContext(pin: ByteArray): SSLContext {
            val trust = object : X509TrustManager {
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException()
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                    val leaf = chain.firstOrNull() ?: throw CertificateException()
                    leaf.checkValidity()
                    if (!MessageDigest.isEqual(pin, fingerprint(leaf))) throw CertificateException("Unpaired device")
                }
            }
            return SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        }
    }

    private val started = AtomicBoolean()
    private val closed = AtomicReference<String?>()
    private val server = AtomicReference<ServerSocket?>()
    private val transport = AtomicReference<Socket?>()
    private val outbound = ArrayBlockingQueue<ByteArray>(32)
    /** The newest frame that may be dropped for a newer one, as a picture of a screen may. */
    private val latest = AtomicReference<ByteArray?>()
    private val streaming get() = maxFrame > MAX_FRAME
    /** Not a frame: the mark after which the link closes itself, see [closeWhenSent]. */
    private val last = ByteArray(0)
    @Volatile private var open = false

    fun listen() = launch { serve() }

    fun connect(code: String) = launch {
        val invitation = parse(code) ?: return@launch finish("invalid")
        val raw = Socket(Proxy.NO_PROXY)
        transport.set(raw)
        raw.use {
            if (closed.get() != null) return@launch
            val address = platform.resolve(invitation.ip)
            require(platform.allowed(address))
            raw.connect(InetSocketAddress(address, invitation.port), AUTH_MS)
            withTLS(raw, clientContext(invitation.pin), client = true) { socket ->
                within(raw, AUTH_MS) {
                    socket.startHandshake()
                    // Never disclose the invitation until after the leaf pin is verified.
                    write(socket, invitation.secret)
                    require(read(socket, accepted.size).contentEquals(accepted))
                }
                connected(socket)
            }
        }
    }

    /** Reject backpressure instead of queuing stale control messages indefinitely. */
    fun send(text: String): Boolean {
        if (!open || closed.get() != null || text.length !in 1..MAX_FRAME) return false
        val data = text.toByteArray(Charsets.UTF_8)
        if (data.size > MAX_FRAME) return false
        if (!outbound.offer(data)) {
            finish("disconnected")
            return false
        }
        return closed.get() == null
    }

    /** In order, like [send]. False when it could not be queued, which also ends the link. */
    fun sendBytes(data: ByteArray): Boolean {
        if (!open || closed.get() != null || data.isEmpty() || data.size > maxFrame) return false
        if (!outbound.offer(data)) {
            finish("disconnected")
            return false
        }
        return closed.get() == null
    }

    /** Replaces a frame that has not left yet. Nothing queues up behind a slow link. */
    fun offerLatest(data: ByteArray): Boolean {
        if (!open || closed.get() != null || data.isEmpty() || data.size > maxFrame) return false
        latest.set(data)
        return true
    }

    override fun close() = finish("closed")

    /** Closes once everything that was queued in order has left, so that a last answer is not lost with the link. */
    fun closeWhenSent() {
        if (!open || closed.get() != null || !outbound.offer(last)) finish("closed")
    }

    private fun launch(work: () -> Unit) {
        if (closed.get() != null || !started.compareAndSet(false, true)) return
        thread(name = "Handoff receive", isDaemon = true) {
            try {
                if (closed.get() == null) work()
            } catch (_: SocketTimeoutException) {
                finish("timeout")
            } catch (_: Exception) {
                finish("disconnected")
            } finally {
                finish("disconnected")
                events.onClosed(checkNotNull(closed.get()))
            }
        }
    }

    private fun finish(reason: String) {
        if (!closed.compareAndSet(null, reason)) return
        open = false
        runCatching { server.getAndSet(null)?.close() }
        runCatching { transport.getAndSet(null)?.close() }
        outbound.clear()
        latest.set(null)
        outbound.offer(heartbeat)
    }

    private fun serve() {
        val ip = runCatching { platform.address() }.getOrNull()
        if (ip == null || !Wire.local(ip)) return finish("unavailable")
        val identity = runCatching { platform.identity() }.getOrElse { return finish("unavailable") }
        try {
            val listener = ServerSocket()
            server.set(listener)
            listener.use {
                if (closed.get() != null) return
                val local = platform.resolve(ip)
                require(platform.allowed(local))
                listener.bind(InetSocketAddress(local, 0), 2)
                require(listener.localPort in 1024..65535)
                val secret = encoded(ByteArray(24).also(SecureRandom()::nextBytes))
                val pin = encoded(fingerprint(identity.certificate))
                val expiry = timers.schedule({ finish("timeout") }, INVITE_MS.toLong(), TimeUnit.MILLISECONDS)
                try {
                    events.onInvitation("taku2:$ip:${listener.localPort}:$pin:$secret")
                    while (closed.get() == null) {
                        val raw = listener.accept()
                        transport.set(raw)
                        raw.use {
                            if (closed.get() != null || !platform.allowed(raw.inetAddress)) return@use
                            try {
                                withTLS(raw, identity.context, client = false) { socket ->
                                    within(raw, AUTH_MS) {
                                        socket.startHandshake()
                                        require(MessageDigest.isEqual(read(socket, 32), secret.toByteArray(Charsets.US_ASCII)))
                                    }
                                    // Once authenticated, no other peer may join, even from the backlog.
                                    listener.close()
                                    server.compareAndSet(listener, null)
                                    expiry.cancel(false)
                                    if (closed.get() != null) return
                                    within(raw, AUTH_MS) { write(socket, accepted) }
                                    connected(socket)
                                }
                                return
                            } catch (failure: Exception) {
                                // A stray LAN connection cannot consume the one-use invitation.
                                if (listener.isClosed) throw failure
                            }
                        }
                        transport.compareAndSet(raw, null)
                    }
                } finally {
                    expiry.cancel(false)
                }
            }
        } finally {
            identity.remove()
        }
    }

    private inline fun withTLS(raw: Socket, context: SSLContext, client: Boolean, work: (SSLSocket) -> Unit) {
        raw.tcpNoDelay = true
        val ip = checkNotNull(raw.inetAddress.hostAddress)
        val socket = context.socketFactory.createSocket(raw, ip, raw.port, true) as SSLSocket
        try {
            socket.useClientMode = client
            socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            socket.soTimeout = AUTH_MS
            work(socket)
        } finally {
            // Interrupt blocked I/O before disposing of the native TLS resources.
            runCatching { raw.close() }
            runCatching { socket.close() }
        }
    }

    private fun connected(socket: SSLSocket) {
        if (closed.get() != null) return
        socket.soTimeout = IDLE_MS
        open = true
        events.onOpen()
        thread(name = "Handoff send", isDaemon = true) {
            try {
                var wrote = System.nanoTime()
                while (closed.get() == null) {
                    val data = if (!streaming) outbound.poll(3, TimeUnit.SECONDS) ?: heartbeat else {
                        // What must arrive goes first. A picture waits at most for one of those.
                        outbound.poll() ?: latest.getAndSet(null) ?: outbound.poll(15, TimeUnit.MILLISECONDS)
                            ?: latest.getAndSet(null)
                            ?: if (System.nanoTime() - wrote >= 3_000_000_000L) heartbeat else continue
                    }
                    if (closed.get() != null) return@thread
                    if (data === last) return@thread finish("closed")
                    within(checkNotNull(transport.get()), IDLE_MS) { write(socket, data) }
                    wrote = System.nanoTime()
                }
            } catch (_: Exception) {
                finish("disconnected")
            }
        }
        val raw = checkNotNull(transport.get())
        while (closed.get() == null) {
            val bytes = within(raw, IDLE_MS) { read(socket, maxFrame) }
            if (bytes.isNotEmpty() && closed.get() == null) events.onBytes(bytes)
        }
    }

    // Absolute deadlines bound trickle input and blocked TLS writes as well
    // as idle sockets. Close the raw socket so a TLS close cannot block.
    private inline fun <T> within(raw: Socket, ms: Int, work: () -> T): T {
        val deadline = timers.schedule({ runCatching { raw.close() }; Unit }, ms.toLong(), TimeUnit.MILLISECONDS)
        try {
            return work()
        } finally {
            deadline.cancel(false)
        }
    }

    private fun read(socket: Socket, maximum: Int): ByteArray {
        val input = DataInputStream(socket.getInputStream())
        val size = input.readInt()
        if (size !in 0..maximum) throw IOException("Invalid frame")
        return ByteArray(size).also(input::readFully)
    }

    private fun write(socket: Socket, data: ByteArray) {
        DataOutputStream(socket.getOutputStream()).apply {
            writeInt(data.size)
            write(data)
            flush()
        }
    }
}
