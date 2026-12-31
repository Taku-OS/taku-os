// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Finds where the user starts and stops talking, for a service that is told instead of deciding itself.
 * No sound leaves the phone while nobody talks. A noise that passes for a voice is dropped later, when the
 * service hears no words in it.
 */
internal class LiveSpeechTurns(private val listener: Listener) {
    interface Listener {
        fun started()
        /** Between [started] and [ended], beginning shortly before the voice. */
        fun audio(pcm: ByteArray)
        fun ended()
    }

    private val lead = ArrayDeque<ByteArray>()
    private val block = ByteArray(BLOCK_BYTES)
    private var filled = 0
    var talking = false
        private set
    /** One bit for each of the last [WINDOW] blocks, set for a voice. */
    private var voiced = 0
    private var quiet = 0
    private var length = 0
    private var floor = FIRST_FLOOR

    /** 16 kHz PCM16 in pieces of any size. */
    fun feed(pcm: ByteArray, count: Int) {
        var at = 0
        while(at < count) {
            val taken = minOf(BLOCK_BYTES - filled, count - at)
            pcm.copyInto(block, filled, at, at + taken)
            filled += taken; at += taken
            if(filled == BLOCK_BYTES) { filled = 0; listen(block.copyOf()) }
        }
    }

    /** What follows is known to be the user, so nothing of it waits for a decision. */
    fun begin() {
        if(talking) return
        talking = true
        clear()
        listener.started()
    }

    /** Whatever was going on is over and nobody is told: the microphone closed or the connection ended. */
    fun reset() { talking = false; filled = 0; clear() }

    private fun clear() { lead.clear(); voiced = 0; quiet = 0; length = 0 }

    private fun listen(pcm: ByteArray) {
        var power = 0.0; var crossings = 0; var last = 0
        for(i in 0 until BLOCK) {
            val sample = (pcm[2 * i].toInt() and 255) or (pcm[2 * i + 1].toInt() shl 8)
            power += sample.toDouble() * sample
            if((sample < 0) != (last < 0) && abs(sample - last) > 1) crossings++
            last = sample
        }
        val rms = sqrt(power / BLOCK)
        // The quietest recent moment: a sentence with its gaps cannot raise it, but a fan can.
        floor = minOf(floor * RISE, rms.coerceAtLeast(MIN_FLOOR), MAX_FLOOR)
        if(talking) {
            listener.audio(pcm)
            length++
            // Consonants are noisy and endings are soft, so it takes less to go on than to start.
            quiet = if(rms > maxOf(GO_ON_RMS, floor * GO_ON_RATIO)) 0 else quiet + 1
            if(quiet >= SILENCE || length >= LONGEST) { talking = false; clear(); listener.ended() }
            return
        }
        lead.addLast(pcm)
        if(lead.size > LEAD) lead.removeFirst()
        val voice = rms > maxOf(START_RMS, floor * START_RATIO) && crossings.toDouble() / BLOCK in VOICED
        voiced = (voiced shl 1 or if(voice) 1 else 0) and (1 shl WINDOW) - 1
        if(Integer.bitCount(voiced) < SUSTAINED) return
        val before = lead.toList()
        begin()
        before.forEach(listener::audio)
    }

    companion object {
        /** 40 ms at 16 kHz. */
        const val BLOCK = 640
        const val BLOCK_BYTES = BLOCK * 2
        /** 160 of 240 ms: longer than a knock, shorter than "停". */
        private const val WINDOW = 6
        private const val SUSTAINED = 4
        /** 480 ms before the decision, so the first syllable is whole. */
        private const val LEAD = 12
        /** 640 ms. Shorter cuts off people who think in the middle of a sentence, longer makes every answer wait. */
        private const val SILENCE = 16
        /** One minute. Music must not hold the line forever. */
        private const val LONGEST = 60 * 25
        private const val START_RMS = 350.0
        private const val START_RATIO = 3.0
        private const val GO_ON_RMS = 200.0
        private const val GO_ON_RATIO = 2.0
        private const val FIRST_FLOOR = 100.0
        private const val MIN_FLOOR = 10.0
        private const val MAX_FLOOR = 1_500.0
        /** Per block: a quarter louder each second. */
        private const val RISE = 1.01
        private val VOICED = 0.015..0.40
    }
}
