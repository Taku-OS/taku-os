package org.taku.acphost

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import java.io.File
import java.io.IOException

/**
 * Who may call the host: only the system server's UID (the Assistant broker), and only while
 * the host runs as its own app UID. Root, ADB shell and apps use the broker's public entry
 * points, which apply the Permission Center first.
 */
internal object RuntimeHostAccess {
    fun allowed(callingUid: Int, myUid: Int): Boolean = callingUid == SYSTEM_UID && myUid in 10000..19999
    private const val SYSTEM_UID = 1000
}

/** Internal, owner-only transport. Neither commands nor paths come from the requester. */
class RuntimeHost : ContentProvider() {
    private val root by lazy { requireNotNull(context).noBackupFilesDir }
    private val downloads by lazy {
        RuntimeDownloads(cache = File(root, "acp"), prepare = {
            val result = ProcessBuilder("/system_ext/bin/taku-prepare-acp", "--repair")
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start().waitFor()
            if (result == 126) throw IOException("RUNTIME_INTEGRITY_FAILED")
            if (result != 0) throw IOException("RUNTIME_STORAGE_ERROR")
        })
    }
    private val channel = RuntimeChannel()
    private val transfers = java.util.concurrent.Executors.newSingleThreadExecutor { job ->
        Thread(job, "runtime-host-update").apply { isDaemon = true }
    }
    private val slots by lazy { RuntimeSlots(File(root, "runtime-updates")) }
    private data class Transfer(val slot: String, @Volatile var bytes: Long = 0, @Volatile var result: String = "busy")
    @Volatile private var transfer: Transfer? = null

    // The broker holds a stable provider reference while this worker downloads. Never let
    // a large download occupy a Binder worker or share a writable directory with the broker.
    @Synchronized private fun prepare(id: String, extras: Bundle) {
        val release = channel.read(requireNotNull(extras.getString("catalog"))).releases[id] ?: updateError("UPDATE_SIGNATURE")
        transfer?.takeIf { it.result == "busy" }?.let {
            if (it.slot == release.slot) return
            updateError("UPDATE_BUSY")
        }
        if (!downloads.installed(id)) updateError("NOT_INSTALLED")
        val keep = extras.getStringArrayList("retain").orEmpty().toSet()
        val job = Transfer(release.slot)
        transfer = job
        transfers.execute {
            job.result = try {
                slots.prune(id, keep, release)
                slots.prepare(release) { job.bytes = it }
                "ready"
            } catch (failure: Exception) { failure.updateCode() }
        }
    }

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (!RuntimeHostAccess.allowed(Binder.getCallingUid(), Process.myUid())) throw SecurityException("PERMISSION_DENIED")
        val id = requireNotNull(arg)
        require(runtimeLayouts[id]?.acp == true)
        val response = Bundle()
        try {
            when (method) {
                "start", "login", "status", "logout", "models", "version" -> {
                    if ((method == "version" && id != "agy") || (method == "models" && id == "agy"))
                        throw IOException("RUNTIME_UNSUPPORTED")
                    requireNotNull(extras)
                    val owner = requireNotNull(extras.getBinder("owner"))
                    val child = start(id, method, extras)
                    val session = Session(child, owner, id, extras.containsKey("catalog"))
                    try {
                        owner.linkToDeath(session, 0)
                    } catch (error: Exception) {
                        child.destroyForcibly()
                        throw error
                    }
                    session.watch()
                    response.putBinder("session", session)
                }
                "stage" -> prepare(id, requireNotNull(extras))
                "progress" -> {
                    val job = transfer ?: updateError("DOWNLOAD_FAILED")
                    response.putString("slot", job.slot)
                    response.putString("result", job.result)
                    response.putLong("bytes", job.bytes)
                }
                "read", "install", "uninstall", "cancelInstall", "cancelDownload" -> {
                    if (method == "uninstall" && transfer?.result == "busy") updateError("UPDATE_BUSY")
                    if (method != "read") downloads.change(id, method)
                    if (method == "uninstall") transfers.execute {
                        runCatching { slots.prune(id, emptySet()) }
                    }
                    val status = downloads.status(id)
                    if (id == "agy") status.put("updateTransferredBytes", slots.agyTransferredBytes)
                    response.putString("download", status.toString())
                }
                else -> throw IllegalArgumentException()
            }
        } catch (error: IOException) {
            response.putString("error", error.message?.takeIf { it.startsWith("RUNTIME_") } ?: "RUNTIME_UNAVAILABLE")
        }
        return response
    }

    private fun start(id: String, method: String, extras: Bundle): java.lang.Process {
        if (!downloads.installed(id)) throw IOException("RUNTIME_NOT_INSTALLED")
        val command = if (method == "start") listOf("/system_ext/bin/$id-acp")
        else if (id == "agy") listOf("/system_ext/bin/agy-acp", if (method == "version") "--version" else method)
        else if (id == "opencode") listOf("/system_ext/bin/opencode-acp", method)
        else {
            require(method != "models")
            require(id == "claude")
            listOf("/system_ext/bin/claude", "auth", method) + if (method == "login") listOf("--claudeai") else emptyList()
        }
        fun profileDir(parent: File, name: String): File {
            val dir = File(parent, name)
            // Do not follow a symlink to another runtime's profile, even on a
            // reinstall that retains the user's earlier configuration.
            if (id == "agy" && java.nio.file.Files.isSymbolicLink(dir.toPath())) updateError("STORAGE_ERROR")
            if (!dir.isDirectory && !dir.mkdir()) updateError("STORAGE_ERROR")
            return dir
        }
        val home = profileDir(root, id)
        val work = profileDir(home, "work")
        profileDir(work, "personal-decisions")
        val builder = ProcessBuilder(command).directory(work)
        if (method == "login" || (id == "agy" && method == "status")) builder.redirectErrorStream(true)
        else builder.redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
        builder.environment().apply {
            clear()
            put("HOME", home.path)
            put("TMPDIR", if (id == "agy") profileDir(home, "tmp").path else requireNotNull(context).cacheDir.path)
            put("NO_PROXY", "127.0.0.1,localhost,::1")
            put("BROWSER", "true")
            put("CI", "")
            for (dir in listOf("config", "data", "cache")) {
                put("XDG_" + dir.uppercase() + "_HOME", profileDir(home, dir).path)
            }
            // Google OAuth belongs solely to the CLI's own private profile. Do
            // not forward Magpie, an API key, or any other provider credentials.
            if (id == "agy") return@apply
            if (id == "opencode") {
                for (key in listOf("TAKU_OC_ROUTE", "TAKU_OC_CREDENTIAL")) extras.getString(key)?.let { put(key, it) }
            }
            for (vendor in listOf("ANTHROPIC", "OPENAI", "DEEPSEEK")) {
                if (id == "opencode" && vendor != "OPENAI") continue
                for (suffix in listOf("BASE_URL", "API_KEY", "MODEL")) {
                    val key = vendor + "_" + suffix
                    extras.getString(key)?.let { put(key, it) }
                }
            }
        }
        extras.getString("catalog")?.let { raw ->
            val release = channel.read(raw, installed = true).releases[id] ?: updateError("UPDATE_SIGNATURE")
            builder.useSlot(release, slots.verify(release))
        }
        return builder.start()
    }

    // Bounded stdio messages over a per-child Binder capability. Never export
    // a listening socket or grant the broker access to other apps' pipes.
    private inner class Session(val child: java.lang.Process, val owner: IBinder, val id: String, val updated: Boolean) : Binder(), IBinder.DeathRecipient {
        override fun binderDied() { child.destroyForcibly() }
        fun watch() {
            kotlin.concurrent.thread(isDaemon = true) {
                if (child.waitFor() == 126 && !updated) downloads.invalidate(id)
                runCatching { owner.unlinkToDeath(this, 0) }
            }
        }
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (getCallingUid() != Process.SYSTEM_UID) throw SecurityException()
            requireNotNull(reply)
            reply.writeNoException()
            when (code) {
                1 -> {
                    val buf = ByteArray(data.readInt().coerceIn(1, 65536))
                    val n = try { child.inputStream.read(buf) } catch (_: IOException) { -1 }
                    reply.writeByteArray(if (n < 0) null else buf.copyOf(n))
                }
                2 -> {
                    child.outputStream.write(requireNotNull(data.createByteArray()))
                    child.outputStream.flush()
                }
                3 -> child.outputStream.close()
                4 -> reply.writeInt(if (child.isAlive) -1 else child.exitValue())
                5 -> child.destroyForcibly()
                else -> return super.onTransact(code, data, reply, flags)
            }
            return true
        }
    }

    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?) = 0
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
}
