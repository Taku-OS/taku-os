package org.agentos.agent.home.feed

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * The Home's side of a suggested email reply (`reply-email`): the automatic reminders cards in
 * src/feed/fixtures/connectorFeedCards.json, as the task service publishes them, parse with it,
 * and the intent is refused anywhere else or in any other shape. Run by scripts/test-feed-reply.sh.
 */
object FeedReplyIntentTest {
  private var passed = 0

  private fun check(condition: Boolean, message: String) {
    if (!condition) throw AssertionError("FAIL: $message")
    passed++
  }

  private fun refused(card: JSONObject, message: String) {
    val code = try { FeedCard.parse(card); "parsed" } catch (failure: FeedException) { failure.code }
    check(code == "INVALID_CARD", "$message ($code)")
  }

  @JvmStatic
  fun main(args: Array<String>) {
    val cards = JSONArray(File(args[0]).readText())
    val example = (0 until cards.length()).map { cards.getJSONObject(it) }
      .first { card -> card.getJSONObject("actions").toString().contains("\"reply-email\"") }
    val parsed = FeedCard.parse(JSONObject(example.toString()))
    val reply = parsed.actions.values.map { it.intent }.filterIsInstance<Intent.ReplyEmail>().single()
    check(reply.app == "gmail" && reply.to == "ada@example.com" && reply.threadId.isNotEmpty() && reply.text.isNotBlank(), "the card's suggested reply parses: $reply")

    fun mutated(change: (JSONObject) -> Unit): JSONObject {
      val card = JSONObject(example.toString())
      val intent = card.getJSONObject("actions").keys().asSequence().map { card.getJSONObject("actions").getJSONObject(it).getJSONObject("intent") }
        .first { it.optString("type") == Intent.ReplyEmail.TYPE }
      change(intent)
      return card
    }
    // Only automatic reminders cards, which the system assistant publishes, may offer a reply.
    refused(JSONObject(example.toString()).put("id", "acme.reply.1"), "a reply on another card")
    refused(mutated { it.put("app", "slack") }, "an app without a reply")
    refused(mutated { it.put("to", "Ada") }, "a recipient that is not an address")
    refused(mutated { it.put("to", "ada@example.com, eve@example.com") }, "more than one recipient")
    refused(mutated { it.put("threadId", "../x") }, "a thread ID that is not one")
    refused(mutated { it.put("text", " ") }, "an empty suggestion")
    refused(mutated { it.put("text", "x".repeat(Intent.ReplyEmail.MAX_TEXT + 1)) }, "a suggestion too long to send")
    refused(mutated { it.put("bcc", "eve@example.com") }, "a field the sheet does not show")
    refused(mutated { it.remove("subject") }, "no subject")
    check(Intent.ReplyEmail.EMAIL.matches("grace@example.com") && !Intent.ReplyEmail.EMAIL.matches("grace") && !Intent.ReplyEmail.EMAIL.matches("a b@example.com"),
      "the sheet's Cc check accepts addresses only")
    println("FeedReplyIntentTest: $passed checks passed")
  }
}
