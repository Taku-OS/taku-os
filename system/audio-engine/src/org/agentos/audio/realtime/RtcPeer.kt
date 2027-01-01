// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

import android.content.Context
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Messenger
import android.os.RemoteException
import android.os.SharedMemory
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.locks.LockSupport
import org.agentos.audio.realtime.LiveRtcProtocol.message
import org.agentos.audio.realtime.LiveRtcProtocol.putData
import org.agentos.audio.realtime.LiveRtcProtocol.putStats
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.IceCandidate
import org.webrtc.JavaI420Buffer
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack.MediaType
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpTransceiver.RtpTransceiverDirection
import org.webrtc.RtpTransceiver.RtpTransceiverInit
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

/** The way back to the engine. If the engine is gone there is no one to tell; unbinding cleans up. */
internal class PeerReply(private val target: Messenger) {
    fun send(what: Int, value: Int = 0, fill: Bundle.() -> Unit = {}) {
        try { target.send(message(what, fill).apply { arg1 = value }) }
        catch (error: RemoteException) { Log.w("LiveRtc", "engine gone ${error.javaClass.simpleName}") }
    }

    fun failed(reason: CloseReason, detail: String?) =
        send(LiveRtcProtocol.FAILED) { putString(LiveRtcProtocol.REASON, reason.name); putString(LiveRtcProtocol.DETAIL, detail) }
}

/**
 * One native peer. Every method runs on [thread]; WebRTC's own callbacks are moved there first and are
 * ignored once the peer is closed.
 */
internal class RtcPeer(
    private val context: Context,
    private val thread: Handler,
    private val spec: PeerSpec,
    private val media: SharedMedia,
    private val reply: PeerReply,
) {
    private val meter = AudioFeedMeter { starvedMs -> reply.send(LiveRtcProtocol.AUDIO_STARVED, starvedMs.toInt()) }
    private var factory: PeerConnectionFactory? = null
    private var connection: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var channel: DataChannel? = null
    private var offered = false
    private var gatheringExpired = false
    private var closed = false

    fun open() {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        reply.send(LiveRtcProtocol.FRAME_CLOCK) { putLong(LiveRtcProtocol.APART_MS, frameClock.apartMs) }
        val device = injectedAudioDevice()
        val factory = try {
            PeerConnectionFactory.builder().setAudioDeviceModule(device)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(null, false, false))
                .createPeerConnectionFactory().also { factory = it }
        } finally {
            device.release() // The factory keeps its own reference.
        }
        val configuration = PeerConnection.RTCConfiguration(spec.iceServers.map {
            PeerConnection.IceServer.builder(it.urls).setUsername(it.username).setPassword(it.credential).createIceServer()
        })
        val connection = checkNotNull(factory.createPeerConnection(configuration, observer)) { "peer connection refused" }
        this.connection = connection
        // The speaker belongs to the engine; this process must never open an output of its own.
        connection.setAudioPlayout(false)
        addAudio(factory, connection)
        spec.video?.let { if(!addVideo(factory, connection, it)) return }
        spec.channel?.let { addChannel(connection, it) }
    }

    /**
     * WebRTC's stock device module with its recorder disabled. It then creates no AudioRecord: each
     * round its capture thread clears the buffer, calls back here, and sends whatever the callback left
     * in the buffer. The callback also has to keep the time, because nothing else blocks that thread.
     */
    private fun injectedAudioDevice(): JavaAudioDeviceModule {
        val pacer = CapturePacer(System::nanoTime) { until -> while(System.nanoTime() < until) LockSupport.parkNanos(until - System.nanoTime()) }
        return JavaAudioDeviceModule.builder(context)
            .setInputSampleRate(spec.audio.sampleRate)
            .setAudioFormat(AudioFormat.ENCODING_PCM_16BIT)
            .setAudioBufferCallback { buffer, _, _, _, _, _ ->
                val capturedAt = pacer.await()
                meter.count(media.fill(buffer))
                capturedAt
            }
            .createAudioDeviceModule()
            .apply { setAudioRecordEnabled(false) }
    }

    private fun addAudio(factory: PeerConnectionFactory, connection: PeerConnection) {
        // The engine already cancelled echo on this audio; a second pass has no speaker signal to work with.
        val untouched = MediaConstraints().apply {
            for(effect in listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression", "googHighpassFilter"))
                mandatory += MediaConstraints.KeyValuePair(effect, "false")
        }
        val source = factory.createAudioSource(untouched).also { audioSource = it }
        val track = factory.createAudioTrack("audio", source).also { audioTrack = it }
        val direction = if(spec.audio.receive) RtpTransceiverDirection.SEND_RECV else RtpTransceiverDirection.SEND_ONLY
        connection.addTransceiver(track, RtpTransceiverInit(direction))
    }

    private fun addVideo(factory: PeerConnectionFactory, connection: PeerConnection, video: PeerSpec.VideoSpec): Boolean {
        val offered = factory.getRtpSenderCapabilities(MediaType.MEDIA_TYPE_VIDEO).codecs
        val chosen = video.codecs.flatMap { wanted ->
            offered.filter { it.name.equals(wanted.name, ignoreCase = true) && it.parameters.entries.containsAll(wanted.parameters.entries) }
        }
        if(chosen.isEmpty()) {
            fail(CloseReason.VIDEO_CODEC_UNAVAILABLE, "device encodes " + offered.map { it.name }.distinct())
            return false
        }
        val source = factory.createVideoSource(video.screen).also { videoSource = it }
        val track = factory.createVideoTrack("video", source).also { videoTrack = it }
        val transceiver = connection.addTransceiver(track, RtpTransceiverInit(RtpTransceiverDirection.SEND_ONLY))
        transceiver.setCodecPreferences(chosen + offered.filter { it.name.equals("rtx", ignoreCase = true) }).throwError()
        source.capturerObserver.onCapturerStarted(true)
        return true
    }

    private fun addChannel(connection: PeerConnection, wanted: PeerSpec.ChannelSpec) {
        val opened = connection.createDataChannel(wanted.label, DataChannel.Init().apply {
            ordered = wanted.ordered
            wanted.negotiatedId?.let { negotiated = true; id = it }
        })
        channel = opened
        opened.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() {
                val state = opened.state()
                onThread {
                    when(state) {
                        DataChannel.State.OPEN -> reply.send(LiveRtcProtocol.CHANNEL_OPEN)
                        DataChannel.State.CLOSED -> fail(CloseReason.CHANNEL_CLOSED, null)
                        else -> Unit
                    }
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                // The buffer is WebRTC's again as soon as this returns.
                val received = DataFrame(ByteArray(buffer.data.remaining()).also(buffer.data::get), buffer.binary)
                onThread { reply.send(LiveRtcProtocol.DATA) { putData(received) } }
            }
        })
    }

    fun createOffer(deadlineMs: Long) {
        val connection = connection ?: return
        thread.postDelayed({ if(!closed && !offered) fail(CloseReason.OFFER_TIMEOUT, "no usable offer") }, deadlineMs)
        connection.createOffer(sdp("offer") { offer ->
            connection.setLocalDescription(sdp("local description") {
                thread.postDelayed({ gatheringExpired = true; sendOffer() }, spec.iceGatheringMs)
            }, offer)
        }, MediaConstraints())
    }

    /**
     * Once: when gathering completes, or with the candidates found within [PeerSpec.iceGatheringMs]. In a
     * process that has just started, gathering can complete before Android has reported any network; it
     * runs again when one appears, so an offer without a candidate waits for that or for the deadline.
     */
    private fun sendOffer() {
        if(closed || offered) return
        val description = connection?.localDescription ?: return
        if("a=candidate" !in description.description) return
        offered = true
        reply.send(LiveRtcProtocol.LOCAL_OFFER) { putString(LiveRtcProtocol.SDP, description.description) }
    }

    fun setAnswer(answer: String) {
        connection?.setRemoteDescription(sdp("answer") {}, SessionDescription(SessionDescription.Type.ANSWER, answer))
    }

    fun send(message: DataFrame) {
        if(channel?.send(DataChannel.Buffer(ByteBuffer.wrap(message.bytes), message.binary)) == true)
            reply.send(LiveRtcProtocol.DATA_SENT, message.bytes.size)
        else fail(CloseReason.CHANNEL_CLOSED, "message refused")
    }

    fun publish(frame: Bundle) {
        val id = frame.getLong(LiveRtcProtocol.ID)
        val memory = frame.getParcelable(LiveRtcProtocol.MEMORY, SharedMemory::class.java)!!
        val pixels = memory.mapReadOnly()
        memory.close()
        val width = frame.getInt(LiveRtcProtocol.WIDTH)
        val height = frame.getInt(LiveRtcProtocol.HEIGHT)
        val chroma = (width + 1) / 2
        val luma = width * height
        val plane = chroma * ((height + 1) / 2)
        fun part(from: Int, size: Int) = pixels.duplicate().apply { position(from).limit(from + size) }.slice()
        val picture = VideoFrame(JavaI420Buffer.wrap(width, height, part(0, luma), width, part(luma, plane), chroma, part(luma + plane, plane), chroma) {
            SharedMemory.unmap(pixels)
            reply.send(LiveRtcProtocol.FRAME_RELEASED) { putLong(LiveRtcProtocol.ID, id) }
        }, frame.getInt(LiveRtcProtocol.ROTATION), frame.getLong(LiveRtcProtocol.CAPTURED_AT_NS))
        // Read last: a permission withdrawn while this frame was queued stops it here.
        if(!closed && media.videoEpoch == frame.getLong(LiveRtcProtocol.EPOCH)) videoSource?.capturerObserver?.onFrameCaptured(picture)
        picture.release()
    }

    fun sampleStats() {
        connection?.getStats { report -> reply.send(LiveRtcProtocol.STATS) { putStats(stats(report)) } }
    }

    private fun stats(report: RTCStatsReport): PeerStats {
        val entries = report.statsMap.values
        fun sent(kind: String, key: String) = entries.filter { it.type == "outbound-rtp" && it.members["kind"] == kind }
            .sumOf { (it.members[key] as? Number)?.toLong() ?: 0L }
        val energy = entries.firstOrNull { it.type == "media-source" && it.members["kind"] == "audio" }?.members?.get("totalAudioEnergy") as? Number
        return PeerStats(meter.injected, meter.starved, sent("audio", "packetsSent"), energy?.toDouble() ?: 0.0, sent("video", "framesSent"))
    }

    private fun fail(reason: CloseReason, detail: String?) {
        if(closed) return
        close()
        reply.failed(reason, detail)
    }

    /** Observers first, then the connection, then what it was sending, then the factory that made them. */
    fun close() {
        if(closed) return
        closed = true
        channel?.run { unregisterObserver(); close(); dispose() }
        videoSource?.capturerObserver?.onCapturerStopped()
        connection?.dispose()
        audioTrack?.dispose(); audioSource?.dispose()
        videoTrack?.dispose(); videoSource?.dispose()
        factory?.dispose()
        channel = null; connection = null; audioTrack = null; audioSource = null
        videoTrack = null; videoSource = null; factory = null
    }

    private fun onThread(task: () -> Unit) { thread.post { if(!closed) task() } }

    /** Both halves of WebRTC's description callback; [next] runs on [thread] with the created description, if any. */
    private fun sdp(step: String, next: (SessionDescription?) -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = onThread { next(description) }
        override fun onSetSuccess() = onThread { next(null) }
        override fun onCreateFailure(error: String?) = onThread { fail(CloseReason.NEGOTIATION_FAILED, "$step: $error") }
        override fun onSetFailure(error: String?) = onThread { fail(CloseReason.NEGOTIATION_FAILED, "$step: $error") }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
            if(state == PeerConnection.IceGatheringState.COMPLETE) onThread(::sendOffer)
        }
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            val reported = when(state) {
                PeerConnection.PeerConnectionState.CONNECTING -> IceState.CHECKING
                PeerConnection.PeerConnectionState.CONNECTED -> IceState.CONNECTED
                PeerConnection.PeerConnectionState.DISCONNECTED -> IceState.DISCONNECTED
                PeerConnection.PeerConnectionState.FAILED -> IceState.FAILED
                else -> return
            }
            onThread {
                reply.send(LiveRtcProtocol.ICE_STATE) { putString(LiveRtcProtocol.STATE, reported.name) }
                if(reported == IceState.FAILED) fail(CloseReason.CONNECTION_LOST, null)
            }
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceCandidate(candidate: IceCandidate) = onThread { if(gatheringExpired) sendOffer() }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private companion object {
        /** One for the process, read when its first peer starts WebRTC, like the native clock it stands for. */
        val frameClock = FrameClock()
    }
}
