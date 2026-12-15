package org.agentos.agent.home.steward

import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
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
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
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

  @Before fun installTestKeyProvider() {
    StewardSecretBox.keyProvider = TestStewardKeyProvider()
  }

  @After fun restoreKeyProvider() {
    StewardSecretBox.keyProvider = AndroidKeyStoreProvider
  }

  @Test fun selectedCandidatesPreferLoopbackAndRelayOverCleartextLan() {
    val local = StewardComputers.Computer(
      JSONObject().put("computerId", "mbp"),
      "local-secret",
      listOf("http://mbp.local:47928", "http://127.0.0.1:47928", "http://localhost:47928"),
    )
    val relayBinding = StewardComputers.Binding(
      StewardComputers.Computer(JSONObject().put("computerId", "mbp"), "relay-secret", emptyList()),
      "scope-1",
      "machine-1",
    )
    val ordered = StewardBridge.orderedCandidates(local, listOf(relayBinding))
    assertEquals(4, ordered.size)
    assertEquals("http://127.0.0.1:47928/", (ordered[0] as StewardBridge.TransportCandidate.Direct).origin.toString())
    assertEquals("http://localhost:47928/", (ordered[1] as StewardBridge.TransportCandidate.Direct).origin.toString())
    assertEquals("machine-1", (ordered[2] as StewardBridge.TransportCandidate.Relay).binding.machineId)
    assertEquals("http://mbp.local:47928/", (ordered[3] as StewardBridge.TransportCandidate.Direct).origin.toString())
  }

  @Test fun feedTracksNativePairingAcrossRemovalAndColdStart() = runBlocking {
    val flow = StewardComputers.paired(context)
    assertFalse(flow.first())
    StewardComputers.importLegacy(context, """[{"computerId":"one","token":"test","pairedUrl":"http://one.local","urls":[]}]""")
    assertTrue(flow.first())
    StewardComputers.removeComputer(context, "one", null)
    assertFalse(flow.first())
  }

  @Test fun accountChangeRetiresAStagedCodeIncludingOneOpenedBeforeSignIn() {
    val handoff = RelayPairHandoff(context)
    handoff.stage("ABCD-1234")
    val uri = RelaySessionStore.ACCOUNT_SETTING
    Settings.Global.putString(context.contentResolver, uri, """{"relayGeneration":"first"}""")
    assertNotNull(handoff.pending())
    Settings.Global.putString(context.contentResolver, uri, """{"relayGeneration":"second"}""")
    assertNull(handoff.pending())
    handoff.stage("EFGH-5678")
    assertEquals("EFGH-5678", handoff.pending()?.getString("code"))
    Settings.Global.putString(context.contentResolver, uri, null)
    assertNull(handoff.pending())
  }

  @Test fun pairingWaitsForAnOpenWindowAndPreservesLegacyBridgeConfirmation() {
    var confirms = 0
    fun confirm(active: Boolean?, pin: String?, accepted: Boolean): String =
      StewardBridge.confirmOpenPairing(JSONObject().put("pairingActive", active), pin) { code ->
        confirms++
        if (!accepted) throw StewardBridge.BridgeException("UNAUTHORIZED", 401)
        code
      }
    fun failure(block: () -> Unit) = assertThrows(StewardBridge.BridgeException::class.java) { block() }.code
    assertEquals("STEWARD_PAIR_REQUIRED", failure { confirm(false, null, false) })
    assertEquals("PAIRING_INACTIVE", failure { confirm(false, "123456", false) })
    assertEquals(0, confirms)
    assertEquals("UNAUTHORIZED", failure { confirm(true, "123456", false) })
    assertEquals("PAIRING_INACTIVE", failure { confirm(null, "123456", false) })
    assertEquals("123456", confirm(null, "123456", true))
    assertEquals("123456", confirm(true, "123456", true))
    assertEquals(4, confirms)
  }

  @Test fun aCancelledBindCannotSaveEvenWhenTheBridgeAlreadyConfirmed() {
    val attempt = RelayBindAttempt()
    attempt.check()
    attempt.cancel()
    var saved = false
    assertThrows(StewardBridge.BridgeException::class.java) { attempt.commit { saved = true } }
    assertFalse(saved)
  }

  @Config(instrumentedPackages = ["org.agentos.agent.home.steward", "org.agentos.agent.home.assistant"])
  @Test fun localDisconnectRemovesOnlyTheVisibleBindingItsIslandAndItsPreviewRoutes() {
    val gateway = Robolectric.setupContentProvider(RelayAccountGateway::class.java, AgentGateway.AUTHORITY)
    gateway.status = """{"signedIn":true,"scope":"one","generation":"g1","environment":"production"}"""
    Settings.Global.putString(context.contentResolver, RelaySessionStore.ACCOUNT_SETTING, """{"relayGeneration":"g1"}""")
    Robolectric.setupContentProvider(IslandAvailabilityProvider::class.java, "com.android.systemui.island")
    fun bind(id: String, scope: String, machine: String) {
      val computer = StewardComputers.Computer(JSONObject().put("computerId", id), "fixture-$id", emptyList())
      StewardComputers.saveRelay(context, StewardComputers.Binding(computer, scope, machine))
    }
    bind("desk", "one", "desk-a"); bind("desk", "one", "desk-b")
    bind("desk", "two", "other-account-desk"); bind("server", "one", "server")
    val bridge = StewardBridge.get(context)
    val version = bridge.approvalVersion("desk")!!
    val previews = mutableListOf<String?>()
    context.contentResolver.registerContentObserver(RelayPreviewProvider.uri, true, object : ContentObserver(null) {
      override fun onChange(selfChange: Boolean, uri: Uri?) { previews.add(uri?.lastPathSegment) }
    })
    val worker = shadowOf(StewardIsland.handler.looper)
    val manager = context.getSystemService(NotificationManager::class.java)
    fun island() = JSONObject(manager.activeNotifications.single { it.tag == StewardIsland.TAG }
      .notification.extras.getString("taku.island.v2")!!)
    val snapshot = """{"synced":{"desk":1,"server":1},"sessions":[
      {"computerId":"desk","sessionId":"d","status":"needs_you","attention":"question","title":"Desk","requestId":"d","updatedAt":1},
      {"computerId":"server","sessionId":"s","status":"needs_you","attention":"question","title":"Server","requestId":"s","updatedAt":2}
    ]}"""
    StewardIsland.dispatch { bridge.syncIsland(snapshot) }
    worker.idle()
    assertEquals("2 needs", island().getJSONObject("compact").getJSONObject("b").getString("text"))
    assertThrows(StewardBridge.BridgeException::class.java) { bridge.remove("desk", "stale-version") }
    assertEquals(4, StewardComputers.relay(context).size)
    bridge.remove("desk", version)
    worker.idle()
    assertEquals(listOf("other-account-desk", "server"), StewardComputers.relay(context).map { it.machineId })
    assertEquals(listOf("desk-a", "desk-b"), previews)
    assertEquals("Server", island().getJSONObject("expanded").getString("title"))
    assertEquals("Reply", island().getJSONObject("compact").getJSONObject("b").getString("text"))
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
