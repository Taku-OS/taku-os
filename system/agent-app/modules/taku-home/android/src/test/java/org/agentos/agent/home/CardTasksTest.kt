package org.agentos.agent.home

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.home.cards.CardTasks
import org.agentos.agent.home.feed.CardPlacement
import org.agentos.agent.home.feed.FeedActionRequest
import org.agentos.agent.home.feed.FeedException
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.feed.FeedSelectionValues
import org.agentos.agent.home.feed.Intent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A card hands work to the assistant and shows how it goes. The assistant is a stand-in. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CardTasksTest {
  private lateinit var repo: FeedRepository
  private lateinit var id: String
  private val sent = ArrayList<JSONObject>()
  private var detail = JSONObject().put("state", "running")
  private var refuse: String? = null

  @Before fun start() {
    forget()
    repo = FeedRepository.get(RuntimeEnvironment.getApplication())
    id = repo.liveBegin("咖啡", CardPlacement.FEED)
    repo.liveSkeleton(id, JSONObject(CARD), listOf("一鍵點咖啡"), FeedOrigin.GUI)
  }

  @After fun forget() {
    FeedRepository::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
  }

  private fun TestScope.tasks() = CardTasks(repo, { action, params ->
    when (action) {
      "createThread" -> JSONObject().put("thread", JSONObject().put("id", "thread-1"))
      "listThreads" -> JSONObject().put("data", JSONArray().put(JSONObject().put("id", "thread-1")))
      "sendMessage" -> { refuse?.let { throw GatewayException(it, it) }; sent += params; JSONObject().put("taskId", "task-1").put("state", "queued") }
      "readTaskDetail" -> detail
      "manageAssistant" -> JSONObject().put("text", "已到付款頁，等你確認。")
      else -> JSONObject()
    }
  }, object : CardTasks.Threads {
    private val kept = HashMap<String, String>()
    override fun get(card: String) = kept[card]
    override fun set(card: String, thread: String) { kept[card] = thread }
  }, backgroundScope + StandardTestDispatcher(testScheduler), pollMs = 1_000, limitMs = 60_000)

  private operator fun kotlinx.coroutines.CoroutineScope.plus(context: kotlin.coroutines.CoroutineContext) = kotlinx.coroutines.CoroutineScope(coroutineContext + context)

  private fun order() = repo.cardState(id).getJSONObject("state").getJSONObject("ui").getJSONObject("order")
  private fun TestScope.slide(tasks: CardTasks): JSONObject {
    val card = repo.card(id)!!
    val action = card.actions.getValue("order")
    repo.acceptAction(FeedActionRequest.Declared(id, "order", FeedSelectionValues.EMPTY), FeedOrigin.GUI)
    return tasks.start(card, action, action.intent as Intent.Task, JSONObject().put("/ui/size", "大杯"))
  }

  @Test fun aTaskOnAButtonBecomesASlide() {
    val element = repo.card(id)!!.json.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements").getJSONObject("go")
    assertEquals("SlideToAct", element.getString("type"))
    assertEquals("order", element.getJSONObject("on").getJSONObject("complete").getJSONObject("params").getString("actionId"))
  }

  @Test fun theCardShowsItRunningAndThenWhatTheAssistantAnswered() = runTest {
    val tasks = tasks()
    assertEquals("task", slide(tasks).getString("effect"))
    assertEquals("running", order().getString("status"))
    val message = sent.single().getString("text")
    assertTrue(message.startsWith("在美團再來一單"))
    assertTrue(message.contains("never pay") && message.contains("feed/input") && message.contains("\"/ui/order/message\"") && message.contains("大杯"))
    // A second slide while it runs is refused.
    try { slide(tasks); fail() } catch (e: FeedException) { assertEquals("BUSY", e.code) }
    detail = JSONObject().put("state", "completed")
    advanceTimeBy(1_100); testScheduler.runCurrent()
    assertEquals("done", order().getString("status"))
    assertEquals("已到付款頁，等你確認。", order().getString("message"))
  }

  @Test fun whatTheAssistantWroteItselfStands() = runTest {
    val tasks = tasks()
    slide(tasks)
    repo.cardInput(id, "/ui/order/message", "付款等你確認：25 元", FeedOrigin.AGENT)
    repo.cardInput(id, "/ui/order/status", "needs_user", FeedOrigin.AGENT)
    detail = JSONObject().put("state", "completed")
    advanceTimeBy(1_100); testScheduler.runCurrent()
    assertEquals("needs_user", order().getString("status"))
    assertEquals("付款等你確認：25 元", order().getString("message"))
  }

  @Test fun aTaskThatCannotBeHandedOverOrFollowedEndsAsFailed() = runTest {
    val tasks = tasks()
    refuse = "THREAD_BUSY"
    try { slide(tasks); fail() } catch (e: FeedException) { assertEquals("TASK_NOT_STARTED", e.code) }
    assertEquals("failed", order().getString("status"))
    refuse = null
    slide(tasks)
    advanceTimeBy(61_000); testScheduler.runCurrent()
    assertEquals("failed", order().getString("status"))
    assertTrue(order().getString("message").contains("longer than"))
  }

  private companion object {
    const val CARD = """
      {"summary":"一鍵點咖啡","ui":{"catalog":"taku-feed-1","spec":{"root":"root","elements":{
        "root":{"type":"Column","props":{"gap":12},"children":["title","go"]},
        "title":{"type":"AppHeader","props":{"title":"常喝的那杯"},"children":[]},
        "go":{"type":"Button","props":{"label":"滑動下單"},"children":[],"on":{"press":{"action":"dispatch","params":{"actionId":"order","select":["/ui/size"]}}}}}},
        "state":{"ui":{"size":"大杯","order":{"status":"idle","message":""}}}},
       "actions":{"order":{"label":"滑動下單","intent":{"type":"task","prompt":"在美團再來一單我最近的那杯咖啡，到付款頁停下。","into":"/ui/order"}}}}
    """
  }
}
