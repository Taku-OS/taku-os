// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.File
import java.util.concurrent.ArrayBlockingQueue

/** Zipformer on its own thread: loading and decoding must not hold up playback. */
internal class ZipformerEars(models: File, language: String, words: (String, Boolean) -> Unit, failed: (String) -> Unit) : LiveEars {
    private val queue = ArrayBlockingQueue<ShortArray>(MAX_BLOCKS)
    @Volatile private var closed = false
    private val worker = Thread({
        try {
            StreamingRecognizer(models, language) { text, final -> if(!closed) words(text, final) }.use { recognizer ->
                while(!closed) recognizer.accept(queue.take())
            }
        } catch(_: InterruptedException) {
        } catch(error: Exception) { if(!closed) failed((error as? AudioFailure)?.code ?: "ASR_FAILED") }
    }, "audio-live-ears").also { it.start() }

    override fun hear(pcm: ByteArray, count: Int) {
        val samples = ShortArray(count / 2) { ((pcm[it * 2].toInt() and 255) or (pcm[it * 2 + 1].toInt() shl 8)).toShort() }
        // While the model loads the first words wait here; after that a full queue means the phone cannot keep up.
        if(!queue.offer(samples)) { queue.poll(); queue.offer(samples) }
    }

    override fun close() { closed = true; worker.interrupt() }

    /** 20 s of the recorder's 40 ms blocks. */
    private companion object { const val MAX_BLOCKS = 500 }
}
