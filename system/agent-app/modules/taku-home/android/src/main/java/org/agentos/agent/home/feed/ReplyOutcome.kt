package org.agentos.agent.home.feed

import org.json.JSONObject

/**
 * What the reply sheet ([EmailReplyActivity]) does next, from what the system assistant answered.
 * Android-free, so scripts/test-feed-reply.sh checks it on the host.
 *
 * The broker records every send before it goes, and keeps the record when the outcome is unknown
 * (`connectors` `reply-target` returns it as `attempt`). The sheet never offers Send again while a
 * send may have gone through: an answer that does not say "nothing was sent" is reconciled with
 * `reply-target` first, and a send still in doubt waits for the user to say whether it is in their
 * sent mail (`reply-resolve`).
 */
internal object ReplyOutcome {
  enum class Next {
    /** Show the reply; Send is offered. */
    READY,
    /** It was sent: say so and close. */
    SENT,
    /** Nothing was sent: show why and offer Send again. */
    RETRY,
    /** The card, its reply, the account or the connection changed: show the reply as it is now, then offer Send. */
    REVIEW_AGAIN,
    /** The card no longer offers a reply: say so and close. */
    GONE,
    /** Gmail or the Taku account is not connected: say so and close. */
    NOT_CONNECTED,
    /** It may have been sent: no Send; ask the user whether it is in their sent mail. */
    UNCERTAIN,
    /** Unclear whether the broker even got the Send: read `reply-target` again before anything else. */
    RECONCILE,
  }

  /** Answers of `reply` after which nothing was sent, by what the sheet does. */
  private val NOT_SENT = mapOf(
    "REPLY_FAILED" to Next.RETRY, "INVALID_ARGUMENT" to Next.RETRY, "OFFLINE" to Next.RETRY, "ACTION_BLOCKED" to Next.RETRY,
    "CONFIRMATION_STALE" to Next.REVIEW_AGAIN, "CONNECTION_CHANGED" to Next.REVIEW_AGAIN,
    "NO_REPLY" to Next.GONE, "UNKNOWN_CONNECTOR" to Next.GONE,
    "NOT_CONNECTED" to Next.NOT_CONNECTED, "SIGN_IN_REQUIRED" to Next.NOT_CONNECTED,
  )

  /** After the sheet opened and read `reply-target` ([target]). */
  fun opened(target: JSONObject): Next = when (attempt(target)) {
    "sent" -> Next.SENT
    "sending", "unknown" -> Next.UNCERTAIN
    else -> if (target.optBoolean("available")) Next.READY else Next.GONE
  }

  /** After Send: [code] is null when the reply was sent, else the failure's code. */
  fun afterSend(code: String?): Next = when (code) {
    null, "REPLY_ALREADY_SENT" -> Next.SENT
    "REPLY_OUTCOME_UNKNOWN", "OUTCOME_UNKNOWN" -> Next.UNCERTAIN
    else -> NOT_SENT[code] ?: Next.RECONCILE
  }

  /**
   * After a Send with an unclear answer, from `reply-target` read again ([target], null when that
   * read failed too) and the publication [revision] the Send was for.
   */
  fun reconciled(target: JSONObject?, revision: Long): Next {
    if (target == null) return Next.UNCERTAIN
    val attempt = target.optJSONObject("attempt")
    if (attempt != null && attempt.optLong("revision") == revision) {
      return if (attempt.optString("state") == "sent") Next.SENT else Next.UNCERTAIN
    }
    // No record of this Send: the broker never got it, so nothing was sent.
    return when {
      !target.optBoolean("available") -> Next.GONE
      target.optLong("revision") != revision -> Next.REVIEW_AGAIN
      else -> Next.RETRY
    }
  }

  private fun attempt(target: JSONObject): String = target.optJSONObject("attempt")?.optString("state").orEmpty()
}
