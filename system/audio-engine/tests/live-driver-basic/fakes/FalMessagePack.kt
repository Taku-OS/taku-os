// SPDX-License-Identifier: Apache-2.0
// Host-test fake: fal's MessagePack framing as plain JSON bytes, so tests read what Grok was sent.
package org.agentos.audio
object FalMessagePack {
  fun encode(value: org.json.JSONObject): ByteArray = value.toString().toByteArray()
  fun decode(bytes: ByteArray): org.json.JSONObject = org.json.JSONObject(String(bytes))
}
