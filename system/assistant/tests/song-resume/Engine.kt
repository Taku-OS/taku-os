// SPDX-License-Identifier: Apache-2.0
@file:Suppress("UNUSED_PARAMETER")
package android.os

import org.json.JSONObject

object SystemClock { fun elapsedRealtime() = 1L }
interface IBinder
object Looper {
    fun getMainLooper() = this
    fun myLooper(): Looper? = null
}
class Handler(looper: Looper, val receive: (Message) -> Boolean = { true }) {
    fun post(command: Runnable) = command.run()
}
class Bundle {
    private val data = mutableMapOf<String, String>()
    fun putString(key: String, value: String) { data[key] = value }
    fun getString(key: String, fallback: String = "") = data[key] ?: fallback
}
class Message {
    companion object { fun obtain(handler: Handler?, what: Int) = Message() }
    lateinit var replyTo: Messenger
    var data = Bundle()
}

/** Deliver engine replies and events in-process, including Running before the open response. */
class Messenger(private val handler: Handler?) {
    constructor(binder: IBinder) : this(null)
    companion object {
        var busy = false
        var calls = 0
    }
    fun send(message: Message) {
        calls++
        fun deliver(json: JSONObject) {
            message.replyTo.handler!!.receive(Message().apply { data.putString("json", json.toString()) })
        }
        val result = JSONObject()
        when (message.data.getString("method")) {
            "audio.capabilities" -> result.put("resourceState", JSONObject().put("busy", busy))
            "audio.session.open" -> {
                result.put("sessionId", "fixture")
                val event = JSONObject().put("sessionId", "fixture").put("phase", "Running").put("sequence", 1)
                deliver(JSONObject().put("event", "audio.session").put("data", event))
            }
            else -> error("Unexpected engine request")
        }
        deliver(JSONObject().put("type", "response").put("id", message.data.getString("id"))
            .put("ok", true).put("result", result))
    }
}
