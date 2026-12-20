// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.util.concurrent.ConcurrentLinkedQueue
import org.json.JSONObject

/** Per consented run. A lost connection neither vetoes consent nor cancels an explicit veto. */
internal class RecordingConfigGate {
    data class State(val name: String = "connecting", val blocked: Boolean = false,
                     val error: String? = null, val failures: Long = 0) {
        fun addTo(status: JSONObject): JSONObject = status.put("configState",name)
            .put("configBlocked",blocked).put("configError",error ?: JSONObject.NULL)
            .put("configFailures",failures)
    }

    @Volatile var state = State()
        private set
    private val pending = ConcurrentLinkedQueue<Pair<String,State>>()
    private val counter = ConfigDiagnostics { reason, count ->
        pending.add("configUnavailable" to State("unavailable",state.blocked,reason,count))
    }

    // Only the subscription thread changes state. The capture thread orders events with segments.
    fun unavailable(reason: String, elapsed: Long) {
        val count = counter.failure(reason,elapsed)
        state = State("unavailable",state.blocked,reason,count)
    }

    fun snapshot(enabled: Boolean, audioEnabled: Boolean) {
        val before = state
        val blocked = !enabled || !audioEnabled
        val next = State(if (blocked) "disabled" else "available",blocked,null,before.failures)
        state = next
        if (before.name == "unavailable") pending.add("configRecovered" to next)
        if (before.blocked != blocked) pending.add((if (blocked) "configDisabled" else "configEnabled") to next)
    }

    fun drain(log: RecordingEvents) {
        while (true) {
            val (type,info) = pending.poll() ?: return
            log.append(type, "reason" to (info.error ?: info.name), "count" to info.failures, "blocked" to info.blocked)
        }
    }
}
