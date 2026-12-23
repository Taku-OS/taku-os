package org.agentos.agent.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.agentos.agent.home.cards.CardModel
import org.agentos.agent.home.cards.LiveCards
import org.agentos.agent.home.feed.CardPlacement
import org.agentos.agent.home.feed.FeedActionRequest
import org.agentos.agent.home.feed.FeedException
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.feed.FeedSelectionValues
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/** Skeletons, hydration and card state, against the real repository and its database. Models are stand-ins. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LiveCardsTest {
  private lateinit var repo: FeedRepository
  private val asked = ArrayList<String>()
  private val told = ArrayList<String>()
  private val skeleton = """{"summary":"Count","root":"r","elements":{
    "r":{"type":"Column","props":{},"children":["count","add","clear","amount"]},
    "count":{"type":"Text","props":{"text":"0"}},
    "add":{"type":"Button","props":{"label":"+"},"intent":"increment"},
    "clear":{"type":"Button","props":{"label":"Reset"},"intent":"reset"},
    "amount":{"type":"NumberInput","props":{"label":"Amount","value":1}}}}"""
  private val lead = """{"state":{"ui":{"count":0}},"bindings":{"count":{"text":{"${'$'}template":"${'$'}{/ui/count}"}}},"actions":{"add":{"type":"local","do":[{"set":"/ui/count","to":{"${'$'}add":[{"${'$'}state":"/ui/count"},{"${'$'}state":"/ui/amount"}]}}]}}}"""
  private val rest = """{"actions":{"clear":{"type":"local","do":[{"set":"/ui/count","to":0}]}}}"""
  private var layout: suspend (String) -> String = { skeleton }
  private var logic = CardModel { _, _ -> "$lead\n$rest" }
  private val gui = FeedOrigin.GUI

  @Before fun start() {
    forget()
    repo = FeedRepository.get(RuntimeEnvironment.getApplication())
  }

  @After fun forget() {
    FeedRepository::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
  }

  private fun TestScope.cards(fallback: CardModel? = null) = LiveCards(
    repo, { CardModel { _, prompt -> asked += prompt; layout(prompt) } }, { listOfNotNull(logic, fallback) },
    { it }, {}, backgroundScope, StandardTestDispatcher(testScheduler),
    replay = { id, key, _, origin -> repo.acceptAction(FeedActionRequest.Declared(id, key, FeedSelectionValues.EMPTY), origin) },
  ).also { it.listener = { _, said -> told += said } }

  private fun LiveCards.create() = request("Count", null, null, null, gui).getString("id")
  private fun state(id: String) = repo.cardState(id).getJSONObject("state").getJSONObject("ui")
  private fun status(id: String) = repo.live(id)!!.describe().getString("status")

  @Test fun primaryArrivesEarlyAndReplayRespectsOrderAndInput() = runTest {
    val gate = CompletableDeferred<Unit>()
    logic = object : CardModel {
      override suspend fun write(instructions: String, prompt: String) = error("expected streaming")
      override suspend fun logic(instructions: String, prompt: String, line: suspend (String) -> Unit) {
        line(lead)
        gate.await()
        line(rest)
      }
    }
    val cards = cards()
    val id = cards.create()
    testScheduler.runCurrent()
    assertEquals("skeleton", status(id))
    repo.cardInput(id, "/ui/amount", 5, gui)
    for (key in listOf("add", "add", "clear", "add")) assertTrue(cards.enqueue(id, key, JSONObject(), gui))
    testScheduler.runCurrent()
    assertEquals("attaching", status(id))
    assertEquals(10, state(id).getInt("count"))
    gate.complete(Unit)
    testScheduler.runCurrent()
    assertEquals("ready", status(id))
    assertEquals(5, state(id).getInt("count"))
    assertFalse(cards.enqueue(id, "add", JSONObject(), gui))
    assertEquals(5, state(id).getInt("amount"))
    forget()
    repo = FeedRepository.get(RuntimeEnvironment.getApplication())
    assertEquals(5, state(id).getInt("count"))
    assertNotNull(repo.live(id)?.skeleton)
  }

  @Test fun speculativeStartAndSessionEndDuringWriting() = runTest {
    val cards = cards()
    val first = cards.create()
    testScheduler.runCurrent()
    advanceTimeBy(1499)
    assertEquals("skeleton", status(first))
    advanceTimeBy(2)
    assertEquals("ready", status(first))
    val other = cards.create()
    cards.settle(listOf(other), gui)
    testScheduler.runCurrent()
    assertEquals("ready", status(other))
  }

  @Test fun aBadRewriteOrTreeReplacementNeverReachesTheScreen() = runTest {
    val cards = cards()
    val id = cards.create()
    testScheduler.runCurrent()
    val before = repo.card(id)
    logic = CardModel { _, prompt -> asked += prompt; """{"elements":{},"actions":{}}""" }
    cards.hydrate(id, gui)
    testScheduler.runCurrent()
    assertTrue(before === repo.card(id))
    assertEquals("failed", status(id))
    assertTrue(repo.live(id)!!.failure!!.contains("elements"))
    assertEquals(3, asked.size)
    assertTrue(asked.last().contains("elements"))
    layout = { skeleton.replace("\"0\"", """{"${'$'}state":"/ui/missing"}""") }
    cards.request("rewrite", id, null, null, gui)
    testScheduler.runCurrent()
    assertTrue(before === repo.card(id))
  }

  @Test fun rewriteSupersedesAStreamAndUndoRestoresPriorSkeleton() = runTest {
    val gate = CompletableDeferred<String>()
    logic = CardModel { _, _ -> gate.await() }
    val cards = cards()
    val id = cards.create()
    testScheduler.runCurrent()
    cards.hydrate(id, gui)
    testScheduler.runCurrent()
    layout = { skeleton.replace("Count", "Second") }
    cards.request("edit", id, null, null, gui)
    testScheduler.runCurrent()
    gate.complete("$lead\n$rest")
    testScheduler.runCurrent()
    assertEquals("Second", repo.card(id)?.summary)
    cards.undo(id, gui)
    assertEquals("Count", repo.card(id)?.summary)
    cards.discard(id, gui)
    assertNull(repo.card(id))
  }

  @Test fun aTitleAloneIsNotAPublishableSkeleton() = runTest {
    val cards = cards()
    layout = { """{"root":"h","summary":"Only","elements":{"h":{"type":"AppHeader","props":{"title":"Only"}}}}""" }
    val id = cards.create()
    testScheduler.runCurrent()
    assertEquals("failed", status(id))
    assertFalse(repo.live(id)!!.stored)
    assertEquals(2, asked.size)
    cards.discard(id, gui)
    assertNull(repo.card(id))
  }

  @Test fun transportFailureUsesSystemFallback() = runTest {
    val fallback = logic
    logic = CardModel { _, _ -> throw IOException("offline") }
    val cards = cards(fallback)
    val id = cards.create()
    cards.settle(listOf(id), gui)
    testScheduler.runCurrent()
    assertEquals("ready", status(id))
  }

  @Test fun voiceNamesTheCardAndNeverMakesOneInstead() = runTest {
    layout = { prompt -> skeleton.replace("\"Count\"", if ("睡眠" in prompt) "\"睡眠计数\"" else "\"喝水计数\"") }
    val cards = cards()
    var shown: String? = null
    val panels = org.agentos.agent.home.assistant.TakuLivePanels(cards, repo, {}, {}, { shown })
    fun refusal(run: () -> Unit) = assertThrows(org.agentos.live.skydive.SkydiveRejected::class.java) { run() }.reason
    fun page(prompt: String) = cards.request(prompt, null, CardPlacement.PAGE, null, gui).getString("id")
    assertTrue(refusal { panels.write("改成蓝色", false) }.contains("There are no cards yet"))
    val water = page("喝水计数")
    val sleep = page("睡眠计数")
    testScheduler.runCurrent()
    val (waterTitle, sleepTitle) = listOf(water, sleep).map { repo.card(it)!!.pin.label }
    val count = repo.liveTitles().size
    // Neither named nor in view: the titles are the answer, and nothing is made.
    for (run in listOf({ panels.write("改成蓝色", false); Unit }, { panels.operation("edit", "改成蓝色"); Unit }, { panels.operation("remove", ""); Unit }, { panels.done(); Unit }, { panels.undo(); Unit }))
      refusal(run).let { said -> assertTrue(said, waterTitle in said && sleepTitle in said) }
    assertEquals(count, repo.liveTitles().size)
    assertEquals(2, asked.size)
    // Named, whatever is in view.
    shown = sleep
    assertTrue(waterTitle != sleepTitle)
    panels.operation("place", "feed", named = waterTitle)
    assertEquals(CardPlacement.FEED, repo.card(water)?.placement)
    assertEquals(CardPlacement.PAGE, repo.card(sleep)?.placement)
    panels.operation("edit", "改成蓝色", named = "喝水")
    testScheduler.runCurrent()
    assertEquals(3, asked.size)
    assertTrue(refusal { panels.operation("edit", "改成蓝色", named = "股票") }.let { "股票" in it && waterTitle in it && sleepTitle in it })
    // More than one fits: none is guessed.
    assertTrue(refusal { panels.operation("remove", "", named = "计数") }.startsWith("several cards fit"))
    panels.operation("remove", "", named = waterTitle)
    assertTrue(repo.isRemoved(water))
    // It is no longer among the titles, and still the one that undo means by that name.
    assertTrue(waterTitle !in repo.liveTitles().values)
    assertEquals(water, JSONObject(panels.operation("undo", "", named = waterTitle)).getString("id"))
  }

  @Test fun voiceAndAgentSharePlacementAndCloseNeverRemoves() = runTest {
    val cards = cards()
    var opened = ""
    val panels = org.agentos.agent.home.assistant.TakuLivePanels(cards, repo, {}, { opened = it }, { opened })
    panels.write("做一个Feed卡片，用于下单美团的咖啡", true)
    val id = opened
    testScheduler.runCurrent()
    assertEquals(CardPlacement.FEED, repo.card(id)?.placement)
    panels.write("移到页面", false)
    assertEquals(CardPlacement.PAGE, repo.card(id)?.placement)
    panels.done()
    testScheduler.runCurrent()
    assertEquals("ready", status(id))
    panels.close()
    panels.close()
    assertFalse(repo.isRemoved(id))
    assertEquals(1, asked.size)
    assertEquals(CardPlacement.PAGE, LiveCards.placementFor("做一个番茄钟的panel"))
  }
}
