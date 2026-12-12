// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import okhttp3.OkHttpClient
import org.json.JSONObject

/** Script a planner completion or a delayed response without opening a network connection. */
internal class SharedRobotBrain(client: OkHttpClient, credential: () -> String, val post: (Proposal) -> Unit) {
    data class Proposal(val revision: Long, val callId: String, val name: String, val arguments: String, val note: String)
    companion object { lateinit var current: SharedRobotBrain }
    init { current = this }
    var revision = 0L
    var cancellations = 0
    var waitingForFrame = false
    var config = ""
    val events = mutableListOf<Pair<String,String>>()
    val frames = mutableListOf<ByteArray>()
    fun setup(setup: JSONObject) { config = setup.toString() }
    fun event(kind: String, text: String) { events.add(kind to text) }
    fun frame(jpeg: ByteArray, watch: Boolean = false) {
        frames.add(jpeg)
        if(waitingForFrame || watch) { revision++; waitingForFrame = false }
    }
    fun interrupt() { revision++; cancellations++; waitingForFrame = false }
    fun plan(deferUntilFrame: Boolean = false) {
        if(deferUntilFrame) waitingForFrame = true else revision++
    }
    fun accept(p: Proposal, share: (String) -> Unit = {}) = p.revision == revision && !waitingForFrame
    fun close() { interrupt() }
}
