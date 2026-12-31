package org.agentos.nshgenui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Whether this process may be ended on request. It draws for every card and for the dedicated screen, so
 * only a main thread that is seen not to answer counts: nothing on it can be harmed any more. [mayRestart]
 * is the decision, without Android.
 */
internal object HostRestart {
    /** Names this process; a request meant for an earlier one does not end this one. */
    val instanceId: String = UUID.randomUUID().toString()
    /** Mounts that were answered. One that is not among them is waiting for the main thread, or holds it. */
    private val answered = ConcurrentHashMap.newKeySet<String>()

    fun answered(mountId: String) {
        if (answered.size >= MAX_KEPT) answered.clear()
        answered += mountId
    }

    /** Null when the process may end, or the code to refuse with. */
    fun mayRestart(instance: String, mountAnswered: Boolean, sinceLastMs: Long, responds: () -> Boolean): String? = when {
        instance != instanceId -> "HOST_REPLACED"
        mountAnswered -> "MOUNT_ANSWERED"
        // Asked before the cooldown, so that a caller can tell a host that is well from one that only may not end yet.
        responds() -> "HOST_RESPONSIVE"
        // Also in the future, after the clock was set back; then the next restart waits for as long again.
        sinceLastMs in 0 until COOLDOWN_MS -> "RESTARTED_LATELY"
        else -> null
    }

    /** Called on a Binder thread, which goes on while the main thread hangs. */
    @Synchronized
    fun request(context: Context, instance: String, mountId: String): String? {
        val last = File(context.filesDir, "host-restart.json")
        val at = runCatching { JSONObject(last.readText()).getLong("at") }.getOrDefault(0L)
        val refusal = mayRestart(instance, mountId in answered, System.currentTimeMillis() - at, ::mainThreadResponds)
        if (refusal != null) return refusal
        // Without a record of it the next process could be restarted right away again.
        val recorded = runCatching { last.writeText(JSONObject().put("at", System.currentTimeMillis()).toString()) }.isSuccess
        if (!recorded) return "STORAGE_UNAVAILABLE"
        Log.w("HostRestart", "the main thread does not answer; restarting for mount $mountId")
        thread(name = "host-restart") {
            Thread.sleep(REPLY_MS)
            Process.killProcess(Process.myPid())
        }
        return null
    }

    private fun mainThreadResponds(): Boolean {
        val done = CountDownLatch(1)
        // Ahead of the mounts that are queued: this asks whether the thread runs at all.
        Handler(Looper.getMainLooper()).postAtFrontOfQueue { done.countDown() }
        return done.await(PROBE_MS, TimeUnit.MILLISECONDS)
    }

    const val COOLDOWN_MS = 600_000L
    private const val PROBE_MS = 2_000L
    /** Time for the answer to reach the caller. */
    private const val REPLY_MS = 200L
    private const val MAX_KEPT = 256
}
