package org.agentos.agent.home

import org.agentos.agent.home.cards.CardBehaviour
import org.agentos.agent.home.cards.CardCheck
import org.agentos.agent.home.cards.CardState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.floor
import kotlin.random.Random

class CardBehaviourTest {
  private val utc = TimeZone.getTimeZone("UTC")
  /** 19:30:00 on a fixed day, so `{"until":"21:00"}` is ninety minutes away as in the prototype's traces. */
  private val t0 = Calendar.getInstance(utc).apply { clear(); set(2026, Calendar.DECEMBER, 21, 19, 30, 0) }.timeInMillis

  private fun state(json: String, saved: JSONObject? = null, now: Long = t0) = CardState(JSONObject(json), saved, now, utc)
  private fun steps(json: String) = JSONArray(json)
  private fun card(name: String) = JSONObject(File("src/test/resources/cards/$name.json").readText())
  private fun trace(name: String) = CardCheck.trace(card(name).also { CardBehaviour.repair(it) }, t0, utc).lines()
  private fun ui(s: CardState, now: Long = t0) = s.snapshot(now).getJSONObject("ui")
  private fun assertHas(problems: List<String>, part: String) = assertTrue("$part in $problems", problems.any { it.contains(part) })

  private val inc = """[{"set":"/ui/count","to":{"${'$'}add":[{"${'$'}state":"/ui/count"},1]}}]"""

  @Test fun counterAddsAndStaysWhole() {
    val s = state("""{"ui":{"count":0}}""")
    assertTrue(s.act(steps(inc), t0))
    assertTrue(s.act(steps(inc), t0))
    assertEquals(2, ui(s).get("count"))
    assertTrue(s.snapshot(t0).toString().contains("\"count\":2}"))
    assertTrue(s.saved(t0).toString().contains("\"count\":2}"))
    assertFalse("unknown steps are skipped", s.act(steps("""[{"toggle":"/ui/count"},7,{"set":"/elsewhere","to":1}]"""), t0))
    assertFalse("same value is no change", s.act(steps("""[{"set":"/ui/count","to":2}]"""), t0))
    assertNull(s.nextTick(t0))
  }

  @Test fun emptyStateIsAnEmptySnapshot() {
    assertEquals("{}", CardState(JSONObject(), null, t0).snapshot(t0).toString())
  }

  @Test fun derivedValuesFollowAndChain() {
    val s = state("""{"ui":{"count":0,
      "progress":{"${'$'}min":[1,{"${'$'}div":[{"${'$'}state":"/ui/count"},8]}]},
      "percent":{"${'$'}round":[{"${'$'}mul":[{"${'$'}state":"/ui/progress"},100]},0]},
      "twice":{"${'$'}mul":[{"${'$'}state":"/ui/percent"},2]},
      "label":{"${'$'}if":[{"${'$'}gt":[{"${'$'}state":"/ui/twice"},40]},"lots","few"]},
      "share":{"${'$'}round":[{"${'$'}div":[99,4]},2]}, "none":{"${'$'}div":[5,0]}}}""")
    assertEquals(0, ui(s).get("progress"))
    assertEquals("few", ui(s).get("label"))
    assertEquals(24.75, ui(s).getDouble("share"), 0.0)
    assertEquals("division by zero is 0", 0, ui(s).get("none"))
    s.act(steps(inc), t0); s.act(steps(inc), t0)
    assertEquals(0.25, ui(s).getDouble("progress"), 0.0)
    assertEquals(25, ui(s).get("percent"))
    assertEquals("lots", ui(s).get("label"))
    assertFalse("a derived value is never written", s.act(steps("""[{"set":"/ui/progress","to":1}]"""), t0))
    assertFalse(s.saved(t0).getJSONObject("ui").has("progress"))
    repeat(10) { s.act(steps(inc), t0) }
    assertEquals(1, ui(s).get("progress"))
  }

  @Test fun randomAndPickUseTheGivenRandom() {
    val names = listOf("小明", "小華", "小美", "阿強", "阿珍")
    val s = state("""{"ui":{"number":"—","winner":null,"box":"","names":["小明","小華","小美","阿強","阿珍"]}}""")
    val draw = steps("""[{"set":"/ui/number","to":{"${'$'}random":[1,50]}},
      {"set":"/ui/winner","to":{"${'$'}pick":{"${'$'}state":"/ui/names"}}},
      {"set":"/ui/box","to":{"${'$'}pick":[["紅盒","金盒","銀盒"]]}}]""")
    val expected = Random(7)
    val random = Random(7)
    repeat(20) {
      s.act(draw, t0, random)
      assertEquals(floor(1 + expected.nextDouble() * 50).toInt(), ui(s).get("number"))
      assertEquals(names[(expected.nextDouble() * 5).toInt()], ui(s).get("winner"))
      assertEquals(listOf("紅盒", "金盒", "銀盒")[(expected.nextDouble() * 3).toInt()], ui(s).get("box"))
    }
    s.act(steps("""[{"set":"/ui/winner","to":{"${'$'}pick":{"${'$'}state":"/ui/nobody"}}}]"""), t0)
    assertTrue(ui(s).isNull("winner"))
  }

  @Test fun queueStepsThroughAndWraps() {
    val s = state("""{"ui":{"index":0,"songs":["平安夜","鈴兒響叮噹","聖誕快樂"],
      "current":{"${'$'}at":[{"${'$'}state":"/ui/songs"},{"${'$'}state":"/ui/index"}]},
      "wrapped":{"${'$'}at":[[["a","b","c"]],{"${'$'}state":"/ui/index"}]},
      "total":{"${'$'}length":{"${'$'}state":"/ui/songs"}}, "also":{"${'$'}length":[["a","b"]]}}}""")
    val next = steps("""[{"set":"/ui/index","to":{"${'$'}mod":[{"${'$'}add":[{"${'$'}state":"/ui/index"},1]},{"${'$'}length":{"${'$'}state":"/ui/songs"}}]}}]""")
    assertEquals("平安夜", ui(s).get("current"))
    assertEquals(3, ui(s).get("total"))
    assertEquals(2, ui(s).get("also"))
    s.act(next, t0)
    assertEquals("鈴兒響叮噹", ui(s).get("current"))
    assertEquals("b", ui(s).get("wrapped"))
    s.act(next, t0); s.act(next, t0)
    assertEquals(0, ui(s).get("index"))
    assertEquals("平安夜", ui(s).get("current"))
  }

  private val timerCard = """{"ui":{"timer":{"seconds":1500},"share":{"${'$'}div":[{"${'$'}state":"/ui/timer/left"},{"${'$'}state":"/ui/timer/total"}]}}}"""
  private fun run(what: String) = steps("""[{"timer":"/ui/timer","run":"$what"}]""")

  @Test fun timerStartsPausesAndResets() {
    val s = state(timerCard)
    val first = ui(s).getJSONObject("timer")
    assertEquals(setOf("total", "left", "running", "clock"), first.keys().asSequence().toSet())
    assertEquals(1500, first.get("total")); assertEquals(1500, first.get("left")); assertEquals(false, first.get("running")); assertEquals("25:00", first.get("clock"))
    assertNull(s.nextTick(t0))

    assertTrue(s.act(run("start"), t0))
    assertFalse("starting twice changes nothing", s.act(run("start"), t0))
    assertEquals(1000L, s.nextTick(t0))
    assertEquals(600L, s.nextTick(t0 + 2400))
    val later = ui(s, t0 + 3000).getJSONObject("timer")
    assertEquals(1497, later.get("left")); assertEquals("24:57", later.get("clock")); assertEquals(true, later.get("running"))
    assertEquals("a derived value follows the timer", 1497.0 / 1500, ui(s, t0 + 3000).getDouble("share"), 1e-9)

    assertTrue(s.act(run("pause"), t0 + 3000))
    assertEquals("24:57", ui(s, t0 + 60_000).getJSONObject("timer").get("clock"))
    assertNull(s.nextTick(t0 + 60_000))
    assertTrue(s.act(run("reset"), t0 + 60_000))
    assertEquals("25:00", ui(s, t0 + 60_000).getJSONObject("timer").get("clock"))
    assertEquals(false, ui(s, t0 + 60_000).getJSONObject("timer").get("running"))
  }

  @Test fun timerKeepsRunningAcrossSaveAndStopsAtZero() {
    val s = state(timerCard)
    s.act(run("start"), t0)
    val saved = JSONObject(s.saved(t0 + 3000).toString())
    val kept = saved.getJSONObject("ui").getJSONObject("timer")
    assertEquals(1500, kept.get("total")); assertEquals(1497, kept.get("left")); assertEquals(true, kept.get("running"))
    assertEquals(t0 + 1_500_000, kept.getLong("endsAt"))

    val resumed = state(timerCard, saved, t0 + 10_000)
    assertEquals(1490, ui(resumed, t0 + 10_000).getJSONObject("timer").get("left"))
    assertEquals(true, ui(resumed, t0 + 10_000).getJSONObject("timer").get("running"))

    val done = ui(resumed, t0 + 1_500_000).getJSONObject("timer")
    assertEquals(0, done.get("left")); assertEquals(false, done.get("running")); assertEquals("00:00", done.get("clock"))
    assertNull(resumed.nextTick(t0 + 1_500_000))
    val after = resumed.saved(t0 + 1_600_000).getJSONObject("ui").getJSONObject("timer")
    assertFalse(after.has("endsAt")); assertEquals(0, after.get("left"))
    assertFalse("nothing left to start", resumed.act(run("start"), t0 + 1_600_000))

    val longGone = state(timerCard, saved, t0 + 9_000_000)
    assertEquals(false, ui(longGone, t0 + 9_000_000).getJSONObject("timer").get("running"))
    assertEquals(0, ui(longGone, t0 + 9_000_000).getJSONObject("timer").get("left"))

    s.act(run("pause"), t0 + 5000)
    val paused = state(timerCard, s.saved(t0 + 5000), t0 + 90_000)
    assertEquals(1495, ui(paused, t0 + 90_000).getJSONObject("timer").get("left"))
  }

  @Test fun settingTimerFieldsActsLikeTimerSteps() {
    val s = state("""{"ui":{"timer":{"seconds":30,"running":false}}}""")
    assertTrue(s.act(steps("""[{"set":"/ui/timer/running","to":true},{"timer":"/ui/timer/seconds","run":"start"}]"""), t0))
    assertEquals("00:27", ui(s, t0 + 3000).getJSONObject("timer").get("clock"))
    s.act(steps("""[{"set":"/ui/timer/running","to":false}]"""), t0 + 3000)
    assertEquals(27, ui(s, t0 + 9000).getJSONObject("timer").get("left"))
    s.act(steps("""[{"set":"/ui/timer/left","to":10},{"set":"/ui/timer/running","to":true}]"""), t0 + 9000)
    assertEquals(8, ui(s, t0 + 11_000).getJSONObject("timer").get("left"))
    s.act(steps("""[{"set":"/ui/timer/seconds","to":3700}]"""), t0 + 11_000)
    val t = ui(s, t0 + 20_000).getJSONObject("timer")
    assertEquals(3700, t.get("total")); assertEquals(3700, t.get("left")); assertEquals(false, t.get("running")); assertEquals("1:01:40", t.get("clock"))
    assertFalse(s.act(steps("""[{"set":"/ui/timer/clock","to":"x"},{"set":"/ui/timer","to":5}]"""), t0 + 20_000))
  }

  @Test fun untilCountsDownToAClockTimeByItself() {
    val authored = """{"ui":{"timer":{"until":"21:00"}}}"""
    val s = state(authored)
    val first = ui(s).getJSONObject("timer")
    assertEquals(5400, first.get("total")); assertEquals(true, first.get("running")); assertEquals("1:30:00", first.get("clock"))
    assertEquals("1:29:57", ui(s, t0 + 3000).getJSONObject("timer").get("clock"))
    assertEquals(500L, s.nextTick(t0 + 3500))
    assertEquals("0:59:59", ui(s, t0 + 1_801_000).getJSONObject("timer").get("clock"))

    val resumed = state(authored, s.saved(t0 + 60_000), t0 + 120_000)
    val later = ui(resumed, t0 + 120_000).getJSONObject("timer")
    assertEquals("the length it started with", 5400, later.get("total")); assertEquals(5280, later.get("left"))

    val over = ui(s, t0 + 5_400_000).getJSONObject("timer")
    assertEquals(0, over.get("left")); assertEquals(false, over.get("running")); assertEquals("0:00:00", over.get("clock"))

    val past = ui(state("""{"ui":{"timer":{"until":"18:00"}}}""")).getJSONObject("timer")
    assertEquals(0, past.get("total")); assertEquals(false, past.get("running")); assertEquals("0:00:00", past.get("clock"))
  }

  @Test fun inputWritesOnlyWhatAUserMayChange() {
    val s = state("""{"ui":{"total":null,"done":[],"scores":{"red":0},"timer":{"seconds":60},
      "per":{"${'$'}div":[{"${'$'}state":"/ui/total"},4]},"count":{"${'$'}length":{"${'$'}state":"/ui/done"}}},"other":1}""")
    assertTrue(s.input("/ui/total", 99, t0))
    assertEquals(24.75, ui(s).getDouble("per"), 0.0)
    assertEquals(99, ui(s).get("total"))
    assertTrue(s.input("/ui/done", JSONArray("""["a","b"]"""), t0))
    assertTrue(s.input("/ui/done", listOf("a", "b", "c"), t0))
    assertEquals(3, ui(s).get("count"))
    assertTrue(s.input("/ui/scores/red", 2.0, t0))
    assertEquals(2, ui(s).getJSONObject("scores").get("red"))
    assertTrue(s.input("/ui/total", null, t0))
    assertTrue(ui(s).isNull("total"))

    assertFalse(s.input("/ui/per", 1, t0))
    assertFalse(s.input("/other", 2, t0))
    assertFalse(s.input("/ui", 2, t0))
    assertFalse(s.input("/ui/timer/clock", "00:01", t0))
    assertFalse(s.input("/ui/timer/total", 5, t0))
    assertFalse(s.input("/ui/timer", 5, t0))
    assertEquals(1, s.snapshot(t0).get("other"))
    assertEquals("01:00", ui(s).getJSONObject("timer").get("clock"))
    assertTrue(s.input("/ui/timer/left", 30, t0))
    assertEquals("00:30", ui(s).getJSONObject("timer").get("clock"))
  }

  @Test fun rewriteCarriesValuesOfTheSameTypeOnly() {
    val old = state("""{"ui":{"count":0,"name":"a","flag":false,"done":[],"gone":1,"was":5,"scores":{"red":0,"blue":0},
      "timer":{"seconds":60},"egg":{"seconds":300},"typed":null}}""")
    old.act(steps("""[{"set":"/ui/count","to":3},{"set":"/ui/name","to":"b"},{"set":"/ui/flag","to":true},{"set":"/ui/done","to":["x"]},
      {"set":"/ui/was","to":9},{"set":"/ui/scores/red","to":4},{"set":"/ui/typed","to":12},
      {"timer":"/ui/timer","run":"start"},{"timer":"/ui/egg","run":"start"}]"""), t0)
    val saved = old.saved(t0 + 5000)

    val now = t0 + 10_000
    val next = state("""{"ui":{"count":0,"name":0,"flag":false,"done":[],"fresh":7,"was":{"${'$'}add":[{"${'$'}state":"/ui/count"},1]},
      "scores":{"red":0,"green":0},"timer":{"seconds":60},"egg":{"seconds":200},"typed":null}}""", saved, now)
    val u = ui(next, now)
    assertEquals(3, u.get("count"))
    assertEquals("a string does not become a number", 0, u.get("name"))
    assertEquals(true, u.get("flag"))
    assertEquals("[\"x\"]", u.getJSONArray("done").toString())
    assertEquals(7, u.get("fresh"))
    assertFalse(u.has("gone"))
    assertEquals("a value that became derived is computed", 4, u.get("was"))
    assertEquals(4, u.getJSONObject("scores").get("red"))
    assertEquals(0, u.getJSONObject("scores").get("green"))
    assertFalse(u.getJSONObject("scores").has("blue"))
    assertEquals("null takes what was typed", 12, u.get("typed"))
    assertEquals(50, u.getJSONObject("timer").get("left")); assertEquals(true, u.getJSONObject("timer").get("running"))
    assertEquals("a timer of another length starts over", 200, u.getJSONObject("egg").get("left"))
    assertEquals(false, u.getJSONObject("egg").get("running"))
  }

  @Test fun isExprKnowsItsOperators() {
    assertTrue(CardBehaviour.isExpr(JSONObject("""{"${'$'}add":[1,2]}""")))
    assertTrue(CardBehaviour.isExpr(JSONObject("""{"${'$'}state":"/ui/x"}""")))
    assertFalse(CardBehaviour.isExpr(JSONObject("""{"${'$'}template":"x"}""")))
    assertFalse(CardBehaviour.isExpr(JSONObject("""{"${'$'}add":[1,2],"b":1}""")))
    assertFalse(CardBehaviour.isExpr(JSONObject("""{"seconds":3}""")))
    assertFalse(CardBehaviour.isExpr(3)); assertFalse(CardBehaviour.isExpr(null)); assertFalse(CardBehaviour.isExpr(JSONArray()))
  }

  @Test fun repairNestsSlashKeysAndFoldsDerivedMaps() {
    val card = JSONObject("""{"ui":{"state":{"/ui/count":0,"ui":{"a/b":1,"derived":{"/ui/double":{"${'$'}mul":[{"${'$'}state":"/ui/count"},2]}}}},
      "derived":{"/ui/progress":{"${'$'}div":[{"${'$'}state":"/ui/count"},8]},"half":{"${'$'}div":[{"${'$'}state":"/ui/count"},2]}}},
      "actions":{"pick":{"label":"Pick","intent":{"type":"local","do":[{"set":"/ui/count","to":{"${'$'}pick":[[2,4]]}}]}}}}""")
    val notes = CardBehaviour.repair(card)
    assertHas(notes, "\"/ui/count\""); assertHas(notes, "\"a/b\""); assertHas(notes, "/ui/progress"); assertHas(notes, "/ui/half"); assertHas(notes, "/ui/double"); assertHas(notes, "Action pick")
    val ui = card.getJSONObject("ui")
    assertFalse(ui.has("derived"))
    val st = ui.getJSONObject("state")
    assertEquals(setOf("ui"), st.keys().asSequence().toSet())
    assertFalse(st.getJSONObject("ui").has("derived"))
    assertEquals(1, st.getJSONObject("ui").getJSONObject("a").get("b"))
    assertEquals("[2,4]", card.getJSONObject("actions").getJSONObject("pick").getJSONObject("intent").getJSONArray("do").getJSONObject(0).getJSONObject("to").getJSONArray("${'$'}pick").toString())
    assertEquals(emptyList<String>(), CardBehaviour.check(card))
    assertEquals(emptyList<String>(), CardBehaviour.repair(card))

    val s = CardState(st, null, t0)
    s.act(card.getJSONObject("actions").getJSONObject("pick").getJSONObject("intent").getJSONArray("do"), t0, Random(3))
    val u = s.snapshot(t0).getJSONObject("ui")
    assertEquals(u.getInt("count") * 2, u.getInt("double"))
    assertEquals(u.getInt("count") / 8.0, u.getDouble("progress"), 0.0)
    assertEquals(u.getInt("count") / 2, u.getInt("half"))
  }

  @Test fun repairFixesWhatRealCardsGotWrong() {
    val drinks = card("beh-drinks-0")
    assertHas(CardBehaviour.check(drinks), "incTea is not in actions")
    assertHas(CardBehaviour.repair(drinks), "inside ui")
    assertFalse(drinks.getJSONObject("ui").has("actions"))
    assertEquals(emptyList<String>(), CardBehaviour.check(drinks))

    val round = card("beh-round-0")
    assertHas(CardBehaviour.check(round), "/ui/timer/seconds is not a timer")
    val notes = CardBehaviour.repair(round)
    assertHas(notes, "now names /ui/timer"); assertHas(notes, "time left")
    assertEquals("\${/ui/timer/left}s", round.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements").getJSONObject("timerText").getJSONObject("props").getJSONObject("text").get("${'$'}template"))
    assertEquals(emptyList<String>(), CardBehaviour.check(round))

    val lucky = card("beh-lucky-0")
    assertHas(CardBehaviour.repair(lucky), "Element valNumber: text")
    assertEquals("\${/ui/number}", lucky.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements").getJSONObject("valNumber").getJSONObject("props").getJSONObject("text").get("${'$'}template"))

    val gift = card("beh-gift-0")
    assertHas(CardBehaviour.repair(gift), "\$pick")
    assertEquals(emptyList<String>(), CardBehaviour.check(gift))

    assertEquals(emptyList<String>(), CardBehaviour.repair(JSONObject()))
    assertEquals(emptyList<String>(), CardBehaviour.repair(JSONObject("""{"ui":{"state":{}},"actions":{}}""")))
  }

  @Test fun soundRealCardsHaveNoProblems() {
    for (name in listOf("astra-water-0", "astra-focus-0", "astra-queue-0", "astra-shopping-0", "astra-bill-1", "astra-agenda-1", "astra-raffle-0",
      "astra-seats-0", "astra-vote-0", "astra-lucky-0", "astra-budget-0", "beh-focus-0")) {
      val c = card(name)
      assertEquals(name, emptyList<String>(), CardBehaviour.repair(c))
      assertEquals(name, emptyList<String>(), CardBehaviour.check(c))
    }
  }

  @Test fun checkNamesWhatWouldNotWork() {
    val card = JSONObject("""{"ui":{"spec":{"root":"r","elements":{
        "r":{"type":"Column","props":{},"children":["a","b","c","d","e","f"]},
        "a":{"type":"Button","props":{"label":"A"},"on":{"press":{"action":"dispatch","params":{"actionId":"nope"}}},"children":[]},
        "b":{"type":"Button","props":{"label":"B"},"children":[]},
        "c":{"type":"Text","props":{"text":{"${'$'}add":[{"${'$'}state":"/ui/count"},1]}},"children":[]},
        "d":{"type":"Text","props":{"text":{"${'$'}template":"${'$'}{/ui/count} of ${'$'}{/ui/missing} ${'$'}{/ui/count > 3 ? 'a' : 'b'} ${'$'}{/ui/timer/clock}"}},"children":[]},
        "e":{"type":"NumberInput","props":{"label":"n","value":{"${'$'}bindState":"/ui/twice"}},"children":[]},
        "f":{"type":"Text","props":{"text":{"${'$'}state":"/count"}},"children":[]}}},
      "state":{"ui":{"count":0,"timer":{"seconds":5},"twice":{"${'$'}mul":[{"${'$'}state":"/ui/count"}]},"roll":{"${'$'}random":[1,6]},"odd":{"${'$'}pow":[2,3]}}}},
      "actions":{
        "bad":{"label":"x","intent":{"type":"local","do":[{"toggle":"/ui/count"},{"set":"count","to":1},{"set":"/ui/twice","to":1},
          {"set":"/ui/timer/clock","to":"x"},{"set":"/ui/count","to":{"${'$'}template":"x"}},{"set":"/ui/count","to":{"${'$'}if":[true,1]}},
          {"set":"/ui/count","to":{"${'$'}state":"/count"}},{"timer":"/ui/count","run":"start"},{"timer":"/ui/timer","run":"stop"}]}},
        "empty":{"label":"y","intent":{"type":"local"}},
        "ask":{"label":"z","intent":{"type":"ask-taku","prompt":"hi"}}}}""")
    val problems = CardBehaviour.check(card)
    for (part in listOf("Element a: action nope", "Element b: the Button has no action", "Element c: a prop uses \$add", "/ui/missing, which is not in state",
      "Element d: the template holds an expression", "Element e: bound to /ui/twice", "Element f: \$state path /count",
      "State value /ui/twice: \$mul takes two values", "State value /ui/roll: a derived value must not use \$random", "State value /ui/odd: unknown operator \$pow",
      "Action bad: step 1 is not a set or timer step", "Action bad: set path count must start with /ui/", "Action bad: sets /ui/twice, which is a derived value",
      "Action bad: sets /ui/timer/clock, which the timer computes", "Action bad: unknown operator \$template", "Action bad: \$if takes",
      "Action bad: \$state path /count must start with /ui/", "Action bad: /ui/count is not a timer", "Action bad: timer run stop", "Action empty: the local intent has no steps"))
      assertHas(problems, part)
    assertFalse(problems.any { it.contains("/ui/timer/clock}") || it.contains("Action ask") || it.contains("reads /ui/count,") })
    assertEquals(20, problems.size)

    assertHas(CardBehaviour.check(card("beh-raffle-0")), "Element winnerLabel: the template holds an expression")
    assertHas(CardBehaviour.check(card("beh-vote-1")), "Action voteAngel: unknown operator \$template")
    assertHas(CardBehaviour.check(card("beh-speech-1")), "/ui/timer/minutes, which is not in state")
    assertEquals(emptyList<String>(), CardBehaviour.check(JSONObject()))
  }

  @Test fun traceOfCounterWithProgress() {
    assertEquals(listOf(
      "0: 喝水提醒 · 已喝 0 杯 · ▮0% · [喝一杯]",
      "press [喝一杯] ×2, 3s: 喝水提醒 · 已喝 2 杯 · ▮25% · [喝一杯]"), trace("astra-water-0"))
    assertEquals(listOf(
      "0: 今晚選最佳造型 · [天使 0 票] · [麋鹿 0 票]",
      "press [天使 2 票] ×2, 3s: 今晚選最佳造型 · [天使 2 票] · [麋鹿 0 票]",
      "press [麋鹿 2 票] ×2, 3s: 今晚選最佳造型 · [天使 2 票] · [麋鹿 2 票]"), trace("astra-vote-0"))
  }

  @Test fun traceOfTimers() {
    assertEquals(listOf(
      "0: 番茄鐘 · 25:00 · [開始] · [暫停] · [重設]",
      "press [開始] ×2, 3s: 番茄鐘 · 24:57 · [開始] · [暫停] · [重設]",
      "press [暫停] ×2, 3s: 番茄鐘 · 24:57 · [開始] · [暫停] · [重設]",
      "press [重設] ×2, 3s: 番茄鐘 · 25:00 · [開始] · [暫停] · [重設]"), trace("astra-focus-0"))
    assertEquals(listOf(
      "0: 25:00 · [開始] · [暫停] · [重設]",
      "press [開始] ×2, 3s: 24:57 · [開始] · [暫停] · [重設]",
      "press [暫停] ×2, 3s: 24:57 · [開始] · [暫停] · [重設]",
      "press [重設] ×2, 3s: 25:00 · [開始] · [暫停] · [重設]"), trace("beh-focus-0"))
    assertEquals(listOf(
      "0: 🎄 聖誕晚會流程 · 抽獎倒數：1:30:00",
      "3s: 🎄 聖誕晚會流程 · 抽獎倒數：1:29:57"), trace("astra-agenda-1"))
    assertEquals("the repaired card counts down where the prototype's stood still", listOf(
      "0: 30s · [Start] · [Pause] · [Reset]",
      "press [Start] ×2, 3s: 27s · [Start] · [Pause] · [Reset]",
      "press [Pause] ×2, 3s: 27s · [Start] · [Pause] · [Reset]",
      "press [Reset] ×2, 3s: 30s · [Start] · [Pause] · [Reset]"), trace("beh-round-0"))
  }

  @Test fun traceOfQueueChecklistAndInput() {
    assertEquals(listOf(
      "0: 點歌排隊 · 平安夜 · [下一首]",
      "press [下一首] ×2, 3s: 點歌排隊 · 聖誕快樂 · [下一首]"), trace("astra-queue-0"))
    assertEquals(listOf(
      "0: 派对采购清单 · ☑[]/4 · 已买 0 / 4 样 · ▮0%",
      "tick 2 rows: 派对采购清单 · ☑[\"lights\",\"cups\"]/4 · 已买 2 / 4 样 · ▮50%"), trace("astra-shopping-0"))
    assertEquals(listOf(
      "0: 餐費分攤 · ⌨總金額（元）=null · 每人應付 · 0 元",
      "type 99 in 總金額（元）: 餐費分攤 · ⌨總金額（元）=99 · 每人應付 · 24.75 元"), trace("astra-bill-1"))
    assertEquals(listOf(
      "0: 晚会开支 · ⌨餐费（元）=0 · ⌨场地费（元）=0 · 合计金额 · ¥0",
      "type 99 in 餐费（元）: 晚会开支 · ⌨餐费（元）=99 · ⌨场地费（元）=0 · 合计金额 · ¥99",
      "type 99 in 场地费（元）: 晚会开支 · ⌨餐费（元）=99 · ⌨场地费（元）=99 · 合计金额 · ¥198"), trace("astra-budget-0"))
    assertEquals(listOf(
      "0: ☑[]/4 <ChecklistPreset>",
      "tick 2 rows: ☑[\"a1\",\"a2\"]/4 <ChecklistPreset>"), trace("astra-seats-0"))
  }

  @Test fun traceOfRandomPicksIsStable() {
    val raffle = trace("astra-raffle-0")
    assertEquals("0: 🎄 聖誕抽獎 · 抽獎名單 · 🎁 幸運得主 · 尚未抽獎 · [抽獎]", raffle[0])
    assertTrue(raffle[1], Regex("press \\[抽獎] ×2, 3s: 🎄 聖誕抽獎 · 抽獎名單 · 🎁 幸運得主 · (小明|小華|小美|阿強|阿珍) · \\[抽獎]").matches(raffle[1]))
    assertEquals(raffle, trace("astra-raffle-0"))

    val lucky = trace("astra-lucky-0")
    assertEquals("0: 抽取幸运号码 · — · [抽号]", lucky[0])
    val drawn = Regex("press \\[抽号] ×2, 3s: 抽取幸运号码 · (\\d+) · \\[抽号]").matchEntire(lucky[1])!!.groupValues[1].toInt()
    assertTrue(drawn in 1..50)

    val gift = trace("beh-gift-0")
    assertEquals("0: 交換禮物 · 盒子：紅盒、金盒、銀盒 · [隨機挑選]", gift[0])
    assertTrue(gift[1], Regex("press \\[隨機挑選] ×2, 3s: 交換禮物 · 盒子：紅盒、金盒、銀盒 · (紅盒|金盒|銀盒) · \\[隨機挑選]").matches(gift[1]))
  }

  @Test fun traceNotesWhatLeavesTheCard() {
    val card = JSONObject("""{"ui":{"spec":{"root":"r","elements":{
        "r":{"type":"Column","props":{},"children":["a","b"]},
        "a":{"type":"Button","props":{"label":"關閉"},"on":{"press":{"action":"dispatch","params":{"actionId":"close"}}},"children":[]},
        "b":{"type":"Button","props":{"label":"?"},"on":{"press":{"action":"dispatch","params":{"actionId":"gone"}}},"children":[]}}},"state":{}},
      "actions":{"close":{"label":"關閉","intent":{"type":"dismiss"}}}}""")
    assertEquals("0: [關閉] · [?]\npress [關閉] → dismiss\npress [?] → no action", CardCheck.trace(card, t0, utc))
    assertEquals("no spec", CardCheck.trace(JSONObject(), t0))
  }
  @Test fun designChecksVisibleStatesIncludingTheFirstPressOfAToggle() {
    val card = JSONObject("""{"ui":{"state":{"ui":{"t":{"seconds":30},"tone":{"@if":[{"@state":"/ui/t/running"},"brand","primary"]}}},
      "spec":{"root":"root","elements":{
        "root":{"type":"Column","children":["header","title","a","b","toggle","other"]},
        "header":{"type":"AppHeader","props":{"title":"Timer"}},
        "title":{"type":"Text","props":{"text":"Timer"}},
        "a":{"type":"Text","props":{"tone":{"@state":"/ui/tone"}}},
        "b":{"type":"Text","props":{"tone":{"@state":"/ui/tone"}}},
        "toggle":{"type":"Button","props":{"variant":"primary","label":"Start"},"on":{"press":{"params":{"actionId":"toggle"}}}},
        "other":{"type":"Button","props":{"variant":"primary","label":"Reset"},"visible":{"@state":"/ui/t/running"}}
      }}}, "actions":{"toggle":{"intent":{"type":"local","do":[{"set":"/ui/t/running","to":{"@eq":[{"@state":"/ui/t/running"},false]}}]}}}}""".replace('@', '$'))
    fun problems(): Set<String> {
      val out = linkedSetOf<String>()
      assertTrue(CardCheck.trace(card, 0, design = out).contains("At zero:"))
      return out.map { it.substringBefore(':') }.toSet()
    }
    assertEquals(setOf("Lead", "Shape", "Title", "Brand", "Label", "Primary"), problems())
    card.getJSONObject("ui").getJSONObject("state").getJSONObject("ui").put("tone", "primary")
    assertTrue("Colour" in problems())
  }

  @Test fun draftLiftsProgressMathAndLiteralTimerLabelsWithoutReplacingUserState() {
    val card = JSONObject("""{"ui":{"state":{"ui":{"display0":7,"timer":{"seconds":10}}},
      "spec":{"root":"p","elements":{
        "p":{"type":"ProgressBar","props":{"value":{"@sub":[1,{"@div":[{"@state":"/ui/timer/left"},10]}]}}},
        "b":{"type":"Button","props":{"label":{"@template":"@{/ui/timer/running ? '暂停' : '开始'}"}}}
      }}}}""".replace('@', '$'))
    CardBehaviour.repairDraft(card)
    val ui = card.getJSONObject("ui")
    val state = CardState(ui.getJSONObject("state"), null, 0)
    fun read(id: String, key: String) = state.read(ui.getJSONObject("spec").getJSONObject("elements")
      .getJSONObject(id).getJSONObject("props").getJSONObject(key).getString("\$state"), 5000)
    assertEquals(7.0, state.read("/ui/display0", 0))
    assertEquals("开始", read("b", "label"))
    state.input("/ui/timer/running", true, 5000)
    assertEquals("暂停", read("b", "label"))
    assertEquals(0.0, read("p", "value"))
  }

}
