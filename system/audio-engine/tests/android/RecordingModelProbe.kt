// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.tests

import android.app.Instrumentation
import android.os.Bundle
import org.agentos.audio.RecordingConfig
import org.agentos.audio.RecordingDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Emulator only. Exercise the APK assets and rollback pack with public 001a0.wav. */
class RecordingModelProbe : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val report = Bundle()
        try {
            val bytes = targetContext.filesDir.resolve("001a0.wav").readBytes()
            require(bytes.size == 44 + 82880 * 2)
            val buffer = ByteBuffer.wrap(bytes,44,bytes.size-44).order(ByteOrder.LITTLE_ENDIAN)
            val pcm = ShortArray(82880).also { buffer.asShortBuffer().get(it) }
            for (id in listOf(RecordingConfig.DEFAULT_ASR, RecordingConfig.LEGACY_ASR)) {
                RecordingDecoder(targetContext, id).use { decoder ->
                    val text = decoder.utterance(pcm)
                    check(text.isNotBlank() && text == decoder.utterance(pcm))
                    if (id == RecordingConfig.DEFAULT_ASR) check(text.any { it in "，。！？" })
                    report.putInt(id, text.length)
                }
            }
            finish(-1, report)
        } catch (e: Exception) {
            report.putString("error", e.javaClass.simpleName)
            finish(0, report)
        }
    }
}
