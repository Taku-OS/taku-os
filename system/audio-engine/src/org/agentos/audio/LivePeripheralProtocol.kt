// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

/**
 * Taku Live peripheral link (`taku-live-peripheral/1`): an external board lends its camera,
 * microphone and speaker to a Live Talk session. The board serves one WebSocket and the phone
 * connects with `Authorization: Bearer <pairing token>`. Kept free of Android types so host tests
 * cover it; the board side is `tooling/live-peripheral`, and `tooling/live-peripheral/vectors.json`
 * pins both.
 *
 * Upstream media is already MOSS-Live `tagged-v1` ([MossWireProtocol.TAG_AUDIO] + 16 kHz PCM16, and
 * [MossWireProtocol.TAG_CAMERA] + capture time in microphone samples + key flag + one H.264 frame),
 * so a valid frame is forwarded to the provider unchanged. Downstream audio is raw PCM16 at the
 * negotiated output rate; each binary frame belongs to the `playback.chunk` sent just before it,
 * and the board answers with receipts once the audio has actually left its speaker.
 */
internal object LivePeripheralProtocol {
    const val VERSION = 1
    const val SUBPROTOCOL = "taku-live-peripheral.v1"
    const val PATH = "/live"
    const val VIDEO_HEADER = 10

    sealed interface Media {
        /** [frame] is the whole tagged frame, ready for the provider. */
        data class Audio(val frame: ByteArray, val samples: Int) : Media
        data class Video(val frame: ByteArray, val captureSamples: Long, val keyFrame: Boolean) : Media
    }

    /** Validates one upstream binary frame; anything else must end the link, never reach the provider. */
    fun media(frame: ByteArray): Media {
        if(frame.isEmpty()) throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "Empty media frame")
        return when(frame[0]) {
            MossWireProtocol.TAG_AUDIO -> {
                if((frame.size - 1) % 2 != 0) throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "Peripheral PCM is not aligned")
                Media.Audio(frame, (frame.size - 1) / 2)
            }
            MossWireProtocol.TAG_CAMERA -> {
                if(frame.size <= VIDEO_HEADER) throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "Peripheral video frame has no payload")
                var samples = 0L
                for(i in 0 until 8) samples = samples or ((frame[1 + i].toLong() and 0xff) shl (8 * i))
                val key = frame[9].toInt()
                if(samples < 0 || key !in 0..1) throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "Peripheral video header is invalid")
                Media.Video(frame, samples, key == 1)
            }
            else -> throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "Unknown peripheral media tag")
        }
    }

    // Phone -> board

    /** [video] is false for an audio-only session; otherwise the stream the provider negotiated. */
    fun hello(outputSampleRate: Int, video: Boolean, fps: Int = 2, bitrateKbps: Int = 400,
              keyframeIntervalMs: Int = 10000, maxLongSide: Int = 720): String {
        require(outputSampleRate in MossWireProtocol.OUTPUT_SAMPLE_RATES)
        val stream: Any = if(!video) JSONObject.NULL else JSONObject().put("codec", "h264").put("fps", fps)
            .put("bitrate_kbps", bitrateKbps).put("keyframe_interval_ms", keyframeIntervalMs).put("max_long_side", maxLongSide)
        return message("hello").put("protocol", VERSION).put("output_sample_rate", outputSampleRate).put("video", stream).toString()
    }

    fun mic(enabled: Boolean): String = message("mic").put("enabled", enabled).toString()
    fun video(enabled: Boolean): String = message("video").put("enabled", enabled).toString()
    fun keyframe(): String = message("keyframe").toString()
    fun playbackBegin(turn: String): String = message("playback.begin").put("turn", turn).toString()

    fun playbackChunk(turn: String, chunk: String, bytes: Int): String {
        require(bytes >= 0 && bytes % 2 == 0)
        return message("playback.chunk").put("turn", turn).put("chunk", chunk).put("bytes", bytes).toString()
    }

    fun playbackEnd(turn: String): String = message("playback.end").put("turn", turn).toString()
    fun playbackStop(turn: String): String = message("playback.stop").put("turn", turn).toString()
    fun ping(timestamp: Long): String = message("ping").put("t", timestamp).toString()

    private fun message(type: String) = JSONObject().put("type", type)

    // Board -> phone

    sealed interface Event {
        /** [aec] false means the board closes its microphone while its speaker plays (no spoken barge-in). */
        data class Ready(val device: String, val aec: Boolean, val camera: Boolean, val videoCodecs: List<String>) : Event
        data class VideoState(val enabled: Boolean, val reason: String) : Event
        data class ChunkPlayed(val turn: String, val chunk: String) : Event
        data class PlaybackDone(val turn: String) : Event
        /** [playedMs] covers only the unfinished head chunk; finished chunks were acknowledged first. */
        data class PlaybackStopped(val turn: String, val playedMs: Long) : Event
        data class Pong(val timestamp: Long) : Event
        data class Failure(val code: String, val message: String) : Event
    }

    fun parse(text: String): Event {
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "Peripheral control message is not JSON")
        return when(val type = root.optString("type")) {
            "ready" -> {
                if(root.optInt("protocol") != VERSION) throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "Peripheral protocol version is unsupported")
                if(root.optInt("input_sample_rate") != MossWireProtocol.INPUT_SAMPLE_RATE)
                    throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "Peripheral microphone rate is unsupported")
                val codecs = root.optJSONArray("video_codecs")
                Event.Ready(root.optString("device"), root.optBoolean("aec"), root.optBoolean("camera"),
                    List(codecs?.length() ?: 0) { codecs!!.optString(it) })
            }
            "video.state" -> Event.VideoState(root.optBoolean("enabled"), root.optString("reason"))
            "playback.chunk.played" -> Event.ChunkPlayed(root.optString("turn"), root.optString("chunk"))
            "playback.done" -> Event.PlaybackDone(root.optString("turn"))
            "playback.stopped" -> Event.PlaybackStopped(root.optString("turn"), root.optLong("played_ms").coerceAtLeast(0))
            "pong" -> Event.Pong(root.optLong("t"))
            "error" -> Event.Failure(root.optString("code"), root.optString("message"))
            else -> throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "Unexpected peripheral message ${type.take(40)}")
        }
    }

    /**
     * A peripheral turn id for a provider reply. MOSS-Live playback receipts need both ids back, and
     * neither contains a slash, so the pair survives the round trip through the board.
     */
    fun turn(runId: String, turnId: String): String = "$runId/$turnId"

    fun ack(turn: String, chunk: String): PlaybackChunkAck {
        val split = turn.indexOf('/')
        if(split < 0) throw AudioFailure("PERIPHERAL_PROTOCOL_ERROR", "Peripheral receipt names an unknown turn")
        return PlaybackChunkAck(turn.substring(0, split), turn.substring(split + 1), chunk)
    }
}
