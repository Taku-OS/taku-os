// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant

import android.content.ContentResolver
import android.content.Context
import kotlinx.coroutines.*
import org.agentos.agent.home.ScreenState
import org.agentos.audio.AudioClient
import org.agentos.audio.AudioProfiles
import org.agentos.audio.LiveCapability
import org.json.JSONObject

private fun live(value: JSONObject) = AudioClient.latest.listener.event(JSONObject().put("type", "event").put("data",
  JSONObject().put("sessionId", "engine").put("kind", "Live").put("live", value)).toString())

private fun connect(talk: LiveTalk): String {
  talk.begin(null); talk.connect(talk.snapshot!!.sessionId)
  AudioClient.latest.listener.connected()
  return AudioClient.latest.calls.last { it.method == "audio.session.open" }.id
}

private fun open(talk: LiveTalk, provider: String) {
  val request = connect(talk)
  AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", request).put("ok", true)
    .put("result", JSONObject().put("sessionId", "engine").put("profileId", provider)).toString())
  live(JSONObject().put("kind", "Mic").put("muted", false))
}

private fun refuse(talk: LiveTalk, code: String) {
  val request = connect(talk)
  AudioClient.latest.listener.event(JSONObject().put("type", "response").put("id", request).put("ok", false)
    .put("error", JSONObject().put("code", code)).toString())
}

private fun can(snapshot: LiveTalkSnapshot) = snapshot.capabilities.json().let { json -> json.keySet().filterTo(sortedSetOf()) { json.getBoolean(it) } }

/** What the UI and the Agent are told about each Live model: what a call can do, what it sends, and what fixes a failure. */
fun main() = runBlocking {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val talk = LiveTalk(Context(), scope, LiveTalkDelivery(), {}, {})
  try {
    // The published names are the ones of the settings snapshot, and every one is always present.
    check(LiveCapabilities().json().keySet() == LiveCapability.entries.mapTo(HashSet()) { it.id })
    val conversation = setOf("delegate", "inputTranscript", "interrupt")
    for ((provider, expected) in mapOf(
      // Skydive never tells the words; the user approves its tasks on the screen instead.
      "skydive" to setOf("delegate", "interrupt", "screenShare"),
      "qwen-omni" to conversation + "screenShare",
      "moss-live" to conversation + "screenShare" + "snapshot",
      "gemini-live" to conversation, "fal-grok" to conversation, "local" to conversation,
      "future-live" to emptySet(),
    )) {
      open(talk, provider)
      check(can(talk.snapshot!!) == expected) { "$provider ${can(talk.snapshot!!)}" }
      val shared = runCatching { talk.setVideo("screen") }.exceptionOrNull() as? AssistantException
      check(shared?.code == "VIDEO_UNSUPPORTED".takeUnless { "screenShare" in expected }) { "$provider: capabilities and setVideo disagree ($shared)" }

      live(JSONObject().put("kind", "Duplex").put("mode", "turn-taking").put("reason", "AEC_UNAVAILABLE"))
      check(can(talk.snapshot!!) == expected - "interrupt") { "$provider without echo cancellation" }
      live(JSONObject().put("kind", "Duplex").put("mode", "full-duplex"))
      ScreenState.isUsable = false; talk.refreshLock()
      check(can(talk.snapshot!!) == expected - setOf("screenShare", "snapshot", "delegate")) { "$provider locked: ${can(talk.snapshot!!)}" }
      if ("screenShare" in expected) talk.setVideo("none")
      ScreenState.isUsable = true; talk.refreshLock()
      check(can(talk.snapshot!!) == expected) { "$provider unlocked again" }
      talk.close()
    }
    check(AudioProfiles.live.none { "act" in can(LiveTalkSnapshot("s", null, it)) }) { "no model operates a phone that carries nothing out" }
    val operable = AudioProfiles.live.associateWith { can(LiveTalkSnapshot("s", null, it, screenOperable = true)) }
    for (profile in AudioProfiles.liveProfiles) for (ability in listOf(LiveCapability.ACT, LiveCapability.ANNOTATE, LiveCapability.OBSERVE_NODES))
      check((ability.id in operable.getValue(profile.id)) == (ability in profile.capabilities)) { "${profile.id} ${ability.id}" }
    check(AudioProfiles.live.none { "act" in can(LiveTalkSnapshot("s", null, it, screenOperable = true, lockScreenMode = true)) }) { "nor a locked one" }
    println("PASS capabilities: the model's own, less the lock screen, turn-taking and what Taku does not carry out")

    check(LiveTalk.DISCLOSURES.keys == AudioProfiles.live) { "every model says what it sends" }
    for (profile in AudioProfiles.liveProfiles) {
      val told = LiveTalkSnapshot("s", null, profile.id, lifecycle = "active").disclosure
      check(("your screen" in told) == (LiveCapability.SCREEN_SHARE in profile.capabilities)) { "${profile.id}: $told" }
      check(LiveTalkSnapshot("s", null, profile.id, lifecycle = "closed").disclosure == LiveTalk.DISCLOSURE)
    }
    check("unofficial" in LiveTalk.DISCLOSURES.getValue("skydive"))
    println("PASS disclosure: one for every model, the screen only where it is seen")

    fun fix(code: String, provider: String?) = LiveTalkSetup.remediation(code, provider)?.let { it.kind to it.target }
    for (code in listOf("PROVIDER_NOT_CONFIGURED", "PROVIDER_REMOVED", "PROVIDER_AUTH_FAILED")) {
      check(AudioProfiles.live.associateWith { fix(code, it) } == mapOf("skydive" to ("account" to "chatgpt"), "qwen-omni" to ("voice-key" to "qwen"),
        "moss-live" to ("voice-key" to "moss"), "gemini-live" to ("voice-key" to "gemini"), "fal-grok" to ("voice-key" to "fal"), "local" to ("local-endpoint" to "local"))) { code }
      for (unknown in listOf(null, "future-live")) check(fix(code, unknown) == "provider" to null) { "an unknown model is never taken for another one" }
    }
    for (code in listOf("UNSUPPORTED_PROFILE", "PROVIDER_BILLING", "PROVIDER_QUOTA_EXHAUSTED", "PROVIDER_REJECTED")) check(fix(code, "qwen-omni") == "provider" to null) { code }
    for (code in listOf("PERMISSION_DENIED", "MIC_PERMISSION_DENIED")) check(fix(code, null) == "permission" to "microphone") { code }
    for (code in listOf("NETWORK_FAILED", "CONNECT_TIMEOUT", "RESOURCE_BUSY")) check(fix(code, "skydive") == "retry" to "call") { code }
    for (provider in listOf("local", "skydive")) check(fix("PROVIDER_CHANGED", provider) == "retry" to "call") { "$provider is still set up: a new call is enough" }
    for (code in listOf("DEVICE_LOCKED", "FOREGROUND_REQUIRED")) check(fix(code, "skydive") == null) { code }

    // In the snapshot: from the refused call, with the selected model read from the settings when the engine named none.
    fun published() = talk.snapshot!!.json().opt("remediation")
    ContentResolver.settings = JSONObject().put("fal", JSONObject().put("configured", false)).put("live", JSONObject().put("profileId", "local"))
    refuse(talk, "PROVIDER_NOT_CONFIGURED")
    withTimeout(2_000) { while (talk.snapshot!!.provider == null) delay(5) }
    check((published() as JSONObject).similar(JSONObject().put("kind", "local-endpoint").put("target", "local"))) { "${published()}" }
    check(talk.snapshot!!.setup == null && talk.snapshot!!.error == "PROVIDER_NOT_CONFIGURED")
    ContentResolver.settings!!.getJSONObject("live").put("profileId", "fal-grok")
    refuse(talk, "PROVIDER_NOT_CONFIGURED")
    withTimeout(2_000) { while (talk.snapshot!!.provider == null) delay(5) }
    check(talk.snapshot!!.setup == "fal" && (published() as JSONObject).getString("target") == "fal") { "the older field keeps its meaning" }
    refuse(talk, "UNSUPPORTED_PROFILE")
    check((published() as JSONObject).similar(JSONObject().put("kind", "provider").put("target", JSONObject.NULL)))

    open(talk, "moss-live")
    check(published() == JSONObject.NULL) { "a call that works needs no fix" }
    fun video(source: String, reason: String, phase: String, masked: Boolean = false) = live(JSONObject().put("kind", "Video").put("source", source)
      .put("active", false).put("masked", masked).put("reason", reason).put("phase", phase))
    video("none", "SCREENSHOTS_OFF", "error")
    check((published() as JSONObject).similar(JSONObject().put("kind", "screen-consent").put("target", "assist-screenshot")))
    check(talk.snapshot!!.capabilities.screenShare) { "the user can still ask to share, and is told what to turn on" }
    video("screen", "FLAG_SECURE", "masked", masked = true)
    check(published() == JSONObject.NULL) { "a protected app is no failure" }
    talk.close()
    check(published() == JSONObject.NULL) { "nor is hanging up" }
    println("PASS remediation: where each failure is fixed, without provider text")
  } finally {
    ScreenState.isUsable = true
    ContentResolver.settings = null
    scope.cancel()
  }
}
