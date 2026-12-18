package org.agentos.agent.home.assistant

import org.agentos.live.handoff.HandoffPairing
import org.json.JSONObject

/** Authorize and parse on the provider path before accessing the enrollment screen.
 * Do not use a data class here: "pair" may carry an invitation. */
internal class TakuLiveHandoffRequest private constructor(
  val action: String,
  val code: String,
  val mic: Boolean,
  val targetId: String?,
) {
  companion object {
    fun parse(args: JSONObject, sessionId: String?): TakuLiveHandoffRequest {
      fun invalid(): Nothing = throw AssistantException("INVALID_ARGUMENT", "Invalid handoff action or fields")
      val action = args.opt("action") as? String ?: invalid()
      val fields = when (action) {
        "invite" -> setOf("mic")
        "pair" -> setOf("mic", "code")
        "transfer" -> setOf("targetId")
        "panel", "standby", "connect", "getInvite", "cancelInvite", "disconnect", "forget", "stop", "reclaim" -> emptySet()
        else -> invalid()
      }
      if (args.keys().asSequence().any { it != "action" && it != "sessionId" && it !in fields }) invalid()
      if (action != "panel" && (sessionId != null || args.has("sessionId")) &&
        (sessionId == null || args.opt("sessionId") != sessionId))
        throw AssistantException("SESSION_CHANGED", "Expected session does not match the active one")
      val mic = if (args.has("mic")) args.opt("mic") as? Boolean ?: invalid() else false
      val code = if (action == "pair") {
        (args.opt("code") as? String)?.trim()?.takeIf { it.length in 1..HandoffPairing.MAX_CODE } ?: invalid()
      } else ""
      val targetId = if (args.has("targetId")) {
        (args.opt("targetId") as? String)?.takeIf { it.length in 1..128 && it.none(Char::isWhitespace) } ?: invalid()
      } else null
      return TakuLiveHandoffRequest(action, code, mic, targetId)
    }
  }
}
