package org.agentos.agent.home

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.agentos.agent.home.assistant.*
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
import org.robolectric.shadows.ShadowLog
import org.robolectric.util.ReflectionHelpers
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AssistantSessionIslandTest {
  private val app = RuntimeEnvironment.getApplication()
  private val session = AssistantSession.get(app)
  private val state get() = session.state.value
  private val input = object : PipedInputStream() {
    @Volatile var reads = 0
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
      reads++
      return super.read(buffer, offset, length)
    }
  }
  private val events = PipedOutputStream(input)
  private lateinit var gateway: ChatGateway

  @Before fun connect() {
    Settings.Global.putInt(app.contentResolver, Settings.Global.DEVICE_PROVISIONED, 1)
    Settings.Secure.putInt(app.contentResolver, DeviceSetup.USER_SETUP_COMPLETE, 1)
    shadowOf(app.getSystemService(UserManager::class.java)!!).setUserUnlocked(true)
    gateway = Robolectric.setupContentProvider(ChatGateway::class.java, AgentGateway.AUTHORITY)
    shadowOf(app.contentResolver).registerInputStream(Uri.parse(STREAM), input)
  }

  @After fun finish() {
    // Each Robolectric test has its own Application and main looper.
    ReflectionHelpers.getField<CoroutineScope>(session, "scope").cancel()
    ReflectionHelpers.setStaticField(AssistantSession::class.java, "instance", null)
    events.close()
    input.close()
  }

  private fun snapshot(seq: Int, status: String = "completed", id: String = "last", answer: String = "Answer") {
    val message = """{"schema":"taku.session-events/1","brokerEpoch":"epoch","threadId":"chat","seq":$seq,
      "method":"session/snapshot","params":{"thread":{"id":"chat","turns":[
        {"id":"first","status":"completed","items":[{"id":"a","type":"agentMessage","text":"Earlier"}]},
        {"id":"$id","status":"$status","items":[{"id":"q","type":"userMessage","text":"Question"},
          {"id":"b","type":"agentMessage","text":${JSONObject.quote(answer)}}]}
      ]}}}"""
    events.write((JSONObject(message).toString() + "\n").toByteArray())
    events.flush()
    // The reader waits for main-thread publication before requesting the next line.
    await { input.reads > seq }
  }

  private fun await(condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!condition()) {
      check(System.nanoTime() < deadline) { "Session did not settle: $state" }
      shadowOf(Looper.getMainLooper()).idle()
      Thread.sleep(1)
    }
  }

  private fun showReply(status: String = "completed") {
    session.resume("chat")
    snapshot(1, status)
    await { state.turn?.turnId == "last" && state.draft == "draft" && state.task == gateway.task }
  }

  @Test fun desktopTextAndHoldWaitForSetupAndRecoverWithoutRestart() {
    Settings.Secure.putInt(app.contentResolver, DeviceSetup.USER_SETUP_COMPLETE, 0)
    session.open(EntryMode.Text)
    session.beginDesktopHold()
    session.startDictation()
    assertFalse(session.voiceStartPending)
    assertEquals(EntryMode.None, state.entry)
    assertFalse(session.gesture.held)
    Settings.Secure.putInt(app.contentResolver, DeviceSetup.USER_SETUP_COMPLETE, 1)
    session.open(EntryMode.Text)
    assertEquals(EntryMode.Text, state.entry)
  }

  @Test fun aVisibleChatCannotStartDictationOrSpeechDuringSetup() {
    val chat = ChatVoiceSession.get(app)
    chat.enter("owner", "chat")
    try {
      Settings.Secure.putInt(app.contentResolver, DeviceSetup.USER_SETUP_COMPLETE, 0)
      assertEquals("PHONE_NOT_READY", assertThrows(AssistantException::class.java) { chat.start("chat") }.code)
      assertEquals("PHONE_NOT_READY", assertThrows(AssistantException::class.java) { chat.speak("chat", "reply", "Read me") }.code)
      assertNull(chat.dictation.value)
      assertNull(chat.speech.value)
    } finally {
      chat.leave("owner")
    }
  }

  @Test fun openingConversationThenPowerKeyLeavesOnlyInputUntilExplicitResume() {
    showReply()
    val request = state.expansionRequest
    session.openConversation()
    await { state.island == IslandMode.Hidden }
    assertEquals("chat", shadowOf(app).nextStartedActivity.getStringExtra("threadId"))
    assertNull(state.turn)
    session.open(EntryMode.Text)
    assertEquals(EntryMode.Text, state.entry)
    assertEquals(IslandMode.Hidden, state.island)
    assertEquals(request, state.expansionRequest)
    assertNull(state.turn)
    assertEquals("chat", state.threadId)
    assertEquals("draft", state.draft)
    snapshot(2)
    assertNull("reconnect must not restore either old reply", state.turn)
    assertEquals(IslandMode.Hidden, state.island)
    session.closeEntry()
    session.resume("chat")
    assertEquals(IslandMode.Expanded, state.island)
    assertTrue(state.expansionRequest > request)
    assertEquals("Answer", state.turn?.reply)
  }

  @Test fun onlyTheMatchingChatConsumesTheResult() {
    showReply()
    session.onChatVoiceFocus("another")
    session.onChatVoiceFocus(null)
    assertEquals("Answer", state.turn?.reply)
    session.onChatVoiceFocus("chat")
    assertEquals(IslandMode.Hidden, state.island)
    assertNull(state.turn)
    assertFalse(session.reclaim("chat"))
  }

  @Test fun textEntryConsumesATurnThatFinishedWhileHidden() {
    showReply("inProgress")
    assertTrue(session.reclaim("chat"))
    assertTrue(state.working)
    snapshot(2)
    assertEquals("Answer", state.turn?.reply)
    session.open(EntryMode.Text)
    assertNull(state.turn)
    assertEquals(IslandMode.Hidden, state.island)
    snapshot(3, "inProgress", "new")
    assertEquals("new", state.turn?.turnId)
    assertTrue(state.working)
  }

  @Test fun reclaimRetiresFailureActionsButKeepsTheDraft() {
    showReply("failed")
    assertEquals("TURN_FAILED", state.error)
    assertEquals("Question", state.failedText)
    assertTrue(session.reclaim("chat"))
    assertNull(state.failedText)
    assertNull(state.error)
    assertNull(state.turn)
    assertEquals("draft", state.draft)
  }

  @Test fun aNewHandoffCanStillRevealItsOwnAnswer() {
    showReply()
    assertTrue(session.reclaim("chat"))
    session.handoff("chat", "new", "job")
    snapshot(2, id = "new")
    await { state.turn?.turnId == "new" && state.revealPending }
    assertEquals(IslandMode.Expanded, state.island)
  }

  // Retest of Astra R1 #1: a request Home sends in the handed-off conversation ends the wait for the
  // earlier figurine reply. That wait neither claims the island for the old app nor opens its card.
  @Test fun aNewRequestInTheSameConversationEndsTheReminderWait() {
    val figurine = "org.agentos.localapp.figurine.f${"ab".repeat(16)}"
    session.handoff("chat", "fig", "job")
    snapshot(1, id = "fig", answer = "Your figurine is ready.\ntaku-figurine-app:$figurine")
    await { state.handoff?.reminder?.packageName == figurine && gateway.islandCalls.isNotEmpty() }
    session.send("Make another")
    assertNull(state.handoff)
    // Well past the 10 s reminder deadline and every claim retry.
    repeat(20) {
      shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
      Thread.sleep(10)
    }
    assertTrue(gateway.islandCalls.none { it.optBoolean("claim") })
    assertFalse(state.revealPending)
    assertNull(state.handoff)
  }

  @Test fun openingInputStillShowsApprovalCards() {
    gateway.task = "needs_user"
    showReply()
    session.openConversation()
    await { state.island == IslandMode.Hidden }
    session.open(EntryMode.Text)
    assertTrue(state.needsUser)
    assertEquals("last", state.turn?.turnId)
    assertEquals(IslandMode.Expanded, state.island)
  }

  @Test fun outfitSendKeepsItsSystemFrameThroughImeDismissalAndActivityStop() {
    showReply()
    val now = android.os.SystemClock.elapsedRealtime()
    val jpeg = byteArrayOf(-1, -40, -1, -39)
    SystemInvocation.latest = "screen"
    session.beginCharacterInvocation("screen", true, "screen", true, now)
    session.finishCharacterCapture("screen", "com.android.gallery3d", now, now, jpeg)
    assertEquals("screen", session.openOverlayText("screen", restoring = false))

    session.send("帮我试穿这件西装")
    assertTrue(state.sending)
    assertEquals("帮我试穿这件西装", state.pending)
    assertNull(state.characterTryOn)
    session.closeEntry()
    session.onCharacterTextStopped("screen")
    assertEquals(EntryMode.None, state.entry)
    assertEquals("screen", session.toJson().getJSONObject("outfitReference").getString("invocationId"))

    session.beginCharacterInvocation("next", true, "next", true, now)
    assertTrue(jpeg.all { it == 0.toByte() })
    assertTrue(session.toJson().isNull("outfitReference"))
  }

  @Test fun onlyOutfitSurvivesWaitingInTheComposerBeyondTheCharacterDeadline() {
    showReply()
    val now = android.os.SystemClock.elapsedRealtime()
    val jpeg = byteArrayOf(-1, -40, -1, -39)
    SystemInvocation.latest = "screen"
    session.beginCharacterInvocation("screen", true, "screen", true, now)
    session.finishCharacterCapture("screen", "com.zhiliaoapp.musically", now, now, jpeg)
    session.openOverlayText("screen", restoring = false)
    assertFalse(session.toJson().isNull("characterReference"))

    shadowOf(Looper.getMainLooper()).idleFor(246, TimeUnit.SECONDS)
    val afterWait = session.toJson()
    assertTrue(afterWait.isNull("characterReference"))
    assertEquals("screen", afterWait.getJSONObject("outfitReference").getString("invocationId"))
    assertTrue(afterWait.getJSONObject("outfitReference").isNull("expiresAtElapsedMs"))
    session.send("帮我试穿这件")
    session.closeEntry()
    session.onCharacterTextStopped("screen")
    assertEquals("帮我试穿这件", state.pending)
    assertEquals("screen", session.toJson().getJSONObject("outfitReference").getString("invocationId"))
    session.reset()
    assertTrue(jpeg.all { it == 0.toByte() })
  }

  @Test fun dismissingALongOpenComposerWithoutSendingWipesTheOriginalScreen() {
    showReply()
    val now = android.os.SystemClock.elapsedRealtime()
    val jpeg = byteArrayOf(-1, -40, -1, -39)
    session.beginCharacterInvocation("screen", true, "screen", false, now)
    session.finishCharacterCapture("screen", "com.android.gallery3d", now, now, jpeg)
    session.openOverlayText("screen", restoring = false)
    shadowOf(Looper.getMainLooper()).idleFor(121, TimeUnit.SECONDS)
    assertFalse(session.toJson().isNull("outfitReference"))
    session.closeEntry()
    assertTrue(session.toJson().isNull("outfitReference"))
    assertTrue(jpeg.all { it == 0.toByte() })
  }

  @Test fun nativeToolRequiresASubmittedScreenAndTheMatchingAgentCall() {
    showReply()
    val now = android.os.SystemClock.elapsedRealtime()
    val jpeg = byteArrayOf(-1, -40, -1, -39)
    SystemInvocation.latest = "outfit-screen"
    session.beginCharacterInvocation("gesture", true, "outfit-screen", false, now)
    session.finishCharacterCapture("gesture", "com.android.gallery3d", now, now, jpeg)
    session.openOverlayText("gesture", restoring = false)
    fun request() = runBlocking { session.requestOutfitTool(OutfitTarget.Top) }
    assertEquals("NO_FRESH_REFERENCE", (request() as CharacterTryOn.RequestResult.Unavailable).code)
    assertFalse(session.toJson().isNull("outfitReference"))

    session.send("帮我试穿这件")
    session.closeEntry()
    val turn = SessionStreamState.Turn("outfit-turn", JSONObject().put("status", "inProgress"))
    turn.items["call"] = JSONObject().put("type", "mcpToolCall").put("server", "taku_outfit")
      .put("tool", "try_on_outfit").put("arguments", JSONObject()).put("id", "call").put("status", "inProgress")
    val flow = ReflectionHelpers.getField<MutableStateFlow<AssistantState>>(session, "flow")
    flow.value = state.copy(turn = ThreadProjection.view(turn, JSONObject()), task = "running", sending = false)
    // The fixture has no signed Try-On app. Reaching the real readiness check
    // proves the tool claimed its own frame, without faking a successful card.
    assertEquals("OUTFIT_UNAVAILABLE", (request() as CharacterTryOn.RequestResult.Unavailable).code)
    assertTrue(session.toJson().isNull("outfitReference"))
    assertTrue(jpeg.all { it == 0.toByte() })
    val logs = ShadowLog.getLogsForTag("TakuOutfit").map { it.msg }
    val prefix = logs.last { it.endsWith(" event=created") }.substringBefore(' ')
    assertTrue(prefix.matches(Regex("ref=[0-9]+")))
    val events = logs.filter { it.startsWith("$prefix ") }.map { it.substringAfter("event=") }
    assertTrue(events.containsAll(listOf("created", "captured", "submitted", "claimed reason=outfit",
      "released reason=unavailable", "request_failed reason=OUTFIT_UNAVAILABLE")))
    assertEquals(1, events.count { it.startsWith("released ") })
    assertTrue(logs.none { it.contains("outfit-screen") || it.contains("gesture") ||
      it.contains("gallery3d") || it.contains("帮我试穿这件") || it.contains("outfit-turn") })
  }

  @Test fun failedMeetingToolChecksOnceAndKeepsTheSubmittedScreenUnclaimed() {
    showReply()
    val now = android.os.SystemClock.elapsedRealtime()
    val jpeg = byteArrayOf(-1, -40, -1, -39)
    SystemInvocation.latest = "album-screen"
    session.beginCharacterInvocation("tap", true, "album-screen", false, now)
    session.finishCharacterCapture("tap", "com.android.gallery3d", now, now, jpeg)
    session.openOverlayText("tap", restoring = false)
    session.send("帮我换装我想试穿这个衣服")
    session.closeEntry()
    val turn = SessionStreamState.Turn("active", JSONObject().put("status", "inProgress"))
    turn.items["meeting"] = JSONObject("""{"id":"meeting","type":"dynamicToolCall","namespace":"taku_phone",
      "tool":"prepare_meeting_look","success":false,"status":"failed",
      "contentItems":[{"type":"inputText","text":"MEETING_LOOK_UNAVAILABLE"}]}""")
    val flow = ReflectionHelpers.getField<MutableStateFlow<AssistantState>>(session, "flow")
    flow.value = state.copy(turn = ThreadProjection.view(turn, JSONObject()), task = "running", sending = false)
    // No signed Try-On is installed here. The read-only probe must leave the frame intact.
    await { session.toJson().optJSONObject("outfitReference")?.optString("readiness") == "unavailable" }
    flow.value = state.copy(turn = state.turn!!.copy(headline = "progress"))
    shadowOf(Looper.getMainLooper()).idle()
    assertEquals(1, ShadowLog.getLogsForTag("TakuOutfit").count { it.msg.contains("event=outfit_check ") })
    assertNull(state.characterTryOn)
    assertEquals("album-screen", session.toJson().getJSONObject("outfitReference").getString("invocationId"))
    assertTrue(jpeg.any { it != 0.toByte() })
    flow.value = state.copy(task = "completed", turn = state.turn!!.copy(active = false))
    await { session.toJson().isNull("outfitReference") }
    assertTrue(jpeg.all { it == 0.toByte() })
  }

  @Test fun aLateCaptureAfterSubmitBelongsToThatRequestOnly() {
    showReply()
    val now = android.os.SystemClock.elapsedRealtime()
    SystemInvocation.latest = "screen"
    session.beginCharacterInvocation("screen", true, "screen", true, now)
    session.openOverlayText("screen", restoring = false)
    session.send("我想要换成这个衣服")
    session.closeEntry()
    assertEquals("我想要换成这个衣服", state.pending)
    val jpeg = byteArrayOf(-1, -40, -1, -39)
    session.finishCharacterCapture("screen", "com.zhiliaoapp.musically", now, now, jpeg)
    assertEquals("screen", session.toJson().getJSONObject("outfitReference").getString("invocationId"))
    session.reset()
    assertTrue(jpeg.all { it == 0.toByte() })
    assertTrue(session.toJson().isNull("outfitReference"))
  }

  @Test fun openingInputDuringWorkKeepsFollowingItsProgress() {
    showReply("inProgress")
    session.openConversation()
    await { state.island == IslandMode.Hidden }
    session.open(EntryMode.Text)
    assertTrue(state.working)
    assertEquals("last", state.turn?.turnId)
    assertEquals(IslandMode.Expanded, state.island)
  }

  class ChatGateway : ContentProvider() {
    @Volatile var task = "completed"
    /** Every `figurine/island` call's params; the reminder stays pending, and a claim would get the card. */
    val islandCalls = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
      val result = when (method) {
        "subscribeSession" -> """{"streamUri":"$STREAM"}"""
        "figurine/island" -> {
          val params = JSONObject(arg ?: "{}").also { islandCalls += it }
          """{"island":"${if (params.optBoolean("claim")) "card" else "pending"}"}"""
        }
        "readSession" -> """{"task":{"id":"job","state":"$task"}}"""
        "composer/read" -> """{"threadId":"chat","revision":"1","text":"draft","attachments":[],"pendingReceipts":[]}"""
        else -> return null
      }
      return Bundle().apply { putString("result", """{"ok":true,"result":$result}""") }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
      sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
  }

  companion object {
    private const val STREAM = "content://${AgentGateway.AUTHORITY}/events/chat"
  }
}
