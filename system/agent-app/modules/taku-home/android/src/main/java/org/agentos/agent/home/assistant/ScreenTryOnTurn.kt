package org.agentos.agent.home.assistant

/**
 * Ownership of one unclaimed system screenshot. A send may start before the gateway has
 * assigned a thread or published a turn. Bind those IDs once, never follow a replacement.
 * Once claimed, CharacterTryOn owns the confirmation independently of the Agent reply.
 */
internal class ScreenTryOnTurn(
  val id: String,
  val invocationId: String,
  private val unclaimedUntil: Long,
) {
  private var generation: Long? = null
  private var thread: String? = null
  private var turn: String? = null

  val submitted: Boolean get() = generation != null

  // A new invocation can open while a previous turn is still using tools.
  // Do not let that turn discover or claim the new input before the user submits it.
  fun visibleToAgent(working: Boolean) = !working || submitted

  fun submit(input: String?, invocation: String?, request: Long, threadId: String?, steerTurn: String?): Boolean {
    if (submitted || input != id || invocation != invocationId) return false
    generation = request
    thread = threadId
    turn = steerTurn
    return true
  }

  /** A null result retains the reference. Reasons are fixed codes safe to trace. */
  fun releaseReason(
    now: Long, inputOpen: Boolean, inputClosed: Boolean, request: Long, threadId: String?,
    turnId: String?, active: Boolean?, working: Boolean, task: String?,
  ): String? {
    // The timeout bounds a capture whose overlay never opened. Once the matching
    // composer or its turn owns the screen, elapsed time alone cannot detach it.
    if (!submitted) return when {
      inputClosed -> "input_closed"
      !inputOpen && now >= unclaimedUntil -> "unclaimed_timeout"
      else -> null
    }
    if (generation != request) return "request_replaced"
    if (thread != null && thread != threadId || turn != null && turn != turnId) return "turn_replaced"
    when (task) {
      "failed" -> return "turn_failed"
      "cancelled" -> return "turn_cancelled"
      "completed" -> return "turn_completed"
    }
    if (!working || active == false) return "turn_ended"
    if (thread == null) thread = threadId
    if (turn == null) turn = turnId
    return null
  }
}
