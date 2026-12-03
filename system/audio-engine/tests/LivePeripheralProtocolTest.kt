// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject
import java.io.File

private fun check(condition: Boolean, label: String) { if(!condition) throw AssertionError(label) }
private fun rejects(label: String, block: () -> Unit) {
    try { block() } catch(error: AudioFailure) { check(error.code == "PERIPHERAL_PROTOCOL_ERROR", "$label code"); return }
    throw AssertionError("$label accepted")
}
private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

/** Run from the repository root; the vectors are shared with `tooling/live-peripheral/test_protocol.py`. */
fun main() {
    val vectors = JSONObject(File("tooling/live-peripheral/vectors.json").readText())

    // Upstream media is forwarded to MOSS-Live unchanged, so it must equal what the phone itself encodes.
    val audio = vectors.getJSONObject("audio")
    val pcm = hex(audio.getString("pcm_hex"))
    val audioFrame = hex(audio.getString("frame_hex"))
    check(MossWireProtocol.encodeAudio(pcm, pcm.size).contentEquals(audioFrame), "audio frame equals the provider encoding")
    val heard = LivePeripheralProtocol.media(audioFrame) as LivePeripheralProtocol.Media.Audio
    check(heard.samples == pcm.size / 2 && heard.frame === audioFrame, "audio is passed through, not copied")

    val video = vectors.getJSONObject("video")
    val videoFrame = hex(video.getString("frame_hex"))
    check(MossWireProtocol.encodeVideo("camera", video.getLong("capture_samples"), video.getBoolean("key"), hex(video.getString("payload_hex")))
        .contentEquals(videoFrame), "video frame equals the provider encoding")
    val seen = LivePeripheralProtocol.media(videoFrame) as LivePeripheralProtocol.Media.Video
    check(seen.captureSamples == video.getLong("capture_samples") && seen.keyFrame && seen.frame === videoFrame, "video header")

    rejects("empty frame") { LivePeripheralProtocol.media(ByteArray(0)) }
    rejects("odd PCM") { LivePeripheralProtocol.media(byteArrayOf(0, 1)) }
    rejects("screen tag from a board") { LivePeripheralProtocol.media(byteArrayOf(MossWireProtocol.TAG_SCREEN) + ByteArray(12)) }
    rejects("video without payload") { LivePeripheralProtocol.media(byteArrayOf(5) + ByteArray(9)) }
    rejects("bad key flag") { LivePeripheralProtocol.media(byteArrayOf(5) + ByteArray(8) + byteArrayOf(2, 1)) }
    rejects("negative capture time") { LivePeripheralProtocol.media(byteArrayOf(5) + ByteArray(8) { 0xff.toByte() } + byteArrayOf(1, 1)) }

    // Phone -> board messages match the vectors field for field.
    val built = mapOf(
        "hello" to LivePeripheralProtocol.hello(24000, video = true),
        "hello_audio_only" to LivePeripheralProtocol.hello(48000, video = false),
        "mic" to LivePeripheralProtocol.mic(true),
        "video" to LivePeripheralProtocol.video(false),
        "keyframe" to LivePeripheralProtocol.keyframe(),
        "playback_begin" to LivePeripheralProtocol.playbackBegin("r1/t1"),
        "playback_chunk" to LivePeripheralProtocol.playbackChunk("r1/t1", "c1", 960),
        "playback_end" to LivePeripheralProtocol.playbackEnd("r1/t1"),
        "playback_stop" to LivePeripheralProtocol.playbackStop("r1/t1"),
        "ping" to LivePeripheralProtocol.ping(1234),
    )
    val hub = vectors.getJSONArray("hub")
    check(hub.length() == built.size, "every phone message has a vector")
    for(i in 0 until hub.length()) {
        val entry = hub.getJSONObject(i)
        val name = entry.getString("name")
        check(JSONObject(built.getValue(name)).similar(entry.getJSONObject("json")), "phone message $name")
    }
    check(runCatching { LivePeripheralProtocol.hello(44100, video = false) }.isFailure, "unsupported output rate")
    check(runCatching { LivePeripheralProtocol.playbackChunk("t", "c", 3) }.isFailure, "odd chunk size")

    // Board -> phone messages parse into typed events.
    val board = vectors.getJSONArray("board")
    val events = (0 until board.length()).associate { board.getJSONObject(it).getString("name") to
        LivePeripheralProtocol.parse(board.getJSONObject(it).getJSONObject("json").toString()) }
    check(events["ready"] == LivePeripheralProtocol.Event.Ready("uno-q", aec = false, camera = true, videoCodecs = listOf("h264")), "ready")
    check(events["video_state"] == LivePeripheralProtocol.Event.VideoState(false, "CAMERA_UNAVAILABLE"), "video state")
    check(events["chunk_played"] == LivePeripheralProtocol.Event.ChunkPlayed("r1/t1", "c1"), "chunk played")
    check(events["playback_done"] == LivePeripheralProtocol.Event.PlaybackDone("r1/t1"), "playback done")
    check(events["playback_stopped"] == LivePeripheralProtocol.Event.PlaybackStopped("r1/t1", 120), "playback stopped")
    check(events["pong"] == LivePeripheralProtocol.Event.Pong(1234), "pong")
    check(events["error"] == LivePeripheralProtocol.Event.Failure("CAPTURE_FAILED", "microphone"), "error")
    rejects("not JSON") { LivePeripheralProtocol.parse("hello") }
    rejects("phone message from a board") { LivePeripheralProtocol.parse(LivePeripheralProtocol.mic(true)) }
    rejects("newer protocol") { LivePeripheralProtocol.parse("""{"type":"ready","protocol":2,"input_sample_rate":16000}""") }
    rejects("wrong microphone rate") { LivePeripheralProtocol.parse("""{"type":"ready","protocol":1,"input_sample_rate":44100}""") }
    check((LivePeripheralProtocol.parse("""{"type":"playback.stopped","turn":"t","played_ms":-5}""") as LivePeripheralProtocol.Event.PlaybackStopped).playedMs == 0L, "played time is never negative")

    // A board receipt becomes exactly the provider receipt the phone sends today.
    val turn = LivePeripheralProtocol.turn("run-1", "turn-2")
    val ack = LivePeripheralProtocol.ack(turn, "c7")
    check(ack == PlaybackChunkAck("run-1", "turn-2", "c7"), "receipt ids survive the board")
    val receipt = JSONObject(MossWireProtocol.playbackChunkCompleted(ack))
    check(receipt.getString("run_id") == "run-1" && receipt.getString("turn_id") == "turn-2" && receipt.getString("chunk_id") == "c7", "provider receipt")
    rejects("receipt for an unknown turn") { LivePeripheralProtocol.ack("nope", "c1") }

    println("PASS LivePeripheralProtocolTest: tagged-v1 pass-through, shared vectors, board events, receipt mapping")
}
