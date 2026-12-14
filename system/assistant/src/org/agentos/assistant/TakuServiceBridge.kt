package org.agentos.assistant

import android.content.Context
import java.io.IOException
import org.json.JSONObject

/**
 * Trusted OpenAccess bridge into the broker's {@code TakuServices} gateway client.
 * Ensures the Taku account token socket is running before forwarding to {@code taku_broker}.
 */
internal object TakuServiceBridge {
    @JvmStatic
    @Throws(IOException::class)
    fun execute(context: Context, operation: String, input: JSONObject): JSONObject {
        val request = TakuServiceRequest.request(operation, input)
        if (operation == "call") {
            TakuAccountTokenServer.ensureStarted(context)
        }
        val timeoutMs = if (operation == "call") 160_000 else 40_000
        try {
            return NativeClient.exchange(request, timeoutMs)
        } catch (failure: NativeClient.Failure) {
            throw IOException(failure.code)
        }
    }
}
