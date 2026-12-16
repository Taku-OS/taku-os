package org.agentos.agent.home

import com.android.systemui.taku.island.IslandLockScreenPolicy
import com.android.systemui.taku.island.IslandPayload
import com.android.systemui.taku.island.IslandStore
import org.agentos.agent.home.island.LiveIslandCard

private fun check(condition: Boolean, label: String) { if (!condition) throw AssertionError(label) }

/**
 * Host contract test for Spec B 2.4 & 2.5:
 * - Every LiveIslandCard payload passes SystemUI's IslandPayload validator (`template = "call"`)
 * - Compact capsule shows Bot avatar + live timer (`startEpochMs`) when connected (zero status text)
 * - Expanded card has zero text status; actions match declared keys; third-party apps cannot claim `call`
 * - Lockscreen card has ONLY Mic (`live_mute`) + Hangup (`live_stop`), both allowed while locked; no Share/Open
 */
fun main() {
  val taku = IslandPayload.Publisher("org.agentos.agent", true)
  val thirdParty = IslandPayload.Publisher("com.example.app", false)
  val connectedAt = 1_700_000_000_000L
  val base = LiveIslandCard.View(
    sessionId = "s-1",
    lifecycle = "active",
    connectedAt = connectedAt,
    muted = false,
    speech = false,
    playback = "stopped",
    level = 0.4f,
    videoSource = "none",
    videoActive = false,
    screenShareSupported = true,
    locked = false,
    canOpen = true,
  )
  val states = listOf(
    base,
    base.copy(connectedAt = 0L, lifecycle = "connecting"),
    base.copy(speech = true, level = 0.9f),
    base.copy(playback = "speaking", level = 0.7f),
    base.copy(muted = true),
    base.copy(videoSource = "screen", videoActive = true),
    base.copy(videoSource = "screen", videoActive = true, muted = true),
    base.copy(screenShareSupported = false),
  )
  val all = states + states.map { it.copy(canOpen = false) } + states.map { it.copy(locked = true) }

  for (view in all) {
    val payload = LiveIslandCard.payload(view)
    val parsed = IslandPayload.parse(payload.toString(), taku)
    check(parsed.isValid, "valid call payload for $view: ${parsed.error}")
    // Third-party app must never claim reserved `call` template.
    check(!IslandPayload.parse(payload.toString(), thirdParty).isValid, "third-party cannot claim call template")

    val expanded = payload.getJSONObject("expanded")
    check(expanded.getString("template") == "call", "uses native call template")
    check(!expanded.has("body"), "zero text status body in Live call card")
    val declared = (0 until expanded.getJSONArray("actions").length())
      .map(expanded.getJSONArray("actions")::getString).toMutableSet()
    expanded.optString("tapAction").takeIf(String::isNotEmpty)?.let(declared::add)
    check(declared == LiveIslandCard.actions(view).toSet(), "declared keys equal attached actions: $declared")
    check((LiveIslandCard.OPEN in declared) == (view.canOpen && !view.locked), "open only when unlocked with thread")
    check((LiveIslandCard.SHARE in declared) == (!view.locked && view.screenShareSupported), "share only when unlocked & supported")
    check(!IslandPayload.isOnboardingProgressCard(IslandPayload.TAKU_PACKAGE, payload, LiveIslandCard.TAG),
      "never hits onboarding progress card")
  }

  // Compact capsule: left icon (`taku`), right timer when connected (zero text status like "Sharing").
  val connectedCompact = LiveIslandCard.payload(base.copy(videoSource = "screen", videoActive = true)).getJSONObject("compact")
  check(connectedCompact.getJSONObject("a").getString("type") == "icon" &&
    connectedCompact.getJSONObject("a").getString("pic") == "taku", "left disc is Bot avatar icon")
  check(connectedCompact.getJSONObject("b").getString("type") == "timer" &&
    connectedCompact.getJSONObject("b").getLong("startEpochMs") == connectedAt, "right pill is live call timer")

  val connectingCompact = LiveIslandCard.payload(base.copy(connectedAt = 0L, lifecycle = "connecting")).getJSONObject("compact")
  check(connectingCompact.getJSONObject("b").getString("type") == "animation", "connecting shows subtle animation, no text")

  // Assistant-card cleanup never cancels the Live call card.
  val tags = listOf("taku-island:thread-1", LiveIslandCard.TAG, "other", null)
  check(tags.filter { LiveIslandCard.assistantCardCancellable(it) } == listOf("taku-island:thread-1"), "cleanup preserves Live card")

  // Lockscreen contract (Spec B 2.5): ONLY Mic + Hangup, both allowed while locked; no Share or Open.
  val locked = base.copy(locked = true, screenShareSupported = true, videoSource = "screen", videoActive = true)
  val lockedPayload = LiveIslandCard.payload(locked)
  check(LiveIslandCard.actions(locked) == listOf(LiveIslandCard.MUTE, LiveIslandCard.STOP), "locked offers only mic & hangup")
  check(!lockedPayload.getJSONObject("expanded").has("tapAction"), "locked card has no tapAction")
  check(!lockedPayload.getJSONObject("expanded").getJSONObject("call").getBoolean("screenShareSupported"), "locked hides share")

  for (actionId in listOf(LiveIslandCard.MUTE, LiveIslandCard.STOP)) {
    val allowed = IslandLockScreenPolicy.trustedLiveCallActionWhileLocked(true, "custom", LiveIslandCard.TAG, actionId, false, false)
    check(allowed && IslandLockScreenPolicy.actionWhileLocked(IslandStore.TIER_ACTIVITY, false, null, false, allowed),
      "locked $actionId runs without unlocking")
  }
  for (blocked in listOf(LiveIslandCard.OPEN, LiveIslandCard.SHARE)) {
    val allowed = IslandLockScreenPolicy.trustedLiveCallActionWhileLocked(true, "custom", LiveIslandCard.TAG, blocked, false, false)
    check(!allowed && !IslandLockScreenPolicy.actionWhileLocked(IslandStore.TIER_ACTIVITY, false, null, false, allowed),
      "locked $blocked still requires authentication")
  }

  // Localized XML labels flow through cleanly.
  val zhLabels = LiveIslandCard.Labels(title = "Live Talk", open = "打开", share = "共享屏幕", stopShare = "停止共享", mute = "静音", unmute = "取消静音", stop = "挂断")
  val zhView = base.copy(labels = zhLabels, muted = true, videoSource = "screen", videoActive = true)
  check(LiveIslandCard.actionLabel(zhView, LiveIslandCard.MUTE) == "取消静音", "zh unmute label")
  check(LiveIslandCard.actionLabel(zhView, LiveIslandCard.SHARE) == "停止共享", "zh stop share label")
  check(LiveIslandCard.actionLabel(zhView, LiveIslandCard.STOP) == "挂断", "zh hangup label")
  println("PASS LiveIslandCardTest: Spec B 2.4/2.5 call template, timer capsule, zero text status, lockscreen mic+hangup policy")
  // CR 6352092233 #5: a card action acts only on the session it was posted for; Mute and Share set the shown state.
  check(LiveIslandCard.tap(LiveIslandCard.STOP, "s1", null, "s2") == null, "a stale card cannot stop a newer call")
  check(LiveIslandCard.tap(LiveIslandCard.MUTE, "s1", true, "s2") == null, "a stale card cannot mute a newer call")
  check(LiveIslandCard.tap(LiveIslandCard.SHARE, "s1", null, "s2", postedSharing = true) == null, "a stale card cannot share a newer call")
  check(LiveIslandCard.tap(LiveIslandCard.STOP, null, null, "s1") == null, "an action without a session does nothing")
  check(LiveIslandCard.tap(LiveIslandCard.STOP, "s1", null, "s1") == LiveIslandCard.Tap(LiveIslandCard.STOP, "s1"), "stop the posted call")
  check(LiveIslandCard.tap(LiveIslandCard.MUTE, "s1", true, "s1")?.muted == true, "Mute mutes, whatever changed since")
  check(LiveIslandCard.tap(LiveIslandCard.MUTE, "s1", false, "s1")?.muted == false, "Unmute unmutes")
  check(LiveIslandCard.tap(LiveIslandCard.MUTE, "s1", null, "s1") == null, "a Mute without its state does nothing")
  check(LiveIslandCard.tap(LiveIslandCard.SHARE, "s1", null, "s1", postedSharing = false)?.sharing == false, "Stop sharing stops")
  check(LiveIslandCard.tap(LiveIslandCard.SHARE, "s1", null, "s1") == null, "a Share without its state does nothing")
  println("PASS CR#5: card Mute/Share/Stop are bound to their session and set the shown state")
}
