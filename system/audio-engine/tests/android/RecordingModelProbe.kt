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

/** Disposable emulator only. Seed sealed public audio without a microphone or playback. */
class CorrectionFixture : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val report=Bundle()
        try {
            require(android.os.Build.MODEL.contains("Android SDK"))
            val ctx=targetContext
            val index=org.agentos.audio.RecordingAccess.index(ctx)
            val now=System.currentTimeMillis()
            RecordingDecoder(ctx,RecordingConfig.DEFAULT_ASR).use { decoder ->
                for ((i,id) in listOf("153b","055b","032b","071b","153b","055b","032b","071b").withIndex()) {
                    val bytes=ctx.filesDir.resolve("$id.wav").readBytes()
                    val pcm=ShortArray((bytes.size-44)/2)
                    ByteBuffer.wrap(bytes,44,bytes.size-44).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
                    val at=now+i*7000
                    val pending=index.begin(at,if (i==7) "call" else "ambient",speech=true,media=i==6)
                    val duration=org.agentos.audio.RecordingCodec(pending.file).use {
                        it.append(bytes.copyOfRange(44,bytes.size))
                        it.finish()
                    }
                    index.seal(pending,at+duration,duration)
                    val text=decoder.utterance(pcm)
                    check(text.isNotBlank())
                    index.recognized(pending.id,0,duration,text,500L*1024*1024,RecordingConfig.DEFAULT_ASR)
                }
            }
            report.putLong("start",now)
            finish(-1,report)
        } catch (e: Exception) {
            report.putString("error",e.javaClass.simpleName)
            finish(0,report)
        }
    }
}
