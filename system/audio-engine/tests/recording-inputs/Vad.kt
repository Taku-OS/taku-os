// SPDX-License-Identifier: Apache-2.0
package com.k2fsa.sherpa.onnx
class SileroVadModelConfig(vararg args:Any)
class TenVadModelConfig
class VadModelConfig(vararg args:Any)
class Vad(handle: Any?, config:VadModelConfig) {
    fun reset() {}
    fun release() {}
    fun compute(pcm:FloatArray)=if (pcm.first()>0.1f) 0.3f else 0f
}
