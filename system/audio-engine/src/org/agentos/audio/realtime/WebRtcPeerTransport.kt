// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

import org.json.JSONArray
import org.json.JSONObject

/**
 * One WebRTC peer, described only by media and channel parameters. Whoever drives it exchanges the
 * SDP, interprets channel messages and decides when a conversation is ready.
 *
 * One instance serves one connection: [prepare] once, [close] any number of times. [PeerEvents.onClosed]
 * is the last event and arrives exactly once after [prepare], however the peer ended.
 */
interface WebRtcPeerTransport {
    /** Microphone audio for this peer. The owner of the only recorder writes here; nothing else records. */
    val audio: ExternalAudioSink
    val video: VideoTrackPublisher
    fun prepare(spec: PeerSpec, events: PeerEvents)
    /** Answers with [PeerEvents.onLocalOffer], or ends the peer once [deadlineMs] have passed. */
    fun createOffer(deadlineMs: Long)
    fun setAnswer(sdp: String)
    fun send(message: DataFrame): SendResult
    fun sampleStats()
    fun close(reason: CloseReason)
}

/** Every callback runs on one thread, in order. Receivers hand the work on and return. */
interface PeerEvents {
    /** How far the clock that names frames to the far end is ahead of `System.nanoTime`. Comes before the offer. */
    fun onFrameClock(apartMs: Long)
    fun onLocalOffer(sdp: String)
    fun onIceState(state: IceState)
    fun onChannelOpen()
    fun onData(message: DataFrame)
    fun onStats(stats: PeerStats)
    /** Capture is active but no PCM has arrived for [starvedMs]; the peer is being sent silence meanwhile. */
    fun onAudioStarved(starvedMs: Long)
    fun onClosed(reason: CloseReason, detail: String?)
}

enum class IceState { CHECKING, CONNECTED, DISCONNECTED, FAILED }

enum class SendResult { ACCEPTED, BACKPRESSURE, NOT_OPEN, TOO_LARGE, STALE }

enum class CloseReason {
    /** The owner closed the peer. */
    REQUESTED,
    OFFER_TIMEOUT,
    /** The device cannot encode any of the requested video codecs. */
    VIDEO_CODEC_UNAVAILABLE,
    NEGOTIATION_FAILED,
    CONNECTION_LOST,
    CHANNEL_CLOSED,
    /** The process hosting the native library could not start, or died. */
    WORKER_UNAVAILABLE,
    WORKER_DIED,
}

/** A data channel message; [binary] is the WebRTC flag, not a guess about the content. */
class DataFrame(val bytes: ByteArray, val binary: Boolean) {
    val text: String get() = bytes.toString(Charsets.UTF_8)

    companion object {
        const val MAX_BYTES = 64 * 1024
        fun text(value: String) = DataFrame(value.toByteArray(), binary = false)
    }
}

data class PeerStats(
    /** 10 ms capture frames handed to WebRTC that carried PCM from the [ExternalAudioSink]. */
    val injectedFrames: Long,
    /** 10 ms frames sent as silence although capture was active, because no PCM had arrived. */
    val starvedFrames: Long,
    val audioPacketsSent: Long,
    /** WebRTC's own energy meter over the injected source. */
    val audioEnergy: Double,
    val videoFramesSent: Long,
)

data class PeerSpec(
    val audio: AudioSpec,
    val video: VideoSpec? = null,
    val channel: ChannelSpec? = null,
    val iceServers: List<IceServer> = emptyList(),
    /** How long the offer waits for candidates before going out with those already gathered. */
    val iceGatheringMs: Long = 4_000,
) {
    /** Remote audio is negotiated only when [receive] is set; it is never played by the transport. */
    data class AudioSpec(val sampleRate: Int = 16_000, val receive: Boolean = false)
    /** The acceptable [codecs], preferred first. If the device encodes none of them the peer ends; nothing is substituted. */
    data class VideoSpec(val codecs: List<Codec>, val screen: Boolean = true)
    data class Codec(val name: String, val parameters: Map<String, String> = emptyMap())
    data class ChannelSpec(val label: String, val ordered: Boolean = true, val negotiatedId: Int? = null)
    data class IceServer(val urls: List<String>, val username: String = "", val credential: String = "")

    fun toJson(): String = JSONObject().apply {
        put("audio", JSONObject().put("sampleRate", audio.sampleRate).put("receive", audio.receive))
        video?.let { video ->
            put("video", JSONObject().put("screen", video.screen).put("codecs", JSONArray().apply {
                video.codecs.forEach { put(JSONObject().put("name", it.name).put("parameters", JSONObject(it.parameters))) }
            }))
        }
        channel?.let { put("channel", JSONObject().put("label", it.label).put("ordered", it.ordered).putOpt("negotiatedId", it.negotiatedId)) }
        put("iceServers", JSONArray().apply {
            iceServers.forEach { put(JSONObject().put("urls", JSONArray(it.urls)).put("username", it.username).put("credential", it.credential)) }
        })
        put("iceGatheringMs", iceGatheringMs)
    }.toString()

    companion object {
        fun fromJson(raw: String): PeerSpec = JSONObject(raw).let { json ->
            PeerSpec(
                audio = json.getJSONObject("audio").let { AudioSpec(it.getInt("sampleRate"), it.getBoolean("receive")) },
                video = json.optJSONObject("video")?.let { video ->
                    VideoSpec(video.getJSONArray("codecs").objects { codec ->
                        val parameters = codec.getJSONObject("parameters")
                        Codec(codec.getString("name"), parameters.keys().asSequence().associateWith(parameters::getString))
                    }, video.getBoolean("screen"))
                },
                channel = json.optJSONObject("channel")?.let {
                    ChannelSpec(it.getString("label"), it.getBoolean("ordered"), if(it.has("negotiatedId")) it.getInt("negotiatedId") else null)
                },
                iceServers = json.getJSONArray("iceServers").objects { server ->
                    val urls = server.getJSONArray("urls")
                    IceServer(List(urls.length(), urls::getString), server.getString("username"), server.getString("credential"))
                },
                iceGatheringMs = json.getLong("iceGatheringMs"),
            )
        }

        private fun <T> JSONArray.objects(read: (JSONObject) -> T): List<T> = List(length()) { read(getJSONObject(it)) }
    }
}
