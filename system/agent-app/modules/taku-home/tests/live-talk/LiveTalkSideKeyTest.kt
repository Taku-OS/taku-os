// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.agent.home.ScreenState
import org.agentos.audio.AudioClient
import org.json.JSONObject

private fun mic() = AudioClient.latest.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
  .put("kind", "Live").put("live", JSONObject().put("kind", "Mic").put("muted", false))).toString())

/** A call the side key starts has no chat, like Hey Taku's, but nobody holds the microphone for it yet. */
fun main() = runBlocking {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val cues = mutableListOf<String>()
  val delivery = LiveTalkDelivery()
  val talk = LiveTalk(Context(), scope, delivery, {}, {}, startCue = { cues.add(it) })
  ScreenState.isUsable = true
  try {
    AudioClient.promotionAllowed = false
    talk.connect(talk.beginSideKey()!!)
    check(talk.snapshot!!.run { !open && error == "FOREGROUND_REQUIRED" && endReason == "connect_failed" }) { "${talk.snapshot}" }
    check(AudioClient.latest.promotions == 1 && AudioClient.latest.connects == 0) { "went on without the foreground" }
    println("PASS side key: a refused foreground promotion ends the call with FOREGROUND_REQUIRED")

    AudioClient.promotionAllowed = true
    val session = talk.beginSideKey()!!
    check(cues == listOf("side_key", "side_key") && talk.canOpenConversation(session) && talk.snapshot!!.threadId == null)
    talk.connect(session)
    val client = AudioClient.latest
    client.listener.connected()
    val open = client.calls.single { it.method == "audio.session.open" }
    check(client.promotions == 1 && !open.params.has("wake") && !open.params.has("video")) { "${open.params}" }
    client.listener.event(JSONObject().put("type", "response").put("id", open.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", "moss-live")).toString())
    mic()
    check(talk.snapshot!!.run { lifecycle == "active" && threadId == null } && delivery.threadsCreated == 0) { "a chat nobody asked for" }
    check(talk.beginSideKey() == null && talk.snapshot!!.sessionId == session)
    println("PASS side key: a call without a chat, a wake capture or a second start cue")

    check(LiveSideKey.action(callOpen = false, locked = false, canTalk = true) == LiveSideKey.Action.Start)
    check(LiveSideKey.action(callOpen = false, locked = false, canTalk = false) == LiveSideKey.Action.Text)
    for (locked in listOf(false, true)) for (canTalk in listOf(false, true))
      check(LiveSideKey.action(callOpen = true, locked = locked, canTalk = canTalk) == LiveSideKey.Action.HangUp) { "holding it again hangs up, locked or not" }
    for (canTalk in listOf(false, true)) check(LiveSideKey.action(callOpen = false, locked = true, canTalk = canTalk) == LiveSideKey.Action.Refuse)

    val press = LiveSideKey.Press()
    press.prepare(1, LiveSideKey.Action.Start)
    check(press.take(1) == LiveSideKey.Action.Start && press.take(1) == null) { "one press acts once" }
    press.prepare(2, LiveSideKey.Action.HangUp)
    check(press.take(3) == null && press.take(2) == null) { "a stale press acts on nothing" }
    press.prepare(4, LiveSideKey.Action.Start); press.prepare(5, null)
    check(press.take(5) == null) { "a later invocation of another kind inherits nothing" }
    println("PASS side key: start, hang up, refuse on the lock screen; one press acts once")
  } finally { AudioClient.promotionAllowed = true; talk.close(); scope.cancel() }
}
