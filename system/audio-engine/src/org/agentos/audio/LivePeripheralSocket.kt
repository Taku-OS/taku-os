// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Where the board listens and the pairing token it expects. */
internal data class LivePeripheralConfig(val host: String, val port: Int, val path: String, val token: String) {
    companion object {
        const val DEFAULT_PORT = 8765
        /** Bring-up default until pairing is stored with the Live settings. */
        const val DEMO_TOKEN = "taku-live-demo"

        /** Null when no board is configured. A value that is set but unusable throws, so it is never silently ignored. */
        fun parse(url: String?, token: String?): LivePeripheralConfig? {
            val text = url?.trim().orEmpty()
            if(text.isEmpty()) return null
            val uri = runCatching { URI(text) }.getOrNull()
            val host = uri?.host
            val secret = token?.trim().orEmpty().ifEmpty { DEMO_TOKEN }
            if(uri == null || uri.scheme != "ws" || host.isNullOrEmpty() || uri.userInfo != null || uri.query != null ||
                secret.length > 256 || secret.any { it <= ' ' || it > '~' })
                throw AudioFailure("PERIPHERAL_UNAVAILABLE", "The Live peripheral address or token is not valid")
            return LivePeripheralConfig(host, if(uri.port > 0) uri.port else DEFAULT_PORT,
                uri.rawPath.orEmpty().ifEmpty { LivePeripheralProtocol.PATH }, secret)
        }
    }
}

/**
 * The WebSocket client side of the peripheral link, over a plain TCP socket. The board is a
 * device on the local network that serves `ws://`; the engine's HTTP stack refuses cleartext to
 * every host, and stays that way, so this one link carries its own minimal RFC 6455 framing.
 * [read] is for one reader thread; the send methods may be called from any thread.
 */
internal class LivePeripheralSocket private constructor(private val socket: Socket, private val input: DataInputStream,
                                                        private val output: OutputStream) {
    sealed interface Message {
        class Text(val text: String) : Message
        class Binary(val bytes: ByteArray) : Message
    }

    private val random = SecureRandom()
    private val writeLock = Any()

    fun sendText(text: String) = write(OP_TEXT, text.toByteArray(Charsets.UTF_8))
    fun sendBinary(bytes: ByteArray) = write(OP_BINARY, bytes)

    /** Blocks for the next message, answering pings on the way; null once the board closed the link. */
    fun read(timeoutMs: Int = 0): Message? {
        socket.soTimeout = timeoutMs
        var opcode = 0
        var assembled: ByteArrayOutputStream? = null
        while(true) {
            val first = input.readUnsignedByte()
            val second = input.readUnsignedByte()
            val code = first and 0x0f
            var length = (second and 0x7f).toLong()
            if(length == 126L) length = input.readUnsignedShort().toLong() else if(length == 127L) length = input.readLong()
            if(length < 0 || length > MAX_MESSAGE) throw IOException("Peripheral frame is too large")
            val mask = if(second and 0x80 != 0) ByteArray(4).also(input::readFully) else null
            val payload = ByteArray(length.toInt()).also(input::readFully)
            if(mask != null) for(i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            when(code) {
                OP_CLOSE -> { runCatching { write(OP_CLOSE, payload.copyOf(minOf(payload.size, 2))) }; return null }
                OP_PING -> write(OP_PONG, payload)
                OP_PONG -> Unit
                OP_TEXT, OP_BINARY, OP_CONTINUATION -> {
                    if(code != OP_CONTINUATION) { opcode = code; assembled = null }
                    else if(opcode == 0) throw IOException("Peripheral continuation without a message")
                    val whole = if(first and 0x80 != 0 && assembled == null) payload else {
                        val buffer = assembled ?: ByteArrayOutputStream().also { assembled = it }
                        if(buffer.size() + payload.size > MAX_MESSAGE) throw IOException("Peripheral message is too large")
                        buffer.write(payload)
                        if(first and 0x80 == 0) continue
                        buffer.toByteArray()
                    }
                    return if(opcode == OP_TEXT) Message.Text(String(whole, Charsets.UTF_8)) else Message.Binary(whole)
                }
                else -> throw IOException("Peripheral frame type is unsupported")
            }
        }
    }

    private fun write(opcode: Int, payload: ByteArray) {
        val header = ByteArrayOutputStream(14)
        header.write(0x80 or opcode)
        when {
            payload.size < 126 -> header.write(0x80 or payload.size)
            payload.size < 65536 -> { header.write(0x80 or 126); header.write(payload.size ushr 8); header.write(payload.size) }
            else -> { header.write(0x80 or 127); for(shift in 56 downTo 0 step 8) header.write((payload.size.toLong() ushr shift).toInt()) }
        }
        val mask = ByteArray(4).also(random::nextBytes)
        header.write(mask)
        val masked = ByteArray(payload.size) { (payload[it].toInt() xor mask[it and 3].toInt()).toByte() }
        synchronized(writeLock) { output.write(header.toByteArray()); output.write(masked); output.flush() }
    }

    /** Safe from any thread; a blocked [read] or send ends with an [IOException]. */
    fun close() { runCatching { socket.close() } }

    companion object {
        private const val OP_CONTINUATION = 0
        private const val OP_TEXT = 1
        private const val OP_BINARY = 2
        private const val OP_CLOSE = 8
        private const val OP_PING = 9
        private const val OP_PONG = 10
        private const val MAX_MESSAGE = 4L * 1024 * 1024
        private const val ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        /** Connects and completes the handshake; every failure is an [AudioFailure] with a peripheral code. */
        fun connect(config: LivePeripheralConfig, timeoutMs: Int): LivePeripheralSocket {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(config.host, config.port), timeoutMs)
                socket.soTimeout = timeoutMs
                val key = Base64.getEncoder().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
                val output = socket.getOutputStream()
                output.write(("GET ${config.path} HTTP/1.1\r\nHost: ${config.host}:${config.port}\r\nUpgrade: websocket\r\n" +
                    "Connection: Upgrade\r\nSec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n" +
                    "Sec-WebSocket-Protocol: ${LivePeripheralProtocol.SUBPROTOCOL}\r\nAuthorization: Bearer ${config.token}\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII))
                output.flush()
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val head = StringBuilder()
                while(!head.endsWith("\r\n\r\n")) {
                    if(head.length > 8192) throw IOException("Peripheral handshake is too large")
                    head.append(input.readUnsignedByte().toChar())
                }
                val lines = head.toString().split("\r\n")
                val status = lines[0].split(' ').getOrNull(1)?.toIntOrNull() ?: 0
                if(status == 401 || status == 403) throw AudioFailure("PERIPHERAL_REJECTED", "The Live peripheral refused the pairing token")
                val headers = lines.drop(1).mapNotNull { line ->
                    line.indexOf(':').takeIf { it > 0 }?.let { line.substring(0, it).trim().lowercase() to line.substring(it + 1).trim() }
                }.toMap()
                val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + ACCEPT_GUID).toByteArray(Charsets.US_ASCII)))
                if(status != 101 || headers["sec-websocket-accept"] != accept || headers["sec-websocket-protocol"] != LivePeripheralProtocol.SUBPROTOCOL)
                    throw AudioFailure("PERIPHERAL_UNAVAILABLE", "The address did not answer as a Live peripheral (HTTP $status)")
                return LivePeripheralSocket(socket, input, output)
            } catch(error: Exception) {
                runCatching { socket.close() }
                throw error as? AudioFailure ?: AudioFailure("PERIPHERAL_UNAVAILABLE", "The Live peripheral could not be reached (${error.javaClass.simpleName})")
            }
        }
    }
}
