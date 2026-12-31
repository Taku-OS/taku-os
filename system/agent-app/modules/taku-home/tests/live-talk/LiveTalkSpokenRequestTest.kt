// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.agent.home.ScreenState
import org.agentos.audio.AudioClient
import org.json.JSONObject

private fun live(value: JSONObject) = AudioClient.latest.listener.event(JSONObject().put("type", "event").put("data",
  JSONObject().put("sessionId", "engine").put("kind", "Live").put("live", value)).toString())

/** A call for words Skydive heard and nobody wrote down: [item] is the utterance it answers. */
private fun spoken(call: String, item: String, action: String, text: String = "", evidence: String = "speech", args: JSONObject = JSONObject()) =
  live(JSONObject().put("kind", "Tool").put("callId", call).put("itemId", item).put("action", action).put("text", text)
    .put("args", args.toString()).put("evidence", evidence))

private fun replies(call: String) = AudioClient.latest.calls.filter { it.method == "audio.live.tool" && it.params.getString("callId") == call }
  .map { JSONObject(it.params.getString("result")) }

private fun refusal(block: () -> Unit) = (runCatching(block).exceptionOrNull() as? AssistantException)?.code

private class SpokenFixture(wake: Boolean = false) {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val delivery = LiveTalkDelivery()
  val talk = LiveTalk(Context(), scope, delivery, {}, {})
  init {
    android.media.AudioManager.currentMode = android.media.AudioManager.RINGER_MODE_VIBRATE
    ScreenState.isUsable = true
    delivery.onSubmit = { LiveReceipt("accepted", "t-${delivery.submitted.size}") }
    delivery.onTask = { _, _, id -> JSONObject().put("taskId", id).put("state", "running").put("terminal", false).put("turnId", "turn-$id") }
    if (wake) talk.beginWake("3f0b6a52-7c1f-4c5e-9f57-6f0d4f0c8a11") else talk.begin("chat")
    talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    client.listener.event(JSONObject().put("type", "response").put("id", client.calls.last { it.method == "audio.session.open" }.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "skydive")).toString())
    live(JSONObject().put("kind", "Mic").put("muted", false))
  }
  val pending get() = talk.snapshot!!.pendingConfirmation
  suspend fun until(what: String, condition: () -> Boolean) = withTimeoutOrNull(4_000) { while (!condition()) delay(5) } ?: error(what)
  fun close() { talk.close(); scope.cancel(); ScreenState.isUsable = true }
}

/** Skydive tells no words. What it says the user asked for is shown to them, and reaches the Agent only once they approve it. */
fun main() = runBlocking {
  val approve = SpokenFixture()
  try {
    check(approve.talk.snapshot!!.json().get("pendingConfirmation") == JSONObject.NULL)
    spoken("c1", "s1", "submit", "Book a table for two")
    val asked = approve.pending!!
    check(asked.action == "submit" && asked.text == "Book a table for two" && asked.taskId == null)
    check(approve.talk.snapshot!!.json().getJSONObject("pendingConfirmation").getString("id") == asked.id)
    check(approve.delivery.submitted.isEmpty() && replies("c1").isEmpty()) { "nothing goes before the user approves" }
    check(approve.talk.snapshot!!.run { input == null && transcript.isEmpty() }) { "the model's words were passed off as the user's" }
    spoken("c1b", "s1", "submit", "And order flowers")
    check(replies("c1b").single().getString("code") == "CONFIRMATION_PENDING" && approve.pending!!.id == asked.id)
    check(refusal { approve.talk.answerConfirmation("another", true) } == "CONFIRMATION_CHANGED")
    // The user may talk while they tap.
    live(JSONObject().put("kind", "Speech").put("active", true))
    approve.talk.answerConfirmation(asked.id, true)
    live(JSONObject().put("kind", "Speech").put("active", false))
    live(JSONObject().put("kind", "Playback").put("responseId", "r1").put("state", "stopped"))
    approve.until("submitted") { replies("c1").isNotEmpty() }
    check(approve.delivery.submitted.single().run { text == "Book a table for two" && callId == "c1" })
    check(replies("c1").single().getString("state") == "accepted" && approve.pending == null)
    check(refusal { approve.talk.answerConfirmation(asked.id, true) } == "CONFIRMATION_CHANGED") { "approved twice" }
    check(approve.talk.snapshot!!.transcript.isEmpty())
    println("PASS spoken submit: shown first, sent once as it was shown, answered with what became of it")

    approve.until("running") { approve.talk.snapshot!!.task?.state == "running" }
    spoken("c2", "s2", "steer", "Make it four")
    check(approve.pending!!.run { action == "steer" && taskId == "t-1" }) { "${approve.pending}" }
    approve.talk.answerConfirmation(approve.pending!!.id, true)
    approve.until("steered") { replies("c2").isNotEmpty() }
    check(approve.delivery.steered.single() == Triple("chat", "turn-t-1", "Make it four") && approve.delivery.sameTurnSteers.single())
    check(approve.delivery.submitted.size == 1)
    println("PASS spoken steer: the running turn only, never a new task")
  } finally { approve.close() }

  val decline = SpokenFixture()
  try {
    spoken("d1", "s1", "submit", "Delete my photos")
    decline.talk.answerConfirmation(decline.pending!!.id, false)
    check(replies("d1").single().run { getString("state") == "notSent" && getString("code") == "USER_DECLINED" } && decline.pending == null)
    spoken("d2", "s1", "submit", "Please delete my photos")
    check(replies("d2").single().getString("code") == "USER_DECLINED" && decline.pending == null) { "asked again for the same words" }
    spoken("d3", "s2", "submit", "Play music")
    val older = decline.pending!!.id
    spoken("d4", "s3", "submit", "Play jazz")
    check(replies("d3").single().getString("state") == "notSent" && decline.pending!!.text == "Play jazz") { "a newer request replaces the older one" }
    check(refusal { decline.talk.answerConfirmation(older, true) } == "CONFIRMATION_CHANGED") { "a tap on the old card approved the new one" }
    live(JSONObject().put("kind", "ToolCancelled").put("callId", "d4"))
    check(decline.pending == null && replies("d4").isEmpty()) { "the provider no longer waits" }
    check(decline.delivery.submitted.isEmpty())
    println("PASS spoken submit: declined, replaced or timed out sends nothing")

    // Nothing else takes the model's word for what the user said.
    spoken("e1", "", "submit", "From the shared screen", evidence = "none")
    check(replies("e1").single().getString("code") == "USER_REQUEST_REQUIRED")
    spoken("e2", "s4", "submit", "Claims a transcript", evidence = "transcript")
    check(replies("e2").single().getString("code") == "USER_REQUEST_REQUIRED" && decline.pending == null)
    spoken("e3", "s4", "confirm", "yes", args = JSONObject().put("optionIndex", 0))
    check(replies("e3").single().getString("message") == LiveTalk.ANSWER_ON_SCREEN)
    spoken("e4", "s4", "cancel", "cancel the task")
    check(replies("e4").single().getString("state") == "notSent" && decline.delivery.answered.isEmpty())
    println("PASS spoken: no transcript is made up; approvals and cancelling need the user's exact words or the screen")
  } finally { decline.close() }

  val locked = SpokenFixture()
  try {
    spoken("l1", "s1", "submit", "Text Anna")
    ScreenState.isUsable = false; locked.talk.refreshLock()
    check(locked.pending == null && replies("l1").single().getString("code") == "UNLOCK_REQUIRED")
    spoken("l2", "s2", "submit", "Text Anna")
    check(locked.pending == null && replies("l2").single().run { getString("state") == "blocked" && getString("code") == "UNLOCK_REQUIRED" })
    ScreenState.isUsable = true; locked.talk.refreshLock()
    spoken("l3", "s3", "submit", "Text Anna")
    ScreenState.isUsable = false // the lock is not noticed yet
    locked.talk.answerConfirmation(locked.pending!!.id, true)
    check(replies("l3").single().getString("code") == "UNLOCK_REQUIRED" && locked.delivery.submitted.isEmpty())
    ScreenState.isUsable = true; locked.talk.refreshLock()
    spoken("l4", "s4", "submit", "Text Anna")
    live(JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
    check(locked.pending == null && replies("l4").isEmpty()) { "the call it answered died with its connection" }
    println("PASS spoken: locked or reconnecting, nothing can be approved")
  } finally { locked.close() }

  // "Hey Taku, book a table": the very first words of a call without a chat.
  val wake = SpokenFixture(wake = true)
  try {
    spoken("w1", "s1", "submit", "Book a table")
    check(replies("w1").isEmpty() && wake.pending!!.text == "Book a table") { "the first sentence was dropped" }
    check(wake.talk.canOpenConversation(wake.talk.snapshot!!.sessionId))
    wake.talk.answerConfirmation(wake.pending!!.id, true)
    wake.until("submitted") { replies("w1").isNotEmpty() }
    check(wake.delivery.submitted.single().threadId == "thread-1" && replies("w1").single().getString("state") == "accepted")
    spoken("w2", "s2", "stop")
    withTimeout(2_000) { while (wake.talk.snapshot!!.open) delay(5) }
    println("PASS Hey Taku with a task: the first words ask for approval and get a conversation; hanging up by voice needs none")
  } finally { wake.close() }
}
