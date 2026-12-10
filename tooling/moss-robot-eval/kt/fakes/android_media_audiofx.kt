// SPDX-License-Identifier: Apache-2.0
package android.media.audiofx
object AudioEffect { const val SUCCESS = 0 }
class AcousticEchoCanceler {
  companion object { fun isAvailable() = true; fun create(id: Int) = AcousticEchoCanceler() }
  val enabled = true
  fun setEnabled(value: Boolean) = 0
  fun release() {}
}
