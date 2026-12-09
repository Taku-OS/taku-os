// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

private fun accepts(method: String, params: JSONObject) = AudioParameters.validate(method, params)
private fun rejects(label: String, method: String, params: JSONObject) {
    try { AudioParameters.validate(method, params) } catch(error: AudioFailure) {
        if(error.code != "INVALID_PARAMS") throw AssertionError("$label: ${error.code}"); return
    }
    throw AssertionError("$label accepted")
}

fun main() {
    val id = "audio-7"
    for(source in listOf("none", "screen")) accepts("audio.live.video", JSONObject().put("sessionId", id).put("source", source))
    rejects("unknown video source", "audio.live.video", JSONObject().put("sessionId", id).put("source", "window"))
    rejects("camera video source", "audio.live.video", JSONObject().put("sessionId", id).put("source", "camera"))
    rejects("missing video source", "audio.live.video", JSONObject().put("sessionId", id))
    rejects("extra video field", "audio.live.video", JSONObject().put("sessionId", id).put("source", "screen").put("fps", 30))
    rejects("bad session", "audio.live.video", JSONObject().put("sessionId", "x").put("source", "screen"))
    accepts("audio.live.keyframe", JSONObject().put("sessionId", id).put("reason", "speech_start"))
    rejects("keyframe reason format", "audio.live.keyframe", JSONObject().put("sessionId", id).put("reason", "Speech Start"))
    accepts("audio.live.context", JSONObject().put("sessionId", id).put("text", "Task 1 is searching flights"))
    rejects("blank context", "audio.live.context", JSONObject().put("sessionId", id).put("text", " "))
    rejects("long context", "audio.live.context", JSONObject().put("sessionId", id).put("text", "x".repeat(4001)))
    for(mode in listOf("hot", "cold", "wake")) accepts("audio.live.standby", JSONObject().put("sessionId", id).put("mode", mode))
    rejects("unknown standby mode", "audio.live.standby", JSONObject().put("sessionId", id).put("mode", "sleep"))
    accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("profileId", "moss-live"))
    // CON373-R1-M1: a model-requested standby carries the tool call it answers.
    accepts("audio.live.standby", JSONObject().put("sessionId", id).put("mode", "hot").put("callId", "call-1"))
    rejects("blank standby callId", "audio.live.standby", JSONObject().put("sessionId", id).put("mode", "cold").put("callId", ""))
    rejects("long standby callId", "audio.live.standby", JSONObject().put("sessionId", id).put("mode", "cold").put("callId", "c".repeat(257)))
    // Robot mode: the GUI/Agent emergency stop is the only robot action over IPC.
    accepts("audio.live.robot", JSONObject().put("sessionId", id).put("action", "stop").put("reason", "user_estop"))
    rejects("unknown robot action", "audio.live.robot", JSONObject().put("sessionId", id).put("action", "move").put("reason", "user_estop"))
    rejects("robot stop without a reason", "audio.live.robot", JSONObject().put("sessionId", id).put("action", "stop"))
    rejects("robot stop reason format", "audio.live.robot", JSONObject().put("sessionId", id).put("action", "stop").put("reason", "User E-Stop"))
    rejects("robot stop with extra fields", "audio.live.robot", JSONObject().put("sessionId", id).put("action", "stop").put("reason", "user_estop").put("endpoint", "http://x"))
    rejects("robot stop without a session", "audio.live.robot", JSONObject().put("action", "stop").put("reason", "user_estop"))
    // CON373-R1-M3: a replacement connection restores the conversation's video choice.
    for(source in listOf("none", "screen")) accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("video", source))
    // R2-m2: the typed client carries the video choice; a null choice leaves the engine default.
    for(source in listOf("none", "screen")) {
        val params = audioOpenParams(AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = source))
        if(params.optString("video") != source) throw AssertionError("typed open drops video=$source")
        accepts("audio.session.open", params)
    }
    if(audioOpenParams(AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live")).has("video")) throw AssertionError("default open sends video")
    if(audioOpenParams(AudioRequest(purpose = "DICTATION", video = "screen")).has("video")) throw AssertionError("video outside Live Talk")
    rejects("unknown initial video", "audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("video", "window"))
    rejects("camera initial video", "audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("video", "camera"))
    rejects("initial video outside Live Talk", "audio.session.open", JSONObject().put("purpose", "DICTATION").put("video", "screen"))
    // CON373-R1-m1: live text is bounded at 12,000 characters everywhere.
    accepts("audio.live.text", JSONObject().put("sessionId", id).put("text", "x".repeat(12_000)))
    rejects("live text over 12,000", "audio.live.text", JSONObject().put("sessionId", id).put("text", "x".repeat(12_001)))
    // CON-502: Taku Agent tells the engine it already played the start cue; only Live Talk takes a boolean.
    for(cue in listOf(true, false)) accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("startCue", cue))
    for((label, value) in listOf<Pair<String, Any>>("string" to "false", "number" to 0, "null" to JSONObject.NULL))
        rejects("startCue as $label", "audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("startCue", value))
    for(other in listOf("DICTATION", "SPEAK", "MEDIA_TRANSLATE", "CALL_TRANSLATE"))
        rejects("startCue outside Live Talk ($other)", "audio.session.open", JSONObject().put("purpose", other).put("startCue", false))
    // The complete open Taku Agent's LiveTalk sends (LiveTalk.kt connected()).
    val history = org.json.JSONArray().put(JSONObject().put("role", "user").put("text", "hi")).put(JSONObject().put("role", "model").put("text", "hello"))
    for(video in listOf(null, "none", "screen")) accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK")
        .put("requestKey", "0f8fad5b-d9cb-469f-a165-70867728950e").put("muted", false).put("history", history).put("startCue", false)
        .apply { video?.let { put("video", it) } })
    rejects("unknown live profile", "audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("profileId", "moss-live-2"))
    println("PASS AudioParametersLiveTest: video source, keyframe and silent-context validation; standby receipts; initial video (typed client too); live text bound; moss-live open; startCue and the full LiveTalk open")
}
