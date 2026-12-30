package org.agentos.agent.shared.nsh

import android.content.Context
import android.net.Uri
import org.json.JSONObject

/** What a card's `taku.action` call came to; [code] and [message] explain a refusal to its script. */
data class NshActionReply(val ok: Boolean, val code: String = "", val message: String = "", val resultJson: String = "{}") {
  companion object {
    fun refused(code: String, message: String) = NshActionReply(ok = false, code = code, message = message)
  }
}

/** Runs the actions the card on one host may ask for. Called on a worker thread. */
fun interface NshCardActions {
  fun run(actionId: String, valuesJson: String): NshActionReply
}

/**
 * A Feed card's declared actions. They go through Home's provider even inside Home's own process:
 * the provider names the caller, so the Feed records the card as the origin and an action that
 * needs the user's confirmation still asks for it. [publication] is the one the user sees, so the Feed
 * refuses the action once another has replaced it; null where the caller does not know it.
 */
class FeedCardActions(context: Context, private val cardId: String, private val publication: String? = null) : NshCardActions {
  private val resolver = context.applicationContext.contentResolver

  override fun run(actionId: String, valuesJson: String): NshActionReply {
    val payload = JSONObject()
      .put("id", cardId)
      .put("actionId", actionId)
      .put("values", runCatching { JSONObject(valuesJson) }.getOrElse { JSONObject() })
    publication?.let { payload.put("publication", it) }
    val raw = resolver.call(HOME_FEED, "feed/action", payload.toString(), null)?.getString("result")
      ?: return NshActionReply.refused("FEED_UNAVAILABLE", "Home Feed provider unavailable")
    val envelope = JSONObject(raw)
    if (envelope.optBoolean("ok", false)) {
      return NshActionReply(ok = true, resultJson = (envelope.opt("result") ?: JSONObject()).toString())
    }
    val code = envelope.optString("code", "ACTION_FAILED")
    return NshActionReply.refused(code, envelope.optString("message", code))
  }

  companion object {
    private val HOME_FEED: Uri = Uri.parse("content://org.agentos.agent.home-feed")
    private const val REF_PREFIX = "feed:"

    /** The actions of the Feed card [presentationRef] names, or null when it names none. */
    fun forPresentation(context: Context, presentationRef: String): FeedCardActions? =
      presentationRef.takeIf { it.startsWith(REF_PREFIX) }?.removePrefix(REF_PREFIX)?.trim()
        ?.takeIf { it.isNotEmpty() }?.let { FeedCardActions(context, it) }
  }
}
