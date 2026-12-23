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
import java.io.InterruptedIOException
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
    broker.turn(MAIN, "old", "completed", "Old answer")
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
          line = try { lines.take() } catch (_: InterruptedException) { throw InterruptedIOException() }
          at = 0
          if (line.isEmpty()) { closed = true; return -1 }
        }
        val n = minOf(length, line.size - at)
        line.copyInto(buffer, offset, at, at + n)
        at += n
        return n
      }
      override fun close() { closed = true }
    }

    @Volatile var main: String? = null
    @Volatile var failMainReads = 0
    @Volatile var refuseStreams = false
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

    @Synchronized fun turn(thread: String, id: String, status: String, answer: String? = null) {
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
      return JSONObject().put("streamUri", uri).put("subscriptionId", "")
    }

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
        "subscribeSession" -> subscribe(thread)
        "createThread" -> JSONObject().put("thread", JSONObject().put("id", "created-1"))
        "sendMessage" -> {
          turn(thread, "sent-1", if (answersAtOnce == null) "inProgress" else "completed", answersAtOnce)
          JSONObject().put("threadId", thread).put("requestId", params.getString("requestId")).put("state", "accepted").put("taskId", "job")
        }
        "readSession" -> JSONObject().put("native", JSONObject().put("activeTurnId", JSONObject.NULL))
        "composer/read" -> JSONObject("""{"threadId":"$thread","revision":"1","text":"","attachments":[],"pendingReceipts":[]}""")
        "manageAssistant", "accounts/agyRead" -> JSONObject()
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
