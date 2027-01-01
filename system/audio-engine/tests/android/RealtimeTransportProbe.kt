// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.tests

import android.app.Instrumentation
import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.os.Process
import android.os.SharedMemory
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.agentos.audio.realtime.CloseReason
import org.agentos.audio.realtime.DataFrame
import org.agentos.audio.realtime.FrameHandle
import org.agentos.audio.realtime.IceState
import org.agentos.audio.realtime.LiveRtcBinding
import org.agentos.audio.realtime.PeerEvents
import org.agentos.audio.realtime.PeerSpec
import org.agentos.audio.realtime.PeerStats
import org.agentos.audio.realtime.SendResult
import org.agentos.audio.realtime.WebRtcPeerTransport
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Proves the isolated peer end to end without a network service: the engine's transport runs its peer
 * in `:live_rtc`, and this instrumented process plays the far end, decoding what actually arrives.
 * `-e scenario media` (default) or `death`; tests/realtime-device.py drives both.
 */
class RealtimeTransportProbe : Instrumentation() {
    private lateinit var scenario: String
    private val report = JSONObject()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        scenario = arguments?.getString("scenario") ?: "media"
        start()
    }

    override fun onStart() {
        val failure = runCatching { if(scenario == "death") workerDeath() else media() }.exceptionOrNull()
        report.put("passed", failure == null).put("mainPid", Process.myPid())
        failure?.let { report.put("error", it.stackTraceToString().take(1500)) }
        finish(if(failure == null) -1 else 1, Bundle().apply { putString("report", report.toString()) })
    }

    private fun media() {
        val recorders = targetContext.getSystemService(AudioManager::class.java)
        check(recorders.activeRecordingConfigurations.isEmpty()) { "another app is recording" }
        // Three rounds in one worker process: the native objects must come and go cleanly.
        repeat(3) { round ->
            val session = Session(targetContext, PeerSpec(PeerSpec.AudioSpec(), PeerSpec.VideoSpec(listOf(PeerSpec.Codec("VP8"))), PeerSpec.ChannelSpec("", negotiatedId = 0)))
            session.connect()
            val tones = listOf(400, 800, 1200, 1600)
            session.speak(tones, millisEach = 500)
            // The recorder is WebRTC's to misuse only while its capture thread runs, which is now.
            check(recorders.activeRecordingConfigurations.isEmpty()) { "injection opened a recorder" }
            val heard = session.far.segments(tones)
            report.put("heard$round", JSONArray(heard.map { "${it.first}Hz ${it.second}ms" }))
            check(heard.map { it.first } == tones) { "order or content changed: $heard" }
            check(heard.all { it.second in 400..600 }) { "audio was cut or stretched: $heard" }

            check(session.transport.send(DataFrame.text("ping")) == SendResult.ACCEPTED)
            check(session.await("echo") { it as? DataFrame }.text == "echo:ping")
            session.showPictures()

            session.transport.sampleStats()
            val stats = session.await("stats") { it as? PeerStats }
            report.put("stats$round", stats.toString())
            check(stats.injectedFrames >= 190 && stats.audioPacketsSent > 50 && stats.audioEnergy > 0 && stats.videoFramesSent > 0) { "$stats" }
            check(session.starved == listOf(500L)) { "silence after the last word was reported ${session.starved}" }
            session.transport.close(CloseReason.REQUESTED)
            check(session.await("close") { it as? CloseReason } == CloseReason.REQUESTED)
            session.far.close()
        }
        val h264 = Session(targetContext, PeerSpec(PeerSpec.AudioSpec(), PeerSpec.VideoSpec(listOf(PeerSpec.Codec("H264", mapOf("packetization-mode" to "1"))))))
        h264.transport.createOffer(8_000)
        report.put("h264", h264.await("H.264 answer") { it as? CloseReason ?: (it as? SessionDescription)?.let { "offered" } }.toString())
        h264.transport.close(CloseReason.REQUESTED); h264.far.close()
    }

    private fun workerDeath() {
        val spec = PeerSpec(PeerSpec.AudioSpec(), channel = PeerSpec.ChannelSpec("", negotiatedId = 0))
        val session = Session(targetContext, spec).apply { connect(); speak(listOf(400), 520) }
        // The runner kills the worker when it sees this.
        sendStatus(0, Bundle().apply { putString("ready", Process.myPid().toString()) })
        check(session.await("worker death", 30_000) { it as? CloseReason } == CloseReason.WORKER_DIED)
        check(session.transport.send(DataFrame.text("x")) == SendResult.NOT_OPEN)
        SystemClock.sleep(500)
        check(session.received.none { it is CloseReason }) { "the end was reported twice" }
        session.far.close()
        Session(targetContext, spec).apply {
            connect(); speak(listOf(800), 520)
            check(far.segments(listOf(800)).size == 1) { "a new call works after the crash" }
            transport.close(CloseReason.REQUESTED); far.close()
        }
    }
}

private class Session(context: Context, spec: PeerSpec) : PeerEvents {
    val received = LinkedBlockingQueue<Any>()
    val starved = Collections.synchronizedList(mutableListOf<Long>())
    val far = FarEnd(context)
    val transport: WebRtcPeerTransport = LiveRtcBinding.transport(context)

    init { transport.prepare(spec, this) }

    override fun onFrameClock(apartMs: Long) { received += apartMs }
    override fun onLocalOffer(sdp: String) { received += SessionDescription(SessionDescription.Type.OFFER, sdp) }
    override fun onIceState(state: IceState) { received += state }
    override fun onChannelOpen() { received += "open" }
    override fun onData(message: DataFrame) { received += message }
    override fun onStats(stats: PeerStats) { received += stats }
    override fun onAudioStarved(starvedMs: Long) { starved += starvedMs }
    override fun onClosed(reason: CloseReason, detail: String?) { android.util.Log.i("RealtimeProbe", "closed $reason $detail"); received += reason }

    fun <T : Any> await(what: String, timeoutMs: Long = 10_000, match: (Any) -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while(true) {
            val event = received.poll(deadline - SystemClock.elapsedRealtime(), TimeUnit.MILLISECONDS) ?: error("no $what")
            match(event)?.let { return it }
            check(event !is CloseReason) { "closed with $event while waiting for $what" }
        }
    }

    fun connect() {
        transport.createOffer(8_000)
        val offer = await("offer") { it as? SessionDescription }
        check("m=audio" in offer.description && "a=candidate" in offer.description) { "incomplete offer" }
        transport.setAnswer(far.answer(offer))
        await("connection") { (it as? IceState)?.takeIf { state -> state == IceState.CONNECTED } }
        await("channel") { (it as? String)?.takeIf { event -> event == "open" } }
    }

    /** Delivers tones the way the engine's recorder does: 40 ms blocks of 16 kHz PCM16 in real time. */
    fun speak(tones: List<Int>, millisEach: Int) {
        val samples = tones.flatMapIndexed { index, hertz -> List(16 * millisEach) { i -> (12_000 * sin(2 * PI * hertz * (i + index * 16 * millisEach) / 16_000)).toInt().toShort() } }
        val pcm = ByteArray(samples.size * 2) { i -> (samples[i / 2].toInt() shr if(i % 2 == 0) 0 else 8).toByte() }
        far.clear()
        transport.audio.setActive(true)
        val block = ByteArray(1280)
        val started = SystemClock.elapsedRealtime()
        for(offset in pcm.indices step block.size) {
            // The first 200 ms arrive at once, like the words kept from before the call.
            val due = started + maxOf(0, offset / 32 - 200)
            SystemClock.sleep(maxOf(0L, due - SystemClock.elapsedRealtime()))
            pcm.copyInto(block, 0, offset, offset + block.size)
            check(transport.audio.write(block, block.size)) { "PCM refused at $offset" }
        }
        SystemClock.sleep(900)
    }

    fun showPictures() {
        val video = transport.video
        val returned = Collections.synchronizedList(mutableListOf<Long>())
        fun picture(id: Long, epoch: Long): FrameHandle {
            val memory = SharedMemory.create("probe-frame", FrameHandle.bytes(320, 240))
            memory.mapReadWrite().let { while(it.hasRemaining()) it.put((id * 20).toByte()); SharedMemory.unmap(it) }
            return FrameHandle(id, epoch, 320, 240, 0, System.nanoTime(), memory) { memory.close(); returned += it }
        }
        val epoch = video.permit()
        var accepted = 0
        for(id in 1L..10L) { if(video.publish(picture(id, epoch)) == SendResult.ACCEPTED) accepted++; SystemClock.sleep(100) }
        check(accepted >= 5) { "only $accepted pictures accepted" }
        video.revoke()
        check(video.publish(picture(99, epoch)) == SendResult.STALE)
        SystemClock.sleep(300)
        check(returned.toSortedSet() == ((1L..10L) + 99L).toSortedSet()) { "pictures not returned: $returned" }
    }
}

/** An ordinary WebRTC receiver. It never plays or records; it keeps the decoded audio. */
private class FarEnd(context: Context) {
    private val heard = Collections.synchronizedList(mutableListOf<Pair<Int, ShortArray>>())
    private val factory: PeerConnectionFactory
    private val connection: PeerConnection
    private val channel: DataChannel

    init {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        val device = JavaAudioDeviceModule.builder(context).createAudioDeviceModule().apply { setAudioRecordEnabled(false) }
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(device).setVideoDecoderFactory(DefaultVideoDecoderFactory(null)).createPeerConnectionFactory()
        device.release()
        connection = factory.createPeerConnection(PeerConnection.RTCConfiguration(emptyList()), object : PeerConnection.Observer {
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
                (receiver.track() as? AudioTrack)?.addSink { data, bits, rate, channels, frames, _ ->
                    check(bits == 16)
                    val samples = data.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
                    heard += rate to ShortArray(frames) { samples.get(it * channels) }
                }
            }
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceCandidate(candidate: IceCandidate) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onDataChannel(channel: DataChannel) = Unit
            override fun onRenegotiationNeeded() = Unit
        })!!
        connection.setAudioPlayout(false)
        channel = connection.createDataChannel("", DataChannel.Init().apply { negotiated = true; id = 0 })
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onStateChange() = Unit
            override fun onMessage(buffer: DataChannel.Buffer) {
                val text = ByteArray(buffer.data.remaining()).also(buffer.data::get).toString(Charsets.UTF_8)
                channel.send(DataChannel.Buffer(ByteBuffer.wrap("echo:$text".toByteArray()), false))
            }
        })
    }

    fun answer(offer: SessionDescription): String {
        wait { connection.setRemoteDescription(it, offer) }
        val answer = wait { connection.createAnswer(it, MediaConstraints()) }!!
        wait { connection.setLocalDescription(it, answer) }
        val deadline = SystemClock.elapsedRealtime() + 4_000
        while("a=candidate" !in connection.localDescription.description && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
        return connection.localDescription.description
    }

    fun clear() = heard.clear()

    /** The tones that were heard, in order, with how long each lasted. */
    fun segments(tones: List<Int>): List<Pair<Int, Int>> {
        val found = mutableListOf<Pair<Int, Int>>()
        for((rate, samples) in heard.toList()) {
            val energy = samples.sumOf { it.toDouble() * it } / samples.size
            if(energy < 250_000) continue
            val loudest = tones.maxBy { power(samples, rate, it) }
            if(found.lastOrNull()?.first == loudest) found += found.removeAt(found.lastIndex).let { it.first to it.second + 10 } else found += loudest to 10
        }
        // One or two frames straddle each change of tone.
        return found.filter { it.second > 30 }
    }

    private fun power(samples: ShortArray, rate: Int, hertz: Int): Double {
        var real = 0.0; var imaginary = 0.0
        samples.forEachIndexed { i, sample -> val angle = 2 * PI * hertz * i / rate; real += sample * cos(angle); imaginary += sample * sin(angle) }
        return real * real + imaginary * imaginary
    }

    private fun wait(start: (SdpObserver) -> Unit): SessionDescription? {
        val done = LinkedBlockingQueue<Result<SessionDescription?>>()
        start(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) { done += Result.success(description) }
            override fun onSetSuccess() { done += Result.success(null) }
            override fun onCreateFailure(error: String?) { done += Result.failure(IllegalStateException(error)) }
            override fun onSetFailure(error: String?) { done += Result.failure(IllegalStateException(error)) }
        })
        return (done.poll(10, TimeUnit.SECONDS) ?: error("far end did not answer")).getOrThrow()
    }

    fun close() { channel.unregisterObserver(); channel.dispose(); connection.dispose(); factory.dispose() }
}
