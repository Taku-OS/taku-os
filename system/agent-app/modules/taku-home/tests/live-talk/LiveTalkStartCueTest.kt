// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.assistant
import android.content.Context
import kotlinx.coroutines.*
import org.agentos.audio.AudioClient
import org.agentos.audio.AudioParameters
import org.json.JSONObject

/**
 * The start cue belongs to the entry the user pressed: it plays when the entry is accepted, before
 * any settings read or engine IPC, once per start; the engine is told not to repeat it.
 */
fun main() {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
  val cues = mutableListOf<String>()
  val talk = LiveTalk(Context(), scope, LiveTalkDelivery(), {}, {}, { cues += it })
  try {
    val created = AudioClient.created
    talk.begin(null, entry = "power_key")
    check(cues == listOf("power_key") && AudioClient.created == created) { "cued before any engine binding: $cues" }
    // A second press while the first start is still connecting is no new start (power-key toggling ends it instead).
    talk.begin(null, entry = "power_key")
    check(cues.size == 1) { "pending start cued once: $cues" }
    talk.connect(talk.snapshot!!.sessionId)
    val client = AudioClient.latest
    client.listener.connected()
    val open = client.calls.single { it.method == "audio.session.open" }
    check(!open.params.getBoolean("startCue")) { "the engine does not cue an entry the app already cued" }
    // CON-502: the engine's field check accepts the whole open LiveTalk sends, startCue included.
    check(open.params.keys().asSequence().toSet() == setOf("purpose", "requestKey", "muted", "history", "startCue")) { open.params.toString() }
    AudioParameters.validate("audio.session.open", open.params)
    AudioParameters.validate("audio.session.open", JSONObject(open.params.toString()).put("video", "camera"))
    check(cues.size == 1)
    talk.close()
    println("PASS start cue: power-key start cued at once, before settings or engine IPC; open says startCue=false and passes the engine field check")

    // A wake-word session was cued by the engine when the word was heard.
    talk.begin(null, entry = "always_on_wake")
    check(cues.size == 1) { "wake entry not cued twice: $cues" }
    talk.close()
    // In-app entries are cued as well.
    talk.begin("thread-1")
    talk.close()
    talk.begin("thread-2", handoff = true, entry = "keep_talking")
    check(cues == listOf("power_key", "chat", "keep_talking")) { "$cues" }
    talk.close()
    println("PASS start cue: chat and keep-talking entries cued; a wake-word attach is not cued again")
  } finally { scope.cancel() }
}
