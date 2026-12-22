package org.agentos.agent.home.cards

import org.agentos.agent.home.feed.CardSize
import org.json.JSONArray
import org.json.JSONObject

/** Answers a batch of typed questions about a state, each with its probability. */
internal fun interface DecisionModel {
  /** The answers by the key of their question. Throws [java.io.IOException] like a [CardModel]. */
  suspend fun decide(state: JSONObject, questions: JSONObject, stats: JSONObject): JSONObject
}

/**
 * Makes a card out of prepared parts. A decision model says which parts, options and sources a request needs, and a text
 * model fills in the words and numbers the chosen parts take from it. The result is an ordinary document, checked and
 * stored like one that a model wrote as HTML. [Unfit] means that these parts are not the card that was asked for.
 */
internal class PartsAuthor(
  private val decider: DecisionModel,
  /** The author of words for one JSON schema. */
  private val writer: (JSONObject) -> CardModel,
  sources: Collection<JSONObject>,
  /** The text of a module in assets/parts. */
  private val module: (String) -> String,
) {
  private val readings = Readings(sources)

  /** All of it is generated, so a new part or source is asked about without an edit here. */
  val questions: JSONObject by lazy {
    readings.questions().apply {
      for (part in Part.ALL) {
        put("part_"+part.id,Readings.statement(part.means))
        for (option in part.options) put(part.id+"_"+option.id,if (option.values == null) Readings.statement(option.asks)
          else JSONObject().put("type","choice").put("instructions",option.asks).put("criteria",JSONObject(option.values)))
      }
      put("fits",JSONObject().put("type","choice")
        .put("instructions","A card can be made of these parts: readings from the phone, ${Part.ALL.joinToString { it.noun }}. How well do these parts cover the request?")
        .put("criteria",JSONObject().put("all","every wish in the request can be met with these parts")
          .put("gap","the main wish can be met, but another wish asks for something else")
          .put("other","the main wish needs something else")))
    }
  }

  suspend fun choose(request: String, stats: JSONObject) = Choices(decider.decide(JSONObject().put("request",request),questions,stats))

  /** A document of the chosen parts. Without [words] it is what can be shown while they are being written. */
  inner class Plan(private val request: String, private val chosen: Choices) {
    private val parts = Part.ALL.filter { chosen.on("part_"+it.id) }
    private val bound = readings.build(chosen)

    init {
      if (chosen.pick("fits") != "all") throw Unfit("the parts do not cover it (${chosen.pick("fits")} ${"%.2f".format(java.util.Locale.ROOT,chosen.sureOf("fits"))})")
      if (parts.isEmpty() && bound == null) throw Unfit("nothing was chosen")
    }

    /** What is left to say in words, or null when the parts say everything themselves. */
    private val schema: JSONObject? = if (parts.isEmpty()) null else Part.fields(
      "title" to Part.text("a short name for the card, in the language of the request"),
      *parts.map { it.id to Part.fields(*it.words(chosen).let { own -> own.keys().asSequence().map { key -> key to own.getJSONObject(key) }.toList().toTypedArray() }) }.toTypedArray())

    val wordy get() = schema != null

    val summary: JSONObject get() = JSONObject().put("parts",JSONArray(parts.map { it.id })).put("sources",JSONArray(bound?.needs?.keys()?.asSequence()?.toList().orEmpty()))

    suspend fun words(stats: JSONObject): JSONObject? = schema?.let { JSONObject(writer(it).writeJson(WORDS,request,stats)) }

    fun document(words: JSONObject?): JSONObject {
      val said = Said(request)
      val built = parts.map { it to it.build(chosen,words?.getJSONObject(it.id),said) }
      val pieces = built.map { it.second } + listOfNotNull(bound?.piece)
      // Home writes where a reading comes from under the card, and a tile the design fills has no room for that.
      val alone = pieces.singleOrNull()?.tile == true && bound == null
      val (tiles,rest) = pieces.partition { it.tile }
      val html = if (alone) pieces.single().html else
        (if (tiles.isEmpty()) "" else "<div class=\"part-tiles\">${tiles.joinToString("") { it.html }}</div>")+rest.joinToString("") { it.html }
      val initial = JSONObject()
      val actions = JSONObject()
      for (piece in pieces) {
        piece.initial.forEach { (key,value) -> initial.put(key,value) }
        piece.actions.forEach { (name,label) -> actions.put(name,JSONObject().put("capability","script").put("label",label).put("args",JSONObject())) }
      }
      val behaving = built.filter { it.second.config != null }
      val doc = JSONObject().put("format","taku-web-1").put("title",words?.optString("title")?.ifBlank { null }?.take(80) ?: bound?.title ?: request.take(24))
        .put("size",(if (alone) CardSize.MEDIUM else CardSize.LARGE).wire).put("html",html).put("css",if (alone) "" else CSS)
        .put("initial",initial).put("actions",actions).put("needs",bound?.needs ?: JSONObject()).put("regions",JSONObject()).put("unmet",JSONArray())
      if (behaving.isNotEmpty()) doc.put("script",behaving.joinToString("\n") { (part) -> module(part.id) }+
        "\nexport default async function attach(taku) {\n"+behaving.joinToString("") { (part,piece) -> "  await ${part.id}(taku,${piece.config})\n" }+"}\n")
      if (bound != null) doc.put("presentation",module("readings")+"\nexport default observations => readings(observations,${bound.items})\n")
      return doc
    }
  }

  private companion object {
    const val WORDS = "Fill in the words and numbers of a card on a phone. The user message is what the person asked for. Reply with one JSON object of the given schema. Write in the language of the request, briefly. Take every number from the request and invent none."
    /** Layout only. Type, colour and controls are the renderer's own styles. */
    const val CSS = """.part-tiles { display: flex; gap: var(--taku-space-standard); justify-content: center; margin-inline: calc(-1 * var(--taku-space-regular)) }
.part-count { display: grid; grid-template-columns: 1fr auto; align-items: center; gap: var(--taku-space-small) var(--taku-space-regular) }
.part-count > * { margin: 0 }
.part-count output { font: var(--taku-font-title-28) }
.part-count footer { grid-column: 1 / -1 }
.part-reading { display: grid; grid-template-columns: auto 1fr; align-items: baseline; column-gap: var(--taku-space-tight) }
.part-reading b { font: var(--taku-font-title-28) }
.part-reading span { grid-column: 1 / -1; color: var(--taku-labels-tertiary) }"""
  }
}
