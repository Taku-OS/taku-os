package org.agentos.agent.home.assistant

import org.agentos.live.handoff.HandoffPairing
import org.json.JSONObject

/** Authorize and parse on the provider path before accessing the enrollment screen.
 * Do not use a data class here: "pair" may carry an invitation. */
internal class TakuLiveHandoffRequest private constructor(
  val action: String,
  val code: String,
  val targetId: String?,
  val confirmationId: String?,
  val muted: Boolean?,
) {
  companion object {
    fun parse(args: JSONObject, sessionId: String?): TakuLiveHandoffRequest {
      fun invalid(): Nothing = throw AssistantException("INVALID_ARGUMENT", "Invalid handoff action or fields")
      val action = args.opt("action") as? String ?: invalid()
      val fields = when (action) {
        "pair" -> setOf("code")
        "transfer" -> setOf("targetId")
        "confirm" -> setOf("targetId", "confirmationId", "muted")
        "cancel" -> setOf("confirmationId")
        "mutePreference" -> setOf("muted")
        "panel", "invite", "connect", "getInvite", "cancelInvite", "disconnect", "forget", "stop", "reclaim" -> emptySet()
        else -> invalid()
      }
      if (args.keys().asSequence().any { it != "action" && it != "sessionId" && it !in fields }) invalid()
      if (action != "panel" && (sessionId != null || args.has("sessionId")) &&
        (sessionId == null || args.opt("sessionId") != sessionId))
        throw AssistantException("SESSION_CHANGED", "Expected session does not match the active one")
      val code = if (action == "pair") {
        (args.opt("code") as? String)?.trim()?.takeIf { it.length in 1..HandoffPairing.MAX_CODE } ?: invalid()
      } else ""
      fun id(key: String): String? = if (args.has(key)) {
        (args.opt(key) as? String)?.takeIf { it.length in 1..128 && it.none(Char::isWhitespace) } ?: invalid()
      } else null
      val target = id("targetId")
      val confirmation = id("confirmationId")
      if (action == "confirm" && (target == null || confirmation == null)) invalid()
      val muted = if ("muted" in fields) args.opt("muted") as? Boolean ?: invalid() else null
      return TakuLiveHandoffRequest(action, code, target, confirmation, muted)
    }
  }
}

/** A delayed stop or microphone command may only affect the session its caller observed. */
internal fun requireLiveSession(args: JSONObject, current: String?, active: Boolean) {
  val expected = args.opt("sessionId") as? String
  if (expected.isNullOrBlank()) throw AssistantException("INVALID_ARGUMENT", "sessionId required")
  if (expected != current || !active) throw AssistantException("SESSION_CHANGED", "Realtime operation no longer current")
}
