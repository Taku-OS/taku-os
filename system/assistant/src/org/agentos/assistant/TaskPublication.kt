package org.agentos.assistant

import java.io.File
import org.json.JSONObject

/** Only the publisher knows that a missing ready marker is a failure and not a write in progress. */
internal object TaskPublication {
    @JvmStatic
    @Throws(Exception::class)
    fun publish(directory: File, state: JSONObject, beforeReady: () -> Unit) {
        val status = File(directory, "state.json")
        TaskRequests.write(status, state.toString())
        try {
            beforeReady()
            TaskRequests.write(File(directory, "ready"), "1")
        } catch (failure: Exception) {
            // ready is an atomic rename and the final operation. Never make this job runnable.
            try {
                state.put("state", "failed").put("message", "Task publication failed.")
                    .put("updatedAt", System.currentTimeMillis())
                TaskRequests.write(status, state.toString())
                TaskRequests.write(File(directory, "done"), "failed")
            } catch (storage: Exception) {
                failure.addSuppressed(storage)
            }
            throw failure
        }
    }
}
