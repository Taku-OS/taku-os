package org.agentos.agent.home.assistant

import android.content.ContentResolver
import android.content.SharedPreferences
import android.os.Bundle
import org.agentos.assistant.AgentGatewayProtocol
import org.agentos.assistant.ComposerState
import org.json.JSONObject
import java.util.UUID

/** Only the transport and thread creation are simulated. Drafts use Assistant's
 * production contract and storage in the test application's private directory. */
object AssistantSession { const val MAX_TEXT = 16_000 }
class GatewayException(val code: String, message: String) : Exception(message)
class AgentGateway(@Suppress("UNUSED_PARAMETER") resolver: ContentResolver) {
  companion object {
    lateinit var preferences: SharedPreferences
    var creates = 0
    var writes = 0
    var onCall: (String) -> Unit = {}
  }

  fun call(method: String, params: JSONObject = JSONObject(), extras: Bundle? = null): JSONObject {
    check(extras == null)
    val input = AgentGatewayProtocol.request(method, params.toString())
    val result = when (method) {
      "createThread" -> {
        creates++
        JSONObject().put("thread", JSONObject().put("id", UUID.randomUUID().toString()))
      }
      "composer/handoff" -> {
        writes++
        ComposerState.handoff(preferences, input.getString("threadId"), input.getString("handoffId"), input.getString("text"))
      }
      "composer/read" -> ComposerState.read(preferences, input.getString("threadId"))
      else -> error("Unexpected gateway command $method")
    }
    // A dropped acknowledgement can occur after the writer committed.
    onCall(method)
    return result
  }
}
