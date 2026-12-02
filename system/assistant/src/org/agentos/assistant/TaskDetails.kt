package org.agentos.assistant

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import org.json.JSONException
import org.json.JSONObject

internal object TaskDetails {
    private val taskIdPattern = Regex("[0-9]{1,20}")
    private const val maxRecordBytes = 256 * 1024

    @JvmStatic
    fun validTaskId(value: String?): Boolean = value != null && taskIdPattern.matches(value)

    @JvmStatic
    fun notificationThread(filesDir: File, taskId: String): String? = try {
        val directory = taskDirectory(filesDir, taskId)
        val request = readRecord(File(directory, "request.json"), taskId)
        readState(directory, taskId)
        val conversation = request.opt("conversationId") as? String
        conversation?.takeIf(AgentGatewayProtocol::isUuid)
    } catch (_: IOException) {
        // The detail page resolves the original task ID and displays the failure.
        null
    }

    @JvmStatic
    @Throws(IOException::class)
    fun notificationState(filesDir: File, taskId: String): JSONObject =
        readState(taskDirectory(filesDir, taskId), taskId)

    @JvmStatic
    @Throws(IOException::class)
    fun read(filesDir: File, taskId: String): JSONObject = read(filesDir, taskId, true)

    @JvmStatic
    @Throws(IOException::class)
    fun readSummary(filesDir: File, taskId: String): JSONObject = read(filesDir, taskId, false)

    private fun read(filesDir: File, taskId: String, full: Boolean): JSONObject {
        val directory = taskDirectory(filesDir, taskId)
        val request = readRecord(File(directory, "request.json"), taskId)
        val state = readState(directory, taskId)
        val result = JSONObject().put("taskId", taskId)
            .put("state", state.optString("state"))
            .put("prompt", request.optString("displayPrompt", state.optString("prompt")))
            .put("message", state.optString("message"))
        if (!full) return result
        val thread = request.optString("conversationId").takeIf(AgentGatewayProtocol::isUuid)
        if (thread != null) {
            result.put("threadId", thread)
            val info = File(directory, "runtime-info.json")
            // Historical tasks may have no runtime binding. Never infer a turn from the latest chat.
            val runtime = runCatching {
                val bytes = Files.newInputStream(info.toPath()).use { it.readNBytes(maxRecordBytes + 1) }
                if (bytes.size > maxRecordBytes) null else JSONObject(bytes.toString(Charsets.UTF_8))
            }.getOrNull()
            if (runtime?.optString("taskId") == taskId && runtime.optString("threadId") == thread)
                runtime.optString("turnId").takeIf(String::isNotBlank)?.let { result.put("turnId", it) }
        }
        if (state.optString("state") == "completed") {
            val reply = File(directory, "result.txt")
            val bytes = runCatching { Files.newInputStream(reply.toPath()).use { it.readNBytes(4 * 1024 * 1024 + 1) } }.getOrNull()
            if (bytes != null && bytes.size <= 4 * 1024 * 1024) {
                result.put("reply", bytes.toString(Charsets.UTF_8)).put("resultAvailable", true)
            } else result.put("resultAvailable", false).put("resultCode", if (bytes == null) "RESULT_UNAVAILABLE" else "RESULT_TOO_LARGE")
        }
        return result
    }

    private fun taskDirectory(filesDir: File, taskId: String): File {
        if (!validTaskId(taskId)) throw IOException("INVALID_TASK_ID")
        return File(filesDir, "runtime/tasks/$taskId")
    }

    private fun readState(directory: File, taskId: String): JSONObject {
        val state = readRecord(File(directory, "state.json"), taskId)
        if ((state.opt("state") as? String).isNullOrBlank()) throw IOException("TASK_UNAVAILABLE")
        return state
    }

    private fun readRecord(path: File, taskId: String): JSONObject = try {
        val bytes = Files.newInputStream(path.toPath()).use { it.readNBytes(maxRecordBytes + 1) }
        if (bytes.size > maxRecordBytes) throw IOException("TASK_UNAVAILABLE")
        val value = JSONObject(bytes.toString(Charsets.UTF_8))
        if (value.opt("id") != taskId) throw IOException("TASK_UNAVAILABLE")
        value
    } catch (_: NoSuchFileException) {
        throw IOException("TASK_NOT_FOUND")
    } catch (_: IOException) {
        throw IOException("TASK_UNAVAILABLE")
    } catch (_: JSONException) {
        throw IOException("TASK_UNAVAILABLE")
    }
}
