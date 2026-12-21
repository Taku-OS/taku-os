// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

fun main() {
    val id = java.util.UUID.randomUUID().toString()
    val path = "/recording/audio/$id"
    check(RecordingPolicy.playbackId(path, "r") == id)
    for (mode in listOf("rw", "w", "wa", "rwt")) check(RecordingPolicy.playbackId(path, mode) == null)
    for (bad in listOf("", "../$id", "$id/", "$id%2F", "1-2-3-4-5", "$id.partial"))
        check(RecordingPolicy.playbackId("/recording/audio/$bad", "r") == null)
    val config = RecordingConfig()
    check(config.segmentSeconds == 300)
    check(config.maxBytes == 500L * 1024 * 1024)
    check(config.autoTranscribe)
    check(!RecordingPolicy.segmentComplete(4_799_999, config))
    check(RecordingPolicy.segmentComplete(4_800_000, config))
    check(runCatching { RecordingConfig(segmentSeconds = 0) }.isFailure)
    check(runCatching { RecordingConfig(maxBytes = Long.MAX_VALUE) }.isFailure)
    for (method in listOf("recording/audio", "recording/transcript","recording/start", "recording/resume", "recording/list", "recording/read", "recording/transcribe", "recording/delete", "recording/configure")) {
        check(RecordingPolicy.accessError(true, false, method) == "UNLOCK_REQUIRED")
        check(RecordingPolicy.accessError(false, true, method) == "PERMISSION_DENIED")
        check(RecordingPolicy.accessError(true, true, method) == null)
    }
    check(RecordingPolicy.accessError(true, false, "recording/status") == null)
    check(RecordingPolicy.accessError(true, false, "recording/stop") == null)
    check(RecordingPolicy.accessError(false, true, "recording/status") == "PERMISSION_DENIED")
    val segments = listOf(RecordingPolicy.Stored("new", 4, 20), RecordingPolicy.Stored("old", 1, 10),
        RecordingPolicy.Stored("tie-b", 2, 20), RecordingPolicy.Stored("tie-a", 2, 10))
    check(RecordingPolicy.evictions(segments, 60).isEmpty())
    check(RecordingPolicy.evictions(segments, 45) == listOf("old", "tie-a"))
    check(RecordingPolicy.evictions(segments, 0) == listOf("old", "tie-a", "tie-b", "new"))
    val session = RecordingSession()
    check(!session.snapshot().enabled)
    val first = session.start().generation
    check(session.current(first))
    session.pause()
    check(!session.current(first))
    check(session.start().manuallyPaused) // repeated start cannot erase a manual pause
    session.resume()
    check(session.current(first))
    session.stop()
    check(!session.current(first))
    val second = session.start().generation
    check(first != second && !session.current(first))
    println("RecordingPolicyTest passed")
}
