package org.taku.acphost

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.json.JSONObject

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
 * HTTPS to an address this class checked. The host is resolved once and every answer must be
 * public ([AddressPolicy]); a mixed answer is refused before connecting. The socket connects to
 * one of those checked addresses, and TLS still verifies the certificate against the host name
 * (SNI, HTTPS endpoint identification and the platform hostname verifier), so no second lookup
 * can move the connection elsewhere.
 */
internal class CheckedTransport(
    private val resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val connect: (InetAddress, Int) -> Socket = { address, port ->
        Socket().apply { connect(InetSocketAddress(address, port), 15000) }
    },
    private val secure: (Socket, String, Int) -> Socket = ::tls,
) : Transport {
    override fun get(url: URL, offset: Long): Response {
        if (url.protocol != "https" || url.userInfo != null || url.host.isNullOrEmpty()) throw IOException("RUNTIME_DOWNLOAD_FAILED")
        val host = url.host
        val port = if (url.port == -1) 443 else url.port
        val addresses = try { resolve(host) } catch (_: IOException) { throw IOException("RUNTIME_DOWNLOAD_FAILED") }
        if (addresses.isEmpty() || addresses.any { !AddressPolicy.isPublic(it) }) throw IOException("RUNTIME_ADDRESS_REFUSED")
        var raw: Socket? = null
        for (address in addresses) {
            raw = runCatching { connect(address, port) }.getOrNull()
            if (raw != null) break
        }
        val socket = try {
            secure(raw ?: throw IOException("RUNTIME_DOWNLOAD_FAILED"), host, port).apply { soTimeout = 20000 }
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
            ssl.startHandshake()
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                ssl.close()
                throw IOException("RUNTIME_DOWNLOAD_FAILED")
            }
            return ssl
        }
    }
}

/**
 * Downloads of the pinned runtime files. One transfer at a time: both profiles own the same Node
 * and adapter archive.
 *
 * Cost: a complete local file counts as reusable only after its digest was checked, so `status`
 * reports `costConfirmed=false` (state `checking`) while that runs. An install never transfers
 * more than the remaining bytes quoted when it started; needing more (a local file turned out
 * invalid, or the server answered a resume with the whole object) pauses it with
 * `RUNTIME_COST_CHANGED` and the new quote.
 *
 * Storage: whatever the current pins no longer name is reclaimed when idle ([reconcile]).
 */
internal class RuntimeDownloads(
    private val pins: File = File("/system_ext/etc/taku-acp/downloads.txt"),
    private val cache: File,
    private val prepare: () -> Unit = {},
    private val transport: Transport = CheckedTransport(),
) {
    private data class Asset(val name: String, val hash: String, val size: Long, val url: URL)
    private val ids = setOf("claude", "dsh", "opencode")
    val enabled = pins.isFile
    private val assets by lazy {
        runCatching {
            val all = pins.readLines().map { row ->
                val (name, hash, bytes, address) = row.split(' ')
                val url = URL(address)
                require(hash.matches(HASH) && bytes.toLong() in 1..1073741824L)
                require(if (name == "claude") address.startsWith("https://downloads.claude.ai/")
                    else address == "https://nightly.taku.ai/runtimes/sha256/$hash/$name")
                Asset(name, hash, bytes.toLong(), url)
            }
            val legacy = listOf("node", "modules.tar.gz", "claude")
            require(all.map { it.name } in listOf(legacy, legacy + "opencode"))
            all
        }.getOrDefault(emptyList())
    }
    private var removing = false
    @Volatile private var working: String? = null
    @Volatile private var cancelled = false
    private val errors = mutableMapOf<String, String>()
    /** Complete files checked against their pin, by hash: the file's modification time then, and whether it matched. */
    private val checked = mutableMapOf<String, Pair<Long, Boolean>>()
    /** Hashes whose server answered a resume with the whole object: their partial bytes are not reusable. */
    private val noResume = mutableSetOf<String>()
    private var reconciled = false

    private fun required(id: String) = assets.filter {
        when (it.name) {
            "node", "modules.tar.gz" -> id == "claude" || id == "dsh"
            "claude", "opencode" -> id == it.name
            else -> false
        }
    }
    private fun receipt(id: String) = File(cache, "$id.installed")
    private fun pending(id: String) = File(cache, "$id.pending")
    private fun version(id: String) = required(id).joinToString(" ") { it.hash }
    private fun Asset.file() = File(cache, hash)
    private fun Asset.part() = File(cache, "$hash.part")
    private fun Asset.ready() = file().isFile && file().length() == size
    private fun Asset.verdict(): Boolean? = checked[hash]?.takeIf { it.first == file().lastModified() }?.second
    /** Bytes on the phone this asset can reuse: a checked complete file, or a partial file the server resumes. */
    private fun Asset.reusable(): Long = when {
        ready() -> if (verdict() == true) size else 0L
        hash in noResume -> 0L
        else -> part().length().coerceAtMost(size)
    }

    fun installed(id: String): Boolean = enabled && id in ids && required(id).isNotEmpty() &&
        runCatching { receipt(id).readText() == version(id) }.getOrDefault(false) && required(id).all { it.ready() }

    @Synchronized
    fun status(id: String): JSONObject {
        if (!reconciled) runCatching { reconcile() }
        val needed = required(id)
        val done = installed(id)
        val unchecked = if (done) emptyList() else needed.filter { it.ready() && it.verdict() == null }
        if (working == null && unchecked.isNotEmpty()) verifyInBackground(unchecked)
        val total = needed.sumOf { it.size }
        val bytes = if (done) total else needed.sumOf { it.reusable() }
        val error = errors[id]
        val state = when {
            needed.isEmpty() -> "unavailable"
            working == id && removing -> "removing"
            working == id -> if (cancelled) "pausing" else "downloading"
            error == "RUNTIME_COST_CHANGED" -> "paused"
            error != null -> "failed"
            done -> "installed"
            unchecked.isNotEmpty() -> "checking"
            pending(id).isFile -> "paused"
            else -> "available"
        }
        return JSONObject().put("state", state).put("totalBytes", total).put("downloadedBytes", bytes)
            .put("remainingBytes", total - bytes).put("busy", working != null && working != VERIFYING)
            .put("costConfirmed", unchecked.isEmpty())
            .put("error", error ?: if (needed.isEmpty()) "RUNTIME_INVALID_MANIFEST" else "")
    }

    @Synchronized
    fun change(id: String, action: String) {
        if (!enabled || id !in ids || required(id).isEmpty()) throw IOException("RUNTIME_DOWNLOAD_UNAVAILABLE")
        if (action == "cancelInstall") {
            if (working == id) cancelled = true
            return
        }
        // A background check may run on: the install checks its files itself.
        if (working != null && working != VERIFYING) throw IOException("RUNTIME_DOWNLOAD_BUSY")
        if (working == null) reconcile()
        errors.remove(id)
        if (action == "uninstall") {
            remove(receipt(id))
            remove(pending(id))
            val keep = (ids - id).filter { installed(it) || pending(it).isFile }.flatMap(::required).toSet()
            val removed = required(id) - keep
            for (asset in removed) {
                remove(asset.file())
                remove(asset.part())
                checked.remove(asset.hash)
                noResume.remove(asset.hash)
            }
            if (removed.any { it.name == "modules.tar.gz" }) {
                removing = true
                working = id
                kotlin.concurrent.thread(name = "acp-clean", isDaemon = true) {
                    try {
                        deleteTree(File(cache, "modules"))
                    } catch (_: Exception) {
                        synchronized(this) { errors[id] = "RUNTIME_STORAGE_ERROR" }
                    } finally {
                        synchronized(this) { removing = false; working = null }
                    }
                }
            }
            return
        }
        if (action != "install") throw IOException("UNSUPPORTED_RUNTIME_ACTION")
        if (installed(id)) return
        if (!cache.isDirectory && !cache.mkdirs()) throw IOException("RUNTIME_STORAGE_ERROR")
        // The quote the user accepted. Unchecked complete files are counted as needed.
        var allowance = required(id).sumOf { it.size - it.reusable() }
        pending(id).writeText(version(id))
        working = id
        cancelled = false
        kotlin.concurrent.thread(name = "acp-install", isDaemon = true) {
            try {
                val files = required(id)
                for ((index, asset) in files.withIndex()) {
                    checkCancelled()
                    if (asset.ready()) {
                        val stamp = asset.file().lastModified()
                        val valid = digest(asset.file()) == asset.hash
                        synchronized(this) { checked[asset.hash] = stamp to valid }
                        if (valid) continue
                        remove(asset.file())
                    }
                    // This file's share of the quote: what the files after it still need comes off first.
                    allowance -= download(asset, allowance - files.drop(index + 1).sumOf { it.size - it.reusable() })
                }
                checkCancelled()
                if (files.any { it.name == "modules.tar.gz" }) prepare()
                synchronized(this) {
                    checkCancelled()
                    if (!pending(id).renameTo(receipt(id))) throw IOException("RUNTIME_STORAGE_ERROR")
                }
            } catch (e: Exception) {
                synchronized(this) {
                    if (!cancelled) errors[id] = when (e.message) {
                        "RUNTIME_STORAGE_ERROR", "RUNTIME_INTEGRITY_FAILED", "RUNTIME_COST_CHANGED", "RUNTIME_ADDRESS_REFUSED" -> e.message!!
                        else -> "RUNTIME_DOWNLOAD_FAILED"
                    }
                }
            } finally {
                synchronized(this) { working = null }
            }
        }
    }

    @Synchronized
    fun invalidate(id: String) {
        remove(receipt(id))
        errors[id] = "RUNTIME_INTEGRITY_FAILED"
    }

    /**
     * Removes what the current pins no longer name: files and partial files of other hashes,
     * receipts and pending installs of another version, extracted trees of another archive and
     * abandoned extraction stages. Files of the current pins stay, whichever runtime uses them;
     * account homes live outside this cache. Links are removed, never followed.
     */
    @Synchronized
    fun reconcile() {
        if (working != null || assets.isEmpty() || !cache.isDirectory) return
        reconciled = true
        val keep = assets.flatMap { listOf(it.hash, "${it.hash}.part") }.toSet()
        for (id in ids) for (file in listOf(receipt(id), pending(id))) {
            if (file.isFile && runCatching { file.readText() }.getOrNull() != version(id)) remove(file)
        }
        for (file in cache.listFiles().orEmpty()) {
            if ((file.name.matches(HASH) || file.name.matches(PART)) && file.name !in keep) {
                remove(file)
                checked.remove(file.name.removeSuffix(".part"))
                noResume.remove(file.name.removeSuffix(".part"))
            }
        }
        val modules = File(cache, "modules")
        if (Files.isSymbolicLink(modules.toPath()) || !modules.isDirectory) return
        val current = assets.first { it.name == "modules.tar.gz" }.hash
        val stale = System.currentTimeMillis() - STAGE_AGE_MS
        for (tree in modules.listFiles().orEmpty()) {
            // A recent stage may belong to an extraction in progress (taku-prepare-acp).
            if (tree.name == current || (tree.name.startsWith(".install.") && tree.lastModified() > stale)) continue
            deleteTree(tree)
        }
    }

    private fun verifyInBackground(files: List<Asset>) {
        working = VERIFYING
        kotlin.concurrent.thread(name = "acp-verify", isDaemon = true) {
            try {
                for (asset in files) {
                    val stamp = asset.file().lastModified()
                    val valid = runCatching { digest(asset.file(), cancellable = false) == asset.hash }.getOrDefault(false)
                    synchronized(this) { checked[asset.hash] = stamp to valid }
                }
            } finally {
                synchronized(this) { if (working == VERIFYING) working = null }
            }
        }
    }

    private fun deleteTree(root: File) {
        val path = root.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        // Files.walk does not follow links: a link is deleted, never what it points to.
        Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
    }

    private fun remove(file: File) {
        if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS) && !file.delete()) throw IOException("RUNTIME_STORAGE_ERROR")
    }

    private fun checkCancelled() {
        if (cancelled) throw IOException("CANCELLED")
    }

    private fun digest(file: File, cancellable: Boolean = true): String {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                if (cancellable) checkCancelled()
                val n = input.read(buf)
                if (n < 0) break
                sha.update(buf, 0, n)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    /** Downloads [asset], transferring at most [allowance] bytes; returns the bytes transferred. */
    private fun download(asset: Asset, allowance: Long): Long {
        val part = asset.part()
        if (part.length() > asset.size || asset.hash in noResume) remove(part)
        var transferred = 0L
        if (part.length() < asset.size) {
            val offset = part.length()
            if (asset.size - offset > allowance) throw IOException("RUNTIME_COST_CHANGED")
            transport.get(asset.url, offset).use { response ->
                val append = when (response.code) {
                    200 -> {
                        // The server ignored Range and sends the whole object, which the quote may not cover.
                        if (offset > 0) {
                            synchronized(this) { noResume += asset.hash }
                            if (asset.size > allowance) throw IOException("RUNTIME_COST_CHANGED")
                        }
                        false
                    }
                    206 -> {
                        if (offset == 0L || response.header("Content-Range") != "bytes $offset-${asset.size - 1}/${asset.size}") {
                            remove(part)
                            throw IOException("RUNTIME_INTEGRITY_FAILED")
                        }
                        true
                    }
                    else -> throw IOException("RUNTIME_DOWNLOAD_FAILED")
                }
                var left = asset.size - if (append) offset else 0L
                if (response.header("Content-Length")?.toLongOrNull() != left) {
                    remove(part)
                    throw IOException("RUNTIME_INTEGRITY_FAILED")
                }
                if (cache.usableSpace < left) throw IOException("RUNTIME_STORAGE_ERROR")
                FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        checkCancelled()
                        val count = response.body.read(buf)
                        if (count < 0) break
                        if (count > left) {
                            remove(part)
                            throw IOException("RUNTIME_INTEGRITY_FAILED")
                        }
                        out.write(buf, 0, count)
                        left -= count
                        transferred += count
                    }
                    if (left != 0L) throw IOException("RUNTIME_DOWNLOAD_FAILED")
                    out.fd.sync()
                }
            }
        }
        if (digest(part) != asset.hash) {
            remove(part)
            throw IOException("RUNTIME_INTEGRITY_FAILED")
        }
        if (!part.setReadOnly() || !part.renameTo(asset.file())) throw IOException("RUNTIME_STORAGE_ERROR")
        synchronized(this) {
            checked[asset.hash] = asset.file().lastModified() to true
            noResume -= asset.hash
        }
        return transferred
    }

    private companion object {
        const val VERIFYING = "#verify"
        const val STAGE_AGE_MS = 60 * 60 * 1000L
        val HASH = Regex("[a-f0-9]{64}")
        val PART = Regex("[a-f0-9]{64}\\.part")
    }
}
