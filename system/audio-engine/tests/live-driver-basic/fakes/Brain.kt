// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import okhttp3.OkHttpClient
import org.json.JSONObject

internal class SharedRobotBrain(client: OkHttpClient, credential: () -> String, val post: (Proposal) -> Unit) {
    data class Proposal(val revision: Long, val callId: String, val name: String, val arguments: String, val note: String)
    companion object { lateinit var current: SharedRobotBrain }
    init { current = this }
    var revision = 0L
    var config = ""
    val events = mutableListOf<Pair<String,String>>()
    val frames = mutableListOf<ByteArray>()
    fun setup(setup: JSONObject) { config = setup.toString() }
    fun event(kind: String, text: String) {
        if(kind in setOf("user", "call", "result")) interrupt()
        events.add(kind to text)
    }
    fun frame(jpeg: ByteArray) { frames.add(jpeg) }
    fun interrupt() { revision++ }
    fun plan(deferUntilFrame: Boolean = false) { interrupt() }
    fun accept(p: Proposal) = p.revision == revision
    fun close() { interrupt() }
}
