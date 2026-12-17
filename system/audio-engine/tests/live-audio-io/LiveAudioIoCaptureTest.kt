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
}
