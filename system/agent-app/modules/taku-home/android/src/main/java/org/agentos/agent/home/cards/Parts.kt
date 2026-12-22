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
  /** These answers with a yes for each of [keys]. */
  fun with(keys: Collection<String>) = if (keys.isEmpty()) this else
    Choices(JSONObject(answers.toString()).also { all -> keys.forEach { all.put(it,JSONObject().put("noul",1.0)) } })
  fun pick(key: String): String = of(key)?.optString("choice").orEmpty()
  /** The likeliest value of a question. */
  fun top(key: String): String = of(key)?.optJSONObject("probabilities")?.let { all -> all.keys().asSequence().maxByOrNull(all::getDouble) } ?: pick(key)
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
 *
 * Digits are numbers wherever they stand. Whether 十 or 万 is one depends on the sentence (十分钟, 十分简洁), so those are
 * read only inside [marks], the places the author of the words says a number stands. A mark that is not in a request is void.
 */
internal class Said(val asked: List<String>, marks: Collection<String> = emptyList()) {
  constructor(text: String, vararg marks: String) : this(listOf(text),marks.asList())

  val latest get() = asked.last()
  /** What the models read. */
  val text: String = if (asked.size == 1) asked[0] else
    asked.dropLast(1).joinToString("\n") { "Earlier request: $it" }+"\nChange to the card that came of it: $latest"

  private val marks = marks.map(String::trim).filter(String::isNotEmpty).distinct()
  fun marked(more: Collection<String>) = Said(asked,marks+more)

  /** The parts have their words in Chinese only. A card in another language is written by an author of HTML. */
  val readable get() = asked.any { text -> text.any { it in '\u4e00'..'\u9fff' } }
  /** Whether the latest request may have a number that only the author of the words can tell from an ordinary word. */
  val unsure get() = latest.any { it in NUMERALS }

  /** [part] is what one of it is of a whole: 85% and 八五折 are .85, 八折 is .8. */
  private class Number(val written: String, val value: Double, val digits: Boolean, val time: Boolean, val part: Double?)

  /** What [pattern] finds in [text] that is written in digits or stands inside a mark. */
  private fun stated(pattern: Regex, text: String): List<MatchResult> {
    val places = marks.flatMap { places(it,text) }
    return pattern.findAll(text).filter { found -> found.value.any { it in '0'..'9' } || places.any { found.range.first in it } }.toList()
  }

  /**
   * Where [mark] stands in [text]: letter for letter, or the same number in the other writing with the same words after it,
   * as models give back 四百五十块 as 450块 and 三个人 as 3. An unwritten unit is enough from 2 up, because 一 is mostly grammar.
   */
  private fun places(mark: String, text: String): List<IntRange> {
    val same = generateSequence(text.indexOf(mark)) { text.indexOf(mark,it+1) }.takeWhile { it >= 0 }.map { it until it+mark.length }.toList()
    val head = NUMBER.matchAt(mark,0)
    if (same.isNotEmpty() || head == null) return same
    fun rest(of: String, from: Int) = of.substring(from).trimStart().removePrefix("个").removePrefix("個").trimStart()
    val unit = rest(mark,head.value.length)
    val value = number(head.value)
    if (unit.isEmpty() && value < 2) return emptyList()
    return NUMBER.findAll(text).filter { near(number(it.value),value) && rest(text,it.range.last+1).startsWith(unit) }.map { it.range }.toList()
  }

  private fun numbers(text: String) = stated(NUMBER,text).map { found ->
    val digits = found.groupValues[1].isNotEmpty()
    val value = number(found.value)
    val after = text.substring(found.range.last+1).trimStart()
    val part = when (after.firstOrNull()) { '%','％' -> value/100; '折','成' -> if (value < 10) value/10 else value/100; else -> null }
    Number(found.value,value,digits,TIME.containsMatchIn(after),part)
  }

  private val values: Set<Double> by lazy {
    asked.flatMap(::numbers).flatMap { listOfNotNull(it.value,it.part) }.toMutableSet()
      .also { all -> if (asked.any { stated(HALF,it).isNotEmpty() }) all += all.map { it+.5 }+listOf(.5,30.0) }
  }
  /** Every length of time that is said, in seconds: 1 小时 30 分 is one, and so are its two halves. */
  private val spans: Set<Double> by lazy {
    val all = mutableSetOf<Double>()
    for (text in asked) {
      var end = -1
      var sum = 0.0
      for (found in stated(SPAN,text)) {
        val (amount,before,unit,after) = found.destructured
        val seconds = ((if (amount == "半") .5 else number(amount))+(if (before.isEmpty() && after.isEmpty()) 0.0 else .5))*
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

  /** How many rows of a list are asked for, when that is the only thing a number can mean. 一个 is mostly grammar. */
  val rows: Int? get() = numbers(latest).filter { it.digits || it.value >= 2 }.singleOrNull()?.value?.takeIf { it % 1 == 0.0 && it in 1.0..20.0 }?.toInt()

  /** Numbers of the latest request that nothing in [words] takes up. A time that a timer runs is checked by [lasts]. */
  fun unused(words: JSONObject, timed: Boolean): List<Double> {
    val taken = mutableListOf<Double>()
    val texts = mutableListOf<String>()
    fun walk(value: Any?) {
      when (value) {
        is JSONObject -> value.keys().forEach { if (it != MARKS) walk(value.get(it)) }
        is JSONArray -> repeat(value.length()) { walk(value.get(it)) }
        is kotlin.Number -> taken += value.toDouble()
        is String -> { texts += value; taken += DIGITS.findAll(value).map { it.value.toDouble() } }
      }
    }
    walk(words)
    // 一个 and 两个 are mostly grammar, also where they are marked.
    return numbers(latest).filter { it.digits || it.value > 2 }
      .filter { said -> !(timed && said.time) && taken.none { near(it,said.value) || said.part != null && near(it,said.part) } && (said.digits || texts.none { said.written in it }) }
      .map { it.value }.distinct()
  }

  /** Numbers in the texts of [words] that nobody said. A label with one would state it as a fact. 1 is the step of a plain count. */
  fun claimed(words: JSONObject): List<String> {
    val all = mutableListOf<String>()
    fun walk(value: Any?) {
      when (value) {
        is JSONObject -> value.keys().forEach { if (it !in listOf(MARKS,"expr","given","id","from")) walk(value.get(it)) }
        is JSONArray -> repeat(value.length()) { walk(value.get(it)) }
        is String -> LONE.findAll(value).filter { found -> found.value.toDouble().let { it != 1.0 && !has(it) } }.forEach { all += it.value }
      }
    }
    walk(words)
    return all.distinct()
  }

  companion object {
    /** A number by itself, not the one in a name such as CO2 or m3. */
    private val LONE = Regex("(?<![A-Za-z0-9.])\\d+(?:\\.\\d+)?(?![A-Za-z0-9])")
    /** Of the words of a card: the marks. */
    const val MARKS = "numbers"
    private val VALUES = "零一二三四五六七八九".withIndex().associate { (i,c) -> c to i } + mapOf('两' to 2,'兩' to 2,'俩' to 2)
    private val UNITS = mapOf('十' to 10,'百' to 100,'千' to 1000,'万' to 10_000,'萬' to 10_000)
    private val NUMERALS = VALUES.keys+UNITS.keys+'半'
    private val DIGITS = Regex("\\d+(?:\\.\\d+)?")
    /** 七块八 and 三点五 are one number. 三点五分 and 两块三个 are not. */
    private const val TAIL = "(?:[点點][零一二三四五六七八九\\d]+(?![十百千\\d分刻])|[块塊][一二三四五六七八九\\d](?![十百千\\d个個]))?"
    private val NUMBER = Regex("(\\d+(?:\\.\\d+)?)$TAIL|[零一二两兩俩三四五六七八九十百千万萬]+$TAIL")
    private val HALF = Regex("(?:\\d\\s*[^\\d\\s]{0,2})?半")
    private val TIME = Regex("^\\s*(个半|個半|个|個|半)?\\s*(小时|小時|钟头|分|秒|刻)")
    private val SPAN = Regex("(半|\\d+(?:\\.\\d+)?|[零一二两兩俩三四五六七八九十百]+)\\s*[个個]?\\s*(半)?\\s*(小时|小時|钟头|鐘頭|分钟|分鐘|分|刻钟|刻鐘|刻|秒)(半)?\\s*")
    private val CLOCK = Regex("(\\d{1,3}):(\\d{2})")

    private fun near(a: Double, b: Double) = (a-b).absoluteValue < 1e-9

    /** The value of a numeral. That it is one has been settled before. */
    private fun number(word: String): Double {
      val cut = word.indexOfAny(charArrayOf('点','點','块','塊'))
      if (cut >= 0) return number(word.take(cut))+("0."+word.drop(cut+1).map { VALUES[it]?.toString() ?: it }.joinToString("")).toDouble()
      if (word[0] in '0'..'9') return word.toDouble()
      // 一百五 is 150 and 一万二 is 12000. 一百零五 is 105.
      val open = word.takeLast(2).takeIf { it.length == 2 && it[1] in VALUES && it[1] != '零' }?.let { UNITS[it[0]] }?.takeIf { it >= 100 }
      if (open != null) return number(word.dropLast(1))+VALUES.getValue(word.last())*open/10
      var sum = 0.0
      var digit = 0
      for (c in word) when (val unit = UNITS[c]) {
        // 八五 and 二零二六 are read out digit by digit.
        null -> digit = digit*10+VALUES.getValue(c)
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
  /** What its module in assets/parts is told, as JavaScript. A module is called by the part's id. */
  val config: String? = null,
  /** By itself it can be a square card. One that turns out too small for it becomes a large one. */
  val compact: Boolean = false,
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
  /** One that [stays] is not asked about again for a change: without it, what the person put on the card would be gone. */
  class Option(val id: String, val asks: String, val values: Map<String,String>? = null, val stays: Boolean = false)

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
  }
}
