// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

private const val RATE = 16_000
private const val FRAME_BYTES = RATE / 100 * 2

private fun pcm(first: Int, samples: Int) = ByteArray(samples * 2).also { bytes ->
    val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    for(i in 0 until samples) view.put((first + i).toShort())
}
private fun ByteBuffer.samples(): List<Int> = duplicate().order(ByteOrder.LITTLE_ENDIAN).apply { flip() }.asShortBuffer().let { view -> List(view.remaining()) { view.get().toInt() } }
private fun memory() = ByteBuffer.allocateDirect(SharedMedia.bytes(RATE))
private fun frame() = ByteBuffer.allocateDirect(FRAME_BYTES)

private fun pcmArrivesInOrderAcrossTheWrap() {
    val shared = memory()
    val engine = SharedMedia(shared, RATE)
    val peer = SharedMedia(shared.duplicate(), RATE)
    engine.setActive(true)
    var written = 1; var heard = 1
    val target = frame()
    repeat(200) {
        check(engine.write(pcm(written, 640), 1280)); written += 640
        while(engine.backlogBytes() > 1920) {
            check(peer.fill(target) == ExternalAudioFeed.Fill.PCM)
            for(sample in target.samples()) { check(sample == heard.toShort().toInt()) { "expected $heard, heard $sample" }; heard++ }
        }
    }
    check(heard > RATE * 3) { "the ring never wrapped" }
}

private fun aFullRingRefusesTheWholeBlock() {
    val media = SharedMedia(memory(), RATE)
    repeat(25) { check(media.write(ByteArray(1280), 1280)) }
    check(!media.write(ByteArray(1280), 1280))
    check(media.backlogBytes() == 32_000L)
}

private fun missingPcmIsReportedAndNeverPassedOffAsAudio() {
    val media = SharedMedia(memory(), RATE)
    val reports = mutableListOf<Long>()
    val meter = AudioFeedMeter(reports::add)
    val target = frame()
    repeat(80) { meter.count(media.fill(target)) }
    check(meter.starved == 0L && reports.isEmpty()) { "inactive capture is not a fault" }
    media.setActive(true)
    repeat(120) { target.put(0, 7); check(media.fill(target).also(meter::count) == ExternalAudioFeed.Fill.STARVED); check(target.samples().all { it == 0 }) }
    check(meter.injected == 0L && meter.starved == 120L && reports == listOf(500L)) { "one report per gap: $reports" }
}

private fun playoutWaitsForACushion() {
    val media = SharedMedia(memory(), RATE).apply { setActive(true) }
    media.write(pcm(1, 640), 1280)
    check(media.fill(frame()) == ExternalAudioFeed.Fill.STARVED) { "40 ms would run dry before the next block" }
    media.write(pcm(641, 640), 1280)
    val target = frame()
    repeat(8) { check(media.fill(target) == ExternalAudioFeed.Fill.PCM) }
    check(target.samples().last() == 1280) { "the cushion holds audio back only at the start" }
}

private fun mutingDropsWhatWasQueued() {
    val media = SharedMedia(memory(), RATE).apply { setActive(true) }
    media.write(pcm(1, 3200), 6400)
    media.setActive(false)
    val target = frame()
    check(media.fill(target) == ExternalAudioFeed.Fill.INACTIVE && target.samples().all { it == 0 })
    media.setActive(true)
    check(media.backlogBytes() == 0L)
}

private fun aMuteTheReaderNeverSawStillDrops() {
    val shared = memory()
    val media = SharedMedia(shared, RATE).apply { setActive(true) }
    val peer = SharedMedia(shared.duplicate(), RATE)
    media.write(pcm(1, 3200), 6400)
    // Muted and unmuted between two frames of the reader.
    media.setActive(false); media.write(pcm(5001, 640), 1280); media.setActive(true)
    check(media.backlogBytes() == 0L) { "what is dropped is not waited for" }
    media.write(pcm(9001, 960), 1920); media.setActive(true)
    val target = frame()
    check(peer.fill(target) == ExternalAudioFeed.Fill.PCM && target.samples().first() == 9001) { "${target.samples().first()}" }
    // Nothing is replayed when it is only muted for a while without any new sound.
    repeat(5) { peer.fill(target) }
    media.setActive(false); peer.fill(target); media.setActive(true)
    check(peer.fill(target) == ExternalAudioFeed.Fill.STARVED)
}

private fun writerAndReaderShareTheRingWithoutLocks() {
    val media = SharedMedia(memory(), RATE).apply { setActive(true) }
    val total = 400_000
    val writer = thread { var next = 0; while(next < total) if(media.write(pcm(next, 160), 320)) next += 160 else Thread.onSpinWait() }
    var heard = 0
    val target = frame()
    while(heard < total - 960) {
        if(media.fill(target) != ExternalAudioFeed.Fill.PCM) continue
        for(sample in target.samples()) { check(sample == heard.toShort().toInt()) { "torn at $heard" }; heard++ }
    }
    writer.join()
}

private fun captureIsPacedAndDoesNotBurstAfterAStall() {
    var now = 0L
    val slept = mutableListOf<Long>()
    val pacer = CapturePacer({ now }) { until -> slept += until - now; now = until }
    pacer.await()
    repeat(10) { now += 2_000_000; pacer.await() }
    check(now == 100_000_000L && slept.all { it == 8_000_000L }) { "$now $slept" }
    now += 5_000_000_000L; slept.clear()
    check(pacer.await() == now); pacer.await()
    check(slept == listOf(10_000_000L)) { "$slept" }
}

fun main() {
    pcmArrivesInOrderAcrossTheWrap()
    aFullRingRefusesTheWholeBlock()
    missingPcmIsReportedAndNeverPassedOffAsAudio()
    playoutWaitsForACushion()
    mutingDropsWhatWasQueued()
    aMuteTheReaderNeverSawStillDrops()
    writerAndReaderShareTheRingWithoutLocks()
    captureIsPacedAndDoesNotBurstAfterAStall()
    println("ExternalAudioTest: 8 passed")
}
