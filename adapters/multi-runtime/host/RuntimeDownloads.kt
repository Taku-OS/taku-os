package org.taku.acphost

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import org.json.JSONObject

/** One transfer at a time: both profiles own the same Node and adapter archive. */
internal class RuntimeDownloads(
    private val pins: File = File("/system_ext/etc/taku-acp/downloads.txt"),
    private val cache: File,
    private val prepare: () -> Unit = {},
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    private data class Asset(val name: String, val hash: String, val size: Long, val url: URL)
    private val ids = setOf("claude", "dsh")
    val enabled = pins.isFile
    private val assets by lazy {
        runCatching {
            val all = pins.readLines().map { row ->
                val (name, hash, bytes, address) = row.split(' ')
                val url = URL(address)
                require(hash.matches(Regex("[a-f0-9]{64}")) && bytes.toLong() in 1..1073741824L)
                require(if (name == "claude") address.startsWith("https://downloads.claude.ai/")
                    else address == "https://nightly.taku.ai/runtimes/sha256/$hash/$name")
                Asset(name, hash, bytes.toLong(), url)
            }
            require(all.map { it.name } == listOf("node", "modules.tar.gz", "claude"))
            all
        }.getOrDefault(emptyList())
    }
    private var removing = false
    private var working: String? = null
    @Volatile private var cancelled = false
    private val errors = mutableMapOf<String, String>()

    private fun required(id: String) = assets.filter { id == "claude" || it.name != "claude" }
    private fun receipt(id: String) = File(cache, "$id.installed")
    private fun version(id: String) = required(id).joinToString(" ") { it.hash }
    private fun Asset.file() = File(cache, hash)
    private fun Asset.part() = File(cache, "$hash.part")
    private fun Asset.ready() = file().isFile && file().length() == size
    private fun Asset.bytes() = if (ready()) size else part().length().coerceAtMost(size)

    fun installed(id: String): Boolean = enabled && id in ids && assets.isNotEmpty() &&
        runCatching { receipt(id).readText() == version(id) }.getOrDefault(false) && required(id).all { it.ready() }

    @Synchronized
    fun status(id: String): JSONObject {
        val needed = required(id)
        val total = needed.sumOf { it.size }
        val bytes = needed.sumOf { it.bytes() }
        val state = when {
            assets.isEmpty() -> "unavailable"
            working == id && removing -> "removing"
            working == id -> if (cancelled) "pausing" else "downloading"
            errors.containsKey(id) -> "failed"
            installed(id) -> "installed"
            File(cache, "$id.pending").isFile -> "paused"
            else -> "available"
        }
        return JSONObject().put("state", state).put("totalBytes", total).put("downloadedBytes", bytes)
            .put("remainingBytes", total - bytes).put("busy", working != null)
            .put("error", errors[id] ?: if (assets.isEmpty()) "RUNTIME_INVALID_MANIFEST" else "")
    }

    @Synchronized
    fun change(id: String, action: String) {
        if (!enabled || id !in ids || assets.isEmpty()) throw IOException("RUNTIME_DOWNLOAD_UNAVAILABLE")
        if (action == "cancelInstall") {
            if (working == id) cancelled = true
            return
        }
        if (working != null) throw IOException("RUNTIME_DOWNLOAD_BUSY")
        errors.remove(id)
        if (action == "uninstall") {
            remove(receipt(id))
            remove(File(cache, "$id.pending"))
            val other = ids.first { it != id }
            val keep = if (installed(other) || File(cache, "$other.pending").isFile) required(other) else emptyList()
            for (asset in required(id) - keep.toSet()) {
                remove(asset.file())
                remove(asset.part())
            }
            if (keep.isEmpty()) {
                removing = true
                working = id
                kotlin.concurrent.thread(name = "acp-clean", isDaemon = true) {
                    try {
                        val modules = File(cache, "modules").toPath()
                        if (java.nio.file.Files.exists(modules)) {
                            // Never follow the ROM native-addon links.
                            java.nio.file.Files.walk(modules).use { paths ->
                                paths.sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.delete(it) }
                            }
                        }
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
        File(cache, "$id.pending").writeText(version(id))
        working = id
        cancelled = false
        kotlin.concurrent.thread(name = "acp-install", isDaemon = true) {
            try {
                for (asset in required(id)) {
                    checkCancelled()
                    if (asset.ready() && digest(asset.file()) == asset.hash) continue
                    remove(asset.file())
                    download(asset)
                }
                checkCancelled()
                prepare()
                synchronized(this) {
                    checkCancelled()
                    if (!File(cache, "$id.pending").renameTo(receipt(id))) throw IOException("RUNTIME_STORAGE_ERROR")
                }
            } catch (e: Exception) {
                synchronized(this) {
                    if (!cancelled) errors[id] = when (e.message) {
                        "RUNTIME_STORAGE_ERROR", "RUNTIME_INTEGRITY_FAILED" -> e.message!!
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

    private fun remove(file: File) {
        if (file.exists() && !file.delete()) throw IOException("RUNTIME_STORAGE_ERROR")
    }

    private fun checkCancelled() {
        if (cancelled) throw IOException("CANCELLED")
    }

    private fun digest(file: File): String {
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                checkCancelled()
                val n = input.read(buf)
                if (n < 0) break
                sha.update(buf, 0, n)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    private fun download(asset: Asset) {
        val part = asset.part()
        if (part.length() > asset.size) remove(part)
        if (part.length() < asset.size) {
            val offset = part.length()
            val conn = open(asset.url)
            try {
                conn.connectTimeout = 15000
                conn.readTimeout = 20000
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) conn.setRequestProperty("Range", "bytes=$offset-")
                val append = when (conn.responseCode) {
                    200 -> false // A server may ignore Range and return the full object.
                    206 -> {
                        if (conn.getHeaderField("Content-Range") != "bytes $offset-${asset.size - 1}/${asset.size}") {
                            remove(part)
                            throw IOException("RUNTIME_INTEGRITY_FAILED")
                        }
                        true
                    }
                    else -> throw IOException("RUNTIME_DOWNLOAD_FAILED")
                }
                var left = asset.size - if (append) offset else 0L
                if (cache.usableSpace < left) throw IOException("RUNTIME_STORAGE_ERROR")
                conn.inputStream.use { input ->
                    FileOutputStream(part, append).use { out ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            checkCancelled()
                            val count = input.read(buf)
                            if (count < 0) break
                            if (count > left) {
                                remove(part)
                                throw IOException("RUNTIME_INTEGRITY_FAILED")
                            }
                            out.write(buf, 0, count)
                            left -= count
                        }
                        if (left != 0L) throw IOException("RUNTIME_DOWNLOAD_FAILED")
                        out.fd.sync()
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
        if (digest(part) != asset.hash) {
            remove(part)
            throw IOException("RUNTIME_INTEGRITY_FAILED")
        }
        if (!part.setReadOnly() || !part.renameTo(asset.file())) throw IOException("RUNTIME_STORAGE_ERROR")
    }

}
