package org.agentos.agent.home

import android.provider.Settings
import org.agentos.agent.home.assistant.HomeAssistantAccess
import org.agentos.agent.home.assistant.HomeAssistantAccess.Caller
import org.agentos.agent.home.assistant.HomeAssistantAccess.LiveOwner
import org.agentos.agent.home.assistant.HomeAssistantProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

/** A Live call is its owner's: no scope lets another app see it, operate it or approve a task in it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LiveTalkOwnershipTest {
  private val own = 10_050
  private val call = LiveOwner(own, "s1")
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
    val theirs = LiveOwner(app.uid, "s2")
    assertNull(refusal("assistant/live-stop", app, theirs, "s2"))
    assertEquals("a later call of the same app", "PERMISSION_DENIED", refusal("assistant/live-stop", app, theirs, "s1"))
    assertEquals("which call is not said", "PERMISSION_DENIED", refusal("assistant/live-stop", app, theirs, null))
    assertEquals("USER_CONFIRMATION_REQUIRED", refusal("assistant/live-confirm", app, theirs, "s2", approved = true))
  }

  @Test fun anotherAndroidUserIsAnotherOwnerEvenWithOurSignature() {
    assertEquals("PERMISSION_DENIED", refusal("assistant/live-get", Caller(1_010_050, trusted = true)))
    assertNull(refusal("assistant/live-get", Caller(1000, trusted = true), LiveOwner(1_010_050, "s1")))
    assertNull(refusal("assistant/live-get", Caller(0, trusted = true), LiveOwner(1_010_050, "s1")))
  }

  @Test fun onlyTheCallsOwnScreenApprovesATask() {
    assertNull(refusal("assistant/live-confirm", taku, approved = true))
    assertEquals("USER_CONFIRMATION_REQUIRED", refusal("assistant/live-confirm", shell, approved = true))
    assertNull("anyone who may operate the call may refuse", refusal("assistant/live-confirm", shell, approved = false))
  }

  @Test fun theStateOfTheSessionLeavesOutAForeignCall() {
    fun state() = JSONObject().put("draft", "hello").put("liveTalk", JSONObject().put("sessionId", "s1"))
    assertTrue(HomeAssistantAccess.withoutForeignLive(state(), app, call).run { isNull("liveTalk") && getString("draft") == "hello" })
    assertTrue("why the last call failed", HomeAssistantAccess.withoutForeignLive(state(), app, null).isNull("liveTalk"))
    assertFalse(HomeAssistantAccess.withoutForeignLive(state(), shell, call).isNull("liveTalk"))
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
