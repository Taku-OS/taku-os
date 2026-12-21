// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.TenVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

/** The recorder and file benchmark use identical Silero scores and frame boundaries. */
internal class RecordingVad(base: File) {
    private val detector = Vad(null, VadModelConfig(
        SileroVadModelConfig(ModelResources.vadModel(base).path, 0.5f, 0.25f, 0.25f, 512, 10f),
        TenVadModelConfig(), 16000, 1, "cpu", false))

    fun score(frame: ShortArray) = detector.compute(FloatArray(512) { frame[it]/32768f })
    fun active(frame: ShortArray) = score(frame) >= 0.2f
    fun reset() = detector.reset()
    fun release() = detector.release()
}
