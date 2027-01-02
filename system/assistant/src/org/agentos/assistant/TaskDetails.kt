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
    private const val maxResultBytes = 1024 * 1024
    private val sharedTasks = File("/data/local/agentos/runtime/tasks")

    @JvmStatic
    fun validTaskId(value: String?): Boolean = value != null && taskIdPattern.matches(value)

    @JvmStatic
    fun taskExists(filesDir: File, taskId: String): Boolean = taskDirectory(filesDir, taskId).exists()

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
    fun notificationState(filesDir: File, taskId: String): JSONObject {
        val directory = taskDirectory(filesDir, taskId)
        return readState(directory, taskId).also { state ->
            val request = readRecord(File(directory, "request.json"), taskId)
            // Confirmation persists on the request, but the wake keeps its original kind.
            state.put("eventProposal", request.optJSONObject("eventWake")?.optString("kind") == "proposal" &&
                request.optLong("confirmedAt") <= 0L)
            val thread = (request.opt("conversationId") as? String)?.takeIf(AgentGatewayProtocol::isUuid)
            state.remove("threadId")
            state.remove("threadRemoved")
            if (thread != null) {
                state.put("threadId", thread)
                // The broker's existing marker also fences late completion broadcasts after removal.
                val marker = directory.parentFile?.parentFile?.let { runtime ->
                    readBounded(File(runtime, "thread-availability/$thread.json"), maxRecordBytes)
                }?.let { runCatching { JSONObject(it) }.getOrNull() }
                val removed = marker?.optString("schema") == "taku.thread-availability/1" &&
                    marker.optString("threadId") == thread && marker.optString("state") in setOf("deleted", "archived")
                // Removing a parent retires its children's existing tasks, never the child thread itself.
                val retired = readBounded(File(directory, "notification-retired.json"), 1024)
                    ?.let { runCatching { JSONObject(it) }.getOrNull() }
                state.put("threadRemoved", removed || (retired?.opt("id") == taskId &&
                    retired.opt("conversationId") == thread && request.optLong("createdAt") > 0L &&
                    retired.opt("createdAt") == request.opt("createdAt")))
            }
        }
    }

    /**
     * The task page and Live Talk's history: the public fields plus, when recorded, the task's
     * conversation and exact turn and a completed task's whole result.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun read(filesDir: File, taskId: String): JSONObject {
        val directory = taskDirectory(filesDir, taskId)
        val request = readRecord(File(directory, "request.json"), taskId)
        val state = readState(directory, taskId)
        val result = JSONObject().put("taskId", taskId)
            .put("state", state.optString("state"))
            .put("prompt", request.optString("displayPrompt", state.optString("prompt")))
            .put("message", state.optString("message"))
        // The screens word Taku's own messages by these, in the user's language.
        for (field in arrayOf("messageCode", "messageDetail"))
            state.optString(field).takeIf(String::isNotEmpty)?.let { result.put(field, it) }
        val thread = (request.opt("conversationId") as? String)?.takeIf(AgentGatewayProtocol::isUuid)
        if (thread != null) {
            result.put("threadId", thread)
            // Only a runtime record of this very task names its turn; never infer it from the newest one.
            val runtime = readBounded(File(directory, "runtime-info.json"), maxRecordBytes)
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (runtime?.opt("taskId") == taskId && runtime.opt("threadId") == thread)
                (runtime.opt("turnId") as? String)?.takeIf(String::isNotBlank)?.let { result.put("turnId", it) }
        }
        if (state.optString("state") == "completed") {
            val reply = readBounded(File(directory, "result.txt"), maxResultBytes)
            if (reply != null) result.put("reply", reply).put("resultAvailable", true)
            else result.put("resultAvailable", false).put("resultCode", "RESULT_UNAVAILABLE")
        }
        return result
    }

    /** The file's text, or null when it is missing, unreadable or larger than [limit] bytes. */
    private fun readBounded(path: File, limit: Int): String? = try {
        val bytes = Files.newInputStream(path.toPath()).use { it.readNBytes(limit + 1) }
        if (bytes.size > limit) null else bytes.toString(Charsets.UTF_8)
    } catch (_: IOException) {
        null
    }

    private fun taskDirectory(filesDir: File, taskId: String): File {
        if (!validTaskId(taskId)) throw IOException("INVALID_TASK_ID")
        val local = File(filesDir, "runtime/tasks/$taskId")
        return if (local.isDirectory) local else File(sharedTasks, taskId).takeIf { it.isDirectory } ?: local
    }

    private fun readState(directory: File, taskId: String): JSONObject {
        val state = readRecord(File(directory, "state.json"), taskId)
        if ((state.opt("state") as? String).isNullOrBlank()) throw IOException("TASK_UNAVAILABLE")
        if (state.has("prompt")) state.put("prompt", LegacyMenuFrame.userText(state.optString("prompt")))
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
