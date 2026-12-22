// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.island

/**
 * The decisions of [LiveOpenActivity], kept free of Android so the host tests cover them. The island's
 * PendingIntent is SINGLE_TOP: a tap on a newer call's card can reach the running Activity while an
 * earlier attempt is still waiting or its Retry prompt is still visible. Every tap names its session;
 * only the latest attempt may navigate, prompt or close.
 */
internal class LiveOpenFlow {
  data class Attempt(val serial: Long, val sessionId: String)

  enum class Outcome {
    /** The conversation opened, or this call can no longer be opened: close the Activity. */
    CLOSE,
    /** Creating the conversation failed while the call goes on: offer Retry for the same session. */
    PROMPT,
    /** A newer tap replaced this attempt: do nothing. */
    STALE,
  }

  private var serial = 0L
  private var opening: Attempt? = null

  /** The session the Retry prompt or the running attempt belongs to. */
  var sessionId: String? = null
    private set

  /**
   * A tap's intent, the first one or one delivered to the running Activity. Returns the attempt to start
   * (the caller drops the previous one and its prompt), or null to keep the current state: a tap without
   * a session, or a repeated tap on the call that is already being opened.
   */
  fun tap(sessionId: String?): Attempt? {
    if (sessionId.isNullOrBlank()) return null
    if (opening?.sessionId == sessionId) return null
    return start(sessionId)
  }

  /** The Retry button: again for the prompt's own session, never another call. */
  fun retry(): Attempt? = sessionId?.takeIf { opening == null }?.let(::start)

  /** [attempt] ended; [failure] is its error code, or null when the conversation opened. */
  fun finished(attempt: Attempt, failure: String?): Outcome {
    if (opening != attempt) return Outcome.STALE
    opening = null
    return if (failure == THREAD_UNAVAILABLE) Outcome.PROMPT else Outcome.CLOSE
  }

  /** The Activity stops: no attempt may act any more. */
  fun stop() {
    serial++
    opening = null
    sessionId = null
  }

  private fun start(id: String): Attempt {
    val next = Attempt(++serial, id)
    opening = next
    sessionId = id
    return next
  }

  companion object {
    const val THREAD_UNAVAILABLE = "THREAD_UNAVAILABLE"
  }
}
