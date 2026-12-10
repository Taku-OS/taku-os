package org.agentos.agent.home.steward

import android.app.Notification
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.res.Resources
import android.database.MatrixCursor
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import org.agentos.agent.home.ScreenState
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class StewardNotificationsTest {
  @Before fun installTestKeyProvider() {
    StewardSecretBox.keyProvider = TestStewardKeyProvider()
  }

  @After fun restoreKeyProvider() {
    StewardSecretBox.keyProvider = AndroidKeyStoreProvider
  }
  // The JVM suite has no application drawables.
  private val context get() = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
    @Suppress("DEPRECATION")
    private val resources = object : Resources(baseContext.assets, baseContext.resources.displayMetrics, baseContext.resources.configuration) {
      override fun getDrawable(id: Int, theme: Theme?): Drawable = ColorDrawable()
    }
    override fun getResources(): Resources = resources
  }

  private fun payload(kind: String) = JSONObject()
    .put("eventId", "evt-1").put("kind", kind).put("computerId", "mbp").put("computerName", "MacBook Pro")
    .put("sessionId", "s-1").put("provider", "claude").put("title", "billing-service")
    .put("body", "Claude Code wants to run npx prisma migrate dev.")

  @Test fun onlyTheFourInterruptingKindsBecomeCards() {
    for (kind in listOf("approval_requested", "question_asked", "review_ready", "run_failed")) assertNotNull(StewardNotifications.Event.parse(payload(kind)))
    assertNull(StewardNotifications.Event.parse(payload("session_running")))
    assertNull(StewardNotifications.Event.parse(payload("approval_requested").put("eventId", "")))
  }

  @Test fun aCardCanAlertEvenWhenTheUnlockedIslandAlsoRequestsAnAlert() {
    val app = context
    assertTrue(ScreenState.usable(app))
    Robolectric.setupContentProvider(IslandAvailabilityProvider::class.java, "com.android.systemui.island")
    val manager = app.getSystemService(NotificationManager::class.java)
    val event = StewardNotifications.Event.parse(payload("approval_requested").put("approvalId", "approval-1"))!!
    assertTrue(StewardNotifications.post(app, event))
    val island = manager.activeNotifications.single { it.tag == StewardIsland.TAG }.notification
    assertTrue(JSONObject(island.extras.getString("taku.island.v2")!!).getBoolean("alert"))
    val card = manager.activeNotifications.single { it.tag == StewardNotifications.tag(event.computerId, event.sessionId) }.notification
    assertEquals("steward-needs-you", card.channelId)
    assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(card.channelId).importance)
    assertNull(card.group)
    assertEquals(Notification.GROUP_ALERT_ALL, card.groupAlertBehavior)
    assertEquals(0, card.flags and Notification.FLAG_ONLY_ALERT_ONCE)
  }

  @Test fun aFailedPostCanBeRetriedAndOnlyASuccessfulPostIsRemembered() {
    val app = context
    val manager = app.getSystemService(NotificationManager::class.java)
    val event = StewardNotifications.Event.parse(payload("review_ready"))!!
    shadowOf(manager).setNotificationsEnabled(false)
    assertFalse(StewardNotifications.post(app, event))
    assertTrue(manager.activeNotifications.isEmpty())
    shadowOf(manager).setNotificationsEnabled(true)
    assertTrue(StewardNotifications.post(app, event))
    assertFalse(StewardNotifications.post(app, event))
    assertEquals(event.eventId, manager.activeNotifications.single().notification.extras.getString(StewardNotifications.EXTRA_EVENT))
  }

  @Test fun secondaryOpensTheSessionAndPrimaryFollowsTheKind() {
    val approval = StewardNotifications.Event.parse(payload("approval_requested"))!!
    assertEquals("Open session", approval.secondary.label)
    assertEquals("approve_once", approval.primary.id)
    assertEquals("Approve once", approval.primary.label)
    assertTrue(approval.needsYou)
    val review = StewardNotifications.Event.parse(payload("review_ready").put("provider", "codex"))!!
    assertEquals("Review diff", review.primary.label)
    assertEquals("codex", review.provider)
    val custom = StewardNotifications.Event.parse(payload("question_asked").put("primary", JSONObject().put("id", "reply").put("label", "Answer")))!!
    assertEquals("Answer", custom.primary.label)
  }

  @Test fun approvalIdsSurviveNotificationSerialization() {
    val event = StewardNotifications.Event.parse(payload("approval_requested").put("approvalId", "original").put("requestId", "request-original")
      .put("sessionTitle", "Add the refunds migration"))!!
    assertEquals("original", event.approvalId)
    assertEquals("Add the refunds migration", event.sessionTitle)
    assertEquals("billing-service", event.title)
    assertTrue(event.canApprove)
    assertEquals(event, StewardNotifications.Event.parse(StewardNotifications.toJson(event)))
    assertEquals("", StewardNotifications.Event.parse(payload("approval_requested"))!!.approvalId)
  }

  @Test fun aDesktopOnlyApprovalWithAnIdStillOffersNoDirectApproval() {
    val event = StewardNotifications.Event.parse(payload("approval_requested").put("approvalId", "original")
      .put("primary", JSONObject().put("id", "open_session").put("label", "Open session")))!!
    assertTrue(event.needsYou)
    assertTrue(!event.canApprove)
  }

  @Test fun bodiesStayShortEnoughForTwoLines() {
    val long = "word ".repeat(80)
    val clamped = StewardNotifications.clamp(long)
    assertTrue(clamped.length <= 140)
    assertTrue(clamped.endsWith("…"))
    assertEquals("a b", StewardNotifications.clamp(" a \n b "))
  }

  @Test fun theBannerLineIsTheCoreActionOnOneShortLine() {
    val approval = StewardNotifications.Event.parse(payload("approval_requested"))!!
    assertEquals("Run npx prisma migrate dev", StewardNotifications.summary(approval))
    val long = StewardNotifications.Event.parse(payload("approval_requested")
      .put("body", "Codex wants to run\n  pnpm --filter @acme/payments-api exec vitest run src/routes/refunds.test.ts --reporter verbose"))!!
    val line = StewardNotifications.summary(long)
    assertTrue(line.startsWith("Run pnpm --filter @acme/payments-api"))
    assertTrue(line.length <= StewardNotifications.SUMMARY_LIMIT)
    assertTrue(line.endsWith("…"))
    assertTrue(!line.contains('\n'))
    // Without a body the kind's own sentence is used, minus the agent's name.
    assertEquals("Claude Code has a question", StewardNotifications.summary(StewardNotifications.Event.parse(payload("question_asked").put("body", ""))!!))
    assertEquals("Run a command", StewardNotifications.summary(StewardNotifications.Event.parse(payload("approval_requested").put("body", "").put("provider", "codex"))!!))
    assertEquals("Tests failed in billing-service", StewardNotifications.summary(StewardNotifications.Event.parse(payload("run_failed").put("body", "Tests failed in billing-service."))!!))
  }

  @Test fun approvalVerifiesThePeerThenPostsTheOriginalId() {
    val executor = Executors.newSingleThreadExecutor()
    try {
      ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { server ->
        val requests = executor.submit<List<String>> {
          listOf("impostor", "paired", "").map { peer ->
            server.accept().use { socket ->
              socket.soTimeout = 3000
              val input = socket.getInputStream().bufferedReader()
              val lines = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
              val size = lines.firstOrNull { it.startsWith("Content-Length:", true) }?.substringAfter(':')?.trim()?.toInt() ?: 0
              val body = CharArray(size) { input.read().toChar() }.concatToString()
              val nonce = lines.first().substringAfter("&nonce=").substringBefore(' ')
              val proof = if (peer == "paired") BridgeAuth.challenge("test-token", peer, nonce).last() else "invalid"
              val response = if (peer.isEmpty()) "{}" else JSONObject().put("computerId", "paired").put("proof", proof).toString()
              socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: ${response.length}\r\n\r\n$response").toByteArray())
              lines.joinToString("\n") + "\n" + body
            }
          }
        }
        val url = "http://127.0.0.1:${server.localPort}"
        val context = RuntimeEnvironment.getApplication()
        StewardComputers.importLegacy(context, """[{"computerId":"paired","name":"Test","token":"test-token","pairedUrl":"$url"}]""")
        val bridge = StewardBridge.get(context)
        val version = bridge.approvalVersion("paired")!!
        org.junit.Assert.assertThrows(StewardBridge.BridgeException::class.java) {
          bridge.approveOnce("paired", version, "session", "original")
        }
        bridge.approveOnce("paired", version, "session", "original")
        val captured = requests.get(5, TimeUnit.SECONDS)
        assertTrue(captured.take(2).all { it.startsWith("GET /api/info?device=") && !it.contains("Authorization:", true) })
        assertTrue(captured.last().startsWith("POST /api/sessions/session/approve "))
        assertTrue(captured.last().contains("Authorization: Taku1 ", ignoreCase = true))
        assertTrue(captured.none { it.contains("test-token") })
        assertEquals("original", JSONObject(captured.last().substringAfterLast('\n')).getString("approvalId"))
      }
    } finally {
      executor.shutdownNow()
    }
  }

  @Test fun nativeProofsMatchTheBridgeWireFormatForUtf8Bodies() {
    val nonce = "00000000-0000-4000-8000-000000000000"
    assertEquals(listOf("96236c709556abeb05089d34cae62059500083bc6c712d4ad5bfb5c46acfdf57", nonce,
      "aee156e4feb67b01855df8283ef4711538eb0a2eabdae7e91e5ca3c9c07efae0"), BridgeAuth.challenge("fixture", "desk", nonce))
    assertEquals("Taku1 96236c709556abeb05089d34cae62059500083bc6c712d4ad5bfb5c46acfdf57:1700000000000:$nonce:" +
      "4e792fa47326c0f1e0de3dc564b34728775a199cbe4e33b1ffd181559e63bed8:" +
      "31f4758861c1ac1db947ef6740c4424b962dd90165eeef3a2e450194f337046b",
      BridgeAuth.authorization("fixture", "POST", "/api/sessions/one/approve", """{"note":"同意"}""", 1700000000000L, nonce))
  }

  @Test fun mirroredComputersNeedATokenAndAnAddress() {
    val rows = org.json.JSONArray("""[
      {"computerId":"mbp","name":"MacBook Pro","token":"t","pairedUrl":"http://127.0.0.1:47928","urls":["http://127.0.0.1:47928","ftp://x"]},
      {"computerId":"studio","name":"Mac Studio","token":"","urls":["http://studio.local:47928"]},
      {"computerId":"box","name":"dev-box","token":"t","urls":[]}
    ]""")
    val computers = StewardComputers.objects(rows).mapNotNull(StewardComputers::localRecord)
    assertEquals(listOf("mbp"), computers.map { it.id })
    assertEquals(listOf("http://127.0.0.1:47928"), computers[0].urls)
  }

  @Test fun usbPairedComputersRetainLocalMdnsFallbackAndRejectOtherHosts() {
    val rows = org.json.JSONArray("""[
      {"computerId":"usb","name":"MacBook Pro","token":"t","pairedUrl":"http://127.0.0.1:47928","urls":["http://macbook-pro.local:47928","http://192.168.1.5:47928","http://evil.com:47928","http://127.0.0.1:47928"]},
      {"computerId":"lan","name":"Mac Studio","token":"t","pairedUrl":"http://192.168.1.5:47928","urls":["http://127.0.0.1:47928","http://studio.local:47928","http://192.168.1.5:47928"]}
    ]""")
    val computers = StewardComputers.objects(rows).mapNotNull(StewardComputers::localRecord)
    assertEquals(listOf("http://macbook-pro.local:47928", "http://127.0.0.1:47928"), computers[0].urls)
    assertEquals(listOf("http://192.168.1.5:47928"), computers[1].urls)
  }

  @Test fun theSessionWindowOnlyOpensWellFormedIds() {
    assertTrue(StewardSessionActivity.Ids.valid("mbp-1", "sess_42"))
    assertTrue(!StewardSessionActivity.Ids.valid("mbp 1", "sess_42"))
    assertTrue(!StewardSessionActivity.Ids.valid("mbp", ""))
    assertTrue(!StewardSessionActivity.Ids.valid(null, "sess_42"))
  }
}

internal class IslandAvailabilityProvider : ContentProvider() {
  override fun onCreate() = true
  override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?,
    sortOrder: String?) = MatrixCursor(arrayOf("result")).apply {
    addRow(arrayOf("""{"enabled":true,"customAllowed":true}"""))
  }
  override fun getType(uri: Uri): String? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
  override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
