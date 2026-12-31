// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private fun expect(name: String, condition: Boolean) { if(!condition) throw AssertionError(name) }

private fun capturing(): LiveAudioIo {
    SystemClock.now = 1_000L
    val speaker = AudioDeviceInfo(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
    val manager = AudioManager().apply { communicationDevice = speaker; availableCommunicationDevices = listOf(speaker); autoApply = true }
    val io = LiveAudioIo(Context(manager), AtomicReference<String?>(), AtomicBoolean(false), { true }, object : LiveAudioIo.Listener {
        override fun emit(event: LiveAudioEvent) {}
        override fun level(level: Float, frames: Int) {}
        override fun upload(bytes: ByteArray, count: Int) = true
        override fun localSpeechStarted() {}
    })
    io.prepare(); io.startCapture()
    return io
}

/** Reads every 10 ms for [ms]. */
private fun LiveAudioIo.steady(ms: Long) { val end = SystemClock.now + ms; while(SystemClock.now < end) { SystemClock.now += 10L; capture() } }

/** The worker returns after [gapMs]; true when the read ended the session with QUEUE_BACKLOG. */
private fun LiveAudioIo.stallFails(gapMs: Long): Boolean {
    SystemClock.now += gapMs
    return try { capture(); false } catch(error: AudioFailure) { error.code == "QUEUE_BACKLOG" }
}

/** 40 ms: a tone whose loudness says which block it is, or the quiet of a room. */
private fun block(number: Int, voice: Boolean) = ByteArray(1280).also { pcm ->
    for(i in 0 until 640) { val value = if(voice) ((3000 + number) * if(i / 16 % 2 == 0) 1 else -1) else 20; pcm[2 * i] = value.toByte(); pcm[2 * i + 1] = (value shr 8).toByte() }
}

/** A connection that takes audio only as fast as it is spoken, as a WebRTC peer does, behind the real capture loop. */
private class RealTime(val speaks: (Int) -> Boolean) {
    var backlog = 0L
    var muted = false
    /** The block numbers of the voices sent. */
    val voices = ArrayList<Int>()
    private var spoken = 0
    val io: LiveAudioIo
    init {
        SystemClock.now = 1_000L
        val speaker = AudioDeviceInfo(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val manager = AudioManager().apply { communicationDevice = speaker; availableCommunicationDevices = listOf(speaker); autoApply = true }
        io = LiveAudioIo(Context(manager), AtomicReference<String?>(), AtomicBoolean(false), { !muted }, object : LiveAudioIo.Listener {
            override fun emit(event: LiveAudioEvent) {}
            override fun level(level: Float, frames: Int) {}
            override fun upload(bytes: ByteArray, count: Int): Boolean {
                val first = ((bytes[0].toInt() and 255) or (bytes[1].toInt() shl 8)).toShort().toInt()
                if(first > 1000) voices += first - 3000
                backlog += count
                return true
            }
            override fun uploadBacklog() = backlog
            override fun localSpeechStarted() {}
        })
        io.prepare(); io.startCapture()
    }
    fun preroll(blocks: Int) = io.preroll((0 until blocks).fold(ByteArray(0)) { pcm, _ -> pcm + block(spoken, speaks(spoken)).also { spoken++ } })
    /** How far the model is behind the user, in ms. */
    val lagMs get() = (held() + backlog) / 32
    fun held(): Long = LiveAudioIo::class.java.getDeclaredField("heldBytes").apply { isAccessible = true }.getInt(io).toLong()
    fun run(ms: Long) {
        android.media.microphone = { bytes, offset, count -> check(count == 1280); block(spoken, speaks(spoken)).copyInto(bytes, offset); spoken++ }
        val end = SystemClock.now + ms
        while(SystemClock.now < end) {
            SystemClock.now += 10; backlog = maxOf(0L, backlog - 320)
            if(SystemClock.now % 40 == 0L) android.media.available = 1280
            io.capture()
        }
        android.media.microphone = { bytes, offset, count -> bytes.fill(7, offset, offset + count) }
    }
}

/** The real LiveAudioIo capture loop against the worker gaps seen in the field and in review. */
fun main() {
    // Field case: a quiet minute, then one slow worker turn. Before the fix this read threw QUEUE_BACKLOG.
    val quiet = capturing()
    quiet.steady(60_000L)
    expect("one 600 ms gap keeps capturing", !quiet.stallFails(600L))
    quiet.steady(1_000L)
    println("PASS LiveAudioIo: one 600 ms worker gap after a quiet minute does not end Live")

    // Long stalls back to back (no normal reads between) end the session on the third, whatever their length.
    for(gap in listOf(300L, 5_100L, 11_000L)) {
        val io = capturing()
        io.steady(1_000L)
        val results = (1..3).map { io.stallFails(gap) }
        expect("$gap ms stalls: $results", results == listOf(false, false, true))
    }
    println("PASS LiveAudioIo: repeated 300 ms, 5.1 s and 11 s stalls end with QUEUE_BACKLOG on the third")

    // Occasional gaps with healthy capture in between never accumulate.
    val spread = capturing()
    repeat(12) { spread.steady(10_500L); expect("spread gap survives", !spread.stallFails(400L)) }
    println("PASS LiveAudioIo: gaps separated by 10 s of normal capture never end Live")

    // startCapture()/resumeClock() after an intentional pause is not a stall.
    val resumed = capturing()
    repeat(5) { SystemClock.now += 5_000L; resumed.resumeClock(); resumed.steady(100L) }
    println("PASS LiveAudioIo: resumeClock after an intentional pause never counts as a stall")

    // Hey Taku: the words after the keyword go first, paced by the connection's backlog; the microphone waits behind them.
    SystemClock.now = 1_000L
    val speaker = AudioDeviceInfo(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
    val manager = AudioManager().apply { communicationDevice = speaker; availableCommunicationDevices = listOf(speaker); autoApply = true }
    val sent = ArrayList<Byte>()
    var backlog = 20_000L
    val io = LiveAudioIo(Context(manager), AtomicReference<String?>(), AtomicBoolean(false), { true }, object : LiveAudioIo.Listener {
        override fun emit(event: LiveAudioEvent) {}
        override fun level(level: Float, frames: Int) {}
        override fun upload(bytes: ByteArray, count: Int): Boolean { for(i in 0 until count) sent.add(bytes[i]); return true }
        override fun uploadBacklog() = backlog
        override fun localSpeechStarted() {}
    })
    io.prepare(); io.startCapture()
    io.preroll(ByteArray(5_000) { 1 })
    expect("a full connection holds the preroll", sent.isEmpty())
    android.media.available = 2_560
    SystemClock.now += 10L; io.capture()
    expect("the microphone waits behind the preroll", sent.isEmpty())
    backlog = 0L
    SystemClock.now += 10L; io.capture()
    expect("preroll first, then the microphone, nothing lost: ${sent.size}", sent.size == 7_560 && sent.take(5_000).all { it == 1.toByte() } && sent.drop(5_000).all { it == 7.toByte() })
    expect("uploaded frames count both", io.uploadedFrames == 3_780L)
    android.media.available = 1_280
    SystemClock.now += 10L; io.capture()
    expect("afterwards the microphone goes straight out", sent.size == 8_840)
    // Over WebRTC nothing drains faster than it is spoken: the pauses are what the model catches up in.
    val asked = RealTime { it < 60 }; asked.preroll(75); asked.run(2_800)
    expect("caught up as soon as the question has been sent: ${asked.lagMs}", asked.lagMs <= 300 && asked.voices == (0 until 60).toList())
    val talk = { number: Int -> number % 50 < 35 }
    val late = RealTime(talk); late.preroll(75)
    expect("three seconds behind at first", late.lagMs == 3_000L)
    late.run(900)
    expect("a connection gets a second to drain it by itself: ${late.lagMs}", late.lagMs > 2_800)
    late.run(11_000)
    expect("caught up: ${late.lagMs}", late.lagMs <= 300)
    late.run(5_000)
    expect("and stays so: ${late.lagMs}", late.lagMs <= 300 && late.held() == 0L)
    expect("no word lost or moved", late.voices == (0..late.voices.last()).filter(talk) && late.voices.size > 200)

    // Somebody who speaks over a constant noise never pauses for the detector.
    val noisy = RealTime { true }; noisy.preroll(75); noisy.run(14_000)
    expect("still whole", noisy.lagMs > 2_800 && noisy.voices.let { it == (0 until it.size).toList() })
    noisy.run(2_000); expect("bounded: ${noisy.lagMs}", noisy.lagMs <= 600)

    // What waits belongs to one connection and to the time before a mute.
    for(end in listOf<(RealTime) -> Unit>({ it.io.dropHeld() }, { it.io.discardBuffered() }, { it.muted = true; it.run(200); it.io.dropHeld(); it.muted = false })) {
        val old = RealTime { it < 75 }; old.preroll(75); old.run(200)
        val before = old.voices.size
        end(old); old.backlog = 0; old.run(3_000)
        expect("nothing said before is sent after: ${old.voices.size - before}", old.voices.size == before && old.held() == 0L && old.lagMs <= 200)
    }
    println("PASS LiveAudioIo: a real-time connection catches up in the pauses, no word is lost, and nothing crosses a mute or a reconnect")
    println("PASS LiveAudioIo: wake preroll goes first, paced by the upload backlog, with the microphone queued behind it")
}
