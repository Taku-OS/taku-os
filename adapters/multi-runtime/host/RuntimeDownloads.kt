package org.taku.acphost

import java.io.File
import java.io.IOException
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import org.json.JSONObject

/**
 * Downloads of pinned runtime files. One transfer at a time. Claude and dsh share
 * the Node and adapter archive. OpenCode and agy own independent files.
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
    private val pins: File = File("/system_ext/etc/taku-acp/downloads.txt").takeIf { it.isFile }
        ?: File("/system_ext/etc/taku-acp/opencode.txt"),
    private val cache: File,
    private val prepare: () -> Unit = {},
    private val transport: Transport = CheckedTransport(),
) {
    private data class Asset(
        val name: String, val hash: String, val size: Long, val url: URL,
        val elfHash: String = "", val elfBytes: Long = 0
    )
    private val ids = setOf("claude", "dsh", "opencode", "agy")
    // The agy pin is independent of the Node/Claude and OpenCode installation layouts.
    private val agyPins = File(pins.parentFile, "agy.txt")
    val enabled = pins.isFile || agyPins.isFile

    private fun agyAsset(): Asset? = runCatching {
        val row = agyPins.readLines().single().split(' ')
        require(row.size == 6 && row[0] == "agy.tar.gz" && isAgyUrl(row[3]))
        require(row[1].matches(HASH) && row[4].matches(HASH))
        require(row[2].toLong() in 1..1073741824L && row[5].toLong() in 64..1073741824L)
        Asset(row[0], row[1], row[2].toLong(), URL(row[3]), row[4], row[5].toLong())
    }.getOrNull()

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
            val names = all.map { it.name }
            if (pins.name == "opencode.txt") require(names == listOf("opencode"))
            else require(names == legacy || names == legacy + "opencode")
            all
        }.getOrDefault(emptyList()) + listOfNotNull(agyAsset())
    }
    private var removing = false
    private var discard = false
    private val traffic = mutableMapOf<String, Long>()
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
            "agy.tar.gz" -> id == "agy"
            else -> false
        }
    }
    private fun receipt(id: String) = File(cache, "$id.installed")
    private fun pending(id: String) = File(cache, "$id.pending")
    private fun version(id: String) = required(id).joinToString(" ") {
        if (it.elfHash.isEmpty()) it.hash else it.hash + " " + it.elfHash
    }
    private fun Asset.file() = File(cache, hash)
    private fun Asset.part() = File(cache, "$hash.part")
    private fun Asset.binary() = File(cache, "agy-$elfHash")
    private fun Asset.ready() = Files.isRegularFile(file().toPath(), LinkOption.NOFOLLOW_LINKS) && file().length() == size
    private fun Asset.present() = ready() && (elfHash.isEmpty() ||
        (Files.isRegularFile(binary().toPath(), LinkOption.NOFOLLOW_LINKS) && binary().length() == elfBytes))
    private fun Asset.verdict(): Boolean? = checked[hash]?.takeIf { it.first == file().lastModified() }?.second
    /** Bytes on the phone this asset can reuse: a checked complete file, or a partial file the server resumes. */
    private fun Asset.reusable(): Long = when {
        ready() -> if (verdict() == true) size else 0L
        hash in noResume -> 0L
        else -> part().length().coerceAtMost(size)
    }

    fun installed(id: String): Boolean = enabled && id in ids && required(id).isNotEmpty() &&
        !Files.isSymbolicLink(cache.toPath()) && Files.isRegularFile(receipt(id).toPath(), LinkOption.NOFOLLOW_LINKS) &&
        runCatching { receipt(id).readText() == version(id) }.getOrDefault(false) && required(id).all { it.present() }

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
            .put("transferredBytes", traffic[id] ?: 0L)
            .put("error", error ?: if (needed.isEmpty()) "RUNTIME_INVALID_MANIFEST" else "")
    }

    private fun discardPartial(id: String) {
        if (installed(id)) return
        remove(pending(id))
        errors.remove(id)
        for (asset in required(id)) {
            if ((ids - id).any { pending(it).exists() && asset in required(it) }) continue
            remove(asset.part())
            noResume.remove(asset.hash)
            // Only this profile owns the standalone archive. Keep shared components.
            if (asset.elfHash.isNotEmpty()) {
                remove(asset.file())
                remove(asset.binary())
                checked.remove(asset.hash)
            }
        }
    }

    @Synchronized
    fun change(id: String, action: String) {
        if (!enabled || id !in ids || required(id).isEmpty()) throw IOException("RUNTIME_DOWNLOAD_UNAVAILABLE")
        if (Files.isSymbolicLink(cache.toPath())) throw IOException("RUNTIME_STORAGE_ERROR")
        if (action == "cancelInstall" || action == "cancelDownload") {
            if (action == "cancelDownload" && id != "agy") throw IOException("UNSUPPORTED_RUNTIME_ACTION")
            if (working == id && !removing) {
                if (action == "cancelDownload") discard = true
                cancelled = true
            } else if (action == "cancelDownload" && working != id) discardPartial(id)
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
                if (asset.elfHash.isNotEmpty()) remove(asset.binary())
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
        if (cache.usableSpace < allowance + required(id).sumOf { it.elfBytes }) throw IOException("RUNTIME_STORAGE_ERROR")
        if (Files.isSymbolicLink(pending(id).toPath())) throw IOException("RUNTIME_STORAGE_ERROR")
        pending(id).writeText(version(id))
        traffic[id] = 0L
        discard = false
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
                    allowance -= download(id, asset, allowance - files.drop(index + 1).sumOf { it.size - it.reusable() })
                }
                checkCancelled()
                if (files.any { it.name == "modules.tar.gz" }) prepare()
                for (asset in files) if (asset.elfHash.isNotEmpty()) {
                    extractAgy(asset.file(), asset.binary(), asset.elfHash, asset.elfBytes, ::checkCancelled)
                }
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
                synchronized(this) {
                    if (discard) runCatching { discardPartial(id) }.onFailure { errors[id] = "RUNTIME_STORAGE_ERROR" }
                    working = null
                }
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
        if (working != null || assets.isEmpty() || !cache.isDirectory || Files.isSymbolicLink(cache.toPath())) return
        // One invalid manifest must not cause cleanup of the other profiles'
        // receipts and downloads. Only reclaim after reading all present pins.
        if (pins.isFile && assets.none { it.elfHash.isEmpty() } ||
            agyPins.isFile && assets.none { it.elfHash.isNotEmpty() }) return
        reconciled = true
        val keep = assets.flatMap { listOf(it.hash, "${it.hash}.part", it.binary().name) }.toSet()
        for (id in ids) for (file in listOf(receipt(id), pending(id))) {
            if (file.isFile && runCatching { file.readText() }.getOrNull() != version(id)) remove(file)
        }
        for (file in cache.listFiles().orEmpty()) {
            if ((file.name.matches(HASH) || file.name.matches(PART) || file.name.matches(AGY_BINARY) ||
                    (file.name.startsWith(".agy-") && file.name.endsWith(".tmp"))) && file.name !in keep) {
                remove(file)
                checked.remove(file.name.removeSuffix(".part"))
                noResume.remove(file.name.removeSuffix(".part"))
            }
        }
        val modules = File(cache, "modules")
        if (Files.isSymbolicLink(modules.toPath()) || !modules.isDirectory) return
        val current = assets.firstOrNull { it.name == "modules.tar.gz" }?.hash ?: return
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
    private fun download(id: String, asset: Asset, allowance: Long): Long {
        if (asset.hash in noResume) remove(asset.part())
        val previous = synchronized(this) { traffic.getValue(id) }
        val transferred = transferPinned(
            RuntimeFile(asset.name, asset.size, asset.hash, asset.url), asset.part(), asset.file(),
            transport, allowance, digest = { digest(it) },
            onIgnoredRange = { synchronized(this) { noResume += asset.hash } }, checkpoint = ::checkCancelled,
        ) { received, _ -> synchronized(this) { traffic[id] = previous + received } }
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
        val AGY_BINARY = Regex("agy-[a-f0-9]{64}")
        val PART = Regex("[a-f0-9]{64}\\.part")
    }
}
