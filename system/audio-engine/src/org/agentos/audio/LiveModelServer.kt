// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import okhttp3.Request
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException

/** Where an omni model answers. [request] may block for a key; [cancel] ends that from another thread. */
internal interface OmniEndpoint {
    fun request(): Request
    fun cancel()
}

/** A chat server in the user's own network (`openai-chat-http`). Everything blocks. An [IOException] means it cannot be reached. */
internal interface LocalModel : Closeable {
    /** Fails unless the server is there and has the chosen model. */
    fun check()
    /** Sends one request; [part] gets each `choices[0].delta` as it arrives. */
    fun ask(request: JSONObject): Answer
    interface Answer : Closeable { fun read(part: (JSONObject) -> Unit) }
}

/** The server understood the request but does not offer functions. */
internal class LocalToolsRefused : Exception()
