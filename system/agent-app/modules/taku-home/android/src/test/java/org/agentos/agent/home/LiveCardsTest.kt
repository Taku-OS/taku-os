package org.agentos.agent.home

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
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
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

/** Drafts, finalising and card state, against the real repository and its database. Models are stand-ins. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LiveCardsTest {
  private lateinit var repo: FeedRepository
  private val asked = ArrayList<String>()
  private val told = ArrayList<String>()
  private var draft: suspend (String) -> String = { counter("乾杯計數") }
  private var final: suspend (String) -> String = { counter("乾杯計數", step = 1) }
  private var valid = true
  private var fallback: CardModel? = null

  @Before fun start() {
    forget()
    repo = FeedRepository.get(RuntimeEnvironment.getApplication())
  }

  @After fun forget() {
    FeedRepository::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
  }

  private fun TestScope.cards(settleMs: Long = 30_000) = LiveCards(
    repo, { CardModel { _, prompt -> asked += prompt; draft(prompt) } }, { listOfNotNull(CardModel { _, prompt -> asked += prompt; final(prompt) }, fallback) },
    { "instructions for $it" }, { if (!valid) throw FeedException("INVALID_SPEC", "not sound") }, backgroundScope,
    StandardTestDispatcher(testScheduler), settleMs, chinese = { false },
  ).also { it.listener = { _, said -> told += said } }

  private fun press(id: String, action: String = "add") = repo.acceptAction(FeedActionRequest.Declared(id, action, FeedSelectionValues.EMPTY), FeedOrigin.GUI)
  private fun count(id: String) = repo.cardState(id).getJSONObject("state").getJSONObject("ui").getInt("count")

  @Test fun aRequestBecomesADraftOnItsOwnPageAndWorksAtOnce() = runTest {
    val cards = cards()
    val id = cards.draft("記今晚乾杯幾次", null, null, null, FeedOrigin.GUI).getString("id")
    // On screen from the first word.
    assertTrue(repo.state.value.live.getValue(id).writing)
    assertEquals(listOf(id), repo.state.value.pages.map { it.id })
    testScheduler.runCurrent()
    val status = repo.state.value.live.getValue(id)
    assertTrue(status.draft); assertFalse(status.writing); assertFalse(status.hasFormal)
    assertEquals("乾杯計數", repo.card(id)!!.pin.label)
    press(id); press(id)
    assertEquals(2, count(id))
    assertEquals("記今晚乾杯幾次", asked.single())
  }

  @Test fun aChangeIsWrittenFromTheCardAsItStandsAndKeepsItsState() = runTest {
    val cards = cards()
    val id = cards.draft("記乾杯", null, null, null, FeedOrigin.GUI).getString("id")
    testScheduler.runCurrent()
    press(id); press(id); press(id)
    draft = { counter("聖誕乾杯") }
    cards.draft("標題改成聖誕乾杯", id, null, """{"id":"title"}""", FeedOrigin.GUI)
    testScheduler.runCurrent()
    val prompt = asked.last()
    assertTrue(prompt.startsWith("Current card:\n{"))
    assertTrue(prompt.contains("The user pointed at this element"))
    assertTrue(prompt.contains("- 標題改成聖誕乾杯"))
    assertEquals("聖誕乾杯", repo.card(id)!!.pin.label)
    // The same path still holds a number: the count goes on.
    assertEquals(3, count(id))
    assertEquals(2, repo.live(id)!!.drafts.size)
    assertEquals(listOf("記乾杯", "標題改成聖誕乾杯"), repo.live(id)!!.requests)
  }

  @Test fun aRequestDuringAnotherReplacesItAndBothAreWrittenTogether() = runTest {
    val cards = cards()
    val gate = CompletableDeferred<Unit>()
    draft = { gate.await(); counter("第一版") }
    val id = cards.draft("計分板", null, null, null, FeedOrigin.GUI).getString("id")
    testScheduler.runCurrent()
    draft = { counter("兩隊計分") }
    cards.draft("加上藍隊", id, null, null, FeedOrigin.GUI)
    testScheduler.runCurrent()
    assertEquals("Make one card from these requests, in order:\n- 計分板\n- 加上藍隊", asked.last())
    assertEquals("兩隊計分", repo.card(id)!!.pin.label)
    assertEquals(1, repo.live(id)!!.drafts.size)
  }

  @Test fun undoGoesBackOneRevisionAndDiscardRemovesWhatWasNeverFinalised() = runTest {
    val cards = cards()
    val id = cards.draft("記乾杯", null, null, null, FeedOrigin.GUI).getString("id")
    testScheduler.runCurrent()
    draft = { counter("第二版") }
    cards.draft("改標題", id, null, null, FeedOrigin.GUI)
    testScheduler.runCurrent()
    cards.undo(id, FeedOrigin.GUI)
    assertEquals("乾杯計數", repo.card(id)!!.pin.label)
    try { cards.undo(id, FeedOrigin.GUI); fail() } catch (e: FeedException) { assertEquals("NOTHING_TO_UNDO", e.code) }
    assertTrue(cards.discard(id, FeedOrigin.GUI).getBoolean("removed"))
    assertNull(repo.card(id))
    assertTrue(repo.state.value.pages.isEmpty())
  }

  @Test fun aDraftThatNeverArrivesLeavesNothingBehind() = runTest {
    val cards = cards()
    draft = { throw IOException("the draft model could not be reached") }
    val id = cards.draft("記乾杯", null, null, null, FeedOrigin.GUI).getString("id")
    testScheduler.runCurrent()
    assertNull(repo.card(id))
    assertTrue(told.single().contains("could not be reached"))
  }

  @Test fun finalisingReplacesTheDraftOnlyWithACardThatPasses() = runTest {
    val cards = cards()
    val id = cards.draft("記乾杯", null, null, null, FeedOrigin.GUI).getString("id")
    testScheduler.runCurrent()
    press(id)
    valid = false
    cards.finalize(id, FeedOrigin.GUI)
    assertTrue(repo.state.value.live.getValue(id).finalizing)
    testScheduler.runCurrent()
    var status = repo.state.value.live.getValue(id)
    assertTrue(status.draft); assertFalse(status.finalizing)
    assertTrue(status.failure!!.contains("did not pass validation"))
    assertEquals(3, asked.size)
    assertTrue(asked.last().contains("not sound"))
    assertTrue(status.failure!!.contains("not sound"))
    assertTrue(LiveCards.validationFailure("timer: bad state", true).contains("计时"))
    // Still the draft, still working.
    press(id)
    assertEquals(2, count(id))

    valid = true
    cards.finalize(id, FeedOrigin.GUI)
    testScheduler.runCurrent()
    status = repo.state.value.live.getValue(id)
    assertFalse(status.draft); assertTrue(status.hasFormal); assertNull(status.failure)
    assertTrue(asked.last().contains("The draft card:\n{") && asked.last().contains("Automatic check:"))
    assertEquals(2, count(id))
    assertTrue(told.last().contains("is finalised"))
    try { cards.finalize(id, FeedOrigin.GUI); fail() } catch (e: FeedException) { assertEquals("NO_DRAFT", e.code) }
  }

  @Test fun requestFailureUsesTheSystemModelAndInvalidOutputRetriesOnlyOnce() = runTest {
    val cards = cards()
    val id = cards.draft("計數", null, null, null, FeedOrigin.GUI).getString("id")
    testScheduler.runCurrent()
    final = { throw IOException("offline") }
    var calls = 0
    fallback = CardModel { _, prompt ->
      calls++
      if (calls == 1) "invalid" else {
        assertTrue(prompt.contains("Expected one JSON card"))
        counter("計數")
      }
    }
    cards.finalize(id, FeedOrigin.GUI)
    testScheduler.runCurrent()
    assertEquals(2, calls)
    assertTrue(repo.live(id)!!.formal != null)
  }

  @Test fun sessionEndSettlesBothVisibleAndStillWritingDraftsWithoutWaiting() = runTest {
    val cards = cards()
    val first = cards.draft("一", null, null, null, FeedOrigin.GUI).getString("id")
    testScheduler.runCurrent()
    val second = cards.draft("二", null, null, null, FeedOrigin.GUI).getString("id")
    cards.settle(listOf(first, second), FeedOrigin.GUI)
    testScheduler.runCurrent()
    assertTrue(repo.live(first)!!.formal != null && repo.live(second)!!.formal != null)
    assertEquals(4, asked.size)
  }

  @Test fun aDraftLeftAloneIsFinalisedByItself() = runTest {
    val cards = cards(settleMs = 30_000)
    val id = cards.draft("記乾杯", null, null, null, FeedOrigin.GUI).getString("id")
    testScheduler.runCurrent()
    advanceTimeBy(29_000); testScheduler.runCurrent()
    assertTrue(repo.state.value.live.getValue(id).draft)
    advanceTimeBy(2_000); testScheduler.runCurrent()
    assertFalse(repo.state.value.live.getValue(id).draft)
  }

  @Test fun changingAFormalCardMakesADraftThatCanBeDiscardedBackToIt() = runTest {
    val cards = cards()
    val id = cards.draft("記乾杯", null, null, null, FeedOrigin.GUI).getString("id")
    testScheduler.runCurrent()
    cards.finalize(id, FeedOrigin.GUI); testScheduler.runCurrent()
    draft = { counter("改過的") }
    cards.draft("改標題", id, null, null, FeedOrigin.GUI); testScheduler.runCurrent()
    assertTrue(repo.state.value.live.getValue(id).let { it.draft && it.hasFormal })
    assertFalse(cards.discard(id, FeedOrigin.GUI).getBoolean("removed"))
    assertEquals("乾杯計數", repo.card(id)!!.pin.label)
    assertFalse(repo.state.value.live.getValue(id).draft)
  }

  @Test fun cardsAndTheirStateAreThereAgainAfterARestart() = runTest {
    val cards = cards()
    val id = cards.draft("記乾杯", null, null, null, FeedOrigin.GUI).getString("id")
    testScheduler.runCurrent()
    press(id); press(id)
    repo.livePlace(id, CardPlacement.FEED, FeedOrigin.AGENT)
    forget()
    val again = FeedRepository.get(RuntimeEnvironment.getApplication())
    assertNotNull(again.card(id))
    assertTrue(again.state.value.live.getValue(id).draft)
    assertEquals(CardPlacement.FEED, again.card(id)!!.placement)
    assertEquals(listOf(id), again.state.value.cards.map { it.id })
    assertEquals(2, again.cardState(id).getJSONObject("state").getJSONObject("ui").getInt("count"))
  }

  @Test fun anAgentWritesABoundPathAndCannotWriteWhatIsDerived() = runTest {
    val cards = cards()
    draft = { counter("喝水", extra = ""","half":{"${'$'}div":[{"${'$'}state":"/ui/count"},2]}""") }
    val id = cards.draft("記喝水", null, null, null, FeedOrigin.AGENT).getString("id")
    testScheduler.runCurrent()
    assertTrue(repo.cardInput(id, "/ui/count", 6, FeedOrigin.AGENT).getBoolean("changed"))
    assertEquals(3, repo.cardState(id).getJSONObject("state").getJSONObject("ui").getInt("half"))
    try { repo.cardInput(id, "/ui/half", 1, FeedOrigin.AGENT); fail() } catch (e: FeedException) { assertEquals("READ_ONLY_STATE", e.code) }
  }

  private fun counter(title: String, step: Int = 1, extra: String = "") = """
    {"summary":"$title","ui":{"catalog":"taku-feed-1","spec":{"root":"root","elements":{
      "root":{"type":"Column","props":{"gap":12},"children":["title","count","add"]},
      "title":{"type":"AppHeader","props":{"title":"$title"},"children":[]},
      "count":{"type":"Text","props":{"text":{"${'$'}template":"${'$'}{/ui/count} 次"}},"children":[]},
      "add":{"type":"Button","props":{"label":"乾杯"},"children":[],"on":{"press":{"action":"dispatch","params":{"actionId":"add"}}}}}},
      "state":{"ui":{"count":0$extra}}},
     "actions":{"add":{"label":"乾杯","intent":{"type":"local","do":[{"set":"/ui/count","to":{"${'$'}add":[{"${'$'}state":"/ui/count"},$step]}}]}}}}
  """.trimIndent()
}
