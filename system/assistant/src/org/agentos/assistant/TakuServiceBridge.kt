package org.agentos.assistant

import android.content.Context
import java.io.IOException
import org.json.JSONObject

/**
 * Trusted OpenAccess bridge into the broker's `TakuServices` gateway client.
 * Ensures the Taku account token socket is running before forwarding to `taku_broker`
 * and propagates a bounded end-to-end deadline shorter than the IPC socket timeout.
 */
internal object TakuServiceBridge {
    private const val CALL_DEADLINE_MS = 150_000
    private const val CALL_IPC_TIMEOUT_MS = 165_000
    private const val META_IPC_TIMEOUT_MS = 40_000

    @JvmStatic
    @Throws(IOException::class)
    fun execute(context: Context, operation: String, input: JSONObject): JSONObject {
        val request = TakuServiceRequest.request(operation, input)
        if (operation == "call") {
            TakuAccountTokenServer.ensureStarted(context)
            request.put("deadlineMs", CALL_DEADLINE_MS)
        }
        val timeoutMs = if (operation == "call") CALL_IPC_TIMEOUT_MS else META_IPC_TIMEOUT_MS
        try {
            return NativeClient.exchange(request, timeoutMs)
        } catch (failure: NativeClient.Failure) {
            throw IOException(failure.code)
        }
    }
}
