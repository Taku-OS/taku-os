// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.Context
import kotlinx.coroutines.*
import android.os.SystemClock
import org.agentos.agent.home.ScreenState
import org.agentos.audio.AudioClient
import org.json.JSONObject

private class FakeScreen : LiveScreenPort {
  override var available = true
  var problem: String? = null
  override fun blocked() = problem
  var watcher: LiveScreenPort.Watcher? = null
  override fun watch(watcher: LiveScreenPort.Watcher?) { this.watcher = watcher }
  val performed = mutableListOf<LiveScreenRequest>()
  var gate: CompletableDeferred<Unit>? = null
  /** Steps whose last check still allowed them. */
  val landed = mutableListOf<String>()
  /** Whether the phone finds that the model's own tap opened the window now in front. */
  var opened = false
  override fun aim() = LiveScreenAim(1, "com.example.shop", null)
  override fun follows(request: LiveScreenRequest, aim: LiveScreenAim) = opened && request.action == "text"
  override suspend fun perform(request: LiveScreenRequest, aim: LiveScreenAim, barred: () -> String?): String? {
    performed.add(request)
    gate?.await()
    barred()?.let { return it }
    landed.add(request.callId)
    return if (request.action == "tap") null else "no such place"
  }
  var cleared = 0
  override fun clearMarks() { cleared++ }
}

private fun live(value: JSONObject) = AudioClient.latest.listener.event(JSONObject().put("type", "event").put("data",
  JSONObject().put("sessionId", "engine").put("kind", "Live").put("live", value)).toString())
private fun step(call: String, action: String = "tap", deadline: Long = SystemClock.now + 20_000) = live(JSONObject().put("kind", "ScreenAction").put("callId", call).put("action", action)
  .put("args", JSONObject().put("x", 1).toString()).put("seenAt", 42).put("deadline", deadline))
private fun video(active: Boolean, masked: Boolean = false, source: String = "screen", reason: String = "") = live(JSONObject().put("kind", "Video")
  .put("source", source).put("active", active).put("masked", masked).put("reason", reason).put("phase", if (active) "active" else if (masked) "masked" else "off"))
private fun replies(call: String) = AudioClient.latest.calls.filter { it.method == "audio.live.tool" && it.params.getString("callId") == call }
  .map { JSONObject(it.params.getString("result")) }

private class ScreenFixture(val screen: FakeScreen = FakeScreen(), var screenshots: Boolean = true, provider: String = "skydive") {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val published = mutableListOf<LiveTalkSnapshot>()
  val delivery = LiveTalkDelivery()
  val talk = LiveTalk(Context(), scope, delivery, { published += it }, {}, assistScreenshotsEnabled = { screenshots }, screen = screen)
  init {
    android.media.AudioManager.currentMode = android.media.AudioManager.RINGER_MODE_VIBRATE
    ScreenState.isUsable = true
    talk.begin("chat"); talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    client.listener.event(JSONObject().put("type", "response").put("id", client.calls.last { it.method == "audio.session.open" }.id).put("ok", true)
      .put("result", JSONObject().put("sessionId", "engine").put("profileId", provider)).toString())
    live(JSONObject().put("kind", "Mic").put("muted", false))
  }
  val open get() = AudioClient.latest.calls.first { it.method == "audio.session.open" }.params
  val can get() = talk.snapshot!!.capabilities
  fun close() { talk.close(); scope.cancel(); ScreenState.isUsable = true }
}

/** What a model does on the screen: only while the user shares it, one step at a time, each answered once. */
fun main() = runBlocking {
  for (off in listOf(ScreenFixture(FakeScreen().apply { available = false }), ScreenFixture(screenshots = false))) try {
    check(!off.open.has("screenActions")) { "a phone that carries nothing out offers nothing" }
    video(true); step("a")
    check(!off.can.act && replies("a").single().getString("state") == "failed" && off.screen.performed.isEmpty() && off.screen.watcher == null)
  } finally { off.close() }
  println("PASS screen: not offered while the service or assistant screenshots are off")

  val call = ScreenFixture()
  try {
    val screen = call.screen
    check(call.open.getBoolean("screenActions") && !call.can.act && screen.watcher == null) { "offered, but nothing is shared yet" }
    step("early")
    check(replies("early").single().getString("message") == LiveScreenActions.NOT_SHARED && screen.performed.isEmpty())
    video(true)
    check(call.can.act && call.can.annotate && screen.watcher != null) { "${call.can}" }
    step("a"); step("b", "swipe"); step("a")
    check(screen.performed.map { it.callId } == listOf("a", "b")) { "a step runs once and is not tried again" }
    check(screen.performed.first().run { seenAt == 42L && args.getInt("x") == 1 })
    check(replies("a").single().getString("state") == "done" && replies("b").single().run { getString("state") == "failed" && getString("message") == "no such place" })

    screen.problem = LiveScreenGuard.SENSITIVE_APP; screen.watcher!!.changed()
    check(!call.can.act && !call.can.annotate && call.can.screenShare)
    screen.problem = null; screen.watcher!!.changed()
    check(call.can.act)
    println("PASS screen: act and annotate follow what the phone allows at the moment")

    // Each of these withdraws what was already begun and what waits behind it.
    fun withdrawn(name: String, reason: String?, restore: () -> Unit, happens: () -> Unit) {
      val gate = CompletableDeferred<Unit>(); screen.gate = gate
      val marks = screen.cleared
      step("$name-1"); step("$name-2")
      happens()
      gate.complete(Unit); screen.gate = null
      check(screen.landed.none { it.startsWith(name) }) { "$name: ${screen.landed}" }
      check(screen.cleared > marks) { "$name left the marks" }
      if (reason != null) for (id in listOf("$name-1", "$name-2")) check(replies(id).single().run { getString("state") == "failed" && getString("message") == reason }) { "$id ${replies(id)}" }
      restore()
      check(call.can.act) { "$name: not restored" }
    }
    withdrawn("hand", LiveScreenActions.TAKEN_OVER, {}) { screen.watcher!!.takenOver() }
    withdrawn("masked", LiveScreenActions.NOT_SHARED, { video(true) }) { video(false, masked = true, reason = "FLAG_SECURE") }
    withdrawn("off", LiveScreenActions.NOT_SHARED, { video(true) }) { call.talk.setVideo("none"); check(!call.can.act && screen.watcher == null) }
    withdrawn("lock", LiveScreenGuard.LOCKED, { ScreenState.isUsable = true; call.talk.refreshLock() }) { ScreenState.isUsable = false; call.talk.refreshLock(); check(!call.can.act) }
    withdrawn("reconnect", null, { live(JSONObject().put("kind", "Connection").put("phase", "connected")); video(true) }) {
      live(JSONObject().put("kind", "Connection").put("phase", "reconnecting"))
    }
    check(replies("reconnect-1").isEmpty() && replies("reconnect-2").isEmpty()) { "answered on a connection that never asked" }

    val gate = CompletableDeferred<Unit>(); screen.gate = gate
    step("m1"); step("m2")
    screen.watcher!!.moved()
    check(replies("m2").single().getString("message") == LiveScreenActions.SCREEN_CHANGED && replies("m1").isEmpty())
    step("m3"); live(JSONObject().put("kind", "ToolCancelled").put("callId", "m3")); live(JSONObject().put("kind", "ToolCancelled").put("callId", "m1"))
    gate.complete(Unit); screen.gate = null
    check(replies("m3").isEmpty() && replies("m1").isEmpty() && screen.landed.none { it.startsWith("m") }) { "a cancelled step happened" }
    step("m4"); check(replies("m4").single().getString("state") == "done")
    println("PASS screen: hand, mask, share off, lock, reconnect, scroll and cancel each stop what was begun")

    // Another window: what waits was meant for the old one. Only text may follow the model's own tap.
    for (opened in listOf(false, true)) {
      val tap = CompletableDeferred<Unit>(); screen.gate = tap; screen.opened = opened
      val name = "w$opened"; val before = screen.cleared
      step("$name-tap"); step("$name-text", "text"); step("$name-back", "back")
      screen.watcher!!.switched()
      check(screen.cleared > before) { "marks of the old window stayed" }
      check(replies("$name-back").single().getString("message") == LiveScreenActions.SCREEN_CHANGED)
      check(replies("$name-text").size == if (opened) 0 else 1) { "$name: ${replies("$name-text")}" }
      tap.complete(Unit); screen.gate = null
      check(screen.landed.filter { it.startsWith(name) } == listOf("$name-tap") + if (opened) listOf("$name-text") else emptyList()) { "$name: ${screen.landed}" }
    }
    println("PASS screen: another window voids every waiting step at once, except text for the field the model's own tap opened")

    // Taku Audio stops waiting at the deadline. A step is refused from then on, wherever it has got to.
    val late = CompletableDeferred<Unit>(); screen.gate = late
    val deadline = SystemClock.now + 20_000
    step("t1", deadline = deadline); step("t2", deadline = deadline); step("t3", deadline = deadline + 1)
    SystemClock.now = deadline
    late.complete(Unit); screen.gate = null
    check(screen.landed.filter { it.startsWith("t") } == listOf("t3") && screen.performed.none { it.callId == "t2" }) { "${screen.landed}" }
    for (id in listOf("t1", "t2")) check(replies(id).single().getString("message") == LiveScreenActions.EXPIRED)
    step("t4", deadline = SystemClock.now); step("t5", deadline = 0)
    check(screen.landed.none { it == "t4" || it == "t5" } && replies("t5").single().getString("state") == "failed")
    println("PASS screen: a step that is overdue when it starts, after a wait or on arrival never lands")

    // Whoever notices the lock first: here a finished answer, a task the model asks for and the poll.
    val noticed = listOf<Pair<String, () -> Unit>>(
      "announce" to { live(JSONObject().put("kind", "Playback").put("responseId", "r").put("state", "stopped")) },
      "tool" to { live(JSONObject().put("kind", "Tool").put("callId", "lt").put("itemId", "i-other").put("action", "submit").put("text", "x").put("args", "{}").put("evidence", "speech")) },
      "poll" to { call.talk.refreshLock() },
    )
    for ((name, notice) in noticed) {
      live(JSONObject().put("kind", "Tool").put("callId", "ask-$name").put("itemId", "i-$name").put("action", "submit").put("text", "Text Anna").put("args", "{}").put("evidence", "speech"))
      val asked = call.talk.snapshot!!.pendingConfirmation!!.id
      val hold = CompletableDeferred<Unit>(); screen.gate = hold
      step("lock-$name")
      val marks = screen.cleared; val from = call.published.size
      ScreenState.isUsable = false
      notice()
      // The end of an answer is shown before anybody asks for the lock; from then on there is one step, to the whole of it.
      val shown = call.published.drop(from).drop(if (name == "announce") 1 else 0)
      check(shown.size == 1 && shown.single().run { lockScreenMode && pendingConfirmation == null && !screenOperable }) {
        "$name: shown on the way to the lock: ${shown.map { Triple(it.lockScreenMode, it.pendingConfirmation != null, it.screenOperable) }}" }
      check(screen.cleared > marks && replies("lock-$name").single().getString("message") == LiveScreenGuard.LOCKED) { "$name: ${replies("lock-$name")}" }
      check(replies("ask-$name").single().getString("code") == "UNLOCK_REQUIRED") { "$name: ${replies("ask-$name")}" }
      ScreenState.isUsable = true; call.talk.refreshLock()
      hold.complete(Unit); screen.gate = null
      check(screen.landed.none { it == "lock-$name" }) { "$name: landed after the unlock" }
      check(runCatching { call.talk.answerConfirmation(asked, true) }.isFailure && call.delivery.submitted.isEmpty()) { "$name: approved after the unlock" }
    }
    println("PASS screen: the lock withdraws steps, marks and the task waiting for approval, whoever notices it first")

    call.screenshots = false; step("s1")
    check(replies("s1").single().getString("state") == "failed") { "assistant screenshots were turned off meanwhile" }
    call.screenshots = true
    // Off and on again: what was begun before stays withdrawn, whether the phone tells of it, a step asks or nobody noticed in time.
    val switched = listOf<Pair<String, () -> Unit>>(
      "told" to { call.screenshots = false; screen.watcher!!.changed(); check(!call.can.act) },
      "asked" to { call.screenshots = false; step("asked-3") },
      "late" to { screen.watcher!!.screenshotsSwitched() },
    )
    for ((name, notice) in switched) {
      val hold = CompletableDeferred<Unit>(); screen.gate = hold
      step("$name-1"); step("$name-2")
      notice()
      call.screenshots = true; screen.watcher!!.changed()
      check(call.can.act) { "$name: a new permission" }
      hold.complete(Unit); screen.gate = null
      check(screen.landed.none { it.startsWith(name) }) { "$name: ${screen.landed}" }
      for (id in listOf("$name-1", "$name-2")) check(replies(id).single().getString("state") == "failed") { "$id ${replies(id)}" }
      step("$name-4"); check(replies("$name-4").single().getString("state") == "done") { "$name: what comes under the new permission lands" }
    }
    println("PASS screen: a withdrawn permission never comes back for what was begun under it")
    val marks = screen.cleared
    call.talk.close()
    check(screen.watcher == null && screen.cleared > marks && !call.can.act)
    println("PASS screen: hanging up clears the marks and stops watching")
  } finally { call.close() }

  val deaf = ScreenFixture(provider = "gemini-live")
  try { video(true); check(!deaf.can.act && !deaf.can.annotate) { "Gemini Live does not operate the phone" } } finally { deaf.close() }
}
