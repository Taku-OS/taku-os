package org.agentos.assistant

import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import org.json.JSONObject
import org.agentos.lab.MailArgumentPrivacy

internal class AgentRepository(context: Context) : AutoCloseable {
    interface Callback<T> {
        fun ready(value: T)
        fun failed(message: String)
    }

    private val context = context.applicationContext
    private val preferences = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var cachedProjection: Projection? = null
    @Volatile private var closed = false

    private data class Projection(val thread: String, val modified: Long, val length: Long, val value: JSONObject)

    fun analyzeJev(image: Bitmap, foreground: String, capturedAt: Long, callback: Callback<JevScreenDecision>) =
        work(callback, "Screen analysis did not complete. Check the model connection and try again.") {
            if (!preferences.getBoolean("jevEnabled", false)) throw IOException("JEV_DISABLED")
            val model = JevSettings.selectedModel(JevSettings.read(context))
            val decision = JevScreenDecision.analyze(model, image, "", "", foreground, capturedAt)
            if (decision.actionable) ImageScreenSuggestion.generate(image, foreground, capturedAt, decision.receipt) else decision
        }

    fun analyzeScreen(image: Bitmap, foreground: String, capturedAt: Long, callback: Callback<JevScreenDecision>) =
        work(callback, "Screen analysis did not complete. Check the model connection and try again.") {
            ImageScreenSuggestion.generate(image, foreground, capturedAt, null)
        }

    fun snapshot(thread: String, callback: Callback<JSONObject>) = work(callback, "Could not read conversation activity.") {
        if (!AgentGatewayProtocol.isUuid(thread)) throw IOException("INVALID_THREAD_ID")
        val file = File(TaskRuntime.ROOT, "agent-view/$thread.json")
        val result = JSONObject()
        if (file.isFile) {
            val modified = file.lastModified()
            val length = file.length()
            val current = cachedProjection
            val value = if (current != null && current.thread == thread && current.modified == modified && current.length == length) {
                current.value
            } else {
                val bytes = file.inputStream().use { it.readNBytes(1024 * 1024 + 1) }
                if (bytes.size > 1024 * 1024) throw IOException("PROJECTION_TOO_LARGE")
                JSONObject(bytes.toString(Charsets.UTF_8)).also {
                    MailArgumentPrivacy.scrubThread(it)
                    cachedProjection = Projection(thread, modified, length, it)
                }
            }
            result.put("thread", value)
        } else cachedProjection = null
        result.put("native", try { AppBudgetApproval.forDisplay(context, thread, NativeClient.state(thread)) } catch (_: Exception) { JSONObject() })
    }

    private fun <T> work(callback: Callback<T>, failureMessage: String, action: () -> T) {
        io.execute {
            val result = try { Result.success(action()) } catch (failure: Exception) { Result.failure(failure) }
            main.post {
                if (!closed) result.fold(callback::ready) { callback.failed(failureMessage) }
            }
        }
    }

    override fun close() {
        closed = true
        io.shutdownNow()
    }
}
