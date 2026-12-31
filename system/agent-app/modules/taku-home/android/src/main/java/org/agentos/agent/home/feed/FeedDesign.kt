package org.agentos.agent.home.feed

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * What the Agent designs a card's body from: its publisher's `ui.brief`, and the names and types of the
 * data it draws. What the card says stays in the Feed, and its buttons are Home's. Two publications with
 * the same design share a body, which reads its data when it runs; the body names its [fingerprint].
 */
internal data class FeedDesign(val brief: String, private val data: String) {
  val fingerprint: String = MessageDigest.getInstance("SHA-256").digest("$brief\n$data".toByteArray()).joinToString("") { "%02x".format(it) }

  fun request(card: FeedCard): JSONObject = JSONObject().put("cardId", card.id).put("publication", card.publication)
    .put("design", fingerprint).put("brief", brief).put("data", JSONObject(data))

  /** Whether [body] was made for this. A body from before designs were named was made for who knows what. */
  fun fits(body: JSONObject?) = body != null && body.optString("design") == fingerprint

  companion object {
    /** Null on a card whose publisher brought the body itself, or wants none. */
    fun of(card: FeedCard): FeedDesign? {
      val ui = card.json.getJSONObject("ui")
      // Taku Assistant trims it too: white space around it is no part of the purpose, nor of the design's name.
      val brief = ui.optString("brief").trim().ifEmpty { return null }
      val params = JSONObject((ui.optJSONObject("params") ?: JSONObject()).toString()).apply { remove(STATE) }
      return FeedDesign(brief, shape(params).toString())
    }

    /** What the body gets as `host.params`: the card's data and its summary. */
    fun params(card: FeedCard): JSONObject =
      JSONObject((card.json.getJSONObject("ui").optJSONObject("params") ?: JSONObject()).toString()).put("summary", card.summary)

    /** The publisher's bookkeeping, which no body draws. */
    private const val STATE = "state"

    private fun shape(value: Any?): Any = when (value) {
      is JSONObject -> JSONObject().also { out -> for (key in value.keys().asSequence().sorted()) out.put(key, shape(value.opt(key))) }
      is JSONArray -> JSONArray().apply { if (value.length() > 0) put(shape(value.opt(0))) }
      is Number -> "number"
      is Boolean -> "true or false"
      else -> "text"
    }
  }
}

/** The card with [project] as its body, or with none. Its text, data and actions stay as published. */
internal fun FeedCard.withBody(project: JSONObject?): FeedCard {
  val next = JSONObject(json.toString())
  val ui = next.getJSONObject("ui")
  if (project == null) ui.remove("project") else ui.put("project", JSONObject(project.toString()))
  return copy(json = next)
}

internal fun FeedCard.withPublication(publication: String): FeedCard = copy(json = JSONObject(json.toString()).put("publication", publication))

/** Home says what a publication took the place of, as it names it: what the publisher put there is ignored. */
internal fun FeedCard.withPlaceOf(publication: String?): FeedCard = copy(json = JSONObject(json.toString()).put("inPlaceOf", publication))

internal val FeedCard.body: JSONObject? get() = json.getJSONObject("ui").optJSONObject("project")

/**
 * The card with a designed body only where it was made for this very design: the one it came with, or else
 * [earlier], from the publication before it. A body the publisher brought itself stays as it is.
 */
internal fun FeedCard.withFittingBody(earlier: JSONObject? = null): FeedCard {
  val design = FeedDesign.of(this) ?: return this
  if (design.fits(body)) return this
  val fitting = earlier?.takeIf(design::fits)
  return if (body == null && fitting == null) this else withBody(fitting)
}
