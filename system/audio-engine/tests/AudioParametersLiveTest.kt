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
    accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("profileId", "moss-live"))
    // Live Talk is a call: there is no standby to request and no engine-opened session to attach.
    for((method, params) in listOf("audio.live.standby" to JSONObject().put("sessionId", id).put("mode", "hot"),
        "audio.session.attach" to JSONObject().put("sessionId", id))) {
        val code = runCatching { AudioParameters.validate(method, params) }.exceptionOrNull() as? AudioFailure
        if(code?.code != "METHOD_NOT_FOUND") throw AssertionError("$method: ${code?.code}")
    }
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
    // Every registered model may be named, an unknown one never; without a name the engine takes the selected one.
    for(profile in AudioProfiles.live) accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("profileId", profile))
    accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK"))
    for(unknown in listOf("grok", "moss-live-2", "", "zipformer")) rejects("profile $unknown", "audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("profileId", unknown))
    if(audioOpenParams(AudioRequest(purpose = "LIVE_TALK")).has("profileId")) throw AssertionError("a typed open names a model nobody chose")
    val acting = audioOpenParams(AudioRequest(purpose = "LIVE_TALK", profileId = "skydive", screenActions = true))
    if(acting.opt("screenActions") != true) throw AssertionError("typed open drops screenActions")
    accepts("audio.session.open", acting)
    rejects("screen actions outside Live Talk", "audio.session.open", JSONObject().put("purpose", "DICTATION").put("screenActions", true))
    rejects("screen actions as text", "audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("screenActions", "true"))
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
    // A Live open names the token of its own foreground promotion, so only its failure releases that promotion.
    accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("promotion", java.util.UUID.randomUUID().toString()))
    for((label, value) in listOf<Pair<String, Any>>("blank" to "", "long" to "a".repeat(65), "spaces" to "a b", "number" to 1, "null" to JSONObject.NULL))
        rejects("promotion as $label", "audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("promotion", value))
    rejects("promotion outside Live Talk", "audio.session.open", JSONObject().put("purpose", "DICTATION").put("promotion", "abc"))
    // Hey Taku: `wake` is the UUID wakeId of a hit, `greet` a boolean; both Live Talk only, both carried by the typed client.
    val wakeId = java.util.UUID.randomUUID().toString()
    accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("wake", wakeId))
    accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("wake", wakeId.uppercase()))
    for(greet in listOf(true, false)) accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("greet", greet))
    for((label, value) in listOf<Pair<String, Any>>("blank" to "", "not a uuid" to "wake-1", "uuid with suffix" to "$wakeId-x", "number" to 1, "null" to JSONObject.NULL))
        rejects("wake as $label", "audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("wake", value))
    for((label, value) in listOf<Pair<String, Any>>("string" to "true", "number" to 1, "null" to JSONObject.NULL))
        rejects("greet as $label", "audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("greet", value))
    rejects("wake outside Live Talk", "audio.session.open", JSONObject().put("purpose", "DICTATION").put("wake", wakeId))
    rejects("greet outside Live Talk", "audio.session.open", JSONObject().put("purpose", "SPEAK").put("greet", true))
    val typed = audioOpenParams(AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", wake = wakeId, greet = true))
    if(typed.optString("wake") != wakeId || typed.opt("greet") != true) throw AssertionError("typed open drops wake/greet: $typed")
    accepts("audio.session.open", typed)
    val plain = audioOpenParams(AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live"))
    if(plain.has("wake") || plain.has("greet")) throw AssertionError("default open sends wake/greet: $plain")
    // The wake call Taku Agent sends: no profileId (the user's provider), no greet, no start cue (the engine cued the hit).
    accepts("audio.session.open", JSONObject().put("purpose", "LIVE_TALK").put("requestKey", "0f8fad5b-d9cb-469f-a165-70867728950e")
        .put("muted", false).put("startCue", false).put("wake", wakeId))
    println("PASS AudioParametersLiveTest: video source, keyframe and silent-context validation; no standby or attach; initial video (typed client too); live text bound; moss-live open; startCue and the full LiveTalk open; promotion token; wake and greet")
}
