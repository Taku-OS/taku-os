package org.agentos.agent.home.cards

import org.json.JSONArray
import org.json.JSONObject

/** What the decision model answered: how likely each statement is, and which value each question got. */
internal class Choices(private val answers: JSONObject) {
  private fun of(key: String) = answers.optJSONObject(key)
  fun sure(key: String): Double = of(key)?.optDouble("noul",0.0) ?: 0.0
  fun on(key: String, least: Double = LIKELY) = sure(key) >= least
  fun pick(key: String): String = of(key)?.optString("choice").orEmpty()
  fun sureOf(key: String): Double = of(key)?.optJSONObject("probabilities")?.optDouble(pick(key),0.0) ?: 0.0

  companion object { const val LIKELY = .5 }
}

/** The request as a source of numbers. A number that is not in it is a model's invention. */
internal class Said(val text: String) {
  private val numbers: Set<Double> by lazy {
    val plain = Regex("\\d+(?:\\.\\d+)?").findAll(text).map { it.value.toDouble() }
    val spelled = Regex("[零一二两兩俩三四五六七八九十百千万萬]+").findAll(text).map { chinese(it.value) }
    (plain+spelled).toMutableSet().also { all -> if ('半' in text) all += all.map { it+.5 }+listOf(.5,30.0) }
  }

  fun has(number: Double) = kotlin.math.abs(number).let { n -> numbers.any { kotlin.math.abs(it-n) < 1e-9 } }

  private fun chinese(word: String): Double {
    var sum = 0
    var digit = 0
    for (c in word) when (val unit = UNITS[c]) {
      null -> digit = DIGITS.getValue(c)
      10_000 -> { sum = (sum+digit).coerceAtLeast(1)*unit; digit = 0 }
      else -> { sum += digit.coerceAtLeast(1)*unit; digit = 0 }
    }
    return (sum+digit).toDouble()
  }

  private companion object {
    val DIGITS = "零一二三四五六七八九".withIndex().associate { (i,c) -> c to i } + mapOf('两' to 2,'兩' to 2,'俩' to 2)
    val UNITS = mapOf('十' to 10,'百' to 100,'千' to 1000,'万' to 10_000,'萬' to 10_000)
  }
}

/** The part of a document one [Part] is. */
internal class Piece(
  val html: String,
  /** Drawn by one of the design library's square tiles, so it can be a tile of the Feed by itself. */
  val tile: Boolean = false,
  val initial: Map<String,Any> = emptyMap(),
  val actions: Map<String,String> = emptyMap(),
  /** What its module in assets/parts is told. A module is called by the part's id. */
  val config: JSONObject? = null,
)

/** No card can be made of parts from this. The reason is for the receipt. */
internal class Unfit(reason: String) : Exception(reason)

/**
 * A kind of part that a card can be made of. Everything the models are asked about it is declared here, so a new part is
 * a new entry in [ALL] with a module in assets/parts and nothing else.
 */
internal abstract class Part(
  val id: String,
  /** What it is, among the parts a card can be made of. */
  val noun: String,
  /** True of a request that needs it. */
  val means: String,
) {
  /** A statement to judge, or a question with [values] to pick from. */
  class Option(val id: String, val asks: String, val values: Map<String,String>? = null)

  open val options: List<Option> = emptyList()

  /** The words and numbers it takes from the request, as properties of a JSON schema. */
  abstract fun words(chosen: Choices): JSONObject

  /** [words] is null until they are written: the part is then drawn without them. */
  abstract fun build(chosen: Choices, words: JSONObject?, said: Said): Piece

  protected fun Choices.option(name: String) = on("${this@Part.id}_$name")
  protected fun Choices.value(name: String) = pick("${this@Part.id}_$name")

  companion object {
    /** Lazy, because each of them is a [Part] itself. */
    val ALL by lazy { listOf<Part>(Tally) }

    fun text(about: String): JSONObject = JSONObject().put("type","string").put("description",about)
    fun number(about: String): JSONObject = JSONObject().put("type","number").put("description",about)
    fun list(of: JSONObject, about: String): JSONObject = JSONObject().put("type","array").put("items",of).put("description",about)
    fun fields(vararg of: Pair<String,JSONObject>): JSONObject = JSONObject().put("type","object").put("additionalProperties",false)
      .put("required",JSONArray(of.map { it.first })).put("properties",JSONObject().also { all -> of.forEach { (name,schema) -> all.put(name,schema) } })

    fun escape(text: String) = text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;")

    /** An element drawn by a component of the design library. [data] is what it starts with. */
    fun component(type: String, id: String, data: JSONObject?, action: String? = null) =
      "<taku-component type=\"$type\" id=\"$id\""+(if (action == null) "" else " name=\"$action\"")+
        (if (data == null) "" else " data='${escape(data.toString())}'")+"></taku-component>"

    /** For a component that has room for a symbol and no fitting one. */
    val NO_SYMBOL: JSONObject get() = JSONObject().put("light","data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg'/%3E")
  }
}

internal object Tally : Part("tally","counters with buttons",
  "The user will press buttons on the card to count things, keep scores, collect votes or add up amounts.") {
  override val options = listOf(
    Option("many","If things are counted by pressing, how many separate numbers are kept?",mapOf(
      "one" to "one number or one sum, even if several buttons add different amounts to it",
      "several" to "a separate number for each of several named things")),
    Option("minus","Counts must also be able to go down by a button."),
    Option("reset","The user asks to clear or reset the count."),
  )

  private fun several(chosen: Choices) = chosen.value("many") == "several"

  override fun words(chosen: Choices) = JSONObject()
    .put("names",list(text("a few characters"),if (several(chosen)) "the things that are counted, each by its name in the request" else "what is counted, one short name taken from the request, such as 计数 when it says nothing about it"))
    .put("steps",list(fields("label" to text("text of the button, such as +1, or the word the request gives it"),"amount" to number("what one press adds, 1 unless the request says another number")),
      "the buttons that add to a count, one unless the request asks for several"))

  override fun build(chosen: Choices, words: JSONObject?, said: Said): Piece {
    val names = words?.optJSONArray("names")?.let { all -> List(all.length()) { all.getString(it) } }?.filter(String::isNotBlank) ?: listOf("")
    val steps = words?.optJSONArray("steps")?.let { all -> List(all.length()) { all.getJSONObject(it) } }.orEmpty()
      .map { it.getString("label").ifBlank { "+"+write(it.getDouble("amount")) } to it.getDouble("amount") }.filter { it.second > 0 }.ifEmpty { listOf((if (words == null) "" else "+1") to 1.0) }
    if (names.isEmpty()) throw Unfit("nothing to count")
    if (!several(chosen) && names.size > 1) throw Unfit("one count with several names")
    steps.firstOrNull { it.second != 1.0 && !said.has(it.second) }?.let { throw Unfit("step ${it.second} is not in the request") }
    val down = chosen.option("minus")
    val reset = chosen.option("reset")
    if (names.size == 1 && steps.size == 1 && !down && !reset) {
      val (label,amount) = steps.single()
      val look = JSONObject().put("label",names[0]).put("icon",NO_SYMBOL).put("action",label).put("digits",3)
      return Piece(component("flip-counter/running-counter-card","tally-0",JSONObject(look.toString()).put("value",0),"tally_0_0"),true,mapOf("tally0" to 0),
        mapOf("tally_0_0" to label.ifEmpty { "+1" }),config(listOf(JSONObject().put("key","tally0").put("at","tally-0").put("look",look)),mapOf("tally_0_0" to mapOf("tally0" to amount))))
    }
    val moves = steps + if (down) listOf("−"+write(steps[0].second) to -steps[0].second) else emptyList()
    val buttons = linkedMapOf<String,Map<String,Double?>>()
    val labels = linkedMapOf<String,String>()
    val rows = names.withIndex().joinToString("") { (i,name) ->
      "<section class=\"part-count\"><h3>${escape(name)}</h3><output id=\"tally-$i\">0</output><footer>"+moves.withIndex().joinToString("") { (j,move) ->
        val action = "tally_${i}_$j"
        buttons[action] = mapOf("tally$i" to move.second)
        labels[action] = move.first
        "<button type=\"button\" name=\"$action\">${escape(move.first)}</button>"
      }+"</footer></section>"
    } + if (reset) {
      buttons["tally_reset"] = names.indices.associate { "tally$it" to null }
      labels["tally_reset"] = "清零"
      "<footer><button type=\"button\" name=\"tally_reset\">清零</button></footer>"
    } else ""
    return Piece(rows,false,names.indices.associate { "tally$it" to 0 },labels,config(names.indices.map { JSONObject().put("key","tally$it").put("at","tally-$it") },buttons))
  }

  private fun write(amount: Double) = if (amount % 1 == 0.0) amount.toLong().toString() else amount.toString()

  private fun config(counts: List<JSONObject>, buttons: Map<String,Map<String,Double?>>) = JSONObject().put("counts",JSONArray(counts))
    .put("buttons",JSONObject().also { all -> buttons.forEach { (name,changes) -> all.put(name,JSONObject().also { o -> changes.forEach { (key,add) -> o.put(key,add ?: JSONObject.NULL) } }) } })
}

/** The values of the phone's sources that were asked for. Which there are and how they read comes from the directory. */
internal class Readings(sources: Collection<JSONObject>) {
  private class Field(val source: String, val display: JSONObject) {
    val key = key(source)+"-"+display.getString("path").trim('/').replace(Regex("[^A-Za-z0-9]"),"-")
    val id = "reading-$key"
  }
  /** A source that wants an argument cannot be bound: nobody has said which one is meant. */
  private val fields = sources.filter { it.getJSONObject("argsSchema").getJSONArray("required").length() == 0 }.mapNotNull { source ->
    source.optJSONObject("display")?.optJSONArray("fields")?.let { all -> source to List(all.length()) { Field(source.getString("id"),all.getJSONObject(it)) } }
  }

  fun questions(): JSONObject = JSONObject().also { all ->
    for ((source,own) in fields) {
      val display = source.getJSONObject("display")
      all.put("source_"+key(source.getString("id")),statement("The card must show, or calculate with, a reading the phone has: ${display.getString("title")} (${own.joinToString { it.display.getString("means") }}). "+
        "False if the user will type or press this in, or did not ask for it. Words like now or today alone do not ask for it."))
      if (own.size > 1) for (field in own) all.put("field_"+field.key,statement("The request asks for this value from the phone: ${field.display.getString("means")} (${field.display.getString("name")})."))
    }
  }

  private fun chosen(chosen: Choices): List<Field> {
    val picked = fields.filter { chosen.on("source_"+key(it.first.getString("id"))) }.map { (_,own) ->
      if (own.size == 1) own else own.filter { chosen.on("field_"+it.key) }
    }.filter { it.isNotEmpty() }
    if (picked.isNotEmpty()) return picked.flatten()
    // A source was asked for and none of its values: the likeliest value of the likeliest source.
    val (source,own) = fields.filter { chosen.on("source_"+key(it.first.getString("id"))) }.maxByOrNull { chosen.sure("source_"+key(it.first.getString("id"))) } ?: return emptyList()
    check(source.has("id"))
    return listOf(own.maxBy { chosen.sure("field_"+it.key) })
  }

  class Bound(val piece: Piece, val needs: JSONObject, val items: JSONArray, val title: String)

  fun build(choices: Choices): Bound? {
    val all = chosen(choices).ifEmpty { return null }
    val needs = JSONObject()
    val items = JSONArray()
    val html = StringBuilder()
    fun item(field: Field, look: JSONObject?) {
      val alias = field.source.replace('.','_')
      needs.put(alias,JSONObject().put("source",field.source).put("args",JSONObject()))
      items.put(JSONObject().put("source",alias).put("id",field.id).put("display",field.display).putOpt("look",look))
    }
    val single = all.singleOrNull()
    val tile = single?.display?.optString("unit") == "%"
    if (single != null && tile) {
      val look = JSONObject().put("caption",single.display.getString("name")).put("captionIcon",Part.NO_SYMBOL).put("unit","%")
      item(single,look)
      html.append(Part.component("gauges/activity-full-gauge",single.id,JSONObject(look.toString()).put("value","–")))
    } else for (field in all) {
      item(field,null)
      html.append("<p id=\"${field.id}\" class=\"part-reading\"><b>–</b><small></small><span>${Part.escape(field.display.getString("name"))}</span></p>")
    }
    return Bound(Piece(html.toString(),tile),needs,items,all.first().display.getString("name"))
  }

  companion object {
    private fun key(source: String) = source.replace('.','-')
    fun statement(text: String): JSONObject = JSONObject().put("type","noul").put("instructions",text)
  }
}
