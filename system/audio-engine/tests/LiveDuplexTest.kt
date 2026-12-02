// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

fun main() {
    val duplex = LiveDuplex()
    duplex.begin(aecAvailable = true)
    check(duplex.mode == LiveDuplex.FULL && duplex.reason == null)
    check(duplex.listens(replyPending = true, now = 0)) { "full duplex listens during replies (barge-in)" }
    check(duplex.event() == LiveAudioEvent.Duplex("full-duplex", null))

    // Device without AEC: the session opens in turn-taking instead of failing with AEC_UNAVAILABLE.
    duplex.begin(aecAvailable = false)
    check(duplex.mode == LiveDuplex.TURN_TAKING && duplex.reason == "AEC_UNAVAILABLE")
    check(duplex.listens(replyPending = false, now = 1000)) { "listens before any reply" }
    check(!duplex.listens(replyPending = true, now = 2000)) { "never uploads while a reply plays" }
    check(!duplex.listens(replyPending = false, now = 2000 + LiveDuplex.TAIL_MS - 1)) { "speaker tail is dropped" }
    check(duplex.listens(replyPending = false, now = 2000 + LiveDuplex.TAIL_MS)) { "listens again after the tail" }

    // Entering a reply clears half-detected speech; listening never does.
    duplex.begin(aecAvailable = false)
    var drops = 0
    check(duplex.listens(replyPending = false, now = 10_000) { drops++ } && drops == 0) { "open capture keeps VAD state" }
    check(!duplex.listens(replyPending = true, now = 10_020) { drops++ } && drops == 1) { "reply start drops speaking/voiced frames" }
    check(!duplex.listens(replyPending = false, now = 10_040) { drops++ } && drops == 2) { "tail keeps VAD state cleared" }
    check(duplex.listens(replyPending = false, now = 10_020 + LiveDuplex.TAIL_MS) { drops++ } && drops == 2) { "first frame after the tail starts clean" }
    duplex.begin(aecAvailable = true)
    check(duplex.listens(replyPending = true, now = 11_000) { drops++ } && drops == 2) { "full duplex keeps barge-in VAD" }

    // AEC stops mid-session: degrade exactly once and keep the first reason.
    duplex.begin(aecAvailable = true)
    check(duplex.degrade(LiveDuplex.AEC_STOPPED))
    check(!duplex.degrade(LiveDuplex.AEC_ENABLE_FAILED)) { "a second failure is not reported again" }
    check(duplex.event() == LiveAudioEvent.Duplex("turn-taking", "AEC_STOPPED"))
    check(!duplex.listens(replyPending = true, now = 5000))

    // A new lease (reconnect) re-evaluates instead of inheriting the old degradation.
    duplex.begin(aecAvailable = true)
    check(duplex.mode == LiveDuplex.FULL && duplex.reason == null)
    println("LiveDuplexTest: passed")
}
