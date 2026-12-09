// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.agent.home.assistant.LiveTalk
import org.agentos.agent.home.assistant.LiveTalkDelivery
import org.json.JSONObject

// CON509-M3 end to end: the real GrokLiveDriver's events, in its real order, reach the real LiveTalk.
// "Be quiet" is confirmed only after new local sound started (Speech(true) first), and Live Talk must
// still close through its authoritative end path with no receipt. Network and Android media are fakes;
// the media fake emits Speech before the driver's callback, as LiveAudioIo does.

private fun Any.set(name: String, value: Any?) = javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
private fun Any.invoke(name: String, vararg args: Any?) =
  javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(this, *args)

private class Chain(silent: Boolean) {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  var ends = 0
  lateinit var talk: LiveTalk
  val driver = GrokLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "fal-grok"))
  init {
    talk = LiveTalk(Context(), scope, LiveTalkDelivery(), {}, {}, endRequested = { ends++; talk.close() })
    talk.begin(null); talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    val open = client.calls.last { it.method == "audio.session.open" }
    client.listener.event(JSONObject().put("type", "response").put("id", open.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "fal-grok")).toString())
    driver.set("socket", okhttp3.WebSocket())
    driver.set("sink", object : AudioDriver.Sink {
      override fun ready() {}; override fun text(text: String, final: Boolean) {}
      override fun completed() {}; override fun failed(code: String) { error(code) }; override fun released(restored: Boolean) {}
      override fun live(event: LiveAudioEvent) {
        val value = when (event) {
          is LiveAudioEvent.Mic -> JSONObject().put("kind", "Mic").put("muted", event.muted)
          is LiveAudioEvent.Speech -> JSONObject().put("kind", "Speech").put("active", event.active)
          is LiveAudioEvent.Input -> JSONObject().put("kind", "Input").put("itemId", event.itemId).put("text", event.text).put("final", event.final)
          is LiveAudioEvent.Tool -> JSONObject().put("kind", "Tool").put("callId", event.callId).put("itemId", event.itemId)
            .put("action", event.action).put("text", event.text).put("args", event.args)
          else -> return
        }
        client.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
          .put("kind", "Live").put("live", value)).toString())
      }
    })
    driver.invoke("ready")
    message("""{"type":"input_audio_buffer.speech_started","item_id":"u1"}""")
    message("""{"type":"input_audio_buffer.speech_stopped","item_id":"u1"}""")
    message("""{"type":"input_audio_buffer.committed","item_id":"u1"}""")
    message("""{"type":"response.created","response":{"id":"r1"}}""")
    message("""{"type":"response.output_item.added","response_id":"r1","item":{"id":"item1"}}""")
    message("""{"type":"conversation.item.added","item":{"id":"item1"},"previous_item_id":"u1"}""")
    val args = if (silent) """{\"action\":\"stop\",\"silent\":true}""" else """{\"action\":\"stop\"}"""
    message("""{"type":"response.function_call_arguments.done","response_id":"r1","call_id":"stop1","item_id":"item1","name":"taku_agent","arguments":"$args"}""")
    message("""{"type":"response.done","response":{"id":"r1","status":"completed"}}""")
  }
  fun message(text: String) { driver.invoke("handleMessage", JSONObject(text)) }
  fun receipts() = AudioClient.latest.calls.filter { it.method == "audio.live.tool" && it.params.optString("callId") == "stop1" }
  fun close() { driver.close(); talk.close(); scope.cancel() }
}

fun main() = runBlocking {
  LiveAudioIo.emitSpeech = true
  Chain(silent = true).run {
    try {
      driver.invoke("beginSpeech", null) // new local sound: the real localSpeechStarted path
      message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u1","transcript":"be quiet"}""")
      check(ends == 1 && !talk.snapshot!!.open) { "silent stop from the real Grok driver left Live Talk open: ${talk.snapshot?.lifecycle}" }
      check(receipts().isEmpty()) { "silent stop sent a receipt: ${receipts().map { it.params }}" }
    } finally { close() }
  }
  println("PASS CON509-M3 chain: real Grok driver -> real LiveTalk, silent stop during new speech closes at once with no receipt")

  Chain(silent = true).run {
    try {
      message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u1","transcript":"be quiet"}""")
      check(ends == 1 && !talk.snapshot!!.open) { "control: silent stop after speech ended did not close" }
    } finally { close() }
  }
  println("PASS CON509-M3 chain control: silent stop with no new speech closes")

  Chain(silent = false).run {
    try {
      message("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"u1","transcript":"goodbye"}""")
      check(receipts().size == 1) { "goodbye got no receipt" }
      withTimeout(2_000) { while (ends == 0) delay(20) }
      check(!talk.snapshot!!.open)
    } finally { close() }
  }
  println("PASS CON509-M3 chain control: a polite stop gets its receipt and closes within the grace")
}
