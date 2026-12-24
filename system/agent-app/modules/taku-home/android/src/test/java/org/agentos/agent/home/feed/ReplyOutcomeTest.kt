package org.agentos.agent.home.feed

import java.io.File
import java.util.UUID
import org.agentos.agent.home.feed.ReplyOutcome.Next
import org.json.JSONArray
import org.json.JSONObject

/**
 * The reply sheet's decisions ([ReplyOutcome]) on the host: Send is never offered again while a
 * send may have gone through, and the Home's action frames name the card publication they were
 * for ([FeedEvent.revisionOf]). Run by scripts/test-feed-reply.sh.
 */
object ReplyOutcomeTest {
  private var passed = 0

  private fun check(condition: Boolean, message: String) {
    if (!condition) throw AssertionError("FAIL: $message")
    passed++
  }

  private fun target(revision: Long, available: Boolean = true, attempt: String? = null, attemptRevision: Long = revision) = JSONObject()
    .put("available", available).put("revision", revision).also { if (attempt != null) it.put("attempt", JSONObject().put("state", attempt).put("revision", attemptRevision)) }

  @JvmStatic
  fun main(args: Array<String>) {
    // Opening the sheet.
    check(ReplyOutcome.opened(target(3)) == Next.READY, "a card that offers the reply: Send")
    check(ReplyOutcome.opened(target(3, attempt = "unknown")) == Next.UNCERTAIN && ReplyOutcome.opened(target(3, attempt = "sending")) == Next.UNCERTAIN,
      "a send in doubt: no Send on opening")
    check(ReplyOutcome.opened(target(3, available = false, attempt = "sent")) == Next.SENT, "a card that went after its reply was sent says so")
    check(ReplyOutcome.opened(target(3, available = false)) == Next.GONE, "a card that offers no reply closes")

    // The provider accepted the mail, then the answer timed out: the broker says so, and Send is not offered.
    check(ReplyOutcome.afterSend("REPLY_OUTCOME_UNKNOWN") == Next.UNCERTAIN, "an uncertain send: no second Send")
    // The answer never reached the sheet (the system assistant timed out): reconcile before anything else.
    check(ReplyOutcome.afterSend("TIMEOUT") == Next.RECONCILE && ReplyOutcome.afterSend("NATIVE_UNAVAILABLE") == Next.RECONCILE
      && ReplyOutcome.afterSend("SOMETHING_NEW") == Next.RECONCILE, "an answer that does not say nothing was sent is reconciled")
    check(ReplyOutcome.reconciled(target(3, attempt = "unknown"), 3) == Next.UNCERTAIN, "the broker recorded the send without an outcome: still no Send")
    check(ReplyOutcome.reconciled(target(3, available = false, attempt = "sent"), 3) == Next.SENT, "the broker recorded it sent: done")
    check(ReplyOutcome.reconciled(null, 3) == Next.UNCERTAIN, "the reconcile read failed as well: no Send")
    check(ReplyOutcome.reconciled(target(3), 3) == Next.RETRY, "no record of the send: the broker never got it, so Send again is safe")
    check(ReplyOutcome.reconciled(target(4), 3) == Next.REVIEW_AGAIN && ReplyOutcome.reconciled(target(4, attempt = "unknown", attemptRevision = 3), 3) == Next.UNCERTAIN,
      "a replaced card is shown again, unless the earlier revision's send is in doubt")
    // Sent, but the card could not be taken down: the reply is sent, not failed.
    check(ReplyOutcome.afterSend(null) == Next.SENT && ReplyOutcome.afterSend("REPLY_ALREADY_SENT") == Next.SENT, "a sent reply closes the sheet, card or no card")
    // Answers after which nothing was sent.
    check(ReplyOutcome.afterSend("REPLY_FAILED") == Next.RETRY && ReplyOutcome.afterSend("OFFLINE") == Next.RETRY, "nothing sent: Send again")
    check(ReplyOutcome.afterSend("CONFIRMATION_STALE") == Next.REVIEW_AGAIN && ReplyOutcome.afterSend("CONNECTION_CHANGED") == Next.REVIEW_AGAIN,
      "a changed card or connection is shown again before Send")
    check(ReplyOutcome.afterSend("NO_REPLY") == Next.GONE && ReplyOutcome.afterSend("SIGN_IN_REQUIRED") == Next.NOT_CONNECTED, "gone and signed out close")

    // The Home's frames carry the card's publication revision; cards without one add nothing.
    val cursor = FeedCursor(UUID.fromString("7ce87ec1-59d8-4fe8-906b-8ff6ad2d12a6"), 9)
    val published = JSONArray(File(args[0]).readText()).getJSONObject(1)
    val card = FeedCard.parse(JSONObject(published.toString()).put("revision", 12))
    val frame = JSONObject(String(FeedEvent.mutation(FeedOrigin.GUI, FeedOperation.REMOVE, card.id).revisionOf(card).encode(cursor), Charsets.UTF_8))
    check(frame.getLong("revision") == 12L && frame.getString("cardId") == card.id, "a removal names the revision shown: $frame")
    val action = card.actions.values.first()
    val accepted = JSONObject(String(FeedEvent.accepted(FeedOrigin.GUI, card.id, action, FeedSelectionValues.EMPTY, false).revisionOf(card).encode(cursor), Charsets.UTF_8))
    check(accepted.getLong("revision") == 12L, "an action names the revision shown")
    val plain = FeedCard.parse(JSONObject(published.toString()).apply { remove("revision") })
    check(!JSONObject(String(FeedEvent.mutation(FeedOrigin.GUI, FeedOperation.REMOVE, plain.id).revisionOf(plain).encode(cursor), Charsets.UTF_8)).has("revision"),
      "a card without a revision adds none")
    println("ReplyOutcomeTest: $passed checks passed")
  }
}
