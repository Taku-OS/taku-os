package org.agentos.assistant

import org.json.JSONObject

/** Real read-only sources; command execution belongs to TaskBroker and its existing approval flow. */
internal interface SourceAdapter {
    // Internal matter adapters are not exported in sources/list.
    fun describe(): JSONObject = error("NOT_EXPORTED")
    fun stream(hz: Int, consumer: (JSONObject) -> Unit): AutoCloseable = error("NOT_STREAMABLE")

    @Throws(Exception::class)
    fun read(resource: JSONObject): JSONObject

    @Throws(Exception::class)
    fun watch(resource: JSONObject, invalidated: Runnable): AutoCloseable
}
