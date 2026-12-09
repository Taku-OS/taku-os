package org.agentos.assistant

import android.content.Context
import java.io.IOException
import org.json.JSONObject

/**
 * The one way into the broker's connectors (`Connectors`): the Connector page's gateway action and
 * the open-access `connectors/…` methods both forward here, so the page and an Agent read and
 * change the same state. Failures surface as their stable code.
 */
internal object ConnectorsBridge {
    @JvmStatic
    @Throws(IOException::class)
    fun execute(context: Context, operation: String, input: JSONObject, mayConfirm: Boolean): JSONObject {
        val request = ConnectorsRequest.request(operation, input, mayConfirm)
        // The broker asks this socket for the account's access token.
        TakuAccountTokenServer.ensureStarted(context)
        try {
            return NativeClient.exchange(request, if (operation == "execute") 110_000 else 60_000)
        } catch (failure: NativeClient.Failure) {
            throw IOException(failure.code)
        }
    }
}
