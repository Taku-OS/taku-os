// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.File
import java.util.concurrent.ArrayBlockingQueue

/** Zipformer on its own thread: loading and decoding must not hold up playback. */
internal class ZipformerEars(models: File, language: String, words: (Long, String, Boolean) -> Unit, failed: (String) -> Unit) : LiveEars {
    private class Block(val recording: Long, val samples: ShortArray)
    private val queue = ArrayBlockingQueue<Block>(MAX_BLOCKS)
    @Volatile private var closed = false
    private val worker = Thread({
        var recording = 0L
        try {
            StreamingRecognizer(models, language) { text, final -> if(!closed) words(recording, text, final) }.use { recognizer ->
                while(!closed) {
                    val block = queue.take()
                    if(block.recording != recording) { recognizer.restart(); recording = block.recording }
                    recognizer.accept(block.samples)
                }
            }
        } catch(_: InterruptedException) {
        } catch(error: Exception) { if(!closed) failed((error as? AudioFailure)?.code ?: "ASR_FAILED") }
    }, "audio-live-ears").also { it.start() }

    override fun hear(recording: Long, pcm: ByteArray, count: Int) {
        val block = Block(recording, ShortArray(count / 2) { ((pcm[it * 2].toInt() and 255) or (pcm[it * 2 + 1].toInt() shl 8)).toShort() })
        // While the model loads the first words wait here; after that a full queue means the phone cannot keep up.
        if(!queue.offer(block)) { queue.poll(); queue.offer(block) }
    }

    override fun forget() = queue.clear()

    override fun close() { closed = true; worker.interrupt() }

    /** 20 s of the recorder's 40 ms blocks. */
    private companion object { const val MAX_BLOCKS = 500 }
}
