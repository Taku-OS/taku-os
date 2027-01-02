package org.agentos.lab

import android.app.ActivityManager
import android.content.AttributionSource
import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.taku.acphost.Release
import org.taku.acphost.updateError

/** The on-demand host is a separate, non-platform-signed ROM app. Pin its identity
 * before passing any account environment. Hold an AMS reference for each child. */
internal object RuntimeHostClient {
    private const val AUTHORITY = "org.taku.acphost"
    val enabled = File("/system_ext/etc/taku-acp/downloads.txt").isFile
    val openCodeOnly = File("/system_ext/etc/taku-acp/opencode.txt").isFile
    val agyAvailable = File("/system_ext/etc/taku-acp/agy.txt").isFile
    fun manages(profile: RuntimeProfile) = profile.builtIn &&
        (if (profile.id == RuntimeRegistry.AGY_ID) agyAvailable
         else enabled || (openCodeOnly && profile.id == RuntimeRegistry.HOSTED_OPENCODE_ID)) &&
        org.taku.acphost.runtimeLayouts[profile.id]?.acp == true && profile.transport == RuntimeProfile.TRANSPORT_ACP_STDIO &&
        profile.command == "/system_ext/bin/${profile.id}-acp"

    private class Host : AutoCloseable {
        private val api = Class.forName("android.app.IActivityManager")
        private val manager = ActivityManager::class.java.getMethod("getService").invoke(null)
        val token = Binder()
        private val closed = AtomicBoolean()
        private val holder = api.getMethod("getContentProviderExternal", String::class.java, Int::class.java,
            IBinder::class.java, String::class.java).invoke(manager, AUTHORITY, 0, token, "taku-acp")
            ?: throw IOException("RUNTIME_UNAVAILABLE")

        fun request(id: String, method: String, extras: Bundle? = null): Bundle {
            val info = holder.javaClass.getField("info").get(holder) as ProviderInfo
            val app = info.applicationInfo
            if (info.packageName != AUTHORITY || app.flags and ApplicationInfo.FLAG_SYSTEM == 0 ||
                app.sourceDir != "/system_ext/priv-app/TakuAcpHost/TakuAcpHost.apk" || app.uid !in 10000..19999)
                throw IOException("RUNTIME_UNAVAILABLE")
            val provider = holder.javaClass.getField("provider").get(holder)
            val caller = AttributionSource.Builder(Process.myUid()).setPackageName("android").build()
            val result = Class.forName("android.content.IContentProvider").getMethod("call",
                AttributionSource::class.java, String::class.java, String::class.java, String::class.java,
                Bundle::class.java).invoke(provider, caller, AUTHORITY, method, id, extras) as? Bundle
                ?: throw IOException("RUNTIME_UNAVAILABLE")
            result.getString("error")?.let { throw IOException(it) }
            return result
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) runCatching {
                api.getMethod("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java,
                    Int::class.java).invoke(manager, AUTHORITY, token, 0)
            }
        }
    }

    fun status(id: String) = runCatching {
        Host().use { JSONObject(it.request(id, "read").getString("download")!!) }
    }.getOrElse { JSONObject().put("state", "unavailable").put("error", "RUNTIME_UNAVAILABLE") }

    fun installed(id: String) = status(id).optString("state") == "installed"

    fun change(id: String, action: String) {
        val host = Host()
        try {
            host.request(id, action)
        } catch (e: Exception) {
            host.close()
            throw e
        }
        if (action == "cancelInstall") {
            host.close()
            return
        }
        // Hold process importance until the install or asynchronous cleanup has
        // finished, even when the settings activity goes into the background.
        kotlin.concurrent.thread(isDaemon = true, name = "acp-transfer") {
            host.use {
                runCatching {
                    do {
                        Thread.sleep(1000)
                        val state = JSONObject(it.request(id, "read").getString("download")!!)
                    } while (state.optBoolean("busy"))
                }
            }
        }
    }

    fun stage(release: Release, keep: Set<String>, progress: (Long) -> Unit) {
        Host().use { host ->
            host.request(release.id, "stage", Bundle().apply {
                putString("catalog", release.envelope)
                putStringArrayList("retain", ArrayList(keep))
            })
            var bytes = -1L
            var lastProgress = System.nanoTime()
            while (true) {
                Thread.sleep(500)
                val state = host.request(release.id, "progress")
                if (state.getString("slot") != release.slot) updateError("DOWNLOAD_FAILED")
                if (bytes != state.getLong("bytes")) {
                    lastProgress = System.nanoTime()
                    bytes = state.getLong("bytes")
                    progress(bytes)
                } else if (System.nanoTime() - lastProgress > java.util.concurrent.TimeUnit.MINUTES.toNanos(8)) {
                    updateError("DOWNLOAD_FAILED")
                }
                when (val result = state.getString("result")) {
                    "ready" -> return
                    "busy" -> continue
                    else -> throw IOException(result)
                }
            }
        }
    }

    fun start(id: String, method: String, env: Map<String, String> = emptyMap()): java.lang.Process {
        val host = Host()
        try {
            val args = Bundle().apply {
                putBinder("owner", host.token)
                RuntimeManager.updates.active(id)?.let { putString("catalog", it.envelope) }
                if (id != RuntimeRegistry.AGY_ID) for ((key, value) in env) {
                    if ((id == "opencode" && key in setOf("TAKU_OC_ROUTE", "TAKU_OC_CREDENTIAL")) ||
                        key.startsWith("OPENAI_") || key.startsWith("ANTHROPIC_") || key.startsWith("DEEPSEEK_"))
                        putString(key, value)
                }
            }
            val session = host.request(id, method, args).getBinder("session") ?: throw IOException("RUNTIME_UNAVAILABLE")
            return Child(host, session)
        } catch (e: Exception) {
            host.close()
            throw e
        }
    }

    private class Child(val host: Host, val session: IBinder) : java.lang.Process() {
        private fun <T> rpc(code: Int, write: (Parcel) -> Unit = {}, read: (Parcel) -> T): T {
            val input = Parcel.obtain()
            val output = Parcel.obtain()
            try {
                write(input)
                if (!session.transact(code, input, output, 0)) throw IOException("RUNTIME_UNAVAILABLE")
                output.readException()
                return read(output)
            } catch (e: Exception) {
                host.close()
                throw IOException("RUNTIME_UNAVAILABLE", e)
            } finally {
                input.recycle()
                output.recycle()
            }
        }
        private val stdin = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))
            override fun write(b: ByteArray, off: Int, len: Int) {
                var offset = off
                while (offset < off + len) {
                    val n = minOf(65536, off + len - offset)
                    rpc(2, { it.writeByteArray(b, offset, n) }) {}
                    offset += n
                }
            }
            override fun close() { rpc(3) {} }
        }
        private val stdout = object : InputStream() {
            override fun read(): Int {
                val byte = ByteArray(1)
                return if (read(byte) < 0) -1 else byte[0].toInt() and 255
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val chunk = rpc(1, { it.writeInt(minOf(len, 65536)) }) { it.createByteArray() } ?: return -1
                chunk.copyInto(b, off)
                return chunk.size
            }
        }
        override fun getInputStream() = stdout
        override fun getOutputStream() = stdin
        override fun getErrorStream() = java.io.ByteArrayInputStream(ByteArray(0))
        override fun exitValue(): Int {
            val value = runCatching { rpc(4) { it.readInt() } }.getOrDefault(255)
            if (value < 0) throw IllegalThreadStateException()
            host.close()
            return value
        }
        override fun waitFor(): Int {
            while (isAlive) Thread.sleep(100)
            return exitValue()
        }
        override fun destroy() {
            runCatching { rpc(5) {} }
            host.close()
        }
    }
}
