package org.agentos.agent.home.steward

import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.agentos.agent.home.assistant.AgentGateway
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.Shadows.shadowOf
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class StewardLifecycleTest {
  private val context: Context get() = RuntimeEnvironment.getApplication()

  @Test fun feedTracksNativePairingAcrossRemovalAndColdStart() = runBlocking {
    val flow = StewardComputers.paired(context)
    assertFalse(flow.first())
    StewardComputers.importLegacy(context, """[{"computerId":"one","token":"test","pairedUrl":"http://one.local","urls":[]}]""")
    assertTrue(flow.first())
    StewardComputers.removeLocal(context, "one")
    assertFalse(flow.first())
  }

  @Test fun disconnectingOnThisPhoneDropsOnlyThatComputersRelayBinding() {
    for (id in listOf("desk", "server")) {
      val paired = StewardComputers.Computer(JSONObject().put("computerId", id), "fixture-$id", emptyList())
      StewardComputers.saveRelay(context, StewardComputers.Binding(paired, "account", "machine-$id"))
    }
    StewardComputers.removeRelayComputer(context, "desk")
    assertEquals(listOf("server" to "machine-server"), StewardComputers.relay(context).map { it.computer.id to it.machineId })
  }

  @Test fun sessionLaunchReusesTheTopActivityAndKeepsTheTarget() {
    for (inActivity in listOf(true, false)) {
      val intent = StewardSessionActivity.intent(context, "one", "task", true, inActivity)
      assertTrue(intent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
      assertEquals(!inActivity, intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
      assertEquals(StewardSessionActivity.Ids("one", "task", true), StewardSessionActivity.Ids.from(intent))
    }
  }

  @Test fun repeatedIntentKeepsTheMountedSessionAndDifferentIntentReplacesItsTarget() {
    val first = StewardSessionActivity.intent(context, "desk", "abc", false, true)
    val controller = org.robolectric.Robolectric.buildActivity(StewardSessionActivity::class.java, first)
    val activity = controller.get()
    controller.newIntent(Intent(first))
    assertSame(first, activity.intent)
    val next = StewardSessionActivity.intent(context, "desk", "def", true, true)
    controller.newIntent(next)
    assertEquals(StewardSessionActivity.Ids("desk", "def", true), StewardSessionActivity.Ids.from(activity.intent))
  }

  @Test fun aLockedDeviceCannotSubmitAnApprovalEvenIfSystemUiDeliversTheAction() {
    val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
    shadowOf(keyguard).setIsDeviceLocked(true)
    assertFalse(StewardActionReceiver.canApprove(context))
    shadowOf(keyguard).setIsDeviceLocked(false)
    assertTrue(StewardActionReceiver.canApprove(context))
  }

  @Test fun islandUpdatesAndHoldTimerShareOneBackgroundQueue() {
    assertNotSame(Looper.getMainLooper(), StewardIsland.handler.looper)
    val calls = java.util.concurrent.CopyOnWriteArrayList<Int>()
    StewardIsland.dispatch { calls.add(1) }
    StewardIsland.dispatch { calls.add(2) }
    shadowOf(StewardIsland.handler.looper).idle()
    assertEquals(listOf(1, 2), calls)
  }

  // A separate sandbox gives this simulated app process its own Bridge and Island singletons.
  @Config(instrumentedPackages = ["org.agentos.agent.home.steward"])
  @Test fun relaySignOutRemovesListedAndPendingRelayRequestsAndKeepsTheLanIsland() {
    val gateway = Robolectric.setupContentProvider(RelayAccountGateway::class.java, AgentGateway.AUTHORITY)
    gateway.status = """{"signedIn":true,"scope":"old-account","generation":"old-generation","environment":"production"}"""
    Settings.Global.putString(context.contentResolver, RelaySessionStore.ACCOUNT_SETTING, """{"relayGeneration":"old-generation"}""")
    StewardComputers.importLegacy(context, """[{"computerId":"lan","token":"fixture-lan","pairedUrl":"http://lan.local"}]""")
    for (id in listOf("lan", "relay")) {
      val paired = StewardComputers.Computer(JSONObject().put("computerId", id), "fixture-relay", emptyList())
      StewardComputers.saveRelay(context, StewardComputers.Binding(paired, "old-account", "machine-$id"))
    }
    Robolectric.setupContentProvider(IslandAvailabilityProvider::class.java, "com.android.systemui.island")
    val manager = context.getSystemService(NotificationManager::class.java)
    val bridge = StewardBridge.get(context)
    assertNotNull(bridge.relay.account())
    val snapshot = """{"synced":{"lan":1,"relay":1},"sessions":[
      {"computerId":"lan","sessionId":"lan-task","status":"needs_you","attention":"question","title":"LAN task","summary":"Choose a size","requestId":"lan-request","updatedAt":1},
      {"computerId":"relay","sessionId":"relay-task","status":"needs_you","attention":"question","title":"Relay task","requestId":"relay-request","updatedAt":2}
    ]}"""
    fun island() = JSONObject(manager.activeNotifications.single { it.tag == StewardIsland.TAG }
      .notification.extras.getString("taku.island.v2")!!)
    fun count() = island().getJSONObject("compact").getJSONObject("b").getString("text")
    fun pending(computerId: String) = StewardNotifications.Event.parse(JSONObject()
      .put("kind", "question_asked").put("eventId", "pending-$computerId").put("computerId", computerId)
      .put("sessionId", "pending-task").put("sessionTitle", "Pending $computerId"))!!
    val worker = shadowOf(StewardIsland.handler.looper)
    StewardIsland.dispatch { bridge.syncIsland(snapshot) }
    worker.idle()
    assertEquals("2 needs", count())
    StewardIsland.dispatch { StewardIsland.showRequest(context, pending("relay"), "A new Relay request") }
    worker.idle()
    assertEquals("3 needs", count())

    gateway.status = """{"signedIn":false}"""
    Settings.Global.putString(context.contentResolver, RelaySessionStore.ACCOUNT_SETTING, null)
    assertNull(bridge.relay.account())
    worker.idle()

    val lan = island().getJSONObject("expanded")
    assertEquals("LAN task", lan.getString("title"))
    assertEquals("Choose a size", lan.getString("body"))
    assertEquals("Reply", count())

    // A snapshot built before sign-out can still be queued behind the native removal.
    StewardIsland.dispatch { bridge.syncIsland(snapshot) }
    worker.idle()
    assertEquals("Reply", count())
    assertEquals(lan.toString(), island().getJSONObject("expanded").toString())

    // A new LAN event can still lead the list using the preserved LAN sync time.
    StewardIsland.dispatch { StewardIsland.showRequest(context, pending("lan"), "A new LAN request") }
    worker.idle()
    assertEquals("2 needs", count())
  }

  @Test fun invalidIslandJsonAndCheckedExceptionsLeaveTheWorkerRunning() {
    assertThrows(JSONException::class.java) { JSONObject("[]") }
    val calls = java.util.concurrent.CopyOnWriteArrayList<Int>()
    StewardIsland.dispatch { StewardIsland.sync(context, "[]", emptySet()) }
    StewardIsland.dispatch { throw IOException("checked failure") }
    StewardIsland.dispatch { calls.add(1) }
    shadowOf(StewardIsland.handler.looper).idle()
    assertEquals(listOf(1), calls)
  }

  class RelayAccountGateway : ContentProvider() {
    var status = "{}"
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
      if (method != "relayControl" || JSONObject(arg!!).optString("operation") != "status") return null
      return Bundle().apply { putString("result", """{"ok":true,"result":$status}""") }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
      sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
  }
}
