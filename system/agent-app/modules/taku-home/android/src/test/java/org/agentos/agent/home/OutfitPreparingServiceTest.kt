package org.agentos.agent.home

import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import java.util.concurrent.TimeUnit
import org.agentos.agent.home.island.OutfitPreparingCard
import org.agentos.agent.home.island.OutfitPreparingService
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
import org.robolectric.shadows.ShadowBinder
import org.taku.cosplay.api.CosplayContract
import org.taku.tryon.contract.OutfitContract

/** Exercise the actual Messenger, notification extras and per-attempt controls without opening a camera. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OutfitPreparingServiceTest {
  private val app = RuntimeEnvironment.getApplication()
  private val manager = app.getSystemService(NotificationManager::class.java)
  private val main = shadowOf(Looper.getMainLooper())
  private val uid = 10428
  private val controller = Robolectric.buildService(OutfitPreparingService::class.java)
  private val service = controller.get()
  private val intent = Intent(app, OutfitPreparingService::class.java)
  private lateinit var endpoint: Messenger

  @Before fun bind() {
    val info = PackageInfo().apply {
      packageName = CosplayContract.TRYON_PACKAGE
      applicationInfo = ApplicationInfo().apply {
        packageName = CosplayContract.TRYON_PACKAGE
        uid = this@OutfitPreparingServiceTest.uid
      }
    }
    shadowOf(app.packageManager).installPackage(info)
    shadowOf(app.packageManager).setPackagesForUid(uid, CosplayContract.TRYON_PACKAGE)
    controller.create()
    endpoint = Messenger(service.onBind(intent))
  }

  @After fun unbind() {
    service.onUnbind(intent)
    controller.destroy()
  }

  private fun message(client: Messenger, command: Int, caller: Int = uid) {
    ShadowBinder.setCallingUid(caller)
    try {
      endpoint.send(Message.obtain(null, command).apply { replyTo = client })
    } finally {
      ShadowBinder.setCallingUid(android.os.Process.myUid())
    }
    main.idle()
  }

  private fun client(received: MutableList<Int> = mutableListOf()) =
    Messenger(Handler(Looper.getMainLooper()) { message -> received.add(message.what); true })

  @Test fun onlyTheCurrentClientCanClearOrStopItsWait() {
    val previous = client()
    message(previous, OutfitContract.PREPARING_SHOW)
    val first = manager.activeNotifications.single().notification
    val payload = JSONObject(first.extras.getString("taku.island.v2")!!)
    assertEquals("ai-working", payload.getJSONObject("compact").getJSONObject("a").getString("name"))
    assertEquals("Preparing…", payload.getJSONObject("compact").getJSONObject("b").getString("text"))
    assertFalse(first.extras.containsKey("taku.island.pics"))
    val commands = mutableListOf<Int>()
    val active = client(commands)
    message(active, OutfitContract.PREPARING_SHOW)
    message(previous, OutfitContract.PREPARING_HIDE)
    first.actions.single().actionIntent.send()
    main.idle()
    assertTrue(commands.isEmpty())
    manager.activeNotifications.single().notification.actions.single().actionIntent.send()
    main.idle()
    assertEquals(listOf(OutfitContract.PREPARING_STOP), commands)
    message(active, OutfitContract.PREPARING_HIDE)
    assertTrue(manager.activeNotifications.isEmpty())
  }

  @Test fun unrelatedUidsAndSharedUidsCannotPublish() {
    message(client(), OutfitContract.PREPARING_SHOW, uid + 1)
    assertTrue(manager.activeNotifications.isEmpty())
    shadowOf(app.packageManager).setPackagesForUid(uid, CosplayContract.TRYON_PACKAGE, "other.package")
    message(client(), OutfitContract.PREPARING_SHOW)
    assertTrue(manager.activeNotifications.isEmpty())
  }

  @Test fun disconnectRemovesTheCardAndLateRequestsAreIgnored() {
    val active = client()
    message(active, OutfitContract.PREPARING_SHOW)
    assertEquals(1, manager.activeNotifications.size)
    service.onUnbind(intent)
    message(active, OutfitContract.PREPARING_SHOW)
    assertTrue(manager.activeNotifications.isEmpty())
  }

  @Test fun acknowledgedCardRestoresControlsWhenTheNotificationTimesOut() {
    val island = Robolectric.setupContentProvider(AcceptingIsland::class.java, "com.android.systemui.island")
    val commands = mutableListOf<Int>()
    message(client(commands), OutfitContract.PREPARING_SHOW)
    val entry = manager.activeNotifications.single()
    island.key = entry.key
    island.payload = entry.notification.extras.getString("taku.island.v2")!!
    main.idleFor(150, TimeUnit.MILLISECONDS)
    // SystemUI verification runs on Dispatchers.IO, outside the paused main looper.
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
    while (commands.isEmpty() && System.nanoTime() < deadline) {
      Thread.sleep(5)
      main.idle()
    }
    assertEquals(listOf(OutfitContract.PREPARING_READY), commands)
    main.idleFor(OutfitPreparingCard.TIMEOUT_S.toLong(), TimeUnit.SECONDS)
    assertEquals(listOf(OutfitContract.PREPARING_READY, OutfitContract.PREPARING_UNAVAILABLE), commands)
    assertTrue(manager.activeNotifications.isEmpty())
  }

  class AcceptingIsland : ContentProvider() {
    lateinit var key: String
    lateinit var payload: String
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
      if (method != "get" || arg != key) return null
      return Bundle().apply { putString("json", """{"activity":{"payload":$payload}}""") }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
      selectionArgs: Array<out String>?, sortOrder: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
  }
}
