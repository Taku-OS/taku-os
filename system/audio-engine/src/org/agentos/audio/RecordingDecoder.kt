// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig

/** One model per recording worker. Each VAD slice gets an independent stream. */
internal class RecordingDecoder(context: android.content.Context, model: String) : AutoCloseable {
    private val legacy = if (model == RecordingConfig.LEGACY_ASR)
        StreamingRecognizer(ModelResources.root(context), "zh-CN", 1) { _, _ -> } else null
    private val offline = if (legacy != null) null else OfflineRecognizer(context.assets,
        OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = "recording/encoder.onnx",
                    decoder = "recording/decoder.onnx",
                    joiner = "recording/joiner.onnx"),
                tokens = "recording/tokens.txt",
                numThreads = 1),
            decodingMethod = "modified_beam_search"))

    fun utterance(pcm: ShortArray): String {
        legacy?.let { return it.utterance(pcm) }
        val recognizer = checkNotNull(offline)
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(FloatArray(pcm.size) { pcm[it]/32768f }, 16000)
            recognizer.decode(stream)
            return recognizer.getResult(stream).text.trim()
        } finally { stream.release() }
    }

    override fun close() {
        offline?.release()
        legacy?.close()
    }
}
