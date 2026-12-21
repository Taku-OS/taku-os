package org.agentos.agent.home.feed

import org.agentos.agent.home.cards.CardBehaviour
import org.json.JSONArray
import org.json.JSONObject

/** One version of a live card, with everything that was asked for up to it, oldest first. */
internal class LiveRevision(val card: FeedCard, val requests: List<String>) {
  fun json(): JSONObject = JSONObject().put("card", card.json).put("requests", JSONArray(requests))
}

/** Where the user pointed inside a card: the element as JSON and its bounds in dp inside the card. */
data class CardSelection(val element: String, val x: Float, val y: Float, val width: Float, val height: Float)

/** What the shell needs to draw a live card's state. Cards that are not live have none. */
data class LiveStatus(
  /** Shown is a draft: there is no formal version yet, or a draft stands in front of it. */
  val draft: Boolean,
  val hasFormal: Boolean,
  /** A rewrite of the draft is on its way. */
  val writing: Boolean,
  /** The main model is correcting the draft. */
  val finalizing: Boolean,
  /** Why the last finalising or rewrite came to nothing, until the next one. */
  val failure: String?,
  val selection: CardSelection?,
)

/**
 * A card written with the user: by voice in Taku Live, by hand, or by an Agent through `feed/draft`. It is one thing
 * from its first word on. Shown and used is the last draft, else the formal version, else [pending], which stands in
 * while the first draft is being written and is never stored.
 */
internal data class LiveCard(
  val id: String,
  val formal: LiveRevision? = null,
  val drafts: List<LiveRevision> = emptyList(),
  val pending: FeedCard? = null,
  val writing: Boolean = false,
  val finalizing: Boolean = false,
  /** What validation found in [shown], as the renderer reported it. */
  val issues: List<String> = emptyList(),
  val failure: String? = null,
  val selection: CardSelection? = null,
) {
  val shown: FeedCard get() = drafts.lastOrNull()?.card ?: formal?.card ?: checkNotNull(pending)
  val isDraft get() = drafts.isNotEmpty() || formal == null
  /** Worth keeping: something whole has been written. */
  val stored get() = formal != null || drafts.isNotEmpty()
  val requests: List<String> get() = (drafts.lastOrNull() ?: formal)?.requests.orEmpty()
  val status get() = LiveStatus(isDraft, formal != null, writing, finalizing, failure, selection)

  fun json(): JSONObject = JSONObject()
    .put("formal", formal?.json() ?: JSONObject.NULL)
    .put("drafts", JSONArray(drafts.map(LiveRevision::json)))

  /** The `live` object of `feed/get`. */
  fun describe(): JSONObject = JSONObject()
    .put("status", if (isDraft) "draft" else "formal").put("hasFormal", formal != null)
    .put("writing", writing).put("finalizing", finalizing).put("revisions", drafts.size)
    .put("requests", JSONArray(requests)).put("issues", JSONArray(issues))
    .put("failure", failure ?: JSONObject.NULL)

  companion object {
    /** Draft revisions kept to go back to. */
    const val MOST = 20
    const val PREFIX = "live."

    fun parse(id: String, text: String): LiveCard {
      val json = JSONObject(text)
      fun revision(o: JSONObject) = LiveRevision(
        FeedCard.parse(o.getJSONObject("card"), forcedSource = "live").also { require(it.id == id) { "stored live card identity mismatch" } },
        o.optJSONArray("requests")?.strings().orEmpty(),
      )
      val drafts = json.optJSONArray("drafts") ?: JSONArray()
      return LiveCard(id, json.optJSONObject("formal")?.let(::revision), List(drafts.length()) { revision(drafts.getJSONObject(it)) })
        .also { require(it.stored) { "stored live card is empty" } }
    }

    /**
     * The whole card around what a model or an Agent wrote ({summary, ui, actions}). The host owns identity, source,
     * layout, rank and the pin; the writer owns what the card shows, holds and does.
     */
    fun card(id: String, content: JSONObject, placement: CardPlacement, rank: Double, createdAt: Long, span: String = "full"): FeedCard {
      val ui = content.optJSONObject("ui") ?: FeedCard.fail("INVALID_CARD", "ui is required")
      val summary = (content.opt("summary") as? String)?.trim()?.takeIf(String::isNotEmpty) ?: FeedCard.fail("INVALID_CARD", "summary is required")
      val raw = JSONObject()
        .put("schema", FeedCard.SCHEMA).put("id", id)
        .put("source", JSONObject().put("id", "live").put("app", "Taku"))
        .put("layout", JSONObject().put("span", span).put("surface", "card").put("placement", placement.wire))
        .put("rank", rank).put("createdAt", createdAt).put("expiresAt", JSONObject.NULL).put("pinned", false)
        .put("summary", summary)
        .put("ui", JSONObject().put("catalog", "taku-feed-1").put("spec", ui.opt("spec")).put("state", ui.optJSONObject("state") ?: JSONObject()))
        .put("actions", content.optJSONObject("actions") ?: JSONObject())
      CardBehaviour.repair(raw)
      confirmTasks(raw)
      val title = title(raw) ?: summary
      raw.put("pin", JSONObject().put("label", title.take(24)).put("icon", JSONObject().put("kind", "pixel").put("glyph", "list")))
      return FeedCard.parse(raw, forcedSource = "live")
    }

    /**
     * A background task is started by a slide, which cannot happen by accident. A model that put one on a button gets
     * the button turned into the slide; anything else that would start one without it is refused.
     */
    private fun confirmTasks(card: JSONObject) {
      val actions = card.optJSONObject("actions") ?: return
      val tasks = actions.keys().asSequence().filter { actions.optJSONObject(it)?.optJSONObject("intent")?.optString("type") == "task" }.toSet()
      if (tasks.isEmpty()) return
      val elements = card.optJSONObject("ui")?.optJSONObject("spec")?.optJSONObject("elements") ?: return
      for (id in elements.keys().asSequence().toList()) {
        val element = elements.optJSONObject(id) ?: continue
        val on = element.optJSONObject("on") ?: continue
        val starts = on.keys().asSequence().toList().filter { on.optJSONObject(it)?.optJSONObject("params")?.optString("actionId") in tasks }
        if (starts.isEmpty() || element.optString("type") == "SlideToAct" && starts == listOf("complete")) continue
        if (element.optString("type") != "Button" || starts != listOf("press")) {
          FeedCard.fail("INVALID_CARD", "element $id starts a background task; only a SlideToAct may (on.complete)")
        }
        val label = (element.optJSONObject("props")?.opt("label") as? String).orEmpty().take(40).ifEmpty { "Slide to confirm" }
        element.put("type", "SlideToAct").put("props", JSONObject().put("label", label)).put("children", JSONArray())
          .put("on", JSONObject().put("complete", on.opt("press")))
      }
    }

    /** What the card calls itself: its header's title, else its first heading. */
    fun title(card: JSONObject): String? {
      val elements = card.optJSONObject("ui")?.optJSONObject("spec")?.optJSONObject("elements") ?: return null
      fun text(type: String, prop: String, heading: Boolean = false): String? = elements.keys().asSequence().mapNotNull(elements::optJSONObject)
        .filter { it.optString("type") == type && (!heading || it.optJSONObject("props")?.optString("variant").orEmpty().startsWith("heading")) }
        .mapNotNull { (it.optJSONObject("props")?.opt(prop) as? String)?.trim()?.takeIf(String::isNotEmpty) }.firstOrNull()
      return text("AppHeader", "title") ?: text("Text", "text", heading = true)
    }

    /** What is on screen from the first word until the first draft lands: the words of the request as a heading. */
    fun pending(id: String, title: String, placement: CardPlacement, rank: Double, createdAt: Long): FeedCard {
      val spec = JSONObject().put("root", "root").put("elements", JSONObject()
        .put("root", JSONObject().put("type", "Column").put("props", JSONObject().put("gap", 12)).put("children", JSONArray().put("title")))
        .put("title", JSONObject().put("type", "Text").put("props", JSONObject().put("text", title).put("variant", "heading-lg")).put("children", JSONArray())))
      return card(id, JSONObject().put("summary", title).put("ui", JSONObject().put("spec", spec).put("state", JSONObject())), placement, rank, createdAt)
    }
  }
}
