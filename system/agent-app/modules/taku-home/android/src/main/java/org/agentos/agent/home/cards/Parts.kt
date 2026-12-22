package org.agentos.agent.home.cards

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.absoluteValue

/** What the decision model answered: how likely each statement is, and which value each question got. */
internal class Choices(private val answers: JSONObject) {
  private fun of(key: String) = answers.optJSONObject(key)
  fun sure(key: String): Double = of(key)?.optDouble("noul",0.0) ?: 0.0
  /** The sure ones of [all]. Without any, the likeliest when there has to be [one]. */
  fun <T> surest(all: List<T>, one: Boolean, key: (T) -> String): List<T> = all.filter { on(key(it),SURE) }
    .ifEmpty { if (one) listOfNotNull(all.maxByOrNull { sure(key(it)) }) else emptyList() }
  fun on(key: String, least: Double = LIKELY) = sure(key) >= least
  fun pick(key: String): String = of(key)?.optString("choice").orEmpty()
  fun sureOf(key: String, value: String = pick(key)): Double =
    of(key)?.let { it.optJSONObject("probabilities")?.optDouble(value,0.0) ?: if (it.optString("choice") == value) 1.0 else 0.0 } ?: 0.0

  companion object {
    const val LIKELY = .5
    /** How likely one of several things on a card is. One that nobody asked for says something that is not wanted, or wrong. */
    const val SURE = .7
    /** So likely that a card without it is not the one that was asked for. */
    const val CERTAIN = .85
  }
}

/**
 * What a person asked for: the request, and for a card that is there the ones that made it, oldest first. It is the only
 * place a number on the card can come from. One that is not in it is a model's invention.
 */
internal class Said(val asked: List<String>) {
  constructor(text: String) : this(listOf(text))

  val latest get() = asked.last()
  /** What the models read. */
  val text: String = if (asked.size == 1) asked[0] else
    asked.dropLast(1).joinToString("\n") { "Earlier request: $it" }+"\nChange to the card that came of it: $latest"

  /** The parts have their words in Chinese only. A card in another language is written by an author of HTML. */
  val readable get() = asked.any { text -> text.any { it in '\u4e00'..'\u9fff' } }

  /** [part] is what one of it is of a whole: 85% and 八五折 are .85, 八折 is .8. */
  private class Number(val value: Double, val digits: Boolean, val time: Boolean, val part: Double?)
  private val numbers: List<Number> by lazy { read(asked.joinToString("\n")) }
  private val values: Set<Double> by lazy {
    numbers.flatMap { listOfNotNull(it.value,it.part) }.toMutableSet().also { all -> if (asked.any { '半' in it }) all += all.map { it+.5 }+listOf(.5,30.0) }
  }
  /** Every length of time that is said, in seconds: 1 小时 30 分 is one, and so are its two halves. */
  private val spans: Set<Double> by lazy {
    val all = mutableSetOf<Double>()
    for (text in asked) {
      var end = -1
      var sum = 0.0
      for (found in SPAN.findAll(text)) {
        val (number,before,unit,after) = found.destructured
        val seconds = ((if (number == "半") .5 else read(number).single().value)+(if (before.isEmpty() && after.isEmpty()) 0.0 else .5))*
          when (unit[0]) { '小','钟','鐘' -> 3600; '分' -> 60; '刻' -> 900; else -> 1 }
        sum = if (found.range.first == end+1) sum+seconds else seconds
        end = found.range.last
        all += seconds
        all += sum
      }
      CLOCK.findAll(text).forEach { all += it.groupValues[1].toDouble()*60+it.groupValues[2].toDouble() }
    }
    all
  }

  fun has(number: Double) = number.absoluteValue.let { n -> values.any { near(it,n) } }

  /** Whether a time of that many seconds is said. */
  fun lasts(seconds: Double) = spans.any { near(it,seconds) }

  /** Numbers that say how many or how much. 一个 and 两个 are mostly grammar. */
  private fun meant(text: String) = read(text).filter { it.digits || it.value > 2 }

  /** How many rows of a list are asked for, when that is the only thing a number can mean. */
  val rows: Int? get() = meant(latest).singleOrNull()?.value?.takeIf { it % 1 == 0.0 && it in 1.0..20.0 }?.toInt()

  /** Numbers of the latest request that nothing in [words] takes up. A time that a timer runs is checked by [lasts]. */
  fun unused(words: JSONObject, timed: Boolean): List<Double> {
    val taken = mutableListOf<Double>()
    fun walk(value: Any?) {
      when (value) {
        is JSONObject -> value.keys().forEach { walk(value.get(it)) }
        is JSONArray -> repeat(value.length()) { walk(value.get(it)) }
        is kotlin.Number -> taken += value.toDouble()
        is String -> taken += read(value).map { it.value }
      }
    }
    walk(words)
    return meant(latest).filter { said -> !(timed && said.time) && taken.none { near(it,said.value) || said.part != null && near(it,said.part) } }.map { it.value }.distinct()
  }

  companion object {
    private val DIGITS = "零一二三四五六七八九".withIndex().associate { (i,c) -> c to i } + mapOf('两' to 2,'兩' to 2,'俩' to 2)
    private val UNITS = mapOf('十' to 10,'百' to 100,'千' to 1000,'万' to 10_000,'萬' to 10_000)
    private val NUMBER = Regex("(\\d+(?:\\.\\d+)?)|[零一二两兩俩三四五六七八九十百千万萬]+")
    private val TIME = Regex("^\\s*(个半|個半|个|個|半)?\\s*(小时|小時|钟头|分|秒|刻)")

    private val SPAN = Regex("(半|\\d+(?:\\.\\d+)?|[零一二两兩俩三四五六七八九十百]+)\\s*[个個]?\\s*(半)?\\s*(小时|小時|钟头|鐘頭|分钟|分鐘|分|刻钟|刻鐘|刻|秒)(半)?\\s*")
    private val CLOCK = Regex("(\\d{1,3}):(\\d{2})")

    private fun near(a: Double, b: Double) = (a-b).absoluteValue < 1e-9

    private fun read(text: String) = NUMBER.findAll(text).map { found ->
      val digits = found.groupValues[1].isNotEmpty()
      val value = if (digits) found.value.toDouble() else chinese(found.value)
      val after = text.substring(found.range.last+1).trimStart()
      val part = when (after.firstOrNull()) { '%','％' -> value/100; '折','成' -> if (value < 10) value/10 else value/100; else -> null }
      Number(value,digits,TIME.containsMatchIn(after),part)
    }.toList()

    private fun chinese(word: String): Double {
      var sum = 0.0
      var digit = 0
      for (c in word) when (val unit = UNITS[c]) {
        // 八五 and 二零二六 are read out digit by digit.
        null -> digit = digit*10+DIGITS.getValue(c)
        10_000 -> { sum = (sum+digit).coerceAtLeast(1.0)*unit; digit = 0 }
        else -> { sum += digit.coerceAtLeast(1).toDouble()*unit; digit = 0 }
      }
      return sum+digit
    }
  }
}

/** The part of a document one [Part] is. */
internal class Piece(
  val html: String,
  val initial: Map<String,Any> = emptyMap(),
  /** The label of every action by its name. */
  val actions: Map<String,String> = emptyMap(),
  /** What its module in assets/parts is told. A module is called by the part's id. */
  val config: JSONObject? = null,
  /** By itself it can be a square card. One that turns out too small for it becomes a large one. */
  val compact: Boolean = false,
  /** A design of the library that is a whole square card, with its own padding. */
  val tile: Boolean = false,
)

/** No card can be made of parts from this. The reason is for the receipt. */
internal class Unfit(reason: String) : Exception(reason)

/** What a part is built from. */
internal class Brief(
  val chosen: Choices,
  /** Its own words, or null until they are written: the part is then drawn without them. */
  val words: JSONObject?,
  val said: Said,
  /** The readings on the same card. */
  val readings: List<Readings.Field>,
  /** Every part of the card. */
  val parts: List<Part>,
  /** The name of the card when this part is all there is on it and has to say it, else empty. */
  val title: String,
  val alone: Boolean,
)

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
  abstract fun words(chosen: Choices, readings: List<Readings.Field>, parts: List<Part>): JSONObject

  /** What the author of the words has to know besides the request, or null. */
  open fun note(chosen: Choices, readings: List<Readings.Field>, parts: List<Part>): String? = null

  /** Whether what [words] ask of it is on the card already. */
  open fun idle(words: JSONObject) = false

  /** Whether [words] give it anything to work with. */
  open fun given(chosen: Choices, words: JSONObject) = true

  abstract fun build(brief: Brief): Piece

  protected fun Choices.option(name: String) = on("${this@Part.id}_$name")
  protected fun Choices.value(name: String) = pick("${this@Part.id}_$name")

  companion object {
    /** Lazy, because each of them is a [Part] itself. */
    val ALL by lazy { listOf(Tally,Clock,Checklist,Calculation) }

    fun text(about: String): JSONObject = JSONObject().put("type","string").put("description",about)
    fun number(about: String): JSONObject = JSONObject().put("type","number").put("description",about)
    fun oneOf(values: Collection<String>, about: String): JSONObject = text(about).put("enum",JSONArray(values))
    fun list(of: JSONObject, about: String): JSONObject = JSONObject().put("type","array").put("items",of).put("description",about)
    fun fields(vararg of: Pair<String,JSONObject>): JSONObject = JSONObject().put("type","object").put("additionalProperties",false)
      .put("required",JSONArray(of.map { it.first })).put("properties",JSONObject().also { all -> of.forEach { (name,schema) -> all.put(name,schema) } })

    fun JSONObject.texts(name: String): List<String> = getJSONArray(name).let { all -> List(all.length()) { all.getString(it).trim() } }.filter(String::isNotEmpty).distinct()
    fun JSONObject.objects(name: String): List<JSONObject> = getJSONArray(name).let { all -> List(all.length()) { all.getJSONObject(it) } }

    fun escape(text: String) = text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;")
    fun write(number: Double): String = java.math.BigDecimal(number.toString()).stripTrailingZeros().toPlainString()
    fun button(name: String, label: String, more: String = "") = "<button type=\"button\" name=\"$name\"$more>${escape(label)}</button>"
    /** The line that names a part, with room for a short note on its right. */
    fun head(title: String, note: String = "") = if (title.isEmpty() && note.isEmpty()) "" else "<header class=\"part-head\"><h3>${escape(title)}</h3>$note</header>"

    /** A key of the saved state for a thing with a name. It stays the same when other things come and go around it. */
    fun key(part: String, name: String) = part+"_"+Integer.toHexString(name.hashCode())

    /** An element drawn by a component of the design library. [data] is what it starts with. */
    fun component(type: String, id: String, data: JSONObject, action: String) =
      "<taku-component type=\"$type\" id=\"$id\" name=\"$action\" data='${escape(data.toString())}'></taku-component>"
  }
}
