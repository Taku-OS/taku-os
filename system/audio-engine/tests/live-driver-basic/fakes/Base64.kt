// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members the Gemini and Grok Live drivers touch.
package android.util
object Base64 {
  const val DEFAULT = 0; const val NO_WRAP = 2
  fun decode(value: String, flags: Int): ByteArray = java.util.Base64.getDecoder().decode(value)
  fun encodeToString(bytes: ByteArray, flags: Int): String = java.util.Base64.getEncoder().encodeToString(bytes)
  fun encodeToString(bytes: ByteArray, offset: Int, count: Int, flags: Int): String =
    java.util.Base64.getEncoder().encodeToString(bytes.copyOfRange(offset, offset + count))
}
