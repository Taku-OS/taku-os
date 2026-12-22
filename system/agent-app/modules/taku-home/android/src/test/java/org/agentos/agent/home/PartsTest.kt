package org.agentos.agent.home

import kotlinx.coroutines.test.runTest
import org.agentos.agent.home.cards.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a card is made of once the two models have answered. Their answers are written here, nothing is asked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PartsTest {
  /** [values] is the schema of the source's value, [display] what the standard has no word for. */
  private fun source(id: String, values: String, display: String, args: String = """{"properties":{},"required":[]}""") =
    JSONObject().put("id",id).put("argsSchema",JSONObject(args)).put("valueSchema",JSONObject(values)).put("display",JSONObject(display))
  private val sources = listOf(
    source("device.battery","""{"title":"电池","properties":{"percent":{"title":"电量","description":"battery level"},"charging":{"title":"充电","description":"whether it is charging","oneOf":[{"const":true,"title":"充电中"}]}}}""",
      """{"fields":[{"path":"/percent","unit":"%"},{"path":"/charging"}]}"""),
    source("device.storage","""{"title":"存储空间","properties":{"free":{"title":"剩余存储","description":"free storage"}}}""","""{"fields":[{"path":"/free","unit":"GB","per":1000000000}]}"""),
    source("usage.apps","""{"title":"今天使用时长","description":"screen time per app","properties":{"apps":{"items":{"properties":{"label":{}}}}}}""","""{"rows":{"path":"/apps","name":{"path":"/label"},"detail":[],"join":"","order":"/ms","size":"/ms"}}"""),
    source("weather.current","""{"title":"天气","properties":{"temperature":{"title":"气温","description":"temperature"}}}""",
      """{"asks":{"arg":"name","missing":"没有说地点"},"about":"/place","fields":[{"path":"/temperature","unitAt":"/unit"}]}""",
      """{"properties":{"name":{"type":"string","description":"as said"},"place":{"type":"string","description":"in English"}},"required":["name","place"]}"""),
    source("memory.query","""{"title":"记忆","properties":{"title":{"title":"标题","description":"title"}}}""","""{"fields":[{"path":"/title"}]}""","""{"properties":{"id":{}},"required":["id"]}"""))

  private val inputs = mutableListOf<String>()
  private fun author(vararg replies: String) = PartsAuthor({ _,_,_ -> JSONObject() },{ CardModel { _,input -> inputs += input; replies[minOf(inputs.size,replies.size)-1] } },sources) { "/* $it */" }

  /** Everything named in [yes] is sure, every choice in [picks] certain. */
  private fun answers(vararg yes: String, picks: Map<String,String> = emptyMap(), sure: Double = .95) = Choices(JSONObject().also { all ->
    yes.forEach { all.put(it,JSONObject().put("noul",sure)); all.put(it.replace("source_","wanted_"),JSONObject().put("noul",sure)) }
    (mapOf("fits" to "all")+picks).forEach { (key,value) -> all.put(key,JSONObject().put("choice",value).put("probabilities",JSONObject().put(value,1.0))) }
  })
  private fun card(asked: Said, chosen: Choices, words: String? = null): JSONObject = author().Plan(asked,chosen).document(words?.let(::JSONObject))
  private fun card(asked: String, chosen: Choices, words: String? = null) = card(Said(asked),chosen,words)
  private fun refused(asked: String, chosen: Choices, words: String) = assertThrows(asked,Unfit::class.java) { card(asked,chosen,words) }
  private fun JSONObject.names(key: String) = getJSONObject(key).keys().asSequence().toSet()

  @Test fun digitsAreNumbersAndChineseNumeralsWhereTheyAreMarked() {
    val said = Said("跑步 12.5 公里，两组，每组二十五个，一共三百零六，泡面三分半","两组","二十五个","三百零六","三分半")
    for (n in listOf(12.5,2.0,25.0,306.0,3.5)) assertTrue("$n",said.has(n))
    for (n in listOf(4.0,7.0,300.0)) assertFalse("$n",said.has(n))
    assertTrue(Said("倒计时 1 小时 30 分").lasts(5400.0))
    assertTrue(Said("泡面三分半","三分半").lasts(210.0))
    assertTrue(Said("一小时二十分十秒","一小时二十分十秒").lasts(4810.0))
    assertTrue(Said("一个半小时","一个半小时").lasts(5400.0) && Said("半小时","半小时").lasts(1800.0) && Said("一刻钟","一刻钟").lasts(900.0))
    assertFalse(Said("泡面三分钟","三分钟").lasts(300.0))
    assertFalse("the half is part of it",Said("泡面三分半","三分半").lasts(180.0))
    for ((text,share) in mapOf("打八五折" to .85,"打八折" to .8,"涨 15%" to .15,"付两成" to .2)) assertTrue(text,Said(text,text.drop(1).trim()).has(share))
    assertTrue("the sign after the mark still counts",Said("打八五折","八五").has(.85))
    assertFalse("85 元 is no share",Said("85 元").has(.85))
    assertTrue(Said("二零二六","二零二六").has(2026.0))
    assertEquals(3,Said("今天用得最多的三个应用","三个").rows)
    assertEquals(2,Said("今天用得最多的两个应用","两个").rows)
    assertNull("一个 is grammar",Said("给我一个应用列表","一个").rows)
  }

  @Test fun ordinaryWordsAreNotNumbers() {
    for ((text,number) in mapOf("做一个十分简洁的计数器" to 10.0,"以防万一的清单" to 10001.0,"千万别忘了带伞" to 10_000_000.0,"三心二意清单" to 3.0)) {
      assertFalse(text,Said(text).has(number))
      assertEquals(text,emptyList<Double>(),Said(text).unused(JSONObject(),false))
      assertNull(text,Said(text).rows)
    }
    assertFalse("a mark that is not in the request is void",Said("计时","三分钟").lasts(180.0))
    val mixed = Said("十分简洁的十分钟倒计时","十分钟")
    assertTrue(mixed.lasts(600.0))
    val said = Said("四个人平分","四个人")
    assertEquals("marked and passed over",listOf(4.0),said.unused(JSONObject("""{"numbers":["四个人"]}"""),false))
    assertEquals(emptyList<Double>(),said.unused(JSONObject("""{"numbers":["四个人"],"n":"4"}"""),false))
  }

  @Test fun theMarksOfTheWordsReachTheChecksAndLaterEdits() {
    val down = answers("part_timer",picks=mapOf("timer_way" to "down"))
    val words = """{"title":"泡面","numbers":["三分半"],"timer":{"seconds":210}}"""
    assertTrue("03:30" in card("泡面三分半",down,words).getString("html"))
    assertTrue("a time with its unit needs no mark","常用" !in card("泡面三分半",down,"""{"title":"泡面","timer":{"seconds":210}}""").getString("html"))
    refused("泡面三分半",down,"""{"title":"泡面","numbers":["三分半"],"timer":{"seconds":180}}""")
    val later = author().Plan(Said(listOf("泡面三分半","标题改成午饭")),down,JSONObject().put("words",JSONObject(words)))
    assertTrue("03:30" in later.document(JSONObject("""{"title":"午饭","numbers":[],"timer":{"seconds":210}}""")).getString("html"))
    val list = answers("source_usage-apps",picks=mapOf("rows_order" to "largest"))
    assertFalse(author().Plan(Said("今天用得最多的 3 个应用"),list).wordy)
    assertTrue("only the author of the words can tell what 三 is here",author().Plan(Said("今天用得最多的三个应用"),list).wordy)
    assertTrue("\"most\":3" in card("今天用得最多的三个应用",list,"""{"numbers":["三个应用"]}""").getString("presentation"))
  }

  @Test fun theQuestionsComeFromThePartsAndTheDirectory() {
    val asked = author().questions
    for (part in Part.ALL) {
      assertTrue(asked.has("part_"+part.id))
      for (option in part.options) assertTrue(asked.has(part.id+"_"+option.id))
      assertTrue(part.noun in asked.getJSONObject("fits").getString("instructions"))
    }
    assertTrue(asked.has("source_device-battery") && asked.has("field_device-battery-percent") && asked.has("source_usage-apps") && asked.has("source_weather-current"))
    assertFalse("one value needs no second question",asked.has("field_device-storage-free"))
    assertFalse("nobody can be asked for its argument",asked.has("source_memory-query"))
  }

  @Test fun aCountIsWrittenOutSoThatNoValueIsCutOff() {
    val words = """{"title":"俯卧撑","tally":{"names":["俯卧撑"],"steps":[{"label":"+1","amount":1}]}}"""
    val one = mapOf("tally_many" to "one")
    val single = card("数俯卧撑",answers("part_tally",picks=one),words)
    assertEquals("medium",single.getString("size"))
    assertFalse("the library's tile has three digits and no fractions","taku-component" in single.getString("html"))
    val both = card("数俯卧撑，按错了能减",answers("part_tally","tally_minus",picks=one),words)
    assertEquals(setOf("tally_0_0","tally_0_1"),both.names("actions"))
    assertEquals("the same count with either set of buttons",single.names("initial"),both.names("initial"))
    val half = card("每按一次加 0.5 杯",answers("part_tally",picks=one),words.replace("\"amount\":1","\"amount\":0.5"))
    assertTrue("0.5" in half.getString("script"))
  }

  @Test fun aStepIsOneOrANumberOfTheRequest() {
    val one = answers("part_tally",picks=mapOf("tally_many" to "one"))
    fun words(step: Int) = """{"title":"水","tally":{"names":["水"],"steps":[{"label":"加","amount":$step}]}}"""
    assertTrue("250" in card("每按一次加 250 毫升",one,words(250)).getString("script"))
    refused("记录喝水",one,words(250))
  }

  @Test fun namedCountsKeepTheirPlaceWhenOneIsAddedOrRemoved() {
    val many = answers("part_tally",picks=mapOf("tally_many" to "several"))
    fun keys(vararg names: String) = card("计票",many,JSONObject("""{"title":"投票","tally":{"steps":[]}}""").apply { getJSONObject("tally").put("names",JSONArray(names)) }.toString()).names("initial")
    assertTrue(keys("火锅","烧烤","寿司").containsAll(keys("寿司","火锅")))
    assertEquals(3,keys("火锅","烧烤","寿司").size)
  }

  @Test fun aCountdownRunsTheTimeThatWasSaid() {
    val down = answers("part_timer",picks=mapOf("timer_way" to "down"))
    val card = card("泡面三分半",down,"""{"title":"泡面","numbers":["三分半"],"timer":{"seconds":210}}""")
    assertTrue("03:30" in card.getString("html"))
    assertEquals("medium",card.getString("size"))
    assertEquals("the length starts as what was said, so one that is asked for anew is not undone by the saved one",mapOf("timer_used" to "0","timer_since" to "0","timer_more" to "0","timer_length" to "210"),
      card.getJSONObject("initial").let { all -> all.keys().asSequence().associateWith { all.get(it).toString() } })
    refused("泡面三分半",down,"""{"title":"泡面","timer":{"seconds":180}}""")
    refused("倒计时",down,"""{"title":"倒计时","timer":{"seconds":0}}""")
    val more = answers("part_timer","timer_more",picks=mapOf("timer_way" to "down"))
    assertTrue("加 5 分钟" in card("25 分钟倒计时，能加 5 分钟",more,"""{"title":"专注","timer":{"seconds":1500,"more":300}}""").getString("html"))
    // 休息五分钟 is not something this timer does, so it is not passed over.
    refused("专注 25 分钟，休息 5 分钟",down,"""{"title":"专注","timer":{"seconds":1500}}""")
    assertTrue(card("秒表",answers("part_timer",picks=mapOf("timer_way" to "up")),"""{"title":"秒表","timer":{}}""").getString("html").contains("00:00"))
  }

  @Test fun aTimeNobodySaidIsAnAssumptionToChange() {
    val down = answers("part_timer",picks=mapOf("timer_way" to "down"))
    val card = card("番茄钟",down,"""{"title":"番茄钟","timer":{"seconds":1500}}""")
    assertTrue(card.getString("html"),listOf("25:00","常用 25 分钟，可调","减 5 分钟","加 5 分钟").all { it in card.getString("html") })
    assertEquals(setOf("timer_reset","timer_less","timer_more","timer_pause","timer_start"),card.names("actions"))
    val both = answers("part_timer","timer_more","timer_less",picks=mapOf("timer_way" to "down"))
    val said = card("25 分钟番茄钟，能加时间和减时间，每次减 1 分钟",both,"""{"title":"番茄钟","timer":{"seconds":1500,"more":0,"less":60}}""").getString("html")
    assertTrue(said,"减 1 分钟" in said && "加 5 分钟" in said && "常用" !in said)
    refused("25 分钟番茄钟",down,"""{"title":"番茄钟","timer":{"seconds":1800}}""")
    assertTrue("a step is not the length","常用 25 分钟" in card("番茄钟，每次加 5 分钟",both,"""{"title":"番茄钟","timer":{"seconds":1500,"more":300,"less":0}}""").getString("html"))
  }

  @Test fun aChecklistKeepsItsTicksByNameAndHasRoomWhenItIsOpen() {
    val fixed = card("带伞和钥匙",answers("part_checklist"),"""{"title":"出门","checklist":{"items":["伞","钥匙 <b>"]}}""")
    assertEquals("ticks save themselves",0,fixed.getJSONObject("actions").length())
    assertTrue("escaped","钥匙 &lt;b&gt;" in fixed.getString("html"))
    val open = card("购物清单，我自己加",answers("part_checklist","checklist_edit"),"""{"title":"购物","checklist":{"items":["伞"]}}""")
    assertEquals(setOf("check_add","check_clear"),open.names("actions"))
    assertTrue("the same item, the same tick",open.names("initial").containsAll(fixed.names("initial").filter { it == Part.key("check","伞") }))
    assertTrue(open.names("initial").contains(Part.key("check","伞")))
  }

  @Test fun theNumbersOfTheRequestAndOfThePhoneReachTheCalculation() {
    val words = """{"title":"还能用多久","calculation":{"inputs":[
      {"id":"left","label":"现在电量","unit":"%","from":"typed","given":""},{"id":"rate","label":"每小时耗电","unit":"%/小时","from":"typed","given":"8"},
      {"id":"unused","label":"无关","unit":"","from":"typed","given":""},{"id":"price","label":"价格","unit":"","from":"typed","given":"99"}],
      "results":[{"label":"还能用","expr":"left/rate+price*0","unit":"小时"}]}}"""
    val card = card("每小时耗电 8%，现在的电量还能用几小时",answers("part_calculation","source_device-battery","field_device-battery-percent"),words)
    val initial = card.getJSONObject("initial")
    assertEquals(mapOf(Part.key("calculation","rate") to "8",Part.key("calculation","price") to "99"),initial.keys().asSequence().associateWith(initial::get))
    assertTrue("the reading is bound although the words asked for it","\"source\":\"device_battery\"" in card.getString("script"))
    assertEquals(setOf("device_battery"),card.names("needs"))
    assertEquals("only the number nobody said is an assumption",listOf("价格"),Regex("<span>([^<]*) <em id=\"[^\"]*\">假设，可改</em>").findAll(card.getString("html")).map { it.groupValues[1] }.toList())
    assertTrue("\"as\":\"99\"" in card.getString("script"))
    assertFalse("无关" in card.getString("html"))
    refused("算一下",answers("part_calculation"),"""{"title":"x","calculation":{"inputs":[],"results":[{"label":"x","expr":"a+1","unit":""}]}}""")
  }

  @Test fun aCalculationNeverStartsFromANumberNobodySaid() {
    val chosen = answers("part_calculation")
    fun words(expr: String, unit: String = "%") = """{"title":"x","calculation":{"inputs":[{"id":"rate","label":"耗电","unit":"%","from":"typed","given":"8"}],"results":[{"label":"还能用","expr":"$expr","unit":"$unit"}]}}"""
    for (bad in listOf("4000 * rate","rate * 7.2","rate * 30","rate * 500","rate * 60","rate * 1000","rate * 1.8 + 32","rate - 1","rate * 2","max(rate, 5)")) {
      refused("每小时耗电 8%",chosen,words(bad))
      assertNotNull(bad,author().Plan(Said("每小时耗电 8%"),chosen).left(JSONObject(words(bad))))
    }
    for ((good,unit) in listOf("rate / 100" to "","rate * (100 - 8) / 100" to "%","rate * (1 - 8 / 100)" to "%","round(rate / 100, 2)" to "","rate > 0 ? rate : 0" to "%"))
      assertTrue(good,"result-0" in card("每小时耗电 8%",chosen,words(good,unit)).getString("html"))
  }

  @Test fun aConversionIsWrittenByItsValueAndAHundredNeedsAShare() {
    assertEquals("n/1000*3600",Calculation.formula("n/milliliters_per_liter*seconds_per_hour"))
    fun words(expr: String, unit: String) = JSONObject("""{"inputs":[{"id":"a","label":"a","unit":"$unit","from":"typed","given":""}],"results":[{"label":"b","expr":"$expr","unit":""}]}""")
    assertEquals(emptyList<String>(),Calculation.invented(words("100 - a","%"),Said("算")))
    assertEquals(listOf("100"),Calculation.invented(words("100 - a","元"),Said("算")))
    assertEquals(emptyList<String>(),Calculation.invented(words("100 - a","元"),Said("100 元")))
  }

  @Test fun unitsAreReadWithTheirScale() {
    fun same(a: String, b: String) = assertTrue("$a = $b",Units.read(a)!!.same(Units.read(b)!!))
    for ((a,b) in listOf("元/升" to "块/L","km/h" to "公里/小时","公里每小时" to "km/h","L/100km" to "升/100公里","kg/m²" to "公斤/平方米","kg/m^2" to "kg/m2","斤" to "500g","kWh" to "1000 W·h","杯/天" to "/天","元/kg" to "元/公斤","" to "人","mAh·V" to "0.001 Wh")) same(a,b)
    for (unknown in listOf("分","度","格","元/格","m/","km·foo")) assertNull(unknown,Units.read(unknown))
    for ((a,b) in listOf("元" to "$","°C" to "°F","km" to "km/h","天" to "月","分钟" to "小时")) assertFalse("$a $b",Units.read(a)!!.same(Units.read(b)!!))
  }

  @Test fun aFormulaIsRefusedWhenItsUnitsDoNotComeToTheResult() {
    fun check(result: String, expr: String, vararg inputs: Pair<String,String>): Pair<String?,List<String>> {
      val open = mutableListOf<String>()
      val words = JSONObject().put("inputs",org.json.JSONArray(inputs.map { (id,unit) -> JSONObject().put("id",id).put("label",id).put("unit",unit).put("from","typed").put("given","") }))
        .put("results",org.json.JSONArray().put(JSONObject().put("label","r").put("expr",expr).put("unit",result)))
      return Calculation.mismatch(words,Said("算"),emptyList(),open) to open
    }
    fun good(result: String, expr: String, vararg inputs: Pair<String,String>) = assertEquals("$expr $result",null to emptyList<String>(),check(result,expr,*inputs))
    fun bad(result: String, expr: String, vararg inputs: Pair<String,String>) = assertNotNull("$expr $result",check(result,expr,*inputs).first)
    good("元","d/100*use*price","d" to "km","use" to "L/100km","price" to "元/L")
    good("元","d*use*price","d" to "km","use" to "L/km","price" to "元/升")
    bad("元","d*price","d" to "km","price" to "元/L")
    bad("元","d*use*price","d" to "km","use" to "L/100km","price" to "元/L")
    good("km","v*t/minutes_per_hour","v" to "km/h","t" to "分钟")
    bad("km","v*t","v" to "km/h","t" to "分钟")
    good("","w/(h/100*h/100)*0","w" to "kg","h" to "cm")
    good("kg/m²","w/(h/100*h/100)","w" to "公斤","h" to "cm")
    bad("kg/m²","w/(h*h)","w" to "kg","h" to "cm")
    good("元","a*(1+t/100)/n","a" to "块","t" to "%","n" to "人")
    good("元","a*(100-t)/100","a" to "块","t" to "%")
    bad("元","a*(1+t)","a" to "块","t" to "%")
    good("%","a/b*100","a" to "页","b" to "页")
    good("°F","fahrenheit(c)","c" to "°C"); bad("°F","c*2","c" to "°C"); bad("°C","fahrenheit(c)","c" to "°C")
    good("小时","max(a-b,0)","a" to "h","b" to "小时"); bad("h","a+b","a" to "h","b" to "分钟"); good("h","a>b ? a-b : 0","a" to "h","b" to "h")
    good("元","a*yuan_per_wan","a" to "万元"); good("斤","a*jin_per_kilogram","a" to "公斤"); bad("元","a*r","a" to "美元","r" to ""); good("元","a*r","a" to "美元","r" to "元/美元")
    good("m","sqrt(a*a+b*b)","a" to "m","b" to "米"); bad("m","sqrt(a)","a" to "m")
    assertEquals("an unknown unit is said and not judged",null to listOf("r"),check("分","a*2","a" to "分"))
    assertEquals(null to listOf("r"),check("元","a*b","a" to "格","b" to "元"))
    for (broken in listOf("a+","(a","a b","a ? a","min(a","*a")) assertThrows(broken,Unfit::class.java) { check("","$broken","a" to "") }
  }

  @Test fun aNumberFitsOnlyTheUnitItWasSaidIn() {
    fun fits(text: String, number: Double, unit: String) = Said(text,Part.write(number),"八五折").fits(number,unit)
    for ((text,number,unit) in listOf(Triple("油价改成七块八",7.8,"元"),Triple("每升油七块八",7.8,"元/升"),Triple("7.8 元/升",7.8,"元/L"),Triple("跑步机每小时八公里",8.0,"km/h"),Triple("时速八十公里",80.0,"km/h"),
      Triple("四十五分钟",45.0,"min"),Triple("两个小时",2.0,"h"),Triple("一个半小时",1.5,"小时"),Triple("三个人",3.0,""),Triple("3万公里",30000.0,"km"),Triple("3万块",3.0,"万元"),Triple("打八五折",.85,""),Triple("耗电 8%",8.0,"%"),
      Triple("每小时耗电 8%",8.0,"%/小时"),Triple("时薪五十块",50.0,"元/h"),Triple("${'$'}20 一份",20.0,"美元/份"),Triple("8 公里每小时",8.0,"km/h"))) assertEquals(text,true,fits(text,number,unit))
    for ((text,number,unit) in listOf(Triple("油价改成七块八",7.8,"元/公里"),Triple("油价改成七块八",7.8,"元/升"),Triple("四十五分钟",45.0,"小时"),Triple("开车 300 公里",300.0,"km/h"),Triple("20 美元",20.0,"元"))) assertEquals(text+unit,false,fits(text,number,unit))
    for ((text,number,unit) in listOf(Triple("价格 99",99.0,"元"),Triple("8 格",8.0,"元"),Triple("8 块",8.0,"格"))) assertNull(text,fits(text,number,unit))
  }

  /** The live run of 22 December: a price per kilometre stood in for price and consumption, and 七块八 went into it. */
  @Test fun aPriceIsNotPutInARateItWasNotSaidIn() {
    val chosen = answers("part_calculation")
    fun words(price: String) = JSONObject("""{"numbers":["300 公里","七块八"],"title":"油费","calculation":{"inputs":[{"id":"distance","label":"距离","unit":"公里","from":"typed","given":"300"},
      {"id":"price","label":"单价","unit":"$price","from":"typed","given":"7.8"}],"results":[{"label":"油费","expr":"distance * price","unit":"元"}]}}""")
    val plan = author().Plan(Said(listOf("开车三百公里，油费大概多少钱","油价改成七块八")),chosen)
    val left = plan.left(words("元/公里"))!!
    assertTrue(left,"七块八" in left && "元/公里" in left)
    assertNull("asked once, then the card asks",plan.left(words("元/公里"),last=true))
    val card = plan.document(words("元/公里"))
    assertEquals("",card.getJSONObject("initial").getString(Part.key("calculation","price")))
    assertTrue("你说的 七块八 和 元/公里 单位对不上，请填" in card.getString("html"))
    assertTrue("the line goes once something is typed","\"as\":\"\"" in card.getString("script"))
    // Without the consumption the units show it, on a new card as on a change.
    assertTrue(plan.left(words("元/升"),last=true)!!.contains("did not come to"))
    assertThrows(Unfit::class.java) { plan.document(words("元/升")) }
  }

  @Test fun anUnknownUnitIsNamedOnTheCard() {
    val card = card("一格 5 分，走了 3 格",answers("part_calculation"),"""{"title":"分","calculation":{"inputs":[{"id":"n","label":"格数","unit":"格","from":"typed","given":"3"},{"id":"p","label":"每格","unit":"分/格","from":"typed","given":"5"}],"results":[{"label":"得分","expr":"n*p","unit":"分"}]}}""")
    assertTrue("单位未核对：得分" in card.getString("html"))
  }

  @Test fun aNumberInATextThatNobodySaidIsReported() {
    val said = Said("每按一次加 250 毫升")
    fun claimed(title: String) = said.claimed(JSONObject("""{"title":"$title","numbers":["9"],"calculation":{"results":[{"label":"第 1 天","expr":"7","unit":"m3"}]}}"""))
    assertEquals(emptyList<String>(),claimed("喝水 250"))
    assertEquals(listOf("2000"),claimed("喝水 目标 2000"))
    assertTrue(author().Plan(said,answers("part_tally",picks=mapOf("tally_many" to "one"))).left(JSONObject("""{"title":"目标 2000","tally":{"names":["水"],"steps":[{"label":"+250","amount":250}]}}"""))!!.contains("2000"))
  }

  @Test fun aSpokenNumberIsKnownWhenTheAuthorWritesItInDigits() {
    fun has(text: String, number: Double, vararg marks: String) = Said(text,*marks).has(number)
    for ((text,mark,value) in listOf(Triple("三个人平分四百五十块","450块",450.0),Triple("三个人平分四百五十块","3",3.0),Triple("三个人平分","3人",3.0),
      Triple("跑步机每小时八公里","8公里",8.0),Triple("油价改成七块八","7块八",7.8),Triple("油价改成七块八","7.8",7.8),Triple("油价 7块8","",7.8),Triple("一瓶三点五升","3.5",3.5),
      Triple("一共一百五","150",150.0),Triple("一共一百零五","105",105.0),Triple("一万二","一万二",12000.0),Triple("两千三","2300",2300.0))) assertTrue(text,has(text,value,mark))
    assertFalse("another unit",has("三个人平分四百五十块",450.0,"450公里"))
    assertFalse("一 alone is grammar",has("算一下",1.0,"1"))
    assertFalse("not said",has("开车三百公里",7.8,"7.8"))
    assertEquals(listOf(5.0),Said("三点五十分 5","三点五十分 5").unused(JSONObject("""{"a":[3,50]}"""),false))
    val words = """{"numbers":["450块"],"title":"平分","calculation":{"inputs":[{"id":"a","label":"总额","unit":"块","from":"typed","given":"450"},{"id":"n","label":"人数","unit":"人","from":"typed","given":"3"},
      {"id":"t","label":"小费","unit":"%","from":"typed","given":"10"}],"results":[{"label":"每人","expr":"a*(1+t/100)/n","unit":"块"}]}}"""
    assertEquals(listOf("小费"),Regex("<span>([^<]*) <em").findAll(card("三个人平分四百五十块，加上小费",answers("part_calculation"),words).getString("html")).map { it.groupValues[1] }.toList())
  }

  @Test fun aListThatIsAddedToByHandStaysSoWhenItIsChanged() {
    fun words(vararg items: String) = JSONObject().put("title","行李").put("checklist",JSONObject().put("items",org.json.JSONArray(items.toList())))
    val first = author().Plan(Said("行李：护照"),answers("part_checklist","checklist_edit"))
    val made = first.made(words("护照"))
    val said = Said(listOf("行李：护照","加上牙刷"))
    val next = author().Plan(said,answers("part_checklist"),made)
    assertTrue("check_add" in next.document(words("护照","牙刷")).getString("html"))
    assertTrue("and through the change after that","check_add" in author().Plan(said,answers("part_checklist"),next.made(words("护照","牙刷"))).document(words("护照")).getString("html"))
    val plain = author().Plan(Said("行李：护照"),answers("part_checklist")).made(words("护照"))
    assertFalse("check_add" in author().Plan(said,answers("part_checklist"),plain).document(words("护照")).getString("html"))
  }

  @Test fun aSourceAskedForInGeneralShowsItsMainValues() {
    val weather = PartsAuthor({ _,_,_ -> JSONObject() },{ CardModel { _,_ -> "" } },listOf(source("w","""{"title":"天气","properties":{
      "t":{"title":"气温","description":"t"},"c":{"title":"状况","description":"c"},"h":{"title":"最高","description":"h"}}}""","""{"main":["/t","/c"],"fields":[{"path":"/t"},{"path":"/c"},{"path":"/h"}]}"""))) { "" }
    fun shown(vararg yes: String) = weather.Plan(Said("天气"),answers("source_w",*yes)).document(null).getString("html").let { html -> listOf("气温","状况","最高").filter { it in html } }
    assertEquals(listOf("气温","状况"),shown("field_w-c"))
    assertEquals(listOf("最高"),shown("field_w-h","named_w-h"))
  }

  @Test fun aNumberThatWasLeftOutIsAskedForByName() = runTest {
    val author = author("""{"title":"AA","numbers":["四个人"],"calculation":{"inputs":[{"id":"n","label":"人数","unit":"","from":"typed","given":"4"}],"results":[]}}""")
    val plan = author.Plan(Said("四个人平分 368 元"),answers("part_calculation"))
    val left = plan.left(checkNotNull(plan.words(JSONObject())))
    assertTrue(left,left!!.contains("368") && !left.contains("4"))
    plan.words(JSONObject(),left)
    assertTrue(inputs.last().endsWith(left))
    val timer = author.Plan(Said("1 小时 20 分倒计时"),answers("part_timer",picks=mapOf("timer_way" to "down")))
    assertNull(timer.left(JSONObject("""{"title":"倒计时","timer":{"seconds":4800}}""")))
  }

  @Test fun ofSeveralPartsEachHasToBeSure() {
    val words = """{"title":"水","tally":{"names":["水"],"steps":[{"label":"+250","amount":250}]}}"""
    val chosen = Choices(JSONObject("""{"part_tally":{"noul":0.95},"part_calculation":{"noul":0.6},"tally_many":{"choice":"one"},"fits":{"choice":"all"}}"""))
    assertFalse("calculation" in card("每按一次加 250 毫升",chosen,words).getString("html"))
    assertTrue("result-0" !in card("每按一次加 250 毫升",chosen,words).getString("html"))
  }

  @Test fun aCalculationThatOnlyRepeatsTheCountIsLeftOut() {
    val chosen = answers("part_tally","part_calculation",picks=mapOf("tally_many" to "one"))
    fun words(expr: String) = """{"title":"水","tally":{"names":["水"],"steps":[{"label":"+250","amount":250}]},"calculation":{"inputs":[{"id":"n","label":"","unit":"毫升","from":"count","given":""}],"results":[{"label":"总量","expr":"$expr","unit":"升"}]}}"""
    val card = card("每按一次加 250 毫升",chosen,words("n"))
    assertFalse("result-0" in card.getString("html"))
    assertEquals("the count is all there is then","medium",card.getString("size"))
    assertTrue("result-0" in card("每按一次加 250 毫升",chosen,words("n / milliliters_per_liter")).getString("html"))
  }

  @Test fun aPartTheWordsLeaveEmptyWasNotAskedFor() {
    val both = answers("part_calculation","part_timer","timer_more",picks=mapOf("timer_way" to "down"),sure=.75)
    val card = card("30 元能喝几杯 8 元的咖啡",both,"""{"title":"咖啡","timer":{"seconds":0,"more":0},"calculation":{"inputs":[
      {"id":"money","label":"钱","unit":"元","from":"typed","given":"30"},{"id":"cup","label":"一杯","unit":"元","from":"typed","given":"8"}],"results":[{"label":"能喝","expr":"floor(money/cup)","unit":"杯"}]}}""")
    assertFalse("timer" in card.getString("html"))
    assertTrue("a button nobody gave a time for has a usual one","加 1 分钟" in card("泡面三分半",answers("part_timer","timer_more",picks=mapOf("timer_way" to "down")),"""{"title":"泡面","numbers":["三分半"],"timer":{"seconds":210,"more":0}}""").getString("html"))
  }

  @Test fun aReadingAloneIsASquareAndSeveralAreNot() {
    val one = card("电量",answers("source_device-battery","field_device-battery-percent"))
    assertEquals("medium",one.getString("size"))
    assertTrue("part-ring" in one.getString("html"))
    assertEquals("nothing is left to write",false,author().Plan(Said("电量"),answers("source_device-battery","field_device-battery-percent")).wordy)
    assertEquals("large",card("电量和存储",answers("source_device-battery","field_device-battery-percent","source_device-storage")).getString("size"))
    val list = card("用得最多的 3 个应用",answers("source_usage-apps",picks=mapOf("rows_order" to "largest")))
    assertTrue(list.getString("presentation").contains("\"most\":3"))
    assertTrue("a single entry",card("用得最多的应用",answers("source_usage-apps","rows_one")).getString("presentation").contains("\"most\":1"))
  }

  @Test fun aCertainPartWithoutWordsIsAskedForAgainAndNeverLeftOutQuietly() {
    val chosen = answers("part_calculation","source_device-battery","field_device-battery-percent")
    val empty = """{"title":"x","calculation":{"inputs":[{"id":"rate","label":"耗电","unit":"","from":"typed","given":"8"}],"results":[]}}"""
    val plan = author().Plan(Said("每小时耗电 8%，还能撑几小时"),chosen)
    assertTrue(plan.left(JSONObject(empty))!!.contains("calculation"))
    refused("每小时耗电 8%，还能撑几小时",chosen,empty)
    val direct = """{"title":"x","calculation":{"inputs":[{"id":"rate","label":"耗电","unit":"%/h","from":"typed","given":"8"}],"results":[{"label":"还能用","expr":"device_battery_percent / rate","unit":"小时"}]}}"""
    assertTrue("\"source\":\"device_battery\"" in card("每小时耗电 8%，还能撑几小时",chosen,direct).getString("script"))
  }

  @Test fun besideOtherPartsAReadingHasToBeSurer() {
    val unsure = answers("part_tally","source_device-storage",picks=mapOf("tally_many" to "one"),sure=.6)
    val words = """{"title":"计数","tally":{"names":["计数"],"steps":[]}}"""
    assertEquals(0,card("计数",unsure,words).getJSONObject("needs").length())
    val charge = card("手机电量",answers("source_device-battery","field_device-battery-percent","field_device-battery-charging",sure=.6)).getString("html")
    assertEquals("of several unsure values only the likeliest",1,Regex("part-reading ").findAll(charge.replace("part-reading\"","part-reading ")).count())
    val helper = Choices(JSONObject("""{"source_usage-apps":{"noul":0.95},"wanted_usage-apps":{"noul":0.9},"source_device-storage":{"noul":0.95},"wanted_device-storage":{"noul":0.2},"fits":{"choice":"all"}}"""))
    assertEquals("only what is wanted itself",setOf("usage_apps"),card("今天用了多久",helper).names("needs"))
    assertEquals(1,card("剩余空间",answers("source_device-storage",sure=.6)).getJSONObject("needs").length())
  }

  @Test fun weatherWithoutAPlaceSaysSoAndBindsNothing() {
    val chosen = answers("source_weather-current")
    fun words(name: String, place: String) = """{"title":"天气","weather_current":{"name":"$name","place":"$place"}}"""
    for (guess in listOf(words("",""),words("上海","Shanghai, China"),words("","Shanghai, China"))) {
      val card = card("今天天气怎么样",chosen,guess)
      assertEquals(guess,0,card.getJSONObject("needs").length())
      assertEquals("没有说地点",card.getJSONArray("unmet").getJSONObject(0).getString("reason"))
      assertTrue("没有说地点" in card.getString("html"))
      assertFalse("上海" in card.getString("html"))
    }
    val named = card("上海天气怎么样",chosen,words("上海","Shanghai, China"))
    val args = named.getJSONObject("needs").getJSONObject("weather_current").getJSONObject("args")
    assertEquals("the source finds the place, no model says where it is",listOf("上海","Shanghai, China"),listOf(args.getString("name"),args.getString("place")))
    assertEquals(2,args.length())
    assertTrue("the name is what the source says it found","\"about\":\"/place\"" in named.getString("presentation").replace("\\/","/"))
    assertEquals(0,named.getJSONArray("unmet").length())
    val blank = words("上海","")
    assertTrue("a place that was named is never said to be missing",author().Plan(Said("上海天气怎么样"),chosen).left(JSONObject(blank))!!.contains("上海"))
    refused("上海天气怎么样",chosen,blank)
    val later = card(Said(listOf("今天天气怎么样","是上海")),chosen,words("上海","Shanghai, China"))
    assertEquals("the place may come with a later request",1,later.getJSONObject("needs").length())
  }

  @Test fun aWishThePartsCannotMeetSendsTheWholeRequestOn() {
    fun fits(all: Double, gap: Double) = Choices(JSONObject("""{"part_tally":{"noul":0.95},"tally_many":{"choice":"one"},"fits":{"choice":"${if (all > gap) "all" else "gap"}","probabilities":{"all":$all,"gap":$gap,"other":${1-all-gap}}}}"""))
    assertThrows("likely enough for all, likelier for a gap",Unfit::class.java) { author().Plan(Said("计数，背景放星空"),fits(.45,.5)) }
    author().Plan(Said("计数"),fits(.5,.45))
    author().Plan(Said("计数"),fits(.38,.32))
  }

  @Test fun aFormulaIsArithmeticAndNothingElse() {
    assertEquals("a*b/(1-c)",Calculation.formula("a×b÷（1−c）"))
    assertEquals("max(a, 0) >= 10.5 ? a : b % 7",Calculation.formula(" max(a, 0) >= 10.5 ? a : b % 7 "))
    for (bad in listOf("a.b","a = 1","a => 1","'a'","`a`","a // b","a /* b */","a; b","[a]","{a}","a++","1e5","0x10","\\u0061","a && b"))
      assertThrows(bad,Unfit::class.java) { Calculation.formula(bad) }
    assertThrows(Unfit::class.java) { Calculation.formula("a".repeat(5000)+"!!!") }
    val chosen = answers("part_calculation")
    fun words(expr: String) = """{"title":"x","calculation":{"inputs":[{"id":"n","label":"数","unit":"小时","from":"typed","given":""}],"results":[{"label":"x","expr":"$expr","unit":"天"}]}}"""
    assertTrue("value:({n}) => floor(n/24)}" in card("算一下",chosen,words("floor(n/hours_per_day)")).getString("script"))
    for (bad in listOf("alert(n)","n + window","n(constructor)")) refused("算一下",chosen,words(bad))
  }

  @Test fun whatThePartsDoNotCoverIsRefused() {
    for (fit in listOf("gap","other")) assertThrows(Unfit::class.java) { author().Plan(Said("画一只猫"),answers("part_tally",picks=mapOf("fits" to fit))) }
    assertThrows(Unfit::class.java) { author().Plan(Said("你好"),answers()) }
    assertFalse(Said("a counter").readable)
  }

  @Test fun aChangeIsMadeFromAllThatWasAsked() = runTest {
    val before = JSONObject("""{"title":"水","tally":{"names":["水"],"steps":[{"label":"+250","amount":250}]}}""")
    val said = Said(listOf("每按一次加 250 毫升","再加一个 500 的按钮"))
    val author = author("""{"title":"水","tally":{"names":["水"],"steps":[{"label":"+250","amount":250},{"label":"+500","amount":500}]}}""")
    val plan = author.Plan(said,answers("part_tally",picks=mapOf("tally_many" to "one")),JSONObject().put("words",before))
    val doc = plan.document(plan.words(JSONObject()))
    assertTrue(inputs.single().let { "再加一个 500" in it && "\"amount\":250" in it })
    assertFalse("the record goes beside the document",doc.has(PartsAuthor.MADE))
    assertEquals(said.asked,plan.made(null).getJSONArray("asked").let { all -> List(all.length()) { all.getString(it) } })
    assertEquals(setOf(Tally.ONLY),doc.names("initial"))
  }
}
