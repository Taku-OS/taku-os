// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.json.JSONObject

// Cold standby carries what reconnects it (the Audio Engine's wake mode and first wake keyword) to
// the GUI and Agent snapshot; outside cold standby both are null.

private fun event(value: JSONObject) {
  AudioClient.latest.listener.event(JSONObject().put("type", "event").put("data", JSONObject()
    .put("sessionId", "engine").put("kind", "Live").put("live", value)).toString())
}
private fun standby(state: String, mode: String = "", word: String = "") =
  event(JSONObject().put("kind", "Standby").put("state", state).put("reason", "quiet").put("wakeMode", mode).put("wakeWord", word))

fun main() = runBlocking {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val talk = LiveTalk(Context(), scope, LiveTalkDelivery(), {}, {})
  try {
    org.agentos.agent.home.ScreenState.isUsable = true
    talk.begin(null); talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    val call = client.calls.last { it.method == "audio.session.open" }
    client.listener.event(JSONObject().put("type", "response").put("id", call.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "moss-live")).toString())
    event(JSONObject().put("kind", "Mic").put("muted", false))

    standby("cold_standby", "keyword", "Hey Taku")
    talk.snapshot!!.let { check(it.standby == "cold_standby" && it.wakeMode == "keyword" && it.wakeWord == "Hey Taku") { "$it" } }
    talk.snapshot!!.json().let { check(it.getString("wakeMode") == "keyword" && it.getString("wakeWord") == "Hey Taku") { "$it" } }
    println("PASS cold standby keyword: wakeMode and wakeWord reach the snapshot JSON")

    standby("cold_standby", "speech", "Hey Taku")
    talk.snapshot!!.let { check(it.wakeMode == "speech" && it.wakeWord == null) { "$it" } }
    println("PASS cold standby speech: no wake word")

    standby("hot_standby", "keyword", "Hey Taku")
    talk.snapshot!!.let { check(it.standby == "hot_standby" && it.wakeMode == null && it.wakeWord == null) { "$it" } }
    talk.snapshot!!.json().let { check(it.isNull("wakeMode") && it.isNull("wakeWord")) { "$it" } }
    println("PASS outside cold standby wakeMode and wakeWord are null")

    standby("cold_standby", "whistle", "x".repeat(65))
    talk.snapshot!!.let { check(it.wakeMode == null && it.wakeWord == null) { "$it" } }
    standby("cold_standby", "keyword", "x".repeat(65))
    talk.snapshot!!.let { check(it.wakeMode == "keyword" && it.wakeWord == null) { "$it" } }
    println("PASS unknown wake modes and over-long words are not shown")
  } finally { talk.close(); scope.cancel() }
}
