// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/** One segment, 512-sample frames at 16 kHz. Bound pre-roll and maximum latency independently. */
internal class SpeechSlices(private val silence: (Long,Long)->Unit,
                            private val speech: (Long,Long,ShortArray)->Unit) {
    private val data = ShortArray(250*512)
    private var size = 0
    private var start = 0L
    private var hits = 0
    private var quiet = 0
    private var silentStart = 0L

    fun accept(frame: ShortArray, active: Boolean) {
        require(frame.size == 512)
        if (active) {
            hits++
            quiet=0
        } else quiet++
        if (hits == 0 && size == 8) {
            // Keep the preceding 256 ms. Publish older silence in roughly one-second batches.
            data.copyInto(data,0,512,size*512)
            size--
            start+=32
            if (start-silentStart >= 1024) flushSilence()
        }
        frame.copyInto(data,size*512)
        size++
        if (size == 250 || (hits>0 && quiet>=15)) flush()
    }

    private fun flushSilence() {
        if (start > silentStart) silence(silentStart,start)
        silentStart=start
    }

    fun flush() {
        val end=start+size*32L
        if (hits >= 3) {
            flushSilence()
            speech(start,end,data.copyOf(size*512))
            silentStart=end
        }
        start=end
        size=0
        hits=0
        quiet=0
        flushSilence()
    }
}
