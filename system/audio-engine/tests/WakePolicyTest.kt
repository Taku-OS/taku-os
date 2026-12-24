// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.util.Locale
import org.json.JSONObject

private fun check(condition: Boolean, label: String) { if(!condition) throw AssertionError(label) }

private fun conditions(vararg overrides: Pair<String, Boolean>): WakeConditions {
    val v = mapOf("enabled" to true, "allowWhenLocked" to true, "stopped" to false, "paused" to false, "permission" to true,
        "models" to true, "voiceEnabled" to true, "armed" to true, "session" to false, "call" to false, "recording" to false,
        "locked" to false, "setupReady" to true) + overrides
    return WakeConditions(v.getValue("enabled"), v.getValue("allowWhenLocked"), v.getValue("stopped"), v.getValue("paused"),
        v.getValue("permission"), v.getValue("models"), v.getValue("voiceEnabled"), v.getValue("armed"), v.getValue("session"),
        v.getValue("call"), v.getValue("recording"), v.getValue("locked"), setupReady = v.getValue("setupReady"))
}

fun main() {
    // Reader → inference queue: bounded, oldest dropped, the gap is visible to the consumer.
    val queue = PcmFrameQueue(3)
    check(queue.push(byteArrayOf(1, 2)) && queue.push(byteArrayOf(3, 4)) && queue.push(byteArrayOf(5, 6)), "fits")
    check(!queue.push(byteArrayOf(7, 8)), "a full queue drops the oldest window")
    check(queue.dropped == 1L && queue.highWater == 3, "drop and depth are counted")
    val firstKept = queue.take(0)!!
    check(firstKept.data.toList() == listOf<Byte>(3, 4) && firstKept.gapBefore, "oldest kept window first, marked after the gap")
    check(!queue.take(0)!!.gapBefore && !queue.take(0)!!.gapBefore && queue.take(0) == null, "later windows are contiguous")
    queue.push(byteArrayOf(1, 1)); queue.reset()
    check(queue.take(0)!!.reset && queue.size == 0, "reset discards audio and leaves one reset marker")
    println("PASS wake queue: the audio-priority reader never blocks on inference; drops mark the gap")

    // Keyword decoding only around near-field speech, with a bounded tail.
    val gate = KeywordWindow(tailWindows = 2)
    check(gate.next(false) == KeywordWindow.Feed.Skip, "silence is not decoded")
    check(gate.next(true) == KeywordWindow.Feed.Start && gate.next(true) == KeywordWindow.Feed.Continue, "speech starts, then continues")
    check(gate.next(false) == KeywordWindow.Feed.Continue && gate.next(false) == KeywordWindow.Feed.Reset && gate.next(false) == KeywordWindow.Feed.Skip, "tail, reset, skip")
    check(WakeSignal.speech(0.6f, 300.0) && !WakeSignal.speech(0.59f, 1000.0) && !WakeSignal.speech(0.9f, 299.0), "speech needs probability and near-field level")
    // One internal keyword set: both phrases always on, every reading labelled with its phrase.
    val encoded = WakeKeywords.encoded().lines()
    check(encoded.count { it.endsWith(" @0") } == 6 && encoded.count { it.endsWith(" @1") } == 6 && encoded.distinct().size == 12, "six readings per phrase")
    check(encoded.contains("HH EY1 T AE1 K UW1 @0") && encoded.contains("h ēi t ā k ù @1"), "flat English and Mandarin readings")
    val tokens = java.io.File("system/audio-engine/out/model-pack/kws/tokens.txt")
    if(tokens.isFile) {
        val missing = WakeKeywords.allTokens() - tokens.readLines().map { it.substringBefore(' ') }.toSet()
        check(missing.isEmpty(), "tokens missing from kws/tokens.txt: $missing")
        println("PASS wake keywords: every token is in the prepared KWS vocabulary")
    }
    println("PASS wake keywords: one set with Hey Taku and 嘿 Taku, decoded only around speech")

    // The capture after a hit: bounded to 8 s, speech counted, finished once by the claiming driver.
    val window = ByteArray(1024) { 1 }
    var released = 0
    val capture = WakeCapture("a", hitAt = 1_000L, capacity = 4096)
    capture.release = { released++; capture.drained() }
    repeat(4) { check(capture.append(window, window.size, speech = it < 2, windowMs = 200), "window $it kept") }
    check(!capture.append(window, window.size, speech = true), "nothing beyond the capacity is kept")
    check(capture.finish() == null && released == 0, "an unclaimed capture cannot be finished")
    WakeCaptures.offer(capture)
    check(WakeCaptures.claim(null, 2_000L) == null && WakeCaptures.claim("other", 2_000L) == null, "no or unknown wakeId claims nothing")
    val claimed = WakeCaptures.claim("a", 2_000L)
    check(claimed === capture && capture.claimed() && capture.live(), "claimed once by its wakeId")
    check(WakeCaptures.claim("a", 2_000L) == null, "used once")
    check(capture.append(window, 0, speech = false) == false, "a claimed full capture keeps nothing more")
    val audio = capture.finish()!!
    check(released == 1 && audio.pcm.size == 4096 && audio.speech, "finish stops the listener's microphone and returns 8 s at most with speech")
    check(capture.finish() == null && !capture.live() && released == 1, "finished once")
    // Speech after the keyword needs at least 300 ms; less is a greeting.
    val quiet = WakeCapture("q", 0L)
    repeat(9) { quiet.append(window, window.size, speech = true) }
    WakeCaptures.offer(quiet)
    check(WakeCaptures.claim("q", 1L)!!.finish()!!.speech == false, "288 ms of speech is not a request")
    // Expiry: 10 s after the hit nobody can claim it, and the listener gets its microphone back.
    val late = WakeCapture("late", 0L)
    WakeCaptures.offer(late)
    check(WakeCaptures.claim("late", WakeCaptures.TTL_MS) == null && late.state == WakeCapture.State.Dropped && !late.live(), "expired at 10 s")
    val unused = WakeCapture("unused", 0L)
    WakeCaptures.offer(unused)
    check(!WakeCaptures.expire(WakeCaptures.TTL_MS - 1) && WakeCaptures.expire(WakeCaptures.TTL_MS) && !unused.live(), "expiry drops what nobody claimed")
    // A newer hit replaces an older unclaimed capture; an Agent refusal withdraws it.
    val older = WakeCapture("older", 0L); val newer = WakeCapture("newer", 0L)
    WakeCaptures.offer(older); WakeCaptures.offer(newer)
    check(!older.live() && WakeCaptures.claim("older", 1L) == null, "an older unclaimed capture is dropped")
    check(WakeCaptures.withdraw("newer") && !newer.live() && !WakeCaptures.withdraw("newer"), "withdrawn once")
    // A claimed capture that no driver finishes gives the microphone back.
    val stuck = WakeCapture("stuck", 0L); WakeCaptures.offer(stuck); WakeCaptures.claim("stuck", 1L)
    check(!stuck.overdue(WakeCapture.CLAIM_LIMIT_MS - 1) && stuck.overdue(WakeCapture.CLAIM_LIMIT_MS), "claimed captures are bounded too")
    println("PASS wake capture: 8 s at most, keyed by wakeId, claimed once, expires 10 s after the hit")

    // The session's opening: speech after the keyword is the first input; otherwise greet once.
    fun captured(id: String, speechWindows: Int): WakeCapture = WakeCapture(id, 0L).also { c ->
        repeat(20) { c.append(window, window.size, speech = it < speechWindows) }; WakeCaptures.offer(c)
    }
    captured("s", 20)
    val spoken = LiveOpening.of(AudioRequest("LIVE_TALK", profileId = AudioProfiles.LIVE_MOSS, wake = "s"), 5L)
    check(spoken.waitingForWake, "no dialing pulse over the user's words")
    val first = spoken.take()
    check(first is LiveOpening.Action.Preroll && first.pcm.size == 20 * 1024 && !spoken.waitingForWake, "speech becomes the first user audio")
    check(spoken.take() == LiveOpening.Action.None, "never again on a reconnect or rotation")
    // The capture ends before the driver's microphone starts; a ready that gives up afterwards keeps its audio for the next one.
    val kept = captured("k", 20)
    val retried = LiveOpening.of(AudioRequest("LIVE_TALK", wake = "k"), 5L)
    retried.endCapture()
    check(kept.state == WakeCapture.State.Finished && !retried.waitingForWake, "the listener's microphone stops before the driver's starts")
    retried.endCapture()
    check((retried.take() as? LiveOpening.Action.Preroll)?.pcm?.size == 20 * 1024, "a ready that gave up after ending the capture loses nothing")
    // A mute before the first ready drops the capture and stops its microphone now; the unmuted call greets and sends nothing recorded meanwhile.
    var stopped = 0
    val muted = captured("m", 20).also { it.release = { stopped++ } }
    val mutedOpening = LiveOpening.of(AudioRequest("LIVE_TALK", wake = "m"), 5L)
    mutedOpening.cancel()
    check(muted.state == WakeCapture.State.Dropped && stopped == 1 && !mutedOpening.waitingForWake, "mute drops the capture and releases the wake microphone at once")
    check(!muted.append(window, window.size, speech = true), "nothing more is kept after the mute")
    check(mutedOpening.take() == LiveOpening.Action.Greet, "the unmuted call greets instead of replaying")
    val afterEnd = captured("l", 20)
    val lateOpening = LiveOpening.of(AudioRequest("LIVE_TALK", wake = "l"), 5L)
    lateOpening.endCapture(); lateOpening.cancel()
    check(afterEnd.state == WakeCapture.State.Finished && lateOpening.take() == LiveOpening.Action.Greet, "a mute after the capture ended still sends none of it")
    val openedMuted = captured("om", 20)
    check(LiveOpening.of(AudioRequest("LIVE_TALK", muted = true, wake = "om"), 5L).take() == LiveOpening.Action.Greet &&
        openedMuted.state == WakeCapture.State.Dropped, "a call opened muted gives the capture up")
    // finish waits for the listener's queued windows, but never for long.
    val slow = captured("slow", 20).also { it.release = {} }
    WakeCaptures.claim("slow", 1L)
    val started = System.nanoTime()
    check(slow.finish(waitMs = 50L)!!.pcm.size == 20 * 1024 && (System.nanoTime() - started) / 1_000_000L < 1_000L, "a slow listener stalls finish only briefly")
    captured("n", 0)
    check(LiveOpening.of(AudioRequest("LIVE_TALK", wake = "n"), 5L).take() == LiveOpening.Action.Greet, "only the keyword: greet")
    check(LiveOpening.of(AudioRequest("LIVE_TALK", wake = "unknown"), 5L).take() == LiveOpening.Action.Greet, "unknown or expired wakeId: still opens, with a greeting")
    check(LiveOpening.of(AudioRequest("LIVE_TALK", greet = true), 5L).let { it.take() == LiveOpening.Action.Greet && !it.waitingForWake }, "greet:true greets once")
    check(LiveOpening.of(AudioRequest("LIVE_TALK"), 5L).take() == LiveOpening.Action.None, "an ordinary call says nothing first")
    val abandoned = captured("x", 20)
    LiveOpening.of(AudioRequest("LIVE_TALK", wake = "x"), 5L).discard()
    check(!abandoned.live(), "a session that ends before its first ready drops the capture")
    println("PASS live opening: wake speech is the first input, otherwise one greeting; never repeated")

    // Greeting messages per provider: one-time instructions, never a transcript or history entry.
    val zh = Locale.forLanguageTag("zh-CN")
    val instructions = LiveGreeting.instructions(zh)
    check(instructions.contains("Chinese") && instructions.contains("Do not call any tool"), "system language and no tools: $instructions")
    check(LiveGreeting.instructions(Locale.US).contains("English"), "English system")
    val moss = JSONObject(LiveGreeting.moss(zh))
    check(moss.keySet() == setOf("action", "response") && moss.getString("action") == "response.create" &&
        moss.getJSONObject("response").keySet() == setOf("instructions") && moss.getJSONObject("response").getString("instructions") == instructions, "MOSS: $moss")
    val grok = LiveGreeting.grok(zh)
    check(grok.keySet() == setOf("type", "response") && grok.getString("type") == "response.create" &&
        grok.getJSONObject("response").getString("instructions") == instructions, "Grok: $grok")
    val gemini = LiveGreeting.gemini(zh).getJSONObject("clientContent")
    val turn = gemini.getJSONArray("turns").getJSONObject(0)
    check(gemini.getBoolean("turnComplete") && gemini.getJSONArray("turns").length() == 1 && turn.getString("role") == "user" &&
        turn.getJSONArray("parts").getJSONObject(0).getString("text") == instructions, "Gemini: $gemini")
    println("PASS live greeting: MOSS and Grok response.create with instructions, Gemini one complete clientContent turn")

    // Runtime state and listener policy.
    fun status(vararg o: Pair<String, Boolean>) = WakePolicy.status(conditions(*o))
    check(status() == WakeStatus("listening", null), "listening")
    check(status("enabled" to false, "stopped" to true) == WakeStatus("off", null), "off wins")
    check(status("stopped" to true, "paused" to true) == WakeStatus("stopped", null), "stopped")
    check(status("paused" to true, "call" to true) == WakeStatus("paused", null), "paused")
    check(status("permission" to false, "models" to false) == WakeStatus("blocked", "permission"), "permission first")
    check(status("models" to false) == WakeStatus("blocked", "models_unavailable"), "models")
    check(status("voiceEnabled" to false) == WakeStatus("blocked", "unsupported"), "voice features off")
    check(status("armed" to false) == WakeStatus("off", null), "on but not started in this boot")
    check(status("session" to true, "call" to true, "recording" to true, "locked" to true, "allowWhenLocked" to false) == WakeStatus("blocked", "live"), "an engine session first")
    check(status("call" to true, "recording" to true) == WakeStatus("blocked", "call"), "call")
    check(status("recording" to true) == WakeStatus("blocked", "recording"), "another app records")
    check(status("locked" to true, "allowWhenLocked" to false) == WakeStatus("blocked", "locked"), "locked and not allowed")
    check(status("locked" to true) == WakeStatus("listening", null), "locked and allowed")
    for(s in listOf(status(), status("call" to true), status("enabled" to false))) check(s.state in WakeStatus.STATES && (s.blockedReason == null || s.blockedReason in WakeStatus.REASONS), "contract values")
    // ENSURE_WAKE arms only when there is something to listen for; an armed service keeps its notification through Pause and yields.
    // Exercise both interrupted writes, missing or invalid settings, and Direct Boot.
    for (device in listOf(-1, 0, 1, 2)) for (user in listOf(-1, 0, 1, 2)) for (unlocked in listOf(false, true)) {
        val ready = WakePolicy.setupReady(device, user, unlocked)
        val expected = device == 1 && user == 1 && unlocked
        val c = conditions("setupReady" to ready, "locked" to true, "allowWhenLocked" to true)
        check(WakePolicy.arm(c.copy(armed = false)) == expected, "arm only after setup and first unlock")
        check(WakePolicy.keep(c) == expected, "drop an active listener when no longer ready")
        check(WakePolicy.capture(c) == expected, "reject a late hit even if lock-screen wake is enabled")
        if (!expected) check(WakePolicy.status(c) == WakeStatus("off", null) && c.enabled, "preference preserved while off")
    }
    check(WakePolicy.arm(conditions("armed" to false)), "ensure arms")
    for(o in listOf("enabled" to false, "stopped" to true, "paused" to true, "permission" to false, "models" to false, "voiceEnabled" to false))
        check(!WakePolicy.arm(conditions(o)), "ensure stops at once: $o")
    check(WakePolicy.keep(conditions("paused" to true)) && WakePolicy.keep(conditions("voiceEnabled" to false)) && WakePolicy.keep(conditions("call" to true)), "pause and yields keep the service")
    for(o in listOf("enabled" to false, "stopped" to true, "permission" to false, "models" to false)) check(!WakePolicy.keep(conditions(o)), "ends listening: $o")
    check(WakePolicy.capture(conditions()) && !WakePolicy.capture(conditions("session" to true)) && !WakePolicy.capture(conditions("armed" to false)), "microphone only while listening")
    // Yield inputs.
    check((1..6).all(WakeYield::call) && !WakeYield.call(0) && !WakeYield.call(-1), "ringtone, call, communication, screening and redirects")
    val own = WakeYield.Recording(41, false)
    check(!WakeYield.recording(listOf(own), 41), "the listener's own recorder is not another app")
    check(WakeYield.recording(listOf(own, WakeYield.Recording(77, false)), 41), "another client records")
    check(WakeYield.recording(listOf(WakeYield.Recording(41, true)), 41), "the listener was silenced: someone else took the microphone")
    check(!WakeYield.recording(emptyList(), 0) && WakeYield.recording(listOf(WakeYield.Recording(5, false)), 0), "without a recorder every client is another")
    println("PASS wake policy: states and reasons, ensure/keep/capture decisions, call and recording yields")

    // Stop and Pause hold for their boot; a force stop in the current boot is detected once.
    check(WakeBootMarks.active(7, 7) && !WakeBootMarks.active(7, 8) && !WakeBootMarks.active(WakeBootMarks.NONE, 7), "boot marks")
    check(WakeBootMarks.active(-1, -1), "an unknown boot count never loses a user's Stop")
    val exits = listOf(WakeForceStop.Exit(WakeForceStop.REASON_USER_REQUESTED, 500L), WakeForceStop.Exit(WakeForceStop.REASON_USER_REQUESTED, 2_000L),
        WakeForceStop.Exit(3, 3_000L))
    check(WakeForceStop.newest(exits, bootWallMs = 1_000L, seenMs = 0L) == 2_000L, "the user's force stop after this boot began")
    check(WakeForceStop.newest(exits, bootWallMs = 2_500L, seenMs = 0L) == null, "a force stop before this boot does not count")
    check(WakeForceStop.newest(exits, bootWallMs = 1_000L, seenMs = 2_000L) == null, "handled once: turning it on again is not undone")
    println("PASS wake stop: Stop and Pause hold for their boot; a force stop in this boot is applied once")

    // The broker's wake setting in a snapshot.
    val snapshot = JSONObject().put("enabled", true).put("audioEnabled", false).put("wake", JSONObject().put("enabled", true).put("allowWhenLocked", false))
    check(WakeSetting.from(snapshot) == WakeSetting(true, false, voiceEnabled = false), "setting and voice switch")
    check(WakeSetting.from(JSONObject()) == null && WakeSetting.from(JSONObject().put("wake", JSONObject().put("enabled", "yes").put("allowWhenLocked", true))) == null, "unreadable")
    println("PASS WakePolicyTest")
}
