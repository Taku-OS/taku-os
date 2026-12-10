// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.Binder
import org.json.JSONObject

/**
 * The Live provider capability table ([AudioProfiles.liveProviders]): what each provider declares, that
 * the settings read reports exactly that table (`live.providers`), that robot mode follows it, and that
 * switching between two providers that support robot mode keeps the robot settings.
 */
fun main() {
    val moss = AudioProfiles.liveCapabilities(AudioProfiles.LIVE_MOSS)
    val gemini = AudioProfiles.liveCapabilities(AudioProfiles.LIVE_GEMINI)
    val grok = AudioProfiles.liveCapabilities(AudioProfiles.LIVE_GROK)
    check(AudioProfiles.live == setOf("fal-grok", "gemini-live", "moss-live") && AudioProfiles.liveProviders.all { (id, row) -> row.profileId == id }) { "every Live profile has its row" }
    check(moss == LiveProviderCapabilities("moss-live", supportsCamera = true, supportsScreen = true, supportsRobot = true, videoTransport = LiveVideoTransport.ENCODED_STREAM,
        maxCameraFps = 5, supportsStandby = true, engineReconnect = true, silentContext = true)) { "MOSS-Live: $moss" }
    check(gemini == LiveProviderCapabilities("gemini-live", supportsCamera = true, supportsScreen = true, supportsRobot = true, videoTransport = LiveVideoTransport.JPEG_FRAMES,
        maxCameraFps = 1)) { "Gemini Live: camera, screen and robot as JPEG pictures, one a second, no standby: $gemini" }
    check(grok == LiveProviderCapabilities("fal-grok") && !grok.supportsVideo && grok.videoSources.isEmpty() && !grok.supports("camera")) { "Grok Voice declares no video and no robot: $grok" }
    check(gemini.videoSources == listOf("screen", "camera") && gemini.supports("camera") && gemini.supports("screen") && !gemini.supports("none") && !gemini.supports("hdmi")) { "sources" }
    val unknown = AudioProfiles.liveCapabilities("qwen-omni-realtime")
    check(!unknown.supportsVideo && !unknown.supportsRobot && !unknown.supportsStandby && AudioProfiles.liveCapabilities(null).profileId.isEmpty()) { "a profile this build does not know can do nothing" }
    // The table cannot say something a driver could not do.
    check(runCatching { LiveProviderCapabilities("x", supportsRobot = true) }.isFailure) { "robot mode without the camera is refused" }
    check(runCatching { LiveProviderCapabilities("x", supportsCamera = true) }.isFailure && runCatching { LiveProviderCapabilities("x", videoTransport = LiveVideoTransport.JPEG_FRAMES) }.isFailure) {
        "a video source needs a transport, and a transport a source" }
    println("PASS Live provider capabilities: MOSS-Live and Gemini Live declare camera, screen and robot (encoded stream, JPEG pictures); Grok Voice and an unknown profile declare nothing; an inconsistent row is refused")

    // What the GUI, an Agent and Live Talk read is that table and nothing else.
    val wire = AudioSettings.liveProviders()
    check(wire.keySet() == AudioProfiles.live) { "one row per provider: ${wire.keySet()}" }
    for((id, row) in AudioProfiles.liveProviders) {
        val json = wire.getJSONObject(id)
        check(json.keySet() == setOf("camera", "screen", "robot", "videoTransport", "maxCameraFps", "standby", "engineReconnect", "silentContext")) { "$id fields: ${json.keySet()}" }
        check(json.getBoolean("camera") == row.supportsCamera && json.getBoolean("screen") == row.supportsScreen && json.getBoolean("robot") == row.supportsRobot &&
            json.getString("videoTransport") == row.videoTransport.wire && json.getInt("maxCameraFps") == row.maxCameraFps && json.getBoolean("standby") == row.supportsStandby &&
            json.getBoolean("engineReconnect") == row.engineReconnect && json.getBoolean("silentContext") == row.silentContext) { "$id: $json" }
    }
    check(wire.getJSONObject("gemini-live").getString("videoTransport") == "jpeg_frames" && wire.getJSONObject("moss-live").getString("videoTransport") == "encoded_stream" &&
        wire.getJSONObject("fal-grok").getString("videoTransport") == "none") { "transport names" }

    // Through the real provider gate: an ordinary caller's read carries the table, and selecting a provider keeps live.robot.
    val context = android.content.Context()
    val provider = AudioOpenAccessProvider().apply { this.context = context }
    fun settings(arg: JSONObject): JSONObject { Binder.caller = 2000; return JSONObject(provider.call("settings", arg.toString(), null).getString("result")!!) }
    fun live(answer: JSONObject) = answer.getJSONObject("result").getJSONObject("live")
    EngineConfig.profile = AudioProfiles.LIVE_MOSS
    check(settings(JSONObject().put("action", "configureLiveRobot").put("enabled", true).put("endpoint", "http://192.168.1.20:8785").put("fps", 3)).getBoolean("ok")) { "robot configured" }
    check(settings(JSONObject().put("action", "saveRobotToken").put("key", "pairing-Token_a1b2-c3d4")).getBoolean("ok")) { "token saved" }
    val before = live(settings(JSONObject().put("action", "read")))
    check(before.getJSONObject("providers").toString() == wire.toString()) { "the settings read reports the table: ${before.optJSONObject("providers")}" }
    check(before.getString("profileId") == "moss-live" && AudioRobotSettings.from(before.getJSONObject("robot")).active("moss-live")) { "robot mode on with MOSS-Live" }
    val switched = live(settings(JSONObject().put("action", "selectLiveProvider").put("profileId", "gemini-live")))
    check(switched.getString("profileId") == "gemini-live" && switched.getJSONObject("robot").toString() == before.getJSONObject("robot").toString()) {
        "switching to Gemini Live keeps the robot address, token, frame rate and switch: ${switched.getJSONObject("robot")}" }
    check(AudioRobotSettings.from(switched.getJSONObject("robot")).active(switched.getString("profileId"))) { "robot mode is on with Gemini Live without entering anything again" }
    val grokSelected = live(settings(JSONObject().put("action", "selectLiveProvider").put("profileId", "fal-grok")))
    check(grokSelected.getJSONObject("robot").toString() == before.getJSONObject("robot").toString() &&
        AudioRobotSettings.from(grokSelected.getJSONObject("robot")).unavailable("fal-grok") == RobotCodes.DISABLED) { "with a provider without robot mode the settings stay saved and robot mode is off" }
    val back = live(settings(JSONObject().put("action", "selectLiveProvider").put("profileId", "moss-live")))
    check(back.getJSONObject("robot").toString() == before.getJSONObject("robot").toString() && AudioRobotSettings.from(back.getJSONObject("robot")).active("moss-live")) { "and back" }
    check(!settings(JSONObject().put("action", "selectLiveProvider").put("profileId", "qwen-omni-realtime")).getBoolean("ok")) { "an unknown provider cannot be selected" }
    EngineConfig.profile = AudioProfiles.LIVE_MOSS
    println("PASS live.providers: the settings read reports the capability table as is; selectLiveProvider between moss-live, gemini-live and fal-grok keeps live.robot, and robot mode follows the selected provider's capability")
}
