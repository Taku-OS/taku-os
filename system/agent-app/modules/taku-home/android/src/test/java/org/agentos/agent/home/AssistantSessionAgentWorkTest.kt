package org.agentos.agent.home

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import org.agentos.agent.home.assistant.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The island follows the turns of the agent's own conversation, whoever started them. The gateway here
 * keeps the turns, and every subscription is a stream of its own that opens with a snapshot of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantSessionAgentWorkTest {
  private val app = RuntimeEnvironment.getApplication()
  private lateinit var broker: Broker
  private lateinit var session: AssistantSession
  private val state get() = session.state.value

  @Before fun connect() {
    broker = Robolectric.setupContentProvider(Broker::class.java, AgentGateway.AUTHORITY)
    broker.turn(MAIN, "old", "completed", "Old answer", at = System.currentTimeMillis() - 3_600_000)
    broker.main = MAIN
  }

  private fun start() { session = AssistantSession.get(app) }

  /** Home at rest, already listening to TAKU's conversation. */
  private fun startAtRest() {
    start()
    settle()
  }

  @After fun finish() {
    // Each Robolectric test has its own Application and main looper.
    ReflectionHelpers.getField<CoroutineScope>(session, "scope").cancel()
    ReflectionHelpers.setStaticField(AssistantSession::class.java, "instance", null)
    broker.dropStreams()
  }

  private fun await(condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!condition()) {
      check(System.nanoTime() < deadline) { "Did not settle: $state" }
      shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
      Thread.sleep(2)
    }
  }

  /** Lets what is under way finish, for the checks that nothing happened. */
  private fun settle() = repeat(60) {
    shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
    Thread.sleep(2)
  }

  private fun awaitCapsule(turn: String) {
    await { state.island == IslandMode.Collapsed && state.turn?.turnId == turn }
    assertTrue(state.working)
    assertEquals(turn, state.handoff?.turnId)
  }

  private fun awaitAnswer(answer: String) {
    await { state.revealPending && state.turn?.reply == answer }
    assertEquals(IslandMode.Expanded, state.island)
    assertNull(state.handoff)
  }

  @Test fun aTurnInTakusConversationReachesTheIslandThoughHomeFollowedNothing() {
    startAtRest()
    assertNull("an old answer is not news", state.threadId)
    broker.turn(MAIN, "new", "inProgress")
    awaitCapsule("new")
    assertEquals(MAIN, state.threadId)
    broker.turn(MAIN, "new", "completed", "Done")
    awaitAnswer("Done")
  }

  @Test fun aTaskSentByLiveShowsEvenWhenTheVoiceSessionEndsRightAway() {
    startAtRest()
    val live = TakuLiveTasks(app) { fail("a closed voice session reports nothing: $it") }
    assertNull(live.send("look up the weather"))
    live.close()
    await { broker.count("sendMessage") == 1 }
    awaitCapsule("sent-1")
    broker.turn(MAIN, "sent-1", "completed", "Sunny")
    awaitAnswer("Sunny")
  }

  @Test fun anAnswerThatIsAlreadyFinishedInTheFirstSnapshotStillOpensOnce() {
    startAtRest()
    // The stream is down while the whole turn runs; the next one opens with it finished.
    broker.refuseStreams = true
    broker.dropStreams()
    broker.turn(MAIN, "quick", "completed", "Quick answer")
    broker.refuseStreams = false
    awaitAnswer("Quick answer")
    session.revealShown()
    session.reset()
    await { broker.watching(MAIN) }
    settle()
    assertNull("the same answer never opens again", state.threadId)
    assertEquals(IslandMode.Hidden, state.island)
  }

  @Test fun aTurnThatRanAndFinishedBeforeTheFirstSubscriptionStillOpensOnce() {
    broker.refuseStreams = true
    start()
    settle()
    broker.turn(MAIN, "quick", "completed", "Quick answer")
    // The record that dates it cannot be read at first either.
    broker.failListReads = 2
    broker.refuseStreams = false
    awaitAnswer("Quick answer")
    session.revealShown()
    session.reset()
    await { broker.watching(MAIN) }
    settle()
    assertNull("the same answer never opens again", state.threadId)
  }

  @Test fun anAnswerFromBeforeHomeStartedStaysClosedThoughTheFirstSubscriptionIsLate() {
    broker.refuseStreams = true
    start()
    settle()
    broker.refuseStreams = false
    await { broker.watching(MAIN) }
    settle()
    assertNull(state.threadId)
    assertEquals(IslandMode.Hidden, state.island)
  }

  @Test fun anAnswerAlreadyReadInTheChatBeforeTheFirstSubscriptionStaysClosed() {
    broker.refuseStreams = true
    start()
    settle()
    broker.turn(MAIN, "quick", "completed", "Quick answer")
    broker.unread = false
    broker.refuseStreams = false
    await { broker.watching(MAIN) }
    settle()
    assertNull(state.threadId)
  }

  @Test fun aTurnStoppedBeforeTheFirstSubscriptionOpensNothing() {
    broker.refuseStreams = true
    start()
    settle()
    broker.turn(MAIN, "answered", "completed", "Answer")
    broker.turn(MAIN, "stopped", "interrupted")
    broker.refuseStreams = false
    await { broker.watching(MAIN) }
    settle()
    assertNull(state.threadId)
  }

  /** Home checks every five minutes; another conversation becomes the agent's between the second check and the third. */
  private fun anotherMainConversationAnswered(secondsAgo: Long) {
    startAtRest()
    shadowOf(Looper.getMainLooper()).idleFor(301, TimeUnit.SECONDS)
    settle()
    broker.turn(OTHER, "theirs", "completed", "Their answer", at = System.currentTimeMillis() - secondsAgo * 1_000)
    broker.main = OTHER
    shadowOf(Looper.getMainLooper()).idleFor(301, TimeUnit.SECONDS)
    await { broker.watching(OTHER) }
  }

  @Test fun anAnswerFromBeforeItsConversationBecameTheAgentsStaysClosed() {
    anotherMainConversationAnswered(secondsAgo = 400)
    settle()
    assertNull(state.threadId)
  }

  @Test fun anAnswerSinceTheLastCheckOpensWhenItsConversationBecameTheAgents() {
    anotherMainConversationAnswered(secondsAgo = 100)
    awaitAnswer("Their answer")
  }

  @Test fun aCallRecordAfterTheRunningTurnDoesNotHideIt() {
    startAtRest()
    broker.turn(MAIN, "new", "inProgress")
    broker.turn(MAIN, "live-call:xyz", "completed")
    awaitCapsule("new")
    settle()
    assertEquals("new", state.turn?.turnId)
    broker.turn(MAIN, "new", "completed", "Done")
    awaitAnswer("Done")
  }

  @Test fun aTaskRefusedAfterTheVoiceSessionEndedSaysSoOnTheIsland() {
    startAtRest()
    broker.agentMissing = true
    val live = TakuLiveTasks(app) { fail("a closed voice session reports nothing: $it") }
    assertNull(live.send("look up the weather"))
    live.close()
    await { state.revealPending }
    assertEquals(IslandMode.Expanded, state.island)
    assertEquals("LIVE_TASK_AGENT_MISSING", state.error)
    assertEquals("look up the weather", state.failedText)
    assertNull("a new conversation must not be made for it", state.retryText)
    assertEquals(0, broker.count("sendMessage") + broker.count("createThread"))
  }

  @Test fun aRefusedTaskWaitsForTheTaskThatIsRunning() {
    startAtRest()
    broker.turn(MAIN, "new", "inProgress")
    awaitCapsule("new")
    broker.agentMissing = true
    val live = TakuLiveTasks(app) {}
    live.send("look up the weather")
    live.close()
    settle()
    assertEquals("new", state.turn?.turnId)
    assertNull(state.error)
    broker.turn(MAIN, "new", "completed", "Done")
    awaitAnswer("Done")
    session.revealShown()
    session.reset()
    await { state.error == "LIVE_TASK_AGENT_MISSING" && state.revealPending }
    // And its card is not replaced by the next task before it could be read.
    broker.turn(MAIN, "next", "inProgress")
    settle()
    assertEquals("LIVE_TASK_AGENT_MISSING", state.error)
    session.dismiss()
    awaitCapsule("next")
  }

  @Test fun openingARefusedTaskShowsTheChatWithoutMakingAConversation() {
    startAtRest()
    broker.agentMissing = true
    val live = TakuLiveTasks(app) {}
    live.send("look up the weather")
    live.close()
    await { state.revealPending }
    session.openConversation()
    settle()
    assertNull(shadowOf(app).nextStartedActivity.getStringExtra("threadId"))
    assertEquals(0, broker.count("createThread"))
    assertEquals(IslandMode.Hidden, state.island)
    assertNull(state.error)
  }

  @Test fun leavingAConversationGivesItsStreamBackAtOnce() {
    startAtRest()
    session.resume(OTHER)
    await { broker.watching(OTHER) }
    session.reset()
    // Nothing is sent on either stream: a blocked read must not hold the lease until the next event.
    await { !broker.watching(OTHER) && broker.leases.size == 1 }
    session.resume(MAIN)
    await { broker.leases.size == 1 && broker.subscribed(MAIN) == 2 }
  }

  @Test fun anAnswerThatIsAlreadyFinishedAlsoOpensWhenHomeFollowsTheConversation() {
    start()
    session.resume(MAIN)
    await { state.turn?.turnId == "old" }
    assertTrue(session.reclaim(MAIN))
    settle()
    assertEquals(IslandMode.Hidden, state.island)
    broker.turn(MAIN, "quick", "completed", "Quick answer")
    awaitAnswer("Quick answer")
  }

  @Test fun aTurnSeenStartingAndEndingAtOnceStillOpensItsAnswer() {
    startAtRest()
    // As when a reconnected stream replays both events in one go.
    broker.turn(MAIN, "burst", "inProgress")
    broker.turn(MAIN, "burst", "completed", "Burst answer")
    Thread.sleep(50)
    awaitAnswer("Burst answer")
  }

  @Test fun aTurnRunningWhenHomeStartsIsFollowed() {
    broker.turn(MAIN, "running", "inProgress")
    start()
    awaitCapsule("running")
  }

  @Test fun anotherConversationAtWorkKeepsTheIslandUntilItIsDone() {
    broker.turn(OTHER, "theirs", "inProgress")
    startAtRest()
    session.handoff(OTHER, "theirs", null)
    awaitCapsule("theirs")
    broker.turn(MAIN, "new", "inProgress")
    settle()
    assertEquals(OTHER, state.threadId)
    broker.turn(OTHER, "theirs", "completed", "Their answer")
    awaitAnswer("Their answer")
    settle()
    assertEquals("an answer nobody has seen yet is not replaced", OTHER, state.threadId)
    session.revealShown()
    session.reset()
    awaitCapsule("new")
  }

  @Test fun openHomeInputIsNotReplacedByWorkUntilItCloses() {
    startAtRest()
    broker.main = null
    session.open(EntryMode.Text)
    broker.turn(MAIN, "new", "inProgress")
    settle()
    assertEquals(EntryMode.Text, state.entry)
    assertNull(state.threadId)
    assertNull(state.handoff)
    session.closeEntry()
    awaitCapsule("new")
  }

  @Test fun anUnreadableMainConversationIsAskedForAgainNotReplaced() {
    val saved = "33333333-3333-4333-8333-333333333333"
    app.getSharedPreferences("skydive-tasks", Context.MODE_PRIVATE).edit().putString("conversation", saved).commit()
    broker.turn(saved, "stale", "inProgress")
    broker.failMainReads = 3
    start()
    await { broker.watching(MAIN) }
    assertFalse(broker.wasWatched(saved))
  }

  @Test fun withoutAMainConversationTheVoiceTaskConversationIsFollowedFromItsFirstTurn() {
    broker.main = null
    start()
    settle()
    broker.answersAtOnce = "Already done"
    val live = TakuLiveTasks(app) {}
    live.send("look up the weather")
    live.close()
    awaitAnswer("Already done")
    assertEquals("created-1", state.threadId)
  }

  class Broker : ContentProvider() {
    private class Events(val thread: String) : InputStream() {
      private val lines = LinkedBlockingQueue<ByteArray>()
      private var line = ByteArray(0)
      private var at = 0
      @Volatile var closed = false
      fun send(event: JSONObject) { lines += (event.toString() + "\n").toByteArray() }
      fun end() { lines += ByteArray(0) }
      override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }
      override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed) return -1
        if (at == line.size) {
          line = next()
          at = 0
          if (line.isEmpty()) { closed = true; return -1 }
        }
        val n = minOf(length, line.size - at)
        line.copyInto(buffer, offset, at, at + n)
        at += n
        return n
      }
      /** As on a pipe: an interrupt does not end a blocked read, closing the stream does. */
      private fun next(): ByteArray {
        var interrupted = false
        try {
          while (true) try { return lines.take() } catch (_: InterruptedException) { interrupted = true }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
      }
      override fun close() { closed = true; end() }
    }

    @Volatile var main: String? = null
    @Volatile var failMainReads = 0
    @Volatile var failListReads = 0
    @Volatile var unread = true
    /** Every task is refused at once. */
    @Volatile var agentMissing = false
    @Volatile var refuseStreams = false
    /** Subscriptions not given back yet. */
    val leases = CopyOnWriteArrayList<String>()
    private val finishedAt = HashMap<String, Long>()
    /** When set, a sent message is answered before anyone can see it run. */
    @Volatile var answersAtOnce: String? = null
    private val threads = LinkedHashMap<String, LinkedHashMap<String, JSONObject>>()
    private val streams = CopyOnWriteArrayList<Events>()
    private val watched = CopyOnWriteArrayList<String>()
    private val calls = CopyOnWriteArrayList<String>()
    private var seq = 0

    fun count(action: String) = calls.count { it == action }
    fun watching(thread: String) = streams.any { it.thread == thread && !it.closed }
    fun wasWatched(thread: String) = thread in watched
    fun subscribed(thread: String) = watched.count { it == thread }

    @Synchronized fun turn(thread: String, id: String, status: String, answer: String? = null, at: Long = System.currentTimeMillis()) {
      if (status == "completed" && !id.startsWith("live-call:")) finishedAt[thread] = at
      val items = JSONArray().put(JSONObject("""{"id":"q-$id","type":"userMessage","text":"Question"}"""))
      if (answer != null) items.put(JSONObject().put("id", "a-$id").put("type", "agentMessage").put("text", answer))
      threads.getOrPut(thread) { LinkedHashMap() }[id] = JSONObject().put("id", id).put("status", status).put("items", items)
      seq++
      streams.filter { it.thread == thread }.forEach { it.send(snapshot(thread)) }
    }

    @Synchronized fun dropStreams() { streams.forEach { it.end() }; streams.clear() }

    private fun snapshot(thread: String) = JSONObject().put("schema", "taku.session-events/1").put("brokerEpoch", "epoch")
      .put("threadId", thread).put("seq", seq).put("method", "session/snapshot").put("params", JSONObject().put("thread",
        JSONObject().put("id", thread).put("turns", JSONArray(threads[thread]?.values.orEmpty().toList()))))

    @Synchronized private fun subscribe(thread: String): JSONObject {
      if (refuseStreams) return JSONObject()
      val events = Events(thread)
      events.send(snapshot(thread))
      streams += events
      watched += thread
      val uri = "content://${AgentGateway.AUTHORITY}/events/${watched.size}"
      shadowOf(context!!.contentResolver).registerInputStream(Uri.parse(uri), events)
      leases += "lease-${watched.size}"
      return JSONObject().put("streamUri", uri).put("subscriptionId", "lease-${watched.size}")
    }

    @Synchronized private fun rows() = JSONArray(threads.keys.map { id ->
      JSONObject().put("id", id).put("unread", unread).also { row -> finishedAt[id]?.let { row.put("lastReplyAt", it) } } })

    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
      calls += method
      val params = JSONObject(arg ?: "{}")
      val thread = params.optString("threadId")
      val result: JSONObject = when (method) {
        "readMainThread" -> {
          if (failMainReads > 0) { failMainReads--; return failure("BUSY") }
          JSONObject().put("threadId", main ?: JSONObject.NULL)
        }
        "listThreads" -> {
          if (failListReads > 0) { failListReads--; return failure("BUSY") }
          JSONObject().put("data", rows())
        }
        "subscribeSession" -> subscribe(thread)
        "unsubscribeSession" -> { leases -= params.getString("subscriptionId"); JSONObject().put("closed", true) }
        "createThread" -> JSONObject().put("thread", JSONObject().put("id", "created-1"))
        "sendMessage" -> {
          turn(thread, "sent-1", if (answersAtOnce == null) "inProgress" else "completed", answersAtOnce)
          JSONObject().put("threadId", thread).put("requestId", params.getString("requestId")).put("state", "accepted").put("taskId", "job")
        }
        "readSession" -> JSONObject().put("native", JSONObject().put("activeTurnId", JSONObject.NULL))
        "composer/read" -> JSONObject("""{"threadId":"$thread","revision":"1","text":"","attachments":[],"pendingReceipts":[]}""")
        "accounts/agyRead" -> JSONObject().put("installed", !agentMissing)
        "manageAssistant" -> JSONObject()
        else -> return failure("UNKNOWN_METHOD")
      }
      return Bundle().apply { putString("result", JSONObject().put("ok", true).put("result", result).toString()) }
    }
    private fun failure(code: String) = Bundle().apply { putString("result", """{"ok":false,"code":"$code"}""") }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
      sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
  }

  private companion object {
    const val MAIN = "11111111-1111-4111-8111-111111111111"
    const val OTHER = "22222222-2222-4222-8222-222222222222"
  }
}
