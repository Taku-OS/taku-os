package org.taku.acphost

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import org.json.JSONObject

internal fun deleteTree(dir: File) {
    if (!Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
    Files.walk(dir.toPath()).use { entries ->
        entries.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}

/** Only fixed names from RuntimeChannel reach this store. No account homes live below it. */
internal class RuntimeSlots(
    private val root: File,
    private val transport: Transport = CheckedTransport(),
    private val system: File = File("/system_ext"),
    private val probe: (File, Release) -> Unit = ::probeRuntime,
    private val free: (File) -> Long = { it.usableSpace },
) {
    private fun parent(id: String): File {
        require(id in runtimeIds)
        val dir = File(root, id)
        if (Files.isSymbolicLink(root.toPath()) || Files.isSymbolicLink(dir.toPath())) updateError("INTEGRITY_FAILED")
        return dir
    }

    fun prune(id: String, retain: Set<String>) {
        parent(id).listFiles()?.filter { it.name !in retain }?.forEach(::deleteTree)
    }

    fun compatible(release: Release) = release.compatible && release.romFiles.all { (name, digest) ->
        val file = File(system, name)
        file.isFile && file.sha256() == digest
    }

    fun prepare(release: Release, progress: (Long) -> Unit) {
        if (!compatible(release)) updateError("UPDATE_COMPATIBILITY")
        val dir = parent(release.id)
        if (!dir.mkdirs() && !dir.isDirectory) updateError("STORAGE_ERROR")
        val slot = File(dir, release.slot)
        val stage = File(dir, ".staging")
        deleteTree(stage)
        // Never publish the folder while a file is still being written. Extraction can
        // require more space than the transfer, so also handle ENOSPC on actual writes.
        if (free(dir) < release.bytes + 32L * 1024 * 1024 || !stage.mkdir()) updateError("STORAGE_ERROR")
        try {
            var done = 0L
            val started = System.nanoTime()
            for (file in release.files) {
                val output = File(stage, file.name)
                val digest = MessageDigest.getInstance("SHA-256")
                transport.get(file.url, 0).use { response ->
                    if (response.code != 200) updateError("DOWNLOAD_FAILED")
                    if (response.header("content-length")?.toLongOrNull() != file.size) updateError("INTEGRITY_FAILED")
                    val buffer = ByteArray(65536)
                    var left = file.size
                    save(output) { out ->
                        while (left > 0) {
                            if (System.nanoTime() - started > TimeUnit.HOURS.toNanos(2)) updateError("DOWNLOAD_FAILED")
                            val n = try { response.body.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()) }
                                catch (_: IOException) { updateError("DOWNLOAD_FAILED") }
                            if (n <= 0) updateError("DOWNLOAD_FAILED")
                            digest.update(buffer, 0, n)
                            out.write(buffer, 0, n)
                            left -= n
                            done += n
                            progress(done)
                        }
                        if (response.body.read() != -1) updateError("INTEGRITY_FAILED")
                    }
                }
                if (digest.digest().hex() != file.digest) updateError("INTEGRITY_FAILED")
            }
            // No executable bit, extraction or child process before the entire set is verified.
            if (!release.layout.acp) {
                for (file in release.files) {
                    val binary = File(stage, file.name)
                    if (!binary.setExecutable(true, true)) updateError("STORAGE_ERROR")
                    // Never relax Android policy to accommodate a release. This ROM must
                    // support the launch path, which is exercised again in the probe.
                    if (!binary.canExecute()) updateError("UPDATE_COMPATIBILITY")
                }
            } else if (release.layout.modules) {
                val modules = File(stage, "modules")
                if (!modules.mkdir()) updateError("STORAGE_ERROR")
                if (!command("/system/bin/tar", "-xozf", File(stage, "modules.tar.gz").path, "-C", modules.path))
                    updateError(if (free(dir) < 16777216) "STORAGE_ERROR" else "INTEGRITY_FAILED")
            }
            deleteTree(slot)
            Files.move(stage.toPath(), slot.toPath(), StandardCopyOption.ATOMIC_MOVE)
            try {
                verify(release)
                probe(slot, release)
            } catch (error: Exception) {
                deleteTree(slot)
                throw error
            }
        } finally {
            deleteTree(stage)
        }
    }

    fun verify(release: Release): File {
        val slot = File(parent(release.id), release.slot)
        if (!compatible(release)) updateError("UPDATE_COMPATIBILITY")
        if (Files.isSymbolicLink(slot.toPath())) updateError("INTEGRITY_FAILED")
        for (file in release.files) {
            val path = File(slot, file.name)
            if (!Files.isRegularFile(path.toPath(), LinkOption.NOFOLLOW_LINKS) || path.length() != file.size ||
                path.sha256() != file.digest) updateError("INTEGRITY_FAILED")
        }
        if (release.layout.modules && !command(File(system, "bin/taku-acp-verify-tree").path,
                File(slot, "modules").path, release.tree)) updateError("INTEGRITY_FAILED")
        return slot
    }

    private fun command(vararg args: String): Boolean {
        val process = ProcessBuilder(*args).redirectError(File("/dev/null")).start()
        return try {
            process.waitFor(120, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun save(file: File, write: (FileOutputStream) -> Unit) {
        try {
            FileOutputStream(file).use {
                write(it)
                it.fd.sync()
            }
            if (!file.setReadOnly()) updateError("STORAGE_ERROR")
        } catch (e: IOException) {
            if (e.message?.startsWith("RUNTIME_") == true) throw e
            updateError("STORAGE_ERROR")
        }
    }
}

internal fun ProcessBuilder.useSlot(release: Release, slot: File) {
    val env = environment()
    env["TAKU_RUNTIME_SLOT"] = slot.name
    env["TAKU_RUNTIME_ID"] = release.id
    for (file in release.files) if (release.layout.acp && file.name != "modules.tar.gz") {
        env["TAKU_" + file.name.uppercase() + "_SHA256"] = file.digest
    }
}

/** Offline smoke test with a disposable, empty HOME. No API key, user database or real prompt. */
private fun probeRuntime(slot: File, release: Release) {
    val home = File(slot, ".probe")
    if (!home.mkdir()) updateError("STORAGE_ERROR")
    val codex = !release.layout.acp
    fun run(cmd: List<String>, handshake: Boolean) {
        val builder = ProcessBuilder(cmd).directory(home).redirectError(File("/dev/null"))
        builder.environment().apply {
            clear()
            put("HOME", home.path)
            put("TMPDIR", home.path)
            put("CODEX_HOME", home.path)
            put("TAKU_RUNTIME_PROBE", "1")
        }
        builder.useSlot(release, slot)
        val child = builder.start()
        try {
            val check = FutureTask {
                val input = child.inputStream.bufferedReader()
                if (handshake) {
                    val params = if (codex) JSONObject().put("clientInfo", JSONObject().put("name", "taku_check")
                        .put("version", "1.0.0")).put("capabilities", JSONObject().put("experimentalApi", true))
                    else JSONObject().put("protocolVersion", 1).put("clientCapabilities", JSONObject())
                    val init = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", "initialize").put("params", params)
                    child.outputStream.write((init.toString() + "\n").toByteArray())
                    child.outputStream.flush()
                    val result = input.lineSequence().take(24).map { JSONObject(it) }
                        .first { it.optInt("id", -1) == 1 }.getJSONObject("result")
                    require(if (codex) result.has("userAgent") else result.optInt("protocolVersion") == 1)
                } else {
                    require(release.layout.cliVersion(input.readLine().orEmpty()) == release.version)
                    require(child.waitFor() == 0)
                }
            }
            kotlin.concurrent.thread(isDaemon = true, name = "runtime-preflight") { check.run() }
            check.get(45, TimeUnit.SECONDS)
        } finally {
            child.destroyForcibly()
            child.waitFor(3, TimeUnit.SECONDS)
        }
    }
    try {
        val cli = "/system_ext/bin/${release.layout.cli}"
        run(listOf(cli, "--version"), false)
        run(if (codex) listOf(cli, "app-server") else listOf("/system_ext/bin/${release.id}-acp"), true)
    } catch (_: Exception) {
        updateError("UPDATE_HEALTH")
    } finally {
        deleteTree(home)
    }
}
