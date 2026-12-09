package org.agentos.agent.home

import com.android.systemui.taku.island.IslandPayload
import org.agentos.agent.home.island.LiveIslandCard
import org.json.JSONObject

private fun check(condition: Boolean, label: String) { if (!condition) throw AssertionError(label) }

/** The Live capsule must pass SystemUI's own island payload validator in every Live Talk state. */
fun main() {
  val taku = IslandPayload.Publisher("org.agentos.agent", true)
  val base = LiveIslandCard.View("active", muted = false, speech = false, playback = "stopped", input = null, output = null, task = null, canOpen = true)
  val states = listOf(
    base,
    base.copy(speech = true, input = "What's the weather in Taipei?"),
    base.copy(playback = "speaking", output = "It is sunny, 24 degrees. ".repeat(80)),
    base.copy(muted = true),
    base.copy(task = "running"),
    base.copy(lifecycle = "connecting"),
    base.copy(lifecycle = "disconnected"),
    base.copy(input = "台北今天天氣如何？🌤".repeat(100)),
    base.copy(standby = "hot_standby"),
    base.copy(standby = "cold_standby", wakeMode = "keyword", wakeWord = "Hey Taku"),
    base.copy(standby = "cold_standby", wakeMode = "speech"),
    base.copy(standby = "cold_standby"),
    base.copy(videoSource = "screen", videoActive = true),
    base.copy(videoSource = "screen", videoActive = true, muted = true),
    base.copy(videoSource = "screen", videoActive = false, videoMasked = true),
    base.copy(videoSource = "screen", videoActive = false, videoMasked = true, videoReason = "FLAG_SECURE"),
    base.copy(videoSource = "camera", videoActive = true),
    base.copy(videoSource = "camera", videoActive = true, robot = "moving"),
    base.copy(videoSource = "camera", videoActive = false, videoMasked = true, robot = "stopped"),
    base.copy(robot = "connecting"),
    base.copy(robot = "ready"),
    base.copy(robot = "moving"),
    base.copy(robot = "fallen"),
    base.copy(robot = "stopped"),
    base.copy(robot = "unreachable"),
    base.copy(robot = "unauthorized", muted = true),
    base.copy(lifecycle = "connecting", connectionPhase = "reconnecting"),
    base.copy(connectionPhase = "reconnecting", output = "An old caption", playback = "speaking"),
    base.copy(connectionPhase = "reconnecting", standby = "hot_standby"),
    base.copy(lifecycle = "failed", error = "PROVIDER_BILLING"),
    base.copy(lifecycle = "failed", error = "PROVIDER_AUTH_FAILED"),
  )
  // A wake-started Live has no conversation thread yet: the same states without an open intent.
  val threadless = states.map { it.copy(canOpen = false) }
  for (view in states + threadless + states.map { it.copy(locked = true) }) {
    val payload = LiveIslandCard.payload(view)
    val parsed = IslandPayload.parse(payload.toString(), taku)
    check(parsed.isValid, "valid payload for $view: ${parsed.error}")
    // Mirror IslandExtractor: every declared key (actions, tapAction, primaryAction) needs a notification
    // action, and the publisher attaches exactly LiveIslandCard.actions(view).
    val expanded = payload.getJSONObject("expanded")
    val declared = (0 until expanded.getJSONArray("actions").length()).map(expanded.getJSONArray("actions")::getString).toMutableSet()
    listOf("tapAction", "primaryAction").forEach { key -> expanded.optString(key).takeIf(String::isNotEmpty)?.let(declared::add) }
    check(declared == LiveIslandCard.actions(view).toSet(), "declared keys equal attached actions for $view: $declared")
    check(LiveIslandCard.OPEN in declared == (view.canOpen && !view.locked), "open offered only with a thread for $view")
  }
  for (view in states) {
    val payload = LiveIslandCard.payload(view)
    val status = payload.getJSONObject("compact").getJSONObject("b").getString("text")
    check(status.length in 1..16, "capsule text bound")
    val expanded = payload.getJSONObject("expanded")
    check(expanded.getString("template") == "basic", "Live never claims the reserved assistant card")
    check(expanded.getString("primaryAction") == LiveIslandCard.OPEN, "tap opens the conversation")
    val actions = expanded.getJSONArray("actions")
    check((0 until actions.length()).map(actions::getString) == LiveIslandCard.actions(view), "actions match")
  }
  check(LiveIslandCard.actions(base).contains(LiveIslandCard.MUTE), "an active session can pause the mic")
  check(!LiveIslandCard.actions(base.copy(lifecycle = "disconnected")).contains(LiveIslandCard.MUTE), "no mic toggle without a connection")
  check(LiveIslandCard.status(base.copy(standby = "cold_standby")) == "Standby", "standby capsule text")
  // R1-M1: sharing is always visible, even when muted or in standby; masked frames are not "sharing".
  check(LiveIslandCard.status(base.copy(videoSource = "screen", videoActive = true)) == "Sharing", "screen sharing shown")
  check(LiveIslandCard.status(base.copy(videoSource = "screen", videoActive = true, muted = true, standby = "hot_standby")) == "Sharing", "sharing shown before mute and standby")
  check(LiveIslandCard.title(base.copy(videoSource = "screen", videoActive = true)).contains("sharing screen"), "card title names sharing")
  check(LiveIslandCard.status(base.copy(videoSource = "screen", videoActive = false, videoMasked = true)) != "Sharing", "masked is not sharing")
  // CON-579: the back camera is named as such, and stays visible before the robot state (D1).
  val camera = base.copy(videoSource = "camera", videoActive = true)
  check(LiveIslandCard.status(camera) == "Camera on" && LiveIslandCard.title(camera).contains("camera on"), "camera shown")
  check(LiveIslandCard.body(camera).contains("back camera") && !LiveIslandCard.body(camera).contains("screen"), "camera body")
  check(LiveIslandCard.status(camera.copy(zh = true)) == "相机已开启" && LiveIslandCard.title(camera.copy(zh = true)) == "Taku 实时语音 · 相机已开启", "camera zh")
  check(LiveIslandCard.status(camera.copy(robot = "moving", muted = true)) == "Camera on", "the camera stays named while the robot moves")
  check(LiveIslandCard.status(camera.copy(locked = true)) != "Camera on", "a locked phone sends no camera frames")
  // The robot's reported state is shown as-is; connecting and ready add nothing to the capsule.
  val robotText = mapOf("moving" to ("Robot moving" to "机器人移动中"), "fallen" to ("Robot fell" to "机器人跌倒"),
    "stopped" to ("Robot stopped" to "机器人已停止"), "unreachable" to ("Robot offline" to "机器人离线"), "unauthorized" to ("Robot offline" to "机器人离线"))
  for ((state, text) in robotText) {
    check(LiveIslandCard.status(base.copy(robot = state)) == text.first, "robot $state")
    check(LiveIslandCard.status(base.copy(robot = state, zh = true)) == text.second, "robot $state zh")
    check(LiveIslandCard.status(base.copy(robot = state, muted = true, standby = "hot_standby")) == text.first, "robot $state before mute and standby")
    check(LiveIslandCard.status(base.copy(robot = state, lifecycle = "disconnected")) == "Disconnected", "a lost Live connection comes first")
  }
  for (state in listOf("connecting", "ready", null)) {
    check(LiveIslandCard.status(base.copy(robot = state)) == "Live" && LiveIslandCard.status(base.copy(robot = state, muted = true)) == "Muted", "robot $state adds nothing")
    check(LiveIslandCard.payload(base.copy(robot = state)).toString() == LiveIslandCard.payload(base).toString(), "robot $state leaves the capsule unchanged")
  }
  println("PASS LiveIslandCardTest CON-579: camera source and robot state on the capsule; no robot leaves it unchanged")
  check(LiveIslandCard.status(base.copy(muted = true)) == "Muted" && LiveIslandCard.muteLabel(base.copy(muted = true)) == "Resume mic", "muted state")
  val listening = LiveIslandCard.payload(base).getJSONObject("compact").getJSONObject("a")
  check(listening.getString("type") == "animation" && listening.getString("name") == "ai-listening", "listening animation")
  check(LiveIslandCard.payload(base.copy(muted = true)).getJSONObject("compact").getJSONObject("a").getString("type") == "icon", "muted shows the Taku icon")
  check(!IslandPayload.parse(LiveIslandCard.payload(base).toString(), IslandPayload.Publisher("com.example", false)).isValid,
    "AI animations stay reserved for Taku Agent")
  check(LiveIslandCard.TAG != "taku-island" && LiveIslandCard.TAG.startsWith("taku-island"), "separate notification tag")
  JSONObject() // org.json is on the test classpath
  // CON-373 R10-M2: candidate, Hidden and card-switch cleanups cancel assistant cards but never the Live capsule.
  val active = listOf("taku-island:thread-1", "taku-island:activity-9", LiveIslandCard.TAG, "other-app", null)
  check(active.filter { LiveIslandCard.assistantCardCancellable(it) } == listOf("taku-island:thread-1", "taku-island:activity-9")) { "candidate/Hidden cleanup" }
  check(active.filter { LiveIslandCard.assistantCardCancellable(it, keep = "taku-island:thread-1") } == listOf("taku-island:activity-9")) { "card switch cleanup" }
  check(!LiveIslandCard.assistantCardCancellable(LiveIslandCard.TAG, keep = "taku-island:thread-1"))
  val locked = base.copy(locked = true, input = "private input", output = "private result", task = "private task")
  val safe = LiveIslandCard.payload(locked)
  check(IslandPayload.parse(safe.toString(), taku).isValid, "locked payload valid")
  check(!safe.toString().contains("private"), "locked card contains no captions or task details")
  check(LiveIslandCard.actions(locked) == listOf(LiveIslandCard.STOP), "locked card only offers stop")
  check(!safe.getJSONObject("expanded").has("tapAction"), "locked card cannot launch a chat")
  val noThread = LiveIslandCard.payload(base.copy(canOpen = false)).getJSONObject("expanded")
  check(!noThread.has("tapAction") && !noThread.has("primaryAction"), "threadless card declares no open action")
  check(LiveIslandCard.actions(base.copy(canOpen = false)) == listOf(LiveIslandCard.MUTE, LiveIslandCard.STOP), "threadless card can still pause and end")
  // Simplified Chinese system: the capsule, card and buttons follow it, and every state stays valid.
  for (view in (states + threadless + states.map { it.copy(locked = true) }).map { it.copy(zh = true) }) {
    val payload = LiveIslandCard.payload(view)
    check(IslandPayload.parse(payload.toString(), taku).isValid, "valid zh payload for $view")
    check(payload.getJSONObject("compact").getJSONObject("b").getString("text").length in 1..16, "zh capsule text bound")
  }
  val zh = base.copy(zh = true)
  check(LiveIslandCard.title(zh.copy(videoSource = "screen", videoActive = true)) == "Taku 实时语音 · 正在共享屏幕", "zh sharing title")
  check(LiveIslandCard.actions(zh).map { LiveIslandCard.actionLabel(zh, it) } == listOf("打开对话", "暂停麦克风", "结束"), "zh buttons")
  check(LiveIslandCard.actionLabel(zh.copy(muted = true), LiveIslandCard.MUTE) == "恢复麦克风", "zh resume")
  check(LiveIslandCard.body(zh.copy(locked = true)).contains("锁屏") && LiveIslandCard.status(zh.copy(standby = "cold_standby")) == "待机", "zh body and status")
  check(LiveIslandCard.actions(base).map { LiveIslandCard.actionLabel(base, it) } == listOf("Open chat", "Pause mic", "End"), "short English buttons")
  // Three buttons share one row: keep every label short enough to fit beside the others.
  for (view in listOf(base, base.copy(muted = true), zh, zh.copy(muted = true)))
    check(LiveIslandCard.actions(view).sumOf { LiveIslandCard.actionLabel(view, it).length } <= 22, "button row fits for $view")
  // CON509-m1: with no caption or task, cold standby says what actually reconnects, as the full screen does.
  val cold = base.copy(standby = "cold_standby")
  check(LiveIslandCard.body(cold.copy(wakeMode = "keyword", wakeWord = "Hey Taku")) == "Standing by. Say \"Hey Taku\" to reconnect.", "cold keyword en")
  check(LiveIslandCard.body(cold.copy(wakeMode = "keyword", wakeWord = "Hey Taku", zh = true)) == "待机中。说「Hey Taku」即可重新连接。", "cold keyword zh")
  check(LiveIslandCard.body(cold.copy(wakeMode = "speech")) == "Standing by. Speak to reconnect.", "cold speech en")
  check(LiveIslandCard.body(cold.copy(wakeMode = "speech", zh = true)) == "待机中。开口即可重新连接。", "cold speech zh")
  check(LiveIslandCard.body(cold) == "Standing by. Say \"Hey Taku\" to reconnect.", "cold without a reported mode defaults to the keyword")
  check(LiveIslandCard.body(cold.copy(wakeMode = "keyword", wakeWord = "Hi Mochi", input = "hello")) == "hello", "captions still win")
  // R8-m1: a reconnect inside the Audio Engine keeps the conversation active and reports only the
  // connection phase; the capsule shows it as reconnecting, not as listening, live or standby.
  val engineRetry = base.copy(connectionPhase = "reconnecting", output = "An old caption", playback = "speaking", standby = "hot_standby")
  check(LiveIslandCard.status(engineRetry) == "Reconnecting", "engine reconnect capsule text: ${LiveIslandCard.status(engineRetry)}")
  check(LiveIslandCard.title(engineRetry) == "Taku Live · reconnecting", "engine reconnect title")
  check(LiveIslandCard.body(engineRetry) == "Reconnecting to Live Talk…", "engine reconnect hides the old caption")
  check(LiveIslandCard.status(engineRetry.copy(zh = true)) == "重连中" && LiveIslandCard.body(engineRetry.copy(zh = true)) == "正在重新连接实时语音…", "engine reconnect zh")
  for (view in listOf(engineRetry, engineRetry.copy(zh = true))) {
    val compact = LiveIslandCard.payload(view).getJSONObject("compact")
    check(compact.getJSONObject("a").getString("type") == "icon", "no listening animation while reconnecting")
    check(compact.getJSONObject("b").getString("text").length in 1..16, "reconnect capsule text bound")
  }
  // The conversation is still active: the mic can be paused and the session ended, as before the drop.
  check(LiveIslandCard.actions(engineRetry) == listOf(LiveIslandCard.OPEN, LiveIslandCard.MUTE, LiveIslandCard.STOP), "engine reconnect keeps the actions")
  // Lock screen still hides everything but the state and End; a failed session still says disconnected.
  val lockedRetry = engineRetry.copy(locked = true)
  check(!LiveIslandCard.payload(lockedRetry).toString().contains("old caption") && LiveIslandCard.actions(lockedRetry) == listOf(LiveIslandCard.STOP), "locked reconnect stays private")
  check(LiveIslandCard.status(engineRetry.copy(lifecycle = "failed")) == "Disconnected", "a failed session is not reconnecting")
  // Control: once connected again the capsule animates and shows the caption as before.
  val back = engineRetry.copy(connectionPhase = "connected", standby = "active")
  check(LiveIslandCard.status(back) == "Speaking" && LiveIslandCard.body(back) == "An old caption", "connected again")
  check(LiveIslandCard.payload(back).getJSONObject("compact").getJSONObject("a").getString("type") == "animation", "listening animation after reconnect")
  // R9-m1: the engine's reconnect goes back-off → socket → handshake → connected; the capsule says
  // reconnecting through every step and is back to normal only once connected.
  for (phase in listOf("reconnecting", "connecting", "handshaking")) {
    val step = engineRetry.copy(connectionPhase = phase)
    check(LiveIslandCard.status(step) == "Reconnecting" && LiveIslandCard.title(step) == "Taku Live · reconnecting", "engine $phase capsule")
    check(LiveIslandCard.body(step) == "Reconnecting to Live Talk…" && !LiveIslandCard.payload(step).toString().contains("old caption"), "engine $phase hides the old caption")
    check(LiveIslandCard.status(step.copy(zh = true)) == "重连中", "engine $phase zh")
    check(LiveIslandCard.payload(step).getJSONObject("compact").getJSONObject("a").getString("type") == "icon", "engine $phase: no listening animation")
    check(LiveIslandCard.actions(step) == listOf(LiveIslandCard.OPEN, LiveIslandCard.MUTE, LiveIslandCard.STOP), "engine $phase keeps the actions")
    check(LiveIslandCard.actions(step.copy(locked = true)) == listOf(LiveIslandCard.STOP) && !LiveIslandCard.payload(step.copy(locked = true)).toString().contains("old caption"), "engine $phase locked stays private")
    check(LiveIslandCard.status(step.copy(lifecycle = "failed")) == "Disconnected", "engine $phase failed is not reconnecting")
  }
  // The session's first connection is still "Connecting", whatever step it is at.
  for (phase in listOf("connecting", "handshaking")) {
    check(LiveIslandCard.status(base.copy(lifecycle = "connecting", connectionPhase = phase)) == "Connecting", "first connection $phase")
  }
  // Live Talk's own retry is unchanged.
  check(LiveIslandCard.status(base.copy(lifecycle = "connecting", connectionPhase = "reconnecting")) == "Reconnecting", "Live Talk retry")
  // Cold standby keeps its wake hint even with a reconnect phase left over.
  val coldLeft = base.copy(standby = "cold_standby", connectionPhase = "reconnecting", wakeMode = "speech")
  check(LiveIslandCard.status(coldLeft) == "Standby" && LiveIslandCard.body(coldLeft) == "Standing by. Speak to reconnect.", "cold standby wins over a stale phase")
  // A full run: connected → back-off → socket → handshake → connected.
  val run = listOf("connected", "reconnecting", "connecting", "handshaking", "connected").map {
    LiveIslandCard.status(engineRetry.copy(connectionPhase = it, standby = "active"))
  }
  check(run == listOf("Speaking", "Reconnecting", "Reconnecting", "Reconnecting", "Speaking"), "engine reconnect run: $run")
  println("PASS R9-m1: the capsule shows Reconnecting through back-off, socket and handshake; first connection, Live Talk retry, cold standby, lock and failure unchanged")
  println("PASS R8-m1: engine reconnect shows Reconnecting (en/zh) without the listening animation; lock, failure and reconnected states unchanged")
  println("PASS LiveIslandCardTest cold standby: keyword and speech wake hints in English and Simplified Chinese")
  println("PASS LiveIslandCardTest zh: Simplified Chinese capsule, card and buttons; short labels fit one row")
  println("PASS LiveIslandCardTest: ${states.size * 3} Live states (with thread, threadless, locked) pass IslandPayload, separate tag, actions and capsule text bounds")
}
