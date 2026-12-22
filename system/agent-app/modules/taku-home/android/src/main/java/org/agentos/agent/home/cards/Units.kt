package org.agentos.agent.home.cards

import kotlin.math.absoluteValue
import kotlin.math.pow

/**
 * What a number is a number of: how many base units one of it is, and the powers of these. 公里/小时 is 1/3.6 of m·s⁻¹.
 * Percent and things that are counted have no dimension. Money of each currency, months, °C and °F have one of their own,
 * because no fixed number turns them into another.
 */
internal data class Quantity(val scale: Double, val powers: Map<String,Int> = emptyMap()) {
  operator fun times(other: Quantity) = Quantity(scale*other.scale,(powers.keys+other.powers.keys).associateWith { (powers[it] ?: 0)+(other.powers[it] ?: 0) }.filterValues { it != 0 })
  operator fun div(other: Quantity) = this*other.to(-1)
  fun to(power: Int) = Quantity(scale.pow(power),powers.mapValues { it.value*power }.filterValues { it != 0 })
  fun root(): Quantity? = if (powers.values.any { it % 2 != 0 }) null else Quantity(kotlin.math.sqrt(scale),powers.mapValues { it.value/2 })
  fun same(other: Quantity) = powers == other.powers && (scale/other.scale-1).absoluteValue < 1e-6

  /** For the author of the words, who is to find out what is missing. */
  override fun toString(): String {
    val base = powers.entries.sortedByDescending { it.value }.joinToString("·") { (unit,power) -> if (power == 1) unit else "$unit^$power" }.ifEmpty { "a plain number" }
    return if ((scale-1).absoluteValue < 1e-6) base else "$base times ${Part.write("%.4g".format(java.util.Locale.ROOT,scale).toDouble())}"
  }
}

/** The units a card can be checked for. One that is not here is unknown, which is said and not guessed. */
internal object Units {
  val ONE = Quantity(1.0)
  private fun of(scale: Double, vararg powers: Pair<String,Int>) = Quantity(scale,powers.toMap())
  private val M = "m" to 1
  private val KG = "kg" to 1
  private val S = "s" to 1
  private val J = of(1.0,KG,"m" to 2,"s" to -2)
  private val W = of(1.0,KG,"m" to 2,"s" to -3)
  private val A = of(1.0,"A" to 1)

  /** Each true by definition. A month is no number of days, a year no number of weeks. */
  private val table: Map<String,Quantity> = buildMap {
    fun add(names: String, quantity: Quantity) = names.split(' ').forEach { check(put(it,quantity) == null) { it } }
    add("% ％ percent",of(.01)); add("‰",of(.001)); add("折",of(.1))
    // What is counted. 度 and 分 are missing, because each means several things.
    add("个 個 人 位 名 件 张 張 份 杯 瓶 次 步 倍 台 部 本 只 隻 条 條 颗 顆 粒 片 块钱的 盒 包 袋 箱 组 組 页 頁 桌 间 間 股 票 辆 輛 套 双 雙 根 支 碗 盘 盤 户 戶 单 單 趟 局 轮 輪 people person persons pcs piece pieces item items cup cups time times step steps x",ONE)
    add("m 米 公尺 meter meters",of(1.0,M)); add("km 公里 千米 kilometer kilometers",of(1000.0,M)); add("cm 厘米 公分 centimeter centimeters",of(.01,M)); add("mm 毫米",of(.001,M))
    add("mi mile miles 英里",of(1609.344,M)); add("ft foot feet 英尺",of(.3048,M)); add("in inch inches 英寸 寸",of(.0254,M))
    add("m² m2 ㎡ 平方米 平米 平方公尺",of(1.0,"m" to 2)); add("km² 平方公里",of(1e6,"m" to 2)); add("cm² 平方厘米",of(1e-4,"m" to 2)); add("公顷 ha",of(1e4,"m" to 2))
    add("m³ m3 立方米",of(1.0,"m" to 3)); add("L l 升 公升 liter liters litre litres",of(1e-3,"m" to 3)); add("mL ml ML 毫升 milliliter milliliters",of(1e-6,"m" to 3)); add("gal 加仑 gallon gallons",of(3.785411784e-3,"m" to 3))
    add("kg 公斤 千克 kilogram kilograms",of(1.0,KG)); add("g 克 gram grams",of(1e-3,KG)); add("mg 毫克",of(1e-6,KG)); add("t 吨 噸",of(1000.0,KG)); add("斤 jin",of(.5,KG)); add("两 兩",of(.05,KG))
    add("lb lbs 磅 pound pounds",of(.45359237,KG)); add("oz 盎司 ounce ounces",of(.028349523125,KG))
    add("ms 毫秒 millisecond milliseconds",of(1e-3,S)); add("s 秒 sec second seconds",of(1.0,S)); add("min mins 分钟 分鐘 minute minutes",of(60.0,S)); add("h hr hrs 小时 小時 钟头 鐘頭 hour hours",of(3600.0,S))
    add("天 日 d day days 晚",of(86400.0,S)); add("周 週 星期 week weeks",of(604800.0,S)); add("月 个月 個月 month months",of(1.0,"month" to 1)); add("年 year years",of(12.0,"month" to 1))
    add("km/h kmh kph 时速 時速",of(1/3.6,M,"s" to -1)); add("mps",of(1.0,M,"s" to -1)); add("mph",of(.44704,M,"s" to -1)); add("Hz",of(1.0,"s" to -1))
    add("元 块 塊 块钱 塊錢 圆 ¥ ￥ 人民币 RMB rmb CNY yuan",of(1.0,"元" to 1)); add("角 毛",of(.1,"元" to 1)); add("万 万元 萬 萬元 wan",of(1e4,"元" to 1)); add("亿 亿元",of(1e8,"元" to 1))
    add("$ 美元 美金 刀 USD usd",of(1.0,"USD" to 1)); add("€ 欧元 EUR",of(1.0,"EUR" to 1)); add("£ 英镑 GBP",of(1.0,"GBP" to 1)); add("日元 日圆 円 JPY",of(1.0,"JPY" to 1))
    add("港币 港元 HKD",of(1.0,"HKD" to 1)); add("新台币 台币 TWD",of(1.0,"TWD" to 1)); add("韩元 KRW",of(1.0,"KRW" to 1))
    add("°C ℃ 摄氏度 celsius",of(1.0,"°C" to 1)); add("°F ℉ 华氏度 fahrenheit",of(1.0,"°F" to 1)); add("°",of(1.0,"°" to 1)); add("rad",ONE); add("px",of(1.0,"px" to 1)); add("lx",of(1.0,"lx" to 1))
    add("J 焦耳",J); add("kJ 千焦",J*of(1e3)); add("cal 卡",J*of(4.184)); add("kcal 大卡 千卡",J*of(4184.0)); add("W 瓦",W); add("kW 千瓦",W*of(1e3)); add("Wh 瓦时",J*of(3600.0)); add("kWh 度电 千瓦时",J*of(3.6e6))
    add("A 安",A); add("mA 毫安",A*of(1e-3)); add("V 伏",W/A); add("mAh 毫安时",A*of(3.6,S)); add("Ah",A*of(3600.0,S)); add("Pa",of(1.0,KG,"m" to -1,"s" to -2)); add("hPa 百帕",of(100.0,KG,"m" to -1,"s" to -2))
    add("B 字节",of(1.0,"byte" to 1)); add("KB kB",of(1e3,"byte" to 1)); add("MB 兆",of(1e6,"byte" to 1)); add("GB",of(1e9,"byte" to 1)); add("TB",of(1e12,"byte" to 1)); add("Mbps Mb/s",of(1.25e5,"byte" to 1,"s" to -1))
  }
  private val POWER = Regex("(.+?)(?:\\^?([23])|([²³]))")
  private val COUNTED = Regex("(\\d+(?:\\.\\d+)?)\\s*(.+)")

  /** What [text] stands for, such as 元/升, L/100km or kg/m². Nothing written is a plain number. Null when a part of it is unknown. */
  fun read(text: String): Quantity? {
    val written = text.trim()
    if (written.isEmpty()) return ONE
    one(written)?.let { return it }
    val parts = written.replace("每","/").replace("／","/").replace("per ","/").trim().split('/').map(String::trim)
    // 每小时 alone is one per hour.
    val factors = parts.mapIndexed { i,part -> (if (part.isEmpty() && i == 0) ONE else product(part) ?: return null).let { if (i == 0) it else it.to(-1) } }
    return factors.reduce(Quantity::times)
  }
  /** Several units together, 1000 W·h. */
  private fun product(text: String): Quantity? = text.split('·','*','×',' ').filter(String::isNotEmpty).ifEmpty { return null }.map { one(it) ?: it.toDoubleOrNull()?.let(::Quantity) ?: return null }.reduce(Quantity::times)
  private fun one(text: String): Quantity? = table[text]
    ?: COUNTED.matchEntire(text)?.let { found -> one(found.groupValues[2])?.let { Quantity(found.groupValues[1].toDouble())*it } }
    ?: POWER.matchEntire(text)?.let { found -> table[found.groupValues[1]]?.to(when (found.groupValues[2]+found.groupValues[3]) { "2","²" -> 2; else -> 3 }) }

  private val longest = table.keys.sortedByDescending(String::length)
  /** The unit that [text] begins with. Latin letters have to end there: 5 minutes is not 5 m. */
  fun opens(text: String): String? = longest.firstOrNull { unit ->
    text.startsWith(unit) && !(unit.last() in 'A'..'z' && text.getOrNull(unit.length)?.let { it in 'A'..'z' } == true)
  }
  fun closes(text: String): String? = longest.firstOrNull(text::endsWith)
}

/** Follows the units through an arithmetic expression, as JavaScript reads it. [written] is the unit a number in it was said in, if any. */
internal class Reduction(expression: String, private val hundred: Quantity, private val units: Map<String,Quantity?>, private val written: (Double) -> Quantity?) {
  /** Of what a part of the expression is. [any] is the zero, which goes with everything. No quantity otherwise: unknown. */
  class Of(val quantity: Quantity?, val any: Boolean = false)
  class Mismatch(message: String) : Exception(message)

  private val tokens = Regex("[A-Za-z_][A-Za-z0-9_]*|\\d+(?:\\.\\d+)?|[<>=!]=*|[-+*/%(),?:]").findAll(expression).map { it.value }.toList()
  private var at = 0
  private fun peek() = tokens.getOrNull(at)
  private fun take(vararg any: String): String? = peek()?.takeIf { it in any }?.also { at++ }
  private fun need(token: String) { if (take(token) == null) throw Unfit("the formula is not well formed") }

  fun result(): Of = choice().also { if (peek() != null) throw Unfit("the formula is not well formed") }

  private fun both(a: Of, b: Of, how: String): Of = when {
    a.any -> b
    b.any -> a
    a.quantity == null || b.quantity == null -> Of(null)
    a.quantity.same(b.quantity) -> a
    else -> throw Mismatch("$how takes ${a.quantity} and ${b.quantity} together")
  }
  private fun choice(): Of {
    val test = compared()
    if (take("?") == null) return test
    val yes = choice(); need(":")
    return both(yes,choice(),"? :")
  }
  private fun compared(): Of {
    var left = sum()
    while (true) { val sign = take("<",">","<=",">=","==","===","!=","!==") ?: return left; both(left,sum(),sign); left = Of(Units.ONE) }
  }
  private fun sum(): Of {
    var left = product()
    while (true) { val sign = take("+","-") ?: return left; left = both(left,product(),sign) }
  }
  private fun product(): Of {
    var left = signed()
    while (true) {
      val sign = take("*","/","%") ?: return left
      val right = signed()
      left = when {
        sign == "%" -> both(left,right,sign)
        left.any -> left
        right.any && sign == "*" -> right
        left.quantity == null || right.quantity == null -> Of(null)
        sign == "*" -> Of(left.quantity!!*right.quantity)
        else -> Of(left.quantity!!/right.quantity)
      }
    }
  }
  private fun signed(): Of = if (take("-","+") != null) signed() else value()
  private fun value(): Of {
    val token = peek() ?: throw Unfit("the formula is not well formed")
    at++
    if (token == "(") return choice().also { need(")") }
    if (token[0].isDigit()) return when (token.toDouble()) { 0.0 -> Of(Units.ONE,true); 100.0 -> Of(hundred); else -> Of(written(token.toDouble()) ?: Units.ONE) }
    if (take("(") != null) {
      val given = mutableListOf(choice())
      while (take(",") != null) given += choice()
      need(")")
      val first = given[0]
      fun turned(from: String, to: String) = both(first,Of(Units.read(from)),token).let { Of(Units.read(to)) }
      return when (token) {
        "min","max" -> given.reduce { a,b -> both(a,b,token) }
        "sqrt" -> if (first.any || first.quantity == null) first else Of(first.quantity.root() ?: throw Mismatch("sqrt of ${first.quantity}"))
        "fahrenheit" -> turned("°C","°F")
        "celsius" -> turned("°F","°C")
        else -> first
      }
    }
    if (!token[0].isLetter() && token[0] != '_') throw Unfit("the formula is not well formed")
    return Of(units[token])
  }
}
