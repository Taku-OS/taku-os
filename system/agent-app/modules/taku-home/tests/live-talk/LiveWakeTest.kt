// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import org.agentos.agent.home.ScreenState
import org.agentos.audio.AudioClient
import org.json.JSONObject
import java.util.UUID

/**
 * Hey Taku (Part C): `assistant/live-wake` accepts only the platform-signed Taku Audio and exactly
 * `{wakeId, locked}`; the wake call opens a normal Live session with the user's provider (none named)
 * and `wake: <wakeId>` once, in a new conversation, without a chat or a start cue of its own.
 */
private fun respond(client: AudioClient, id: String, provider: String) =
  client.listener.event(JSONObject().put("type", "response").put("id", id).put("ok", true)
    .put("result", JSONObject().put("sessionId", "engine").put("profileId", provider)).toString())
private fun live(client: AudioClient, value: JSONObject) =
  client.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
    .put("kind", "Live").put("live", value)).toString())
private fun opens(client: AudioClient) = client.calls.filter { it.method == "audio.session.open" }
private fun invalid(params: JSONObject?, extrasEmpty: Boolean = true) = try {
  LiveWake.parse(params, extrasEmpty); false
} catch (e: AssistantException) { e.code == "INVALID_ARGUMENT" }

fun main() {
  // The gate: the removed assistant/live-attach rule, nothing else.
  val audio = arrayOf(LiveWake.ENGINE_PACKAGE)
  check(LiveWake.callerAllowed("org.agentos.audio", audio) { true })
  check(!LiveWake.callerAllowed("org.agentos.audio", audio) { false }) { "an unsigned Taku Audio is refused" }
  check(!LiveWake.callerAllowed("org.agentos.audio", arrayOf("com.example.spoof")) { true }) { "a claimed name of another UID is refused" }
  check(!LiveWake.callerAllowed("org.agentos.audio", null) { true })
  check(!LiveWake.callerAllowed(null, audio) { true })
  for (other in listOf("com.android.shell", "android", "org.agentos.agent", "com.example.app"))
    check(!LiveWake.callerAllowed(other, arrayOf(other)) { true }) { "$other must not wake Live" }
  var signatureRead = false
  check(!LiveWake.callerAllowed("com.example.app", arrayOf("com.example.app")) { signatureRead = true; true })
  check(!signatureRead) { "the signature is read only for Taku Audio's own UID" }
  println("PASS live-wake gate: only the platform-signed org.agentos.audio UID; shell, system and apps are refused")

  val wakeId = UUID.randomUUID().toString()
  check(LiveWake.parse(JSONObject().put("wakeId", wakeId).put("locked", false)) == LiveWake.Request(wakeId, false))
  check(LiveWake.parse(JSONObject().put("wakeId", wakeId).put("locked", true)).locked)
  check(invalid(null))
  check(invalid(JSONObject()))
  check(invalid(JSONObject().put("wakeId", wakeId)))
  check(invalid(JSONObject().put("locked", false)))
  check(invalid(JSONObject().put("wakeId", wakeId).put("locked", false).put("provider", "moss-live")))
  check(invalid(JSONObject().put("wakeId", "audio-12").put("locked", false)))
  check(invalid(JSONObject().put("wakeId", "$wakeId ").put("locked", false)))
  check(invalid(JSONObject().put("wakeId", 7).put("locked", false)))
  check(invalid(JSONObject().put("wakeId", wakeId).put("locked", "false")))
  check(invalid(JSONObject().put("wakeId", wakeId).put("locked", 0)))
  check(invalid(JSONObject().put("wakeId", wakeId).put("locked", false), extrasEmpty = false))
  println("PASS live-wake arguments: exactly {wakeId: UUID, locked: boolean}")

  check(LiveWake.refusal(liveOpen = true, liveLifecycle = "connecting", voiceBusy = false) == "VOICE_BUSY")
  check(LiveWake.refusal(liveOpen = true, liveLifecycle = "active", voiceBusy = false) == "VOICE_BUSY")
  check(LiveWake.refusal(liveOpen = true, liveLifecycle = "failed", voiceBusy = false) == null)
  check(LiveWake.refusal(liveOpen = true, liveLifecycle = "disconnected", voiceBusy = false) == null)
  check(LiveWake.refusal(liveOpen = false, liveLifecycle = "closed", voiceBusy = false) == null)
  check(LiveWake.refusal(liveOpen = false, liveLifecycle = null, voiceBusy = true) == "VOICE_BUSY")
  check(LiveWake.overApp(locked = false, screenUsable = true))
  check(!LiveWake.overApp(locked = true, screenUsable = true)) { "no overlay over the keyguard" }
  check(!LiveWake.overApp(locked = false, screenUsable = false)) { "no overlay once the phone locked" }
  println("PASS live-wake admission: a running Live call keeps the microphone; overlay only over an unlocked app")

  fun settings(enabled: Boolean, state: String) = JSONObject().put("wake", JSONObject().put("enabled", enabled).put("state", state))
  check(LiveWake.ensureNeeded(settings(true, "off"))) { "on but not armed in this boot: Home starts listening" }
  check(!LiveWake.ensureNeeded(settings(false, "off"))) { "Hey Taku off (the default): Home starts nothing" }
  for (state in listOf("listening", "paused", "stopped", "blocked"))
    check(!LiveWake.ensureNeeded(settings(true, state))) { "$state needs no start" }
  check(!LiveWake.ensureNeeded(JSONObject())) { "an engine without wake settings is not started" }
  check(LiveWake.ensureNeeded(null)) { "an unreadable settings read still lets listening resume after boot" }
  println("PASS ensure wake: Home starts Taku Audio only when listening is on and not armed")

  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val cues = mutableListOf<String>()
  val delivery = LiveTalkDelivery()
  val talk = LiveTalk(Context(), scope, delivery, {}, {}, { cues += it })
  try {
    // Unlocked: a new conversation, no chat host, the user's provider and the capture named once.
    ScreenState.isUsable = true
    val session = talk.beginWake(wakeId)!!
    check(cues.isEmpty()) { "Taku Audio already cued the wake: $cues" }
    check(delivery.threadsCreated == 0 && talk.snapshot!!.threadId == null) { "no conversation before the user speaks: ${talk.snapshot}" }
    talk.connect(session)
    val client = AudioClient.latest
    check(client.promotions == 1 && client.connects == 1)
    client.listener.connected()
    val open = opens(client).single()
    check(open.params.getString("purpose") == "LIVE_TALK")
    check(open.params.getString("wake") == wakeId)
    check(!open.params.has("profileId")) { "the engine opens the user's provider; Agent never names one (never MOSS)" }
    check(!open.params.has("greet")) { "the engine greets for a wake by itself" }
    check(!open.params.has("video") && open.params.getJSONArray("history").length() == 0)
    check(open.params.keys().asSequence().toSet() == setOf("purpose", "requestKey", "muted", "history", "startCue", "wake")) { open.params.toString() }
    respond(client, open.id, "fal-grok")
    live(client, JSONObject().put("kind", "Mic").put("muted", false))
    check(talk.snapshot!!.lifecycle == "active" && talk.snapshot!!.provider == "fal-grok" && !talk.snapshot!!.lockScreenMode)
    check(delivery.threadsCreated == 0) { "a greeting alone creates no conversation" }
    // The user's first words create the call's one conversation.
    live(client, JSONObject().put("kind", "Input").put("itemId", "w1").put("text", "What's the weather").put("final", false))
    check(delivery.threadsCreated == 0) { "a partial caption creates no conversation" }
    live(client, JSONObject().put("kind", "Input").put("itemId", "w1").put("text", "What's the weather").put("final", true))
    check(delivery.threadsCreated == 1 && talk.snapshot!!.threadId == "thread-1") { "a new conversation: ${talk.snapshot}" }
    check(delivery.gatewayReads.none { it.first == "readSession" }) { "a new conversation has no history to read" }
    live(client, JSONObject().put("kind", "Input").put("itemId", "w2").put("text", "And tomorrow").put("final", true))
    check(delivery.threadsCreated == 1) { "one conversation per wake call" }
    println("PASS wake call: LIVE_TALK open with wake=<wakeId> and no provider/greet, no own start cue; conversation at the first words")

    // A wake while the call runs is ignored; the running call is untouched.
    val created = AudioClient.created
    check(talk.beginWake(UUID.randomUUID().toString()) == null)
    check(talk.snapshot!!.sessionId == session && talk.snapshot!!.lifecycle == "active" && AudioClient.created == created)
    println("PASS wake while Live runs: ignored, no second session")

    // Only the engine reconnects. No second session or capture is opened by the client.
    live(client, JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
    check(talk.snapshot!!.connection.phase == "reconnecting" && talk.snapshot!!.lifecycle == "active")
    live(client, JSONObject().put("kind", "Connection").put("phase", "connected"))
    check(AudioClient.created == created && opens(client).size == 1)
    check(talk.snapshot!!.threadId == "thread-1" && delivery.threadsCreated == 1)
    client.listener.event(JSONObject().put("type", "event").put("data", JSONObject().put("sessionId", "engine")
      .put("kind", "Closed").put("reason", "NETWORK_FAILED")).toString())
    check(talk.snapshot!!.lifecycle == "closed" && talk.snapshot!!.endReason == "call_interrupted")
    check(delivery.savedCalls.single().getString("threadId") == "thread-1")
    println("PASS wake reconnect: same conversation, wake not sent again")

    // Home may be in the background: a refused promotion is no failure, Taku Audio holds the microphone.
    AudioClient.promotionAllowed = false
    val background = talk.beginWake(UUID.randomUUID().toString())!!
    talk.connect(background)
    check(talk.snapshot!!.lifecycle == "connecting" && talk.snapshot!!.error == null) { "${talk.snapshot}" }
    check(AudioClient.latest.connects == 1)
    AudioClient.latest.listener.connected()
    check(opens(AudioClient.latest).single().params.has("wake"))
    talk.close()
    // An ordinary entry still needs the promotion.
    talk.begin(null)
    talk.connect(talk.snapshot!!.sessionId)
    check(talk.snapshot!!.lifecycle == "closed" && talk.snapshot!!.error == "FOREGROUND_REQUIRED")
    AudioClient.promotionAllowed = true
    // A failed Live call does not hold the microphone: a wake replaces it.
    val replacing = talk.beginWake(UUID.randomUUID().toString())
    check(replacing != null && talk.snapshot!!.sessionId == replacing && talk.snapshot!!.lifecycle == "connecting")
    talk.close()
    check(delivery.threadsCreated == 1) { "wake calls nobody spoke in leave no conversation: ${delivery.threadsCreated}" }
    println("PASS wake from the background: refused promotion still opens; a failed call is replaced")

    // Locked: the locked Live call, audio only, with the capture.
    ScreenState.isUsable = false
    val lockedWake = UUID.randomUUID().toString()
    val locked = talk.beginWake(lockedWake)!!
    talk.connect(locked)
    AudioClient.latest.listener.connected()
    val lockedOpen = opens(AudioClient.latest).single()
    check(lockedOpen.params.getString("wake") == lockedWake && !lockedOpen.params.has("video"))
    check(talk.snapshot!!.lockScreenMode) { "the locked gate applies: ${talk.snapshot}" }
    respond(AudioClient.latest, lockedOpen.id, "gemini-live")
    live(AudioClient.latest, JSONObject().put("kind", "Mic").put("muted", false))
    check(talk.snapshot!!.lifecycle == "active" && talk.snapshot!!.lockScreenMode)
    fun openError(id: String) = runBlocking {
      try { talk.conversationForOpen(id); error("Should have rejected this card") }
      catch (e: AssistantException) { e.code }
    }
    check(openError(locked) == "DEVICE_LOCKED")
    talk.close()
    check(delivery.threadsCreated == 1 && delivery.savedCalls.size == 1) { "a silent wake leaves no chat or record" }
    ScreenState.isUsable = true
    println("PASS locked wake: locked Live call with the capture, no video")

    // An explicit tap can create the chat without speech. A failed attempt can be retried in place.
    val tapped = talk.beginWake(UUID.randomUUID().toString())!!
    check(openError(locked) == "SESSION_CHANGED")
    delivery.threadGate = CompletableDeferred<Unit>().apply { completeExceptionally(IllegalStateException("Broker unavailable")) }
    check(openError(tapped) == "THREAD_UNAVAILABLE" && talk.snapshot!!.threadId == null)
    delivery.threadGate = null
    runBlocking {
      check(talk.conversationForOpen(tapped) == "thread-2")
      check(talk.conversationForOpen(tapped) == "thread-2")
    }
    check(talk.snapshot!!.sessionId == tapped && delivery.threadsCreated == 2)
    talk.close()
    check(openError(tapped) == "SESSION_CHANGED")
    println("PASS wake card: no speech required, retry keeps session, duplicate and stale taps are safe")

    // A request spoken before the conversation exists waits for it instead of creating a second one.
    val gate = CompletableDeferred<Unit>()
    delivery.threadGate = gate
    delivery.onSubmit = { LiveReceipt("accepted", "task-1") }
    val before = delivery.threadsCreated
    val slow = talk.beginWake(UUID.randomUUID().toString())!!
    check(talk.snapshot!!.threadId == null)
    talk.connect(slow)
    AudioClient.latest.listener.connected()
    respond(AudioClient.latest, opens(AudioClient.latest).single().id, "moss-live")
    live(AudioClient.latest, JSONObject().put("kind", "Mic").put("muted", false))
    val opening = scope.async { talk.conversationForOpen(slow) }
    check(!opening.isCompleted)
    live(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "u1").put("text", "Find coffee shops").put("final", true))
    live(AudioClient.latest, JSONObject().put("kind", "Tool").put("callId", "submit-u1").put("itemId", "u1").put("action", "submit")
      .put("text", "Find three nearby quiet coffee shops").put("args", "{}").put(LiveTalk.USER_INPUT_ID, "u1"))
    check(delivery.submitted.isEmpty()) { "the request waits for the wake conversation" }
    delivery.threadGate = null
    gate.complete(Unit)
    runBlocking { withTimeout(5_000) { while (delivery.submitted.isEmpty()) delay(10) } }
    val thread = "thread-${before + 1}"
    check(runBlocking { opening.await() } == thread)
    check(delivery.threadsCreated == before + 1) { "one conversation for the wake call: ${delivery.threadsCreated - before}" }
    check(delivery.submitted.single().threadId == thread && talk.snapshot!!.threadId == thread) { "${delivery.submitted} ${talk.snapshot}" }
    println("PASS wake conversation: a tap, first speech and a request share one creation")

    talk.close()
    val replaced = talk.beginWake(UUID.randomUUID().toString())!!
    val late = CompletableDeferred<Unit>()
    delivery.threadGate = late
    val pending = scope.async { runCatching { talk.conversationForOpen(replaced) }.exceptionOrNull() }
    talk.close()
    val fresh = talk.beginWake(UUID.randomUUID().toString())!!
    late.complete(Unit)
    check((runBlocking { pending.await() } as AssistantException).code == "SESSION_CHANGED")
    check(talk.snapshot!!.sessionId == fresh && talk.snapshot!!.threadId == null)
    println("PASS wake card: late creation cannot open a replacement session")

    // The tap's Activity stops (and cancels its wait) while the conversation is still being created: the
    // creation still binds it to the call, the user's words reuse it, and the cancelled tap never navigates.
    talk.close()
    val left = talk.beginWake(UUID.randomUUID().toString())!!
    talk.connect(left)
    AudioClient.latest.listener.connected()
    respond(AudioClient.latest, opens(AudioClient.latest).single().id, "moss-live")
    live(AudioClient.latest, JSONObject().put("kind", "Mic").put("muted", false))
    val leftGate = CompletableDeferred<Unit>()
    delivery.threadGate = leftGate
    val beforeLeft = delivery.threadsCreated
    var navigated = false
    val tap = scope.launch { talk.conversationForOpen(left); navigated = true }
    check(tap.isActive && talk.snapshot!!.threadId == null)
    tap.cancel()
    delivery.threadGate = null
    leftGate.complete(Unit)
    val leftThread = "thread-${beforeLeft + 1}"
    check(delivery.threadsCreated == beforeLeft + 1 && talk.snapshot!!.threadId == leftThread) { "bound without its waiter: ${talk.snapshot}" }
    live(AudioClient.latest, JSONObject().put("kind", "Input").put("itemId", "l1").put("text", "Are you there").put("final", true))
    check(delivery.threadsCreated == beforeLeft + 1) { "the first words reuse the created conversation: ${delivery.threadsCreated - beforeLeft}" }
    check(talk.snapshot!!.sessionId == left && talk.snapshot!!.threadId == leftThread) { "live-get shows the conversation: ${talk.snapshot}" }
    check(tap.isCancelled && !navigated) { "a cancelled tap never navigates late" }
    check(runBlocking { talk.conversationForOpen(left) } == leftThread && delivery.threadsCreated == beforeLeft + 1)
    println("PASS wake card: a tap that stops waiting still binds the one created conversation, without late navigation")
  } finally { talk.close(); scope.cancel(); AudioClient.promotionAllowed = true; ScreenState.isUsable = true }
}
