package org.agentos.assistant

import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/** Only the broker transport is replaced; AssistantRequestsTest runs the production request handling. */
internal object NativeClient {
    class Failure(val code: String, message: String) : java.io.IOException(message)

    var pending = JSONArray()
    val sent = ArrayList<JSONObject>()

    @JvmStatic
    fun state(id: String?): JSONObject = JSONObject().put("requests", pending)

    @JvmStatic
    fun exchange(request: JSONObject): JSONObject {
        sent.add(request)
        return JSONObject()
    }
}

/** No credential descriptor is passed in this test. */
internal object AssistantAccounts {
    fun credentialText(extras: Bundle?): String? = null
}
