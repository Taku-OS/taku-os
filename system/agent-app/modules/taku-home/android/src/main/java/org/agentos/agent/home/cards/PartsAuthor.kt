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
  /** How long an answer of each model is waited for before it is asked for again. */
  val choiceMs: Long = AuthorRoute.PARTS_MS,
  val wordsMs: Long = AuthorRoute.PARTS_MS,
  /** The text of a file in assets/parts. */
  private val module: (String) -> String,
) {
  /** Layout. Type, colour and controls are the renderer's own styles and tokens. */
  private val css by lazy { module("parts.css") }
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
        .put("instructions","A card can be made of these parts: ${readings.noun}, ${Part.ALL.joinToString { it.noun }}. How well do these parts cover the request?")
        .put("criteria",JSONObject().put("all","every wish in the request can be met with these parts")
          .put("gap","the main wish can be met, but another wish asks for something else")
          .put("other","the main wish needs something else")))
    }
  }

  suspend fun choose(said: Said, stats: JSONObject) = Choices(decider.decide(JSONObject().put("request",said.text),questions,stats))

  /** A document of the chosen parts. Without words it is what can be shown while they are being written. */
  inner class Plan(private val said: Said, private val chosen: Choices, private val before: JSONObject? = null) {
    private val parts = chosen.surest(Part.ALL.filter { chosen.on("part_"+it.id) },true) { "part_"+it.id }
    private fun bound() = readings.Bound(chosen,parts)
    private val read = bound()

    init {
      val fit = chosen.sureOf("fits","all")
      if (fit < COVERED) throw Unfit("the parts do not cover it (${chosen.pick("fits")}, all ${"%.2f".format(java.util.Locale.ROOT,fit)})")
      if (parts.isEmpty() && !read.any) throw Unfit("nothing was chosen")
    }

    /** What is left to say in words, or null when the parts say everything themselves. */
    private val schema: JSONObject? = if (parts.isEmpty() && read.words.isEmpty()) null else Part.fields(
      "title" to Part.text("a short name for the card, a few characters, in the language of the request"),
      *parts.map { it.id to it.words(chosen,read.fields,parts).let { own -> Part.fields(*own.keys().asSequence().map { key -> key to own.getJSONObject(key) }.toList().toTypedArray()) } }.toTypedArray(),
      *read.words.toTypedArray())

    val wordy get() = schema != null

    val summary: JSONObject get() = JSONObject().put("parts",JSONArray(parts.map { it.id })).put("sources",JSONArray(read.aliases))

    /** [left] says what the previous answer passed over. */
    suspend fun words(stats: JSONObject, left: String? = null): JSONObject? = schema?.let { schema ->
      val input = StringBuilder(said.text)
      if (before != null) input.append("\n\nWhat the card says now. Keep all of it that the change does not touch:\n").append(before)
      parts.mapNotNull { it.note(chosen,read.fields,parts) }.forEach { input.append("\n\n").append(it) }
      if (left != null) input.append("\n\n").append(left)
      JSONObject(writer(schema).writeJson(WORDS,input.toString(),stats))
    }

    private fun certain(part: Part) = chosen.on("part_"+part.id,Choices.CERTAIN)

    /** What [words] pass over: a number the person gave, or a whole part. Null when nothing. */
    fun left(words: JSONObject): String? {
      val numbers = said.unused(words,Clock in parts)
      val empty = parts.filter { certain(it) && !it.idle(words.getJSONObject(it.id)) && !it.given(chosen,words.getJSONObject(it.id)) }
      val invented = if (Calculation in parts) Calculation.invented(words.getJSONObject(Calculation.id),said) else emptyList()
      return listOfNotNull(
        if (invented.isEmpty()) null else "An earlier answer calculated with ${invented.joinToString()}, which nobody said. Such a number is an input: one the card fills in, or typed with given empty.",
        if (numbers.isEmpty()) null else "An earlier answer left out these numbers of the request: ${numbers.joinToString { Part.write(it) }}. Each belongs in one of the fields.",
        if (empty.isEmpty()) null else "An earlier answer left this empty: ${empty.joinToString { it.id }}. The request asks for it.",
      ).plus(read.left(words,said)).ifEmpty { null }?.joinToString("\n")
    }

    fun document(words: JSONObject?): JSONObject {
      val read = bound()
      // One that the words leave empty was not asked for, unless it was certain or is all there is.
      val given = parts.filter { words == null || words.getJSONObject(it.id).let { own -> !it.idle(own) && (certain(it) || it.given(chosen,own)) } }
      val parts = if (given.isEmpty() && !read.any) parts else given
      val alone = parts.size+(if (read.any) 1 else 0) == 1
      val title = words?.optString("title")?.trim()?.ifEmpty { null }?.take(40)
      val built = parts.map { part ->
        part to part.build(Brief(chosen,words?.optJSONObject(part.id),said,read.fields,parts,if (alone) title.orEmpty() else "",alone))
      }
      val values = read.build(words,said,alone)
      val pieces = built.map { it.second }
      val tile = pieces.singleOrNull()?.tile == true && alone
      val compact = alone && (pieces.singleOrNull()?.compact ?: read.compact)
      val html = (if (alone) "" else "<h2>${Part.escape(title.orEmpty())}</h2>")+values+pieces.joinToString("") { it.html }
      val initial = JSONObject()
      val actions = JSONObject()
      for (piece in pieces) {
        piece.initial.forEach { (key,value) -> initial.put(key,value) }
        piece.actions.forEach { (name,label) -> actions.put(name,JSONObject().put("capability","script").put("label",label).put("args",JSONObject())) }
      }
      val behaving = built.filter { it.second.config != null }
      val doc = JSONObject().put("format","taku-web-1").put("title",title ?: read.title.ifEmpty { said.latest.take(24) })
        .put("size",(if (tile || compact) CardSize.MEDIUM else CardSize.LARGE).wire).put("html",html).put("css",if (tile) "" else css)
        .put("initial",initial).put("actions",actions).put("needs",read.needs).put("regions",JSONObject()).put("unmet",read.unmet)
      if (behaving.isNotEmpty()) doc.put("script",behaving.joinToString("\n") { (part) -> module("${part.id}.js") }+
        "\nexport default async function attach(taku) {\n"+behaving.joinToString("") { (part,piece) -> "  await ${part.id}(taku,${piece.config})\n" }+"}\n")
      if (read.items.length() > 0) doc.put("presentation",module("readings.js")+"\nexport default observations => readings(observations,${read.items})\n")
      // What it was made from, so that a change of it is made here again. An author of HTML neither sees nor keeps it.
      return if (words == null && wordy) doc else doc.put(MADE,JSONObject().put("asked",JSONArray(said.asked)).putOpt("words",words))
    }
  }

  companion object {
    /** How likely the parts have to be all that is asked for. */
    private const val COVERED = .4
    /** Of a document made of parts: the requests that made it and the words they got. */
    const val MADE = "parts"
    private const val WORDS = "Fill in the words and numbers of a card on a phone. The user message is what the person asked for. Reply with one JSON object of the given schema. "+
      "Write in the language of the request, briefly. Take every number from the request, use every number it gives, and invent none."
  }
}
