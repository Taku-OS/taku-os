// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore

/** Stands in for the native recognizer: every block is one letter, and a sentence ends with a full stop. */
internal class StreamingRecognizer(base: File, language: String, private val text: (String, Boolean) -> Unit) : AutoCloseable {
    private val words = StringBuilder()
    fun accept(samples: ShortArray) {
        taken.release(); steps.acquire()
        words.append(samples[0].toInt().toChar())
        val final = words.endsWith('.')
        text(words.toString(), final)
        if(final) words.setLength(0)
    }
    fun restart() = words.setLength(0)
    override fun close() {}
    companion object { val taken = Semaphore(0); val steps = Semaphore(0) }
}

fun main() = runTests({
    val heard = CopyOnWriteArrayList<String>()
    val ears = ZipformerEars(File("."), "en-US", { recording, text, final -> heard += "$recording:$text${if(final) "!" else ""}" }, { error("failed: $it") })
    fun say(recording: Long, words: String) = words.forEach { ears.hear(recording, byteArrayOf(it.code.toByte(), 0), 2) }
    say(1, "abc")
    StreamingRecognizer.taken.acquire()
    // Muted while the first block is being decoded: the other two are never listened to.
    ears.forget()
    say(2, "de.f")
    StreamingRecognizer.steps.release(5)
    repeat(500) { if(heard.size < 5) Thread.sleep(10) }
    check(heard == listOf("1:a", "2:d", "2:de", "2:de.!", "2:f")) { "words are made of one recording and carry its number: $heard" }
    ears.close()
    println("PASS ZipformerEarsTest: sound dropped on a mute, no word across two recordings, late words carry their recording")
})
