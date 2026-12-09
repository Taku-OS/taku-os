// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.json.JSONObject

// The model ends Live Talk with taku_agent action=stop: "be quiet" (silent=true) closes at once with
// no receipt for the model to answer; a goodbye gets its receipt and closes within the stop grace.
// Both go through the owner's end path (the close button's), and both are allowed while locked.

private fun event(value: JSONObject) {
  AudioClient.latest.listener.event(JSONObject().put("type", "event").put("data", JSONObject()
    .put("sessionId", "engine").put("kind", "Live").put("live", value)).toString())
}
private fun input(id: String, text: String) = event(JSONObject().put("kind", "Input").put("itemId", id).put("text", text).put("final", true))
private fun tool(id: String, item: String, action: String, args: JSONObject = JSONObject()) =
  event(JSONObject().put("kind", "Tool").put("callId", id).put("itemId", item).put("action", action).put("text", "").put("args", args.toString()))
private fun replies(call: String) = AudioClient.latest.calls.filter { it.method == "audio.live.tool" && it.params.optString("callId") == call }

private class StopFixture(locked: Boolean = false, provider: String = "moss-live") {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  var ends = 0
  lateinit var talk: LiveTalk
  init {
    org.agentos.agent.home.ScreenState.isUsable = !locked
    talk = LiveTalk(Context(), scope, LiveTalkDelivery(), {}, {}, endRequested = { ends++; talk.close() })
    talk.begin(null); talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    val call = client.calls.last { it.method == "audio.session.open" }
    client.listener.event(JSONObject().put("type", "response").put("id", call.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", provider)).toString())
    event(JSONObject().put("kind", "Mic").put("muted", false))
  }
  fun close() { talk.close(); scope.cancel(); org.agentos.agent.home.ScreenState.isUsable = true }
}

fun main() = runBlocking {
  val silent = StopFixture()
  try {
    input("a", "闭嘴")
    tool("quiet", "a", "stop", JSONObject().put("silent", true))
    check(silent.ends == 1) { "silent stop did not take the owner's end path at once: ${silent.ends}" }
    check(silent.talk.snapshot!!.lifecycle == "closed" && !silent.talk.snapshot!!.open) { "silent stop left Live Talk open" }
    check(replies("quiet").isEmpty()) { "silent stop sent a receipt the model could answer aloud" }
    println("PASS stop silent=true: closes at once through the owner's end path, no receipt to the model")
  } finally { silent.close() }

  val polite = StopFixture()
  try {
    input("b", "好了谢谢，挂了吧")
    tool("bye", "b", "stop")
    check(replies("bye").single().params.getString("result").let { JSONObject(it).getString("state") } == "applied") { "goodbye got no receipt" }
    check(polite.ends == 0 && polite.talk.snapshot!!.open) { "goodbye closed before its receipt could be sent" }
    withTimeout(2_000) { while (polite.ends == 0) delay(20) }
    check(polite.ends == 1 && !polite.talk.snapshot!!.open) { "goodbye did not close" }
    println("PASS stop silent=false/omitted: receipt first, then the owner's end path within the stop grace")
  } finally { polite.close() }

  val notBoolean = StopFixture()
  try {
    input("c", "bye")
    tool("bye-str", "c", "stop", JSONObject().put("silent", "true"))
    check(replies("bye-str").size == 1 && notBoolean.ends == 0) { "a non-boolean silent ended without a receipt" }
    withTimeout(2_000) { while (notBoolean.ends == 0) delay(20) }
    println("PASS stop with a non-boolean silent is a goodbye")
  } finally { notBoolean.close() }

  val locked = StopFixture(locked = true)
  try {
    input("d", "shut up")
    tool("locked-quiet", "d", "stop", JSONObject().put("silent", true))
    check(locked.ends == 1 && !locked.talk.snapshot!!.open) { "locked phone refused stop" }
    println("PASS locked phone: stop passes the Keyguard Action Gate")
  } finally { locked.close() }

  // CON509-M3: the user makes new sound before the transcript of "be quiet" is final. A confirmed silent
  // stop still closes at once; anything else waits for the speech to end, and an unconfirmed input never closes.
  for (provider in listOf("moss-live", "gemini-live", "fal-grok")) {
    val speaking = StopFixture(provider = provider)
    try {
      event(JSONObject().put("kind", "Speech").put("active", true))
      input("s1", "be quiet")
      tool("goodbye-during-speech", "s1", "stop")
      check(replies("goodbye-during-speech").single().params.getString("result").let { JSONObject(it).getString("state") } == "notSent") {
        "$provider: a goodbye was taken while the user was speaking" }
      tool("submit-during-speech", "s1", "submit", JSONObject())
      check(replies("submit-during-speech").single().params.getString("result").let { JSONObject(it).getString("state") } == "notSent")
      tool("unowned-quiet", "other", "stop", JSONObject().put("silent", true))
      check(speaking.ends == 0 && speaking.talk.snapshot!!.open) { "$provider: a silent stop for an unconfirmed input closed Live Talk" }
      tool("quiet-during-speech", "s1", "stop", JSONObject().put("silent", true))
      check(speaking.ends == 1 && !speaking.talk.snapshot!!.open) { "$provider: silent stop was refused while speech was active" }
      check(replies("quiet-during-speech").isEmpty()) { "$provider: silent stop sent a receipt" }
    } finally { speaking.close() }
  }
  println("PASS CON509-M3: a confirmed silent stop closes during speech on every provider; goodbye, submit and unconfirmed stops are held")

  // A stop for a session that was already replaced does nothing.
  val stale = StopFixture()
  try {
    input("e", "bye")
    tool("late", "e", "stop")
    stale.talk.close()
    delay(500)
    check(stale.ends == 0) { "a stop after the session closed ended it again" }
    println("PASS a delayed stop for a closed session is dropped")
  } finally { stale.close() }

  // The model's pause: the receipt goes first, then the microphone pauses within the mute grace.
  val paused = StopFixture()
  try {
    input("m", "pause the mic")
    tool("pause", "m", "mute")
    check(replies("pause").single().params.getString("result").let { JSONObject(it).getString("state") } == "applied") { "pause got no receipt" }
    check(!paused.talk.snapshot!!.muted) { "pause applied before its receipt could be sent" }
    withTimeout(2_000) { while (!paused.talk.snapshot!!.muted) delay(20) }
    println("PASS mute: receipt first, then the microphone pauses within the mute grace")
  } finally { paused.close() }

  // A model pause belongs to the connection it arrived on: a pause/resume, cold standby or engine
  // reconnect within the grace retires that connection, and the late pause must not override it.
  val overtaken = listOf<Pair<String, (StopFixture) -> Unit>>(
    "user pause and resume" to { f -> f.talk.setMuted(true); f.talk.setMuted(false); event(JSONObject().put("kind", "Mic").put("muted", false)) },
    "cold standby" to { _ -> event(JSONObject().put("kind", "Standby").put("state", "cold_standby").put("reason", "quiet")) },
    "engine reconnect" to { _ ->
      event(JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
      event(JSONObject().put("kind", "Connection").put("phase", "connected"))
    },
  )
  for ((name, overtake) in overtaken) {
    val f = StopFixture()
    try {
      input("o", "pause the mic")
      tool("late-pause", "o", "mute")
      check(replies("late-pause").size == 1) { "$name: pause got no receipt" }
      overtake(f)
      delay(600)
      check(!f.talk.snapshot!!.muted && f.talk.snapshot!!.open) { "$name: a late model pause overrode the newer state: ${f.talk.snapshot}" }
    } finally { f.close() }
  }
  println("PASS mute: a pause/resume, cold standby or engine reconnect within the grace drops the old model pause")

  // Without an owner, the model's stop is LiveTalk's own close.
  val ownerless = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  try {
    val talk = LiveTalk(Context(), ownerless, LiveTalkDelivery(), {}, {})
    talk.begin(null); talk.connect(talk.snapshot!!.sessionId)
    AudioClient.latest.listener.connected()
    val call = AudioClient.latest.calls.last { it.method == "audio.session.open" }
    AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", call.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "moss-live")).toString())
    event(JSONObject().put("kind", "Mic").put("muted", false))
    input("f", "be quiet")
    tool("own", "f", "stop", JSONObject().put("silent", true))
    check(!talk.snapshot!!.open) { "ownerless stop did not close" }
    println("PASS without an owner the stop is LiveTalk.close()")
  } finally { ownerless.cancel() }
}
