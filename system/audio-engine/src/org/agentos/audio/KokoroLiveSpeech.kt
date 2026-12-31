// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Kokoro on its own thread, with the user's reading voice for each language. */
internal class KokoroLiveSpeech(private val models: File, private val voice: (String) -> Pair<LocalVoice, Float>) : LiveSpeech {
    private class Line(val epoch: Long, val id: String, val text: String, val last: Boolean)
    private val lines = LinkedBlockingQueue<Line>(MAX_LINES)
    private val blocks = ArrayBlockingQueue<Pair<Long, LiveSpeech.Block>>(MAX_BLOCKS)
    private val epoch = AtomicLong()
    @Volatile private var closed = false
    private val worker = Thread({ run() }, "audio-live-speech").also { it.start() }

    override fun say(id: String, text: String, last: Boolean) {
        if(!lines.offer(Line(epoch.get(), id, text, last))) throw AudioFailure("QUEUE_BACKLOG", "Too many replies are waiting to be spoken")
    }

    override fun poll(): LiveSpeech.Block? {
        while(true) {
            val (spoken, block) = blocks.poll() ?: return null
            if(spoken == epoch.get()) return block
        }
    }

    override fun cancel() { epoch.incrementAndGet(); lines.clear(); blocks.clear() }
    override fun close() { closed = true; cancel(); worker.interrupt() }

    private fun run() {
        var synthesizer: LocalSynthesizer? = null
        var line: Line? = null
        try {
            synthesizer = LocalSynthesizer(models)
            if(synthesizer.sampleRate != RATE) throw AudioFailure("PLAYBACK_FAILED", "The reading voice has an unexpected sample rate")
            while(!closed) {
                val next = lines.take()
                line = next
                if(next.text.isNotBlank()) {
                    val (speaker, speed) = voice(language(next.text))
                    synthesizer.generate(next.text, speaker, speed) { samples -> if(emit(next, samples)) 1 else 0 }
                }
                offer(next, LiveSpeech.Block(next.id, ByteArray(0), next.last))
            }
        } catch(_: InterruptedException) {
        } catch(error: Exception) {
            val code = (error as? AudioFailure)?.code ?: "PLAYBACK_FAILED"
            runCatching { blocks.put(epoch.get() to LiveSpeech.Block(line?.id.orEmpty(), ByteArray(0), true, code)) }
        } finally { synthesizer?.close() }
    }

    private fun emit(line: Line, samples: FloatArray): Boolean {
        for(start in samples.indices step BLOCK_SAMPLES) {
            val count = minOf(BLOCK_SAMPLES, samples.size - start)
            val pcm = ByteArray(count * 2)
            for(i in 0 until count) {
                val value = (samples[start + i].coerceIn(-1f, 1f) * 32767).toInt()
                pcm[i * 2] = value.toByte(); pcm[i * 2 + 1] = (value shr 8).toByte()
            }
            if(!offer(line, LiveSpeech.Block(line.id, pcm, false))) return false
        }
        return true
    }

    /** Waits while playback is behind; false once the reply is no longer wanted. */
    private fun offer(line: Line, block: LiveSpeech.Block): Boolean {
        while(!closed && line.epoch == epoch.get()) if(blocks.offer(line.epoch to block, 100, TimeUnit.MILLISECONDS)) return true
        return false
    }

    companion object {
        const val RATE = 24_000
        /** 200 ms. */
        private const val BLOCK_SAMPLES = RATE / 5
        private const val MAX_BLOCKS = 16
        private const val MAX_LINES = 64

        /** The reading voices speak Chinese or English; a sentence with any Chinese goes to the first. */
        fun language(text: String): String = if(text.any { it in '\u3400'..'\u9fff' }) "zh-CN" else "en-US"
    }
}
