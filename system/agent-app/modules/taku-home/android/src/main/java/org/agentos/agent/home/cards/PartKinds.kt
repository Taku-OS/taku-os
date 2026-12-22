package org.agentos.agent.home.cards

import org.json.JSONArray
import org.json.JSONObject

internal object Tally : Part("tally","counters with buttons that add, subtract or start again",
  "The user will press buttons on the card to count things, keep scores, collect votes or add up amounts.") {
  override val options = listOf(
    Option("many","If things are counted by pressing, how many separate numbers are kept?",mapOf(
      "one" to "one number or one sum, even if several buttons add different amounts to it",
      "several" to "a separate number for each of several named things")),
    Option("minus","Counts must also be able to go down by a button."),
    Option("reset","The user asks to clear or reset the count."),
  )
  /** The state of the only count of a card. A calculation can use it. */
  const val ONLY = "tally0"

  fun several(chosen: Choices) = chosen.value("many") == "several"

  override fun words(chosen: Choices, readings: List<Readings.Field>, parts: List<Part>) = JSONObject()
    .put("names",list(text("a few characters"),if (several(chosen)) "the things that are counted, each by its name in the request" else "what is counted, one short name taken from the request, such as 计数 when it says nothing about it"))
    .put("steps",list(fields("label" to text("text of the button, such as +1, or the word the request gives it"),"amount" to number("what one press adds, 1 unless the request says another number")),
      "the buttons that add to a count, one unless the request asks for several"))

  override fun given(chosen: Choices, words: JSONObject) = words.texts("names").isNotEmpty()

  override fun build(brief: Brief): Piece {
    val (chosen,words,said) = Triple(brief.chosen,brief.words,brief.said)
    val names = words?.texts("names") ?: listOf("")
    val steps = words?.objects("steps").orEmpty().map { it.getDouble("amount").let { by -> it.getString("label").ifBlank { "+"+write(by) } to by } }
      .filter { it.second > 0 }.ifEmpty { listOf((if (words == null) "" else "+1") to 1.0) }
    if (names.isEmpty()) throw Unfit("nothing to count")
    if (names.size+steps.size > 12) throw Unfit("too much to count")
    if (!several(chosen) && names.size > 1) throw Unfit("one count with several names")
    steps.firstOrNull { it.second != 1.0 && !said.has(it.second) }?.let { throw Unfit("step ${it.second} is not in the request") }
    val down = chosen.option("minus")
    val reset = chosen.option("reset")
    val moves = (if (down) listOf("−"+write(steps[0].second) to -steps[0].second) else emptyList())+steps
    val buttons = linkedMapOf<String,Map<String,Double?>>()
    val labels = linkedMapOf<String,String>()
    val keys = if (names.size == 1) listOf(ONLY) else names.map { key("tally",it) }
    fun moves(i: Int) = moves.withIndex().joinToString("") { (j,move) ->
      val action = "tally_${i}_$j"
      buttons[action] = mapOf(keys[i] to move.second)
      labels[action] = move.first.ifEmpty { "+1" }
      button(action,move.first)
    }
    fun clear() = if (!reset) "" else {
      buttons["tally_reset"] = keys.associateWith { null }
      labels["tally_reset"] = "清零"
      button("tally_reset","清零")
    }
    val html = if (names.size == 1) "<section>${head(names[0])}<output id=\"tally-0\" class=\"part-number\">0</output><footer>${clear()}${moves(0)}</footer></section>"
      else "<section>"+head(brief.title)+names.withIndex().joinToString("") { (i,name) ->
        "<div class=\"part-count${if (moves.size > 2) " part-wide" else ""}\"><h3>${escape(name)}</h3><output id=\"tally-$i\">0</output><div>${moves(i)}</div></div>"
      }+(if (reset) "<footer class=\"part-quiet\">${clear()}</footer>" else "")+"</section>"
    return Piece(html,keys.associateWith { 0 },labels,config(keys.indices.map { JSONObject().put("key",keys[it]).put("at","tally-$it") },buttons),
      compact=names.size == 1 && buttons.size <= 2)
  }

  private fun config(counts: List<JSONObject>, buttons: Map<String,Map<String,Double?>>) = JSONObject().put("counts",JSONArray(counts))
    .put("buttons",JSONObject().also { all -> buttons.forEach { (name,changes) -> all.put(name,JSONObject().also { o -> changes.forEach { (key,add) -> o.put(key,add ?: JSONObject.NULL) } }) } }).toString()
}

internal object Clock : Part("timer","a countdown or a stopwatch with start, pause, restart and buttons that add time or take time away","The card needs running time that the user starts and stops: a countdown or a stopwatch. False when a length of time is only calculated or read.") {
  override val options = listOf(
    Option("way","If there is running time, does it count down or up?",mapOf("down" to "down from a set time, also when the request does not say how long","up" to "up from zero, a stopwatch")),
    Option("more","There should be a button that adds more time to the timer."),
    Option("less","There should be a button that takes time away from the timer."),
  )
  private const val LENGTH = "seconds"

  private fun down(chosen: Choices) = chosen.value("way") == "down"

  override fun words(chosen: Choices, readings: List<Readings.Field>, parts: List<Part>) = JSONObject().apply {
    if (!down(chosen)) return@apply
    put(LENGTH,number("how long it runs, in seconds: the time the request sets. If it sets none, the usual time for what is timed, such as 1500 for a 番茄钟, or 300 when nothing says what it is for. The card shows that as an assumption to change"))
    if (chosen.option("more")) put("more",number("the time one press adds, in seconds, 0 if the request does not say"))
    if (chosen.option("less")) put("less",number("the time one press takes away, in seconds, 0 if the request does not say"))
  }

  override fun given(chosen: Choices, words: JSONObject) = !down(chosen) || words.getDouble(LENGTH) > 0

  /** The times of the request that the timer does not run, when it is the only thing they can be for. A usual length is only for a request that names none. */
  fun passed(words: JSONObject, said: Said, alone: Boolean): List<Double> {
    if (!words.has(LENGTH)) return emptyList()
    val length = words.getDouble(LENGTH)
    val used = listOf(length,words.optDouble("more",0.0),words.optDouble("less",0.0))
    val times = if (!said.lasts(length)) said.times(said.asked) else if (alone) said.times(listOf(said.latest)) else return emptyList()
    return times.filter { time -> used.none { it == time } }
  }

  /** What one press changes when nobody said it: a step that suits the length. */
  private fun step(seconds: Double) = when { seconds >= 1200 -> 300.0; seconds >= 180 -> 60.0; else -> 10.0 }
  private fun span(seconds: Double) = if (seconds % 60 == 0.0) write(seconds/60)+" 分钟" else write(seconds)+" 秒"

  override fun build(brief: Brief): Piece {
    val words = brief.words
    val down = down(brief.chosen)
    val seconds = if (down) words?.getDouble(LENGTH) ?: 0.0 else 0.0
    if (down && words != null) {
      if (seconds !in 1.0..359_999.0 || seconds % 1 != 0.0) throw Unfit("a countdown of $seconds s")
      passed(words,brief.said,brief.alone).firstOrNull()?.let { throw Unfit("the countdown runs $seconds s and the request says $it s") }
    }
    // A length nobody said is shown as what it is, with the means to change it.
    val assumed = down && words != null && !brief.said.lasts(seconds)
    fun change(name: String) = if (!down || !assumed && !brief.chosen.option(name)) 0.0
      else words?.optDouble(name,0.0)?.takeIf { it > 0 && brief.said.lasts(it) } ?: step(seconds)
    val more = change("more")
    val less = change("less")
    val changes = listOf("timer_less" to if (less > 0) "减 ${span(less)}" else "","timer_more" to if (more > 0) "加 ${span(more)}" else "").filter { it.second.isNotEmpty() }
    val note = if (assumed) "常用 ${span(seconds)}，可调" else ""
    val start = if (down && words == null) "" else written(seconds.toLong())
    val html = "<section>${head(brief.title,"<small id=\"timer-note\">$note</small>")}<output id=\"timer-clock\" class=\"part-number\">$start</output>"+
      (if (changes.isEmpty()) "" else changes.joinToString("","<footer class=\"part-quiet\">","</footer>") { (name,label) -> button(name,if (words == null) "" else label) })+
      "<footer>${button("timer_reset","重置")}${button("timer_pause","暂停"," hidden")}${button("timer_start","开始")}</footer></section>"
    // The length is saved, because a press can change it. One that is asked for anew starts anew.
    return Piece(html,mapOf("timer_used" to 0,"timer_since" to 0,"timer_more" to 0)+(if (down) mapOf("timer_length" to seconds.toLong()) else emptyMap()),
      (listOf("timer_reset" to "重置")+changes+listOf("timer_pause" to "暂停","timer_start" to "开始")).toMap(),
      JSONObject().put("seconds",seconds).put("more",more).put("less",less).put("note",note).toString(),compact=changes.isEmpty())
  }

  private fun written(s: Long) = (if (s >= 3600) "${s/3600}:" else "")+"%02d:%02d".format(java.util.Locale.ROOT,s%3600/60,s%60)
}

internal object Checklist : Part("checklist","checklists, also ones the user adds to and clears","The user wants a list of things to tick off.") {
  override val options = listOf(Option("edit","The user wants to add or remove items of the checklist by hand on the card. False when the request itself says which items to add, replace or remove.",stays=true))
  /** Rows for what a person adds. They are there from the start, so what is saved finds its place again. */
  private const val ROOM = 20

  override fun words(chosen: Choices, readings: List<Readings.Field>, parts: List<Part>) = JSONObject()
    .put("items",list(text("one thing, a few characters"),"the things to tick off, each as the request names it, empty if it names none"))

  override fun given(chosen: Choices, words: JSONObject) = chosen.option("edit") || words.texts("items").isNotEmpty()

  override fun build(brief: Brief): Piece {
    val items = brief.words?.texts("items") ?: listOf("","","")
    val open = brief.chosen.option("edit") || items.isEmpty()
    if (items.size > 40) throw Unfit("too many items")
    val initial = linkedMapOf<String,Any>()
    fun row(name: String, inside: String, hidden: Boolean) = "<li${if (hidden) " hidden" else ""}><label><input type=\"checkbox\" name=\"$name\">$inside</label></li>"
    val keys = items.mapIndexed { i,item -> if (item.isEmpty()) "check_$i" else key("check",item) }
    val given = keys.zip(items).joinToString("") { (key,item) ->
      initial[key] = false
      if (open) initial[key+"_gone"] = false
      row(key,"<span>${escape(item)}</span>",false)
    }
    val own = if (!open) "" else (0 until ROOM).joinToString("") { i ->
      initial["own$i"] = ""
      initial["own${i}_done"] = false
      row("own${i}_done","<output name=\"own$i\"></output>",true)
    }
    if (open) initial["check_new"] = ""
    val html = "<section>${head(brief.title.ifEmpty { "清单" },"<output id=\"check-count\">0 / ${items.size}</output>")}<ul class=\"part-checks\">$given$own</ul>"+
      (if (!open) "" else "<div class=\"part-add\"><input name=\"check_new\" placeholder=\"添加一项\" autocomplete=\"off\">${button("check_add","添加")}</div><footer class=\"part-quiet\">${button("check_clear","移除已完成")}</footer>")+"</section>"
    return Piece(html,initial,if (open) mapOf("check_add" to "添加","check_clear" to "移除已完成") else emptyMap(),
      JSONObject().put("given",JSONArray(keys)).put("room",if (open) ROOM else 0).toString())
  }
}

internal object Calculation : Part("calculation","calculations with numbers that are typed in, counted or read from the phone",
  "A new number has to be calculated that is neither a plain reading nor a plain count: from numbers in the request or that the user types, from the count, or by converting or comparing a reading. "+
    "False for the total of what is counted, which the count itself shows, for the progress of counted things and for changes to a timer.") {
  private const val TYPED = "typed"
  private const val COUNT = "count"
  private const val UNIT = "its whole unit, with per what, as in 元, 元/升, km/h, L/100km or %. Empty only for a plain number. The units of the inputs have to come to the unit of the result by themselves"
  private val WORD = Regex("[A-Za-z_][A-Za-z0-9_]*")
  private val FUNCTIONS = setOf("floor","ceil","round","min","max","abs","sqrt","fahrenheit","celsius")

  private fun counted(parts: List<Part>, chosen: Choices) = Tally in parts && !Tally.several(chosen)

  override fun words(chosen: Choices, readings: List<Readings.Field>, parts: List<Part>): JSONObject {
    val known = known(chosen,readings,parts)
    return JSONObject().put("inputs",list(fields(
        "id" to text("one English word"),"label" to text("what it is, in a few characters"),"unit" to text(UNIT),
        "from" to oneOf(known.map { it.first }+TYPED,(known.joinToString("") { (id,means) -> "$id: $means, filled in by the card itself. " })+"$TYPED: a number of the user. Choose it only for what the card does not fill in"),
        "given" to text("the number the request gives for it, in digits. If the request gives none but there is a usual value, that value: the card shows it as an assumption to change. Else empty")),
      "every number the calculation starts from, including those in the request, so that they can be changed. A rate, price, share or amount that the request does not give is an input too, never a number in expr"))
      .put("results",list(fields("label" to text("what it is, in a few characters"),
        "expr" to text("one arithmetic expression of input ids with + - * / % ( ), ${FUNCTIONS.joinToString()} and a ? b : c. fahrenheit(x) converts from celsius, celsius(x) from fahrenheit. Conversions of units are written by name, never as a number: ${UNITS.keys.joinToString()}"),"unit" to text(UNIT)),
        "what is calculated, only what the request asks for. A result of two numbers is two entries"))
  }

  private fun known(chosen: Choices, readings: List<Readings.Field>, parts: List<Part>) =
    readings.filter { it.number }.map { it.variable to it.means+it.unit.orEmpty().let { unit -> if (unit.isEmpty()) "" else ", in $unit" } } + if (counted(parts,chosen)) listOf(COUNT to "the number the count on the card shows, with the amounts of its buttons already added up") else emptyList()

  /** Tells the author of the words which numbers the card has without asking the person. */
  override fun note(chosen: Choices, readings: List<Readings.Field>, parts: List<Part>) = known(chosen,readings,parts).ifEmpty { null }
    ?.let { all -> "Numbers the card fills in by itself. List each one the calculation needs as an input, with this in from:\n"+all.joinToString("\n") { (id,means) -> "$id: $means" } }

  private fun JSONObject.expressions() = objects("results").map { it.getString("expr").trim() }.filter(String::isNotEmpty)
  private val LITERAL = Regex("(?<![A-Za-z_0-9.])\\d+(?:\\.\\d+)?")
  /**
   * What one unit is of another. Each is true by definition, so it is no assumption. They are used by name and not as
   * numbers, because a bare 60 or 500 can also be a price. A month of 30 days or a year of 365 is not true and not here.
   */
  private val UNITS = listOf("milliseconds_per_second","milliseconds_per_minute","milliseconds_per_hour","seconds_per_minute","minutes_per_hour","seconds_per_hour","hours_per_day",
    "minutes_per_day","days_per_week","months_per_year","grams_per_kilogram","grams_per_jin","jin_per_kilogram","grams_per_pound","grams_per_ounce","milliliters_per_liter",
    "liters_per_gallon","meters_per_kilometer","centimeters_per_meter","centimeters_per_inch","centimeters_per_foot","meters_per_mile","kmh_per_mps","yuan_per_wan")
    .associateWith { name -> name.split("_per_").map { checkNotNull(Units.read(it)) { name } } }
  private fun worth(name: String): Double? = UNITS[name]?.let { (of,per) -> java.math.BigDecimal(per.scale/of.scale).round(java.math.MathContext(12)).toDouble() }
  /** Whether the number at [at] is only the form of the calculation: a zero, a share of a hundred, 1−x or 1+x, or how many digits to round to. */
  private fun formal(expression: String, at: IntRange, percent: Boolean): Boolean {
    val before = expression.substring(0,at.first).trimEnd()
    val after = expression.substring(at.last+1).trimStart()
    val opens = before.isEmpty() || before.last() in "(,?:"
    fun rounds(): Boolean {
      var depth = 0
      for (i in before.indices.reversed()) when (before[i]) {
        ')' -> depth++
        '(' -> if (depth-- == 0) return before.substring(0,i).trimEnd().endsWith("round")
      }
      return false
    }
    return when (expression.substring(at).toDouble()) {
      0.0 -> true
      100.0 -> before.endsWith("/") || percent && (before.endsWith("*") || opens && after.firstOrNull() in listOf('-','+','*'))
      1.0 -> opens && after.firstOrNull() in listOf('-','+')
      else -> false
    } || before.endsWith(",") && after.startsWith(")") && rounds()
  }
  /** The numbers in the expressions that nobody said. A card must not calculate with them, because nobody could see that it does. */
  fun invented(words: JSONObject, said: Said): List<String> {
    val percent = (words.objects("inputs")+words.objects("results")).any { it.getString("unit").trim() in listOf("%","％") }
    return words.expressions().map(::plainSigns).flatMap { expression ->
      LITERAL.findAll(expression).filter { !said.has(it.value.toDouble()) && !formal(expression,it.range,percent) }.map { it.value }
    }.distinct()
  }

  /** The unit of [input] as the source of its number says it, else as the author of the words does. Null when it is unknown. */
  private fun unit(input: JSONObject, readings: List<Readings.Field>): Quantity? {
    val reading = readings.firstOrNull { it.variable == input.getString("from") } ?: return Units.read(input.getString("unit"))
    return reading.unit?.let(Units::read)
  }
  /**
   * Whether the units of the inputs come to the unit of the result. Null when they do, else what does not. A formula that lacks
   * an input fails here, as distance × price does for a cost. [unchecked] gets every result with a unit that is not known.
   */
  fun mismatch(words: JSONObject, said: Said, readings: List<Readings.Field>, unchecked: MutableCollection<String> = mutableListOf()): String? {
    val units = readings.associate { it.variable to it.unit?.let(Units::read) }+words.objects("inputs").associate { it.getString("id") to unit(it,readings) }+
      UNITS.mapValues { (_,pair) -> pair[0]/pair[1] }
    for (result in words.objects("results")) {
      val expression = plainSigns(result.getString("expr"))
      if (expression.isEmpty() || plain(expression)) continue
      val target = Units.read(result.getString("unit"))
      // Dividing by 100 takes a percent, or a rate per 100, to one: its hundred is hundredths. A hundred that was said may be a plain number.
      val tries = listOfNotNull(Quantity(.01),Units.ONE.takeIf { said.has(100.0) }).map { hundred ->
        try {
          val found = Reduction(expression,hundred,units,said::unit).result()
          if (target == null || !found.any && found.quantity == null) { unchecked += result.getString("label"); null }
          else if (found.any || found.quantity!!.same(target)) null
          else "it comes to ${found.quantity} and not to ${result.getString("unit").ifEmpty { "a plain number" }}, which is $target"
        } catch (error: Reduction.Mismatch) { error.message }
      }
      if (tries.all { it != null }) return "${result.getString("label")} = $expression: ${tries[0]}"
    }
    return null
  }
  /** The numbers of the request that were put in an input of another unit than they were said in. */
  fun misfits(words: JSONObject, said: Said): List<JSONObject> = words.objects("inputs").filter { input ->
    input.getString("from") == TYPED && input.getString("given").trim().toDoubleOrNull()?.let { said.has(it) && said.fits(it,input.getString("unit")) == false } == true
  }

  private val SIGNS = mapOf('×' to '*','÷' to '/','−' to '-','（' to '(','）' to ')','，' to ',')
  /** Arithmetic and nothing else: no text, no assignment, no comment, no member of anything. */
  private val ARITHMETIC = Regex("(?:[A-Za-z_][A-Za-z0-9_]*+|\\d++(?:\\.\\d++)?+(?![A-Za-z_.])|[<>]=?|[=!]==?|[-+*/%(),?:]|\\s)++")
  /** [expression] as the JavaScript it becomes. Its names are checked against the inputs by [build]. Whether it is well formed is for the page that loads it to say. */
  fun formula(expression: String): String = plainSigns(expression).also {
    if (!ARITHMETIC.matches(it) || "//" in it || "/*" in it || "++" in it || "--" in it) throw Unfit("$it is no arithmetic")
  }.let { WORD.replace(it) { word -> worth(word.value)?.let(::write) ?: word.value } }
  private fun plainSigns(expression: String) = expression.map { SIGNS[it] ?: it }.joinToString("").trim()

  /** A number by itself is not calculated. */
  private fun plain(expression: String) = WORD.matches(expression)
  override fun idle(words: JSONObject) = words.expressions().let { all -> all.isNotEmpty() && all.all(::plain) }
  override fun given(chosen: Choices, words: JSONObject) = words.expressions().isNotEmpty()

  override fun build(brief: Brief): Piece {
    val words = brief.words ?: return Piece("<section>${head(brief.title)}<div class=\"part-result\"><span></span><output>–</output></div></section>")
    val results = words.objects("results").filter { it.getString("expr").trim().let { expr -> expr.isNotEmpty() && !plain(expr) } }
    if (results.isEmpty() || results.size > 6) throw Unfit("no calculation given")
    invented(words,brief.said).firstOrNull()?.let { throw Unfit("$it is in the calculation and not in the request") }
    val unchecked = mutableSetOf<String>()
    mismatch(words,brief.said,brief.readings,unchecked)?.let { throw Unfit("the units do not fit: $it") }
    val misfits = misfits(words,brief.said).map { it.getString("id") }
    val formulas = results.map { formula(it.getString("expr")) }
    val used = results.flatMap { WORD.findAll(it.getString("expr")).map(MatchResult::value) }.toSet()-FUNCTIONS-UNITS.keys
    val listed = words.objects("inputs").filter { it.getString("id") in used }.distinctBy { it.getString("id") }
    // A number the card fills in may also be used by its own name.
    val inputs = listed + known(brief.chosen,brief.readings,brief.parts).map { it.first }.filter { id -> id in used && listed.none { it.getString("id") == id } }
      .map { JSONObject().put("id",it).put("label","").put("unit","").put("from",it).put("given","") }
    (used-inputs.map { it.getString("id") }.toSet()).firstOrNull()?.let { throw Unfit("$it has no value") }
    if (inputs.isEmpty()) throw Unfit("the calculation starts from nothing")
    val initial = linkedMapOf<String,Any>()
    val sources = JSONArray()
    val rows = StringBuilder()
    for (input in inputs) {
      val id = input.getString("id")
      val label = input.getString("label")
      val typed = input.getString("from") == TYPED
      val number = input.getString("given").trim().toDoubleOrNull()
      val given = number?.takeIf { brief.said.has(it) }
      // What the phone knows is not asked for, also when the author of the words overlooked it.
      val reading = brief.readings.filter { it.number }.firstOrNull { it.variable == input.getString("from") || typed && given == null && it.name in label }
      when {
        reading != null -> sources.put(JSONObject().put("id",id).put("source",reading.alias).put("path",reading.path).put("per",reading.per))
        !typed -> sources.put(JSONObject().put("id",id).put("key",Tally.ONLY))
        else -> {
          val key = key("calculation",id)
          val misfit = id in misfits
          initial[key] = if (misfit) "" else number?.let(::write).orEmpty()
          // A number nobody said is shown as what it is, until the person puts their own in its place.
          val assumed = number != null && given == null
          sources.put(JSONObject().put("id",id).put("key",key).apply { if (assumed || misfit) put("assumed","assumed-$key").put("as",if (misfit) "" else write(number!!)) })
          rows.append("<label class=\"part-field\"><span>${escape(label)}${if (assumed) " <em id=\"assumed-$key\">假设，可改</em>" else ""}</span><input name=\"$key\" type=\"number\" step=\"any\" inputmode=\"decimal\" placeholder=\"0\"><small>${escape(input.getString("unit"))}</small></label>")
          if (misfit) rows.append("<small class=\"part-note\" id=\"assumed-$key\">你说的 ${escape(brief.said.spoken(number!!))} 和 ${escape(input.getString("unit").ifEmpty { "这里" })} 单位对不上，请填</small>")
        }
      }
    }
    val answers = results.withIndex().joinToString("") { (i,result) ->
      "<div class=\"part-result\"><span>${escape(result.getString("label"))}</span><output id=\"result-$i\">–</output><small>${escape(result.getString("unit"))}</small></div>"
    }
    val note = if (unchecked.isEmpty()) "" else "<small class=\"part-note\">单位未核对：${escape(unchecked.joinToString("、"))}</small>"
    return Piece("<section>${head(brief.title)}$rows$answers$note</section>",initial,emptyMap(),
      "{inputs:$sources,results:[${formulas.withIndex().joinToString(",") { (i,formula) -> "{at:'result-$i',value:({${used.joinToString(",")}}) => $formula}" }}]}")
  }
}
