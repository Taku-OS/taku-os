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
  inner class Plan(private val said: Said, answers: Choices, made: JSONObject? = null) {
    private val before = made?.optJSONObject("words")
    private val chosen = answers.with(made?.optJSONArray(STAYS)?.let { all -> List(all.length()) { all.getString(it) } }.orEmpty())
    private val parts = chosen.surest(Part.ALL.filter { chosen.on("part_"+it.id) },true) { "part_"+it.id }
    private fun bound() = readings.Bound(chosen,parts)
    private val read = bound()

    init {
      // A wish the parts cannot meet would be left out without a word.
      val fit = chosen.top("fits")
      if (fit != "all") throw Unfit("the parts do not cover it ($fit ${"%.2f".format(java.util.Locale.ROOT,chosen.sureOf("fits",fit))})")
      if (parts.isEmpty() && !read.any) throw Unfit("nothing was chosen")
    }

    /** What is left to say in words, or null when the parts say everything themselves. */
    private val schema: JSONObject? = if (parts.isEmpty() && read.words.isEmpty()) (if (read.lists && said.unsure) Part.fields(MARKED) else null) else Part.fields(
      MARKED,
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

    /**
     * What [words] pass over: a number the person gave, or a whole part. Null when nothing. A number in a field of another unit is
     * only worth asking about once: the [last] time the card leaves the field open and asks the person.
     */
    fun left(words: JSONObject, last: Boolean = false): String? {
      val said = heard(words)
      val claimed = said.claimed(words)
      val numbers = said.unused(words,Clock in parts)
      val empty = parts.filter { certain(it) && !it.idle(words.getJSONObject(it.id)) && !it.given(chosen,words.getJSONObject(it.id)) }
      val times = if (Clock in parts) Clock.passed(words.getJSONObject(Clock.id),said,parts.size == 1 && !read.any) else emptyList()
      val invented = if (Calculation in parts) Calculation.invented(words.getJSONObject(Calculation.id),said) else emptyList()
      val sums = if (Calculation in parts) words.getJSONObject(Calculation.id) else null
      val units = sums?.let { Calculation.mismatch(it,said,read.fields) }
      val misfits = if (last || sums == null) emptyList() else Calculation.misfits(sums,said)
      return listOfNotNull(
        units?.let { "In an earlier answer the units did not come to that of the result. $it. Either an input is missing or a unit or conversion is wrong. Add the input with nothing in given, and do not change a unit only to make them fit." },
        if (misfits.isEmpty()) null else "An earlier answer put "+misfits.joinToString { "${said.spoken(it.getString("given").trim().toDouble())} in ${it.getString("label")} with the unit ${it.getString("unit").ifEmpty { "of a plain number" }}" }+". That is not what it was said in. Put it in an input of its own unit, with the other inputs that then are needed.",
        if (times.isEmpty()) null else "The request says these times, in seconds, and an earlier answer did not use them for the timer: ${times.joinToString(transform=Part::write)}.",
        if (invented.isEmpty()) null else "An earlier answer calculated with ${invented.joinToString()}, which nobody said, or which is not marked in numbers. A conversion of units is written by its name. Any other such number is an input: one the card fills in, or typed, with a usual value or nothing in given.",
        if (claimed.isEmpty()) null else "An earlier answer wrote ${claimed.joinToString()} in a text, which nobody said. Leave it out.",
        if (numbers.isEmpty()) null else "An earlier answer left out these numbers of the request: ${numbers.joinToString { Part.write(it) }}. Each belongs in one of the fields.",
        if (empty.isEmpty()) null else "An earlier answer left this empty: ${empty.joinToString { it.id }}. The request asks for it.",
      ).plus(read.left(words,said)).ifEmpty { null }?.joinToString("\n")
    }

    /** The request with the numbers marked that [words] found in it, and those that were found before. */
    private fun heard(words: JSONObject?) = said.marked(listOfNotNull(before,words).flatMap { with(Part) {
      // What it gives an input is a number it read too, also when it is not among the marks.
      (if (it.has(Said.MARKS)) it.texts(Said.MARKS) else emptyList())+it.optJSONObject(Calculation.id)?.objects("inputs").orEmpty().map { input -> input.optString("given") }
    } })

    fun document(words: JSONObject?): JSONObject {
      val said = heard(words)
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
        .put("size",(if (compact) CardSize.MEDIUM else CardSize.LARGE).wire).put("html",html).put("css",css)
        .put("initial",initial).put("actions",actions).put("needs",read.needs).put("regions",JSONObject()).put("unmet",read.unmet)
      if (behaving.isNotEmpty()) doc.put("script",behaving.joinToString("\n") { (part) -> module("${part.id}.js") }+
        "\nexport default async function attach(taku) {\n"+behaving.joinToString("") { (part,piece) -> "  await ${part.id}(taku,${piece.config})\n" }+"}\n")
      if (read.items.length() > 0) doc.put("presentation",module("readings.js")+"\nexport default observations => readings(observations,${read.items})\n")
      return doc
    }

    /** What it was made from, so that a change of it is made here again. */
    fun made(words: JSONObject?): JSONObject = JSONObject().put("asked",JSONArray(said.asked)).putOpt("words",words)
      .also { made -> parts.flatMap { part -> part.options.filter { it.stays }.map { part.id+"_"+it.id } }.filter(chosen::on).takeIf { it.isNotEmpty() }?.let { made.put(STAYS,JSONArray(it)) } }
  }

  companion object {
    private val MARKED = Said.MARKS to Part.list(Part.text("one number, copied exactly as the request writes it, with its unit"),
      "where the requests state a number, such as 250 毫升, 三分半, 八五折 or 四个人. Not where the character is part of an ordinary word, such as 十分简洁, 万一 or 一下")
    /**
     * Of a stored card made of parts: the requests that made it and the words they got. Only this author has it written,
     * see `made` of WebCards.call. Any other write drops it, because the document is then no longer what the parts would make.
     */
    const val MADE = "parts"
    /** Of [MADE]: what the document was when it was made, see [record]. */
    private const val OF = "of"
    /** [made] as it is stored in [doc]. */
    fun sealed(made: JSONObject, doc: JSONObject): JSONObject = JSONObject(made.toString()).put(OF,seal(doc))
    /**
     * What [doc] was made from, or null. A build from before there were parts keeps a record it does not know when it changes
     * the card, so one that is of another document says nothing.
     */
    fun record(doc: JSONObject): JSONObject? = doc.optJSONObject(MADE)?.takeIf { it.optString(OF) == seal(doc) }
    private fun seal(doc: JSONObject): String {
      fun write(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted().joinToString(",","{","}") { JSONObject.quote(it)+":"+write(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",","[","]") { write(value.get(it)) }
        is String -> JSONObject.quote(value)
        else -> value.toString()
      }
      val file = JSONObject(doc.toString()).apply { listOf(MADE,"size","unmet").forEach(::remove) }
      return java.security.MessageDigest.getInstance("SHA-256").digest(write(file).toByteArray()).joinToString("") { "%02x".format(it) }
    }
    /** Of [MADE]: the options that stay on, see [Part.Option]. */
    private const val STAYS = "stays"
    private const val WORDS = "Fill in the words and numbers of a card on a phone. The user message is what the person asked for. Reply with one JSON object of the given schema. "+
      "Write in the language of the request, briefly. Take every number from the request, use every number it gives, and invent none, except where a field asks for a usual value."
  }
}
