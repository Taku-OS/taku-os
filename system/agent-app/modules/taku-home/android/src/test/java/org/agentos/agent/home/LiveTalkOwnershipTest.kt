package org.agentos.agent.home

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.HomeAssistantAccess
import org.agentos.agent.home.assistant.HomeAssistantAccess.Caller
import org.agentos.agent.home.assistant.HomeAssistantAccess.LiveOwner
import org.agentos.agent.home.assistant.HomeAssistantProvider
import org.agentos.agent.home.assistant.LiveTalk
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowProcess
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A Live call is its owner's: no scope lets another app see it, operate it or approve a task in it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LiveTalkOwnershipTest {
  private val own = 10_050
  private val call = LiveOwner(own, own, "s1")
  private val taku = Caller(own, trusted = true)
  private val shell = Caller(2000, trusted = true)
  private val app = Caller(10_099, trusted = false)
  private val methods = listOf("assistant/live-get", "assistant/live-stop", "assistant/live-toggle-mic", "assistant/live-set-mic",
    "assistant/live-set-video", "assistant/live-text", "assistant/live-open", "assistant/live-start", "assistant/live-confirm", "assistant/live-something-new")

  private fun refusal(method: String, caller: Caller, owner: LiveOwner? = call, session: String? = "s1", approved: Boolean? = null) =
    HomeAssistantAccess.liveRefusal(method, JSONObject().put("sessionId", session).put("approved", approved), caller, owner, own)

  @Test fun anotherAppReachesNoLiveMethodOfSomeoneElsesCall() {
    for (method in methods) {
      assertEquals(method, "PERMISSION_DENIED", refusal(method, app))
      assertEquals("$method without a call", "PERMISSION_DENIED", refusal(method, app, owner = null))
      assertNull(method, refusal(method, taku))
      assertNull(method, refusal(method, shell))
    }
    assertNull("other methods have their own scopes", refusal("assistant/get", app))
  }

  @Test fun anAppReachesOnlyTheVeryCallThatIsItsOwn() {
    val theirs = LiveOwner(own, app.uid, "s2")
    assertNull(refusal("assistant/live-stop", app, theirs, "s2"))
    assertEquals("a later call of the same app", "PERMISSION_DENIED", refusal("assistant/live-stop", app, theirs, "s1"))
    assertEquals("which call is not said", "PERMISSION_DENIED", refusal("assistant/live-stop", app, theirs, null))
    assertEquals("USER_CONFIRMATION_REQUIRED", refusal("assistant/live-confirm", app, theirs, "s2", approved = true))
  }

  @Test fun anotherAndroidUserIsAnotherOwnerEvenWithOurSignature() {
    assertEquals("PERMISSION_DENIED", refusal("assistant/live-get", Caller(1_010_050, trusted = true)))
  }

  /** Taku runs in user 10 there, whoever asked for the call. */
  @Test fun aCallBelongsToTheUserItRunsInWhoeverStartedIt() {
    val host = 1_010_050
    for (starter in listOf(host, 0, 1000)) {
      val call = LiveOwner(host, starter, "s1")
      fun refusal(method: String, uid: Int, approved: Boolean? = null) = HomeAssistantAccess.liveRefusal(method,
        JSONObject().put("sessionId", "s1").put("approved", approved), Caller(uid, trusted = true), call, host)
      for (method in methods) {
        for (uid in listOf(host, 1_002_000, 0, 1000)) assertNull("$method by $uid, started by $starter", refusal(method, uid))
        for (uid in listOf(2000, own, 1_110_050)) assertEquals("$method by $uid, started by $starter", "PERMISSION_DENIED", refusal(method, uid))
      }
      assertNull("its own screen approves", refusal("assistant/live-confirm", host, approved = true))
      val state = JSONObject().put("liveTalk", JSONObject().put("sessionId", "s1"))
      assertTrue(HomeAssistantAccess.withoutForeignLive(JSONObject(state.toString()), Caller(2000, trusted = true), call, host).isNull("liveTalk"))
      assertFalse(HomeAssistantAccess.withoutForeignLive(state, Caller(host, trusted = true), call, host).isNull("liveTalk"))
    }
  }

  @Test fun theAppOfAnotherUserKeepsACallThatRootStartedThere() {
    val app = RuntimeEnvironment.getApplication()
    val host = 1_010_050
    val before = android.os.Process.myUid()
    ShadowProcess.setUid(host)
    val provider = Robolectric.setupContentProvider(HomeAssistantProvider::class.java, "org.agentos.agent.home-assistant")
    val session = AssistantSession.get(app)
    try {
      shadowOf(app.packageManager).apply {
        getInternalMutablePackageInfo(app.packageName).signatures = arrayOf(android.content.pm.Signature("01"))
        setPackagesForUid(host, app.packageName)
      }
      val live = ReflectionHelpers.getField<LiveTalk>(session, "live")
      live.begin("chat")
      ReflectionHelpers.setField(session, "liveStartedBy", 0)
      fun get(uid: Int): JSONObject { ShadowBinder.setCallingUid(uid); return JSONObject(provider.call("assistant/live-get", null, null).getString("result")!!) }
      for (uid in listOf(host, 0)) get(uid).let { assertTrue("$uid: $it", it.getBoolean("ok")) }
      assertEquals("the shell of the first user", "PERMISSION_DENIED", get(2000).getString("code"))
      live.close()
    } finally {
      ShadowBinder.reset(); ShadowProcess.setUid(before)
      ReflectionHelpers.getField<CoroutineScope>(session, "scope").cancel()
      ReflectionHelpers.setStaticField(AssistantSession::class.java, "instance", null)
      // Whatever the session still has posted would be dropped with this test, and the next one's Compose waits for it.
      shadowOf(Looper.getMainLooper()).idle()
    }
  }

  @Test fun theFirstCallToo() {
    assertNull(refusal("assistant/live-start", taku, owner = null))
    for (method in methods) assertEquals("$method from another user", "PERMISSION_DENIED", refusal(method, Caller(1_010_050, trusted = true), owner = null))
    for (uid in listOf(0, 1000)) assertNull("uid $uid acts for every user", refusal("assistant/live-start", Caller(uid, trusted = true), owner = null))
    val state = JSONObject().put("liveTalk", JSONObject().put("error", "MIC_LOST"))
    assertTrue(HomeAssistantAccess.withoutForeignLive(state, Caller(1_010_050, trusted = true), null, own).isNull("liveTalk"))
  }

  /** What a caller reads is decided where it is read, not before the wait for the saved draft. */
  @Test fun aCallThatBeginsWhileTheDraftIsReadIsNotShownToAnotherUser() {
    val app = RuntimeEnvironment.getApplication()
    val provider = Robolectric.setupContentProvider(HomeAssistantProvider::class.java, "org.agentos.agent.home-assistant")
    Robolectric.setupContentProvider(SlowGateway::class.java, AgentGateway.AUTHORITY)
    val session = AssistantSession.get(app)
    val other = 1_010_050
    shadowOf(app.packageManager).apply {
      getInternalMutablePackageInfo(app.packageName).signatures = arrayOf(android.content.pm.Signature("01"))
      setPackagesForUid(other, app.packageName)
    }
    try {
      for ((uid, visible) in listOf(other to false, 1000 to true)) {
        SlowGateway.reading = CountDownLatch(1); SlowGateway.answer = CountDownLatch(1)
        var reply: JSONObject? = null
        val caller = Thread {
          ShadowBinder.setCallingUid(uid)
          reply = JSONObject(provider.call("assistant/get", null, null).getString("result")!!)
        }.apply { start() }
        await { check(caller.isAlive) { "answered without the draft: $reply" }; SlowGateway.reading.count == 0L }
        val live = ReflectionHelpers.getField<LiveTalk>(session, "live")
        live.begin("chat-$uid")
        SlowGateway.answer.countDown()
        await { !caller.isAlive }
        assertTrue("$reply", reply!!.getBoolean("ok"))
        val shown = reply!!.getJSONObject("result")
        assertEquals("uid $uid: $shown", visible, !shown.isNull("liveTalk"))
        if (visible) assertEquals("chat-$uid", shown.getJSONObject("liveTalk").getString("threadId"))
        live.close()
      }
    } finally {
      ShadowBinder.reset()
      ReflectionHelpers.getField<CoroutineScope>(session, "scope").cancel()
      ReflectionHelpers.setStaticField(AssistantSession::class.java, "instance", null)
    }
  }

  private fun await(condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!condition()) {
      check(System.nanoTime() < deadline) { "never happened" }
      shadowOf(Looper.getMainLooper()).idle()
      Thread.sleep(1)
    }
  }

  /** The Agent gateway, answering the read of a draft only when told to. */
  class SlowGateway : ContentProvider() {
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
      if (method == "composer/read") { reading.countDown(); answer.await(5, TimeUnit.SECONDS) }
      return Bundle().apply { putString("result", """{"ok":false,"code":"UNAVAILABLE"}""") }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    companion object { @Volatile var reading = CountDownLatch(0); @Volatile var answer = CountDownLatch(0) }
  }

  @Test fun onlyTheCallsOwnScreenApprovesATask() {
    assertNull(refusal("assistant/live-confirm", taku, approved = true))
    assertEquals("USER_CONFIRMATION_REQUIRED", refusal("assistant/live-confirm", shell, approved = true))
    assertNull("anyone who may operate the call may refuse", refusal("assistant/live-confirm", shell, approved = false))
  }

  @Test fun theStateOfTheSessionLeavesOutAForeignCall() {
    fun state() = JSONObject().put("draft", "hello").put("liveTalk", JSONObject().put("sessionId", "s1"))
    assertTrue(HomeAssistantAccess.withoutForeignLive(state(), app, call, own).run { isNull("liveTalk") && getString("draft") == "hello" })
    assertTrue("why the last call failed", HomeAssistantAccess.withoutForeignLive(state(), app, null, own).isNull("liveTalk"))
    assertFalse(HomeAssistantAccess.withoutForeignLive(state(), shell, call, own).isNull("liveTalk"))
  }

  @Test fun aGrantFromThePermissionCenterDoesNotOpenTheProvider() {
    val provider = Robolectric.setupContentProvider(HomeAssistantProvider::class.java, "org.agentos.agent.home-assistant")
    Settings.Global.putInt(provider.context!!.contentResolver, Settings.Global.DEVICE_PROVISIONED, 1)
    ShadowBinder.setCallingUid(app.uid)
    try {
      for (method in methods) assertEquals(method, "PERMISSION_DENIED",
        JSONObject(provider.call(method, """{"sessionId":"s1","approved":true}""", null).getString("result")!!).getString("code"))
    } finally { ShadowBinder.reset() }
  }
}
