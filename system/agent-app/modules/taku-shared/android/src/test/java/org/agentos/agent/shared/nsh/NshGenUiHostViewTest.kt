package org.agentos.agent.shared.nsh

import android.animation.ValueAnimator
import android.app.Activity
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost.SurfacePackage
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import android.window.InputTransferToken
import org.agentos.genui.CardControl
import org.agentos.genui.CardGround
import org.agentos.genui.InlineRenderContract
import org.agentos.genui.MountIdentity
import org.agentos.genui.RenderTarget
import org.agentos.genui.UserActivation
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSurfaceControl
import org.robolectric.shadows.ShadowSurfaceView
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** Robolectric windows have no input channel, so the surface has no token of its own to embed with. */
@Implements(SurfaceView::class)
class TokenSurfaceView : ShadowSurfaceView() {
  var child: SurfacePackage? = null
  private val layer = Shadow.newInstanceOf(SurfaceControl::class.java)
  @Implementation fun getHostToken(): IBinder = Binder()
  @Implementation fun getSurfaceControl(): SurfaceControl = layer
  @Implementation fun setChildSurfacePackage(child: SurfacePackage) { this.child = child }
}

@Implements(SurfaceControl::class)
class ValidLayer : ShadowSurfaceControl() {
  @Implementation fun isValid() = true
}

/** What the layers were cut off at, one after the other. */
@Implements(SurfaceControl.Transaction::class)
class RecordedCrops {
  @RealObject private lateinit var transaction: SurfaceControl.Transaction
  @Implementation fun setCrop(layer: SurfaceControl, crop: Rect?): SurfaceControl.Transaction {
    crops += layer to crop?.let(::Rect)
    return transaction
  }
  companion object { val crops = mutableListOf<Pair<SurfaceControl, Rect?>>() }
}

@Implements(SurfacePackage::class)
class RecordedSurfacePackage {
  var released = false
  @Implementation fun release() { released = true }
}

/** A window that can be told apart from others by those who hand touches from one to the other, as of Android 15. */
@Implements(SurfacePackage::class)
class TouchableSurfacePackage {
  @Implementation fun release() = Unit
  @Implementation fun getInputTransferToken(): InputTransferToken = Shadow.newInstanceOf(InputTransferToken::class.java)
}

@Implements(className = "android.view.ViewRootImpl")
class TouchableWindow : ShadowViewRootImpl() {
  @Implementation fun getInputTransferToken(): InputTransferToken = Shadow.newInstanceOf(InputTransferToken::class.java)
}

@Implements(className = "android.view.WindowManagerImpl")
class RecordedHandovers : ShadowWindowManagerImpl() {
  @Implementation fun transferTouchGesture(from: InputTransferToken, to: InputTransferToken): Boolean = true.also { count++ }
  companion object { var count = 0 }
}

/** Taku Assistant's gateway, which compiles nothing here but keeps what it is asked. */
class RecordedGateway : ContentProvider() {
  class Asked(val method: String, val input: JSONObject, val onMainThread: Boolean)
  private val calls = CopyOnWriteArrayList<Asked>()
  val asked get() = calls.filter { it.method == "genui/projects/recompile" }
  val settled get() = calls.filter { it.method == "genui/views/settle" }
  /** The version a refused project is replaced with. */
  @Volatile var stable: String? = null
  /** What a receipt is answered with; null for a gateway that does not answer. */
  @Volatile var state: String? = "applied"
  @Volatile var answer: String? = """{"ok":true,"result":{"recompiling":true}}"""
  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    calls += Asked(method, JSONObject(arg!!), Looper.myLooper() == Looper.getMainLooper())
    return Bundle().apply { putString("result", if (method.endsWith("settle")) state?.let { """{"ok":true,"result":{"state":"$it","project":$stable}}""" } else answer) }
  }
  fun clear() = calls.clear()
  override fun onCreate() = true
  override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
  override fun getType(uri: Uri): String? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
  override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}

/** The render host's control provider. */
class RecordedRenderHost : ContentProvider() {
  val restarts = CopyOnWriteArrayList<JSONObject>()
  @Volatile var restarting = false
  /** Why it does not restart. */
  @Volatile var refusal = "HOST_RESPONSIVE"
  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    if (method == "host/restart") restarts += JSONObject(arg!!)
    val answer = when {
      method == "host/instance" -> """{"ok":true,"result":{"instanceId":"host-1"}}"""
      restarting -> """{"ok":true,"result":{"restarting":true}}"""
      else -> """{"ok":false,"code":"$refusal"}"""
    }
    return Bundle().apply { putString("result", answer) }
  }
  override fun onCreate() = true
  override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
  override fun getType(uri: Uri): String? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
  override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}

/** The host view against a stand-in render service that records what it is sent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [TokenSurfaceView::class, RecordedSurfacePackage::class, ValidLayer::class, RecordedCrops::class])
class NshGenUiHostViewTest {
  private class Sent(val what: Int, val data: Bundle, val replyTo: Messenger?)

  private val sent = mutableListOf<Sent>()
  private val service = Messenger(object : Handler(Looper.getMainLooper()) {
    override fun handleMessage(msg: Message) { sent += Sent(msg.what, Bundle(msg.data), msg.replyTo) }
  })
  private val gateway = Robolectric.setupContentProvider(RecordedGateway::class.java, "org.agentos.assistant.agent-gateway")
  private val renderHost = Robolectric.setupContentProvider(RecordedRenderHost::class.java, "org.agentos.nshgenui.host")
  private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
  private val host = run { NshReceipts.reset(); NshMountLedger.reset(); NshGenUiHostView(activity) }
  private val ran = mutableListOf<String>()
  private val events = mutableListOf<String>()

  /** One nothing shows through, which the veil paints wherever it stands for the card; [glass] is Home's own over a wallpaper. */
  private val ground = CardGround(dark = false, argb = 0xFFE6E6E6.toInt())
  private val glass = CardGround(dark = false, argb = 0xE6FFFFFF.toInt())
  private val card = NshProject("feed:a", "key-1", "taku.sample", 1L, """{"n":1}""", buildId = "bld-1")
  private val mounts get() = sent.filter { it.what == MOUNT }
  private val releases get() = sent.filter { it.what == RELEASE }

  @Before fun mountCard() {
    shadowOf(activity.application).setComponentNameAndServiceForBindService(
      ComponentName("org.agentos.nshgenui", "org.agentos.nshgenui.InlineRenderService"), service.binder)
    activity.setContentView(host, FrameLayout.LayoutParams(400, 300))
    listen()
    host.show(card, NshSurface.FEED, ground)
    settle()
    attach()
    events.clear()
  }

  private fun surfacePackage() = Shadow.newInstanceOf(SurfacePackage::class.java)
  private val SurfacePackage.released get() = Shadow.extract<RecordedSurfacePackage>(this).released
  private val shownSurface get() = Shadow.extract<TokenSurfaceView>(host.getChildAt(0)).child

  /** The render service has mounted what the host asked for last. */
  private fun embed(surface: SurfacePackage = surfacePackage(), mount: Sent = mounts.last()) = reply(MOUNT_REPLY, mount) {
    putBoolean("ok", true)
    putInt(InlineRenderContract.KEY_CAPABILITY_VERSION, InlineRenderContract.CAPABILITY_VERSION)
    putParcelable("surfacePackage", surface)
  }

  private fun firstFrame(mount: Sent = mounts.last()) = reply(InlineRenderContract.MSG_FIRST_FRAME, mount) {
    putInt(InlineRenderContract.KEY_CAPABILITY_VERSION, InlineRenderContract.CAPABILITY_VERSION)
  }

  /** The mounted project has drawn as well. */
  private fun attach(surface: SurfacePackage = surfacePackage(), mount: Sent = mounts.last()) {
    embed(surface, mount)
    firstFrame(mount)
  }

  private fun listen() {
    host.actions = NshCardActions { action, _ -> synchronized(ran) { ran += action }; NshActionReply(ok = true) }
    host.listener = object : NshGenUiHostView.Listener {
      override fun onMounted(presentationRef: String, mountId: String) { events += "mounted $presentationRef" }
      override fun onFailed(presentationRef: String, code: String, message: String?) { events += "failed $presentationRef $code" }
      override fun onRolledBack(code: String, project: NshProject) { events += "rolled back ${project.artifactKey}" }
      override fun onWaiting(presentationRef: String) { events += "waiting $presentationRef" }
      override fun onContentHeight(presentationRef: String, heightDp: Int) { events += "height $presentationRef $heightDp" }
      override fun onContentWidth(presentationRef: String, widthDp: Int) { events += "width $presentationRef $widthDp" }
    }
  }

  private val given = mutableSetOf<SurfaceView>()
  /** Robolectric makes no surface for a surface view that is new in the window. */
  private fun giveSurface(to: NshGenUiHostView = host): Boolean {
    val view = (to.getChildAt(0) as? SurfaceView)?.takeIf { it.isAttachedToWindow && it.width > 0 && it.height > 0 && given.add(it) } ?: return false
    val callbacks = shadowOf(view).fakeSurfaceHolder.callbacks
    callbacks.forEach { it.surfaceCreated(view.holder) }
    callbacks.forEach { it.surfaceChanged(view.holder, 0, view.width, view.height) }
    return true
  }
  private fun idle(time: Duration) {
    giveSurface()
    shadowOf(Looper.getMainLooper()).idleFor(time)
    if (giveSurface()) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
  }
  private fun settle() = idle(Duration.ofMillis(100))

  /** The render service answering for [mount]. */
  private fun reply(what: Int, mount: Sent = mounts.last(), fill: Bundle.() -> Unit = {}) {
    mount.replyTo!!.send(Message.obtain(null, what).apply {
      data = Bundle().apply {
        MountIdentity.from(mount.data)!!.writeTo(this)
        fill()
      }
    })
    settle()
  }

  private fun scriptActs(mount: Sent = mounts.last(), activation: UserActivation? = null): Bundle {
    val before = sent.size
    reply(HOST_ACTION, mount) { putString("actionRequestId", "r"); putString("actionId", "open"); activation?.writeTo(this) }
    val deadline = System.currentTimeMillis() + 5_000
    while (sent.drop(before).none { it.what == HOST_ACTION_REPLY } && System.currentTimeMillis() < deadline) { Thread.sleep(5); settle() }
    return sent.drop(before).single { it.what == HOST_ACTION_REPLY }.data
  }

  private fun activation(number: Long = 1) = UserActivation(number, SystemClock.uptimeMillis())
  private val next = card.copy(presentationRef = "feed:b", artifactKey = "key-2", buildId = "bld-2")
  private fun showNext() {
    host.show(next, NshSurface.FEED, ground)
    settle()
  }

  private fun touch(vararg actions: Int) {
    val at = SystemClock.uptimeMillis()
    for (action in actions) MotionEvent.obtain(at, at, action, 50f, 50f, 0).let { host.dispatchTouchEvent(it); it.recycle() }
  }

  @Test fun mountsTheProjectItShows() {
    val mount = mounts.last().data
    assertEquals("feed:a", mount.getString("presentationRef"))
    assertEquals("key-1", mount.getString("artifactKey"))
    assertEquals("feed", mount.getString("surface"))
    assertEquals("""{"n":1}""", mount.getString("paramsJson"))
    assertEquals(400, mount.getInt("width"))
  }

  /** The render host sends data and operations only to the version they name, so it has to be told which one it shows. */
  @Test fun saysWhichVersionItMounts() {
    val shown = card.copy(projectRevision = 3L, publication = "e:4")
    host.show(shown, NshSurface.FEED, ground)
    settle()
    val mount = mounts.last().data
    val target = RenderTarget(MountIdentity.from(mount)!!.presentationRef, mount.getString("projectId")!!, mount.getLong("projectRevision"),
      mount.getString("artifactKey")!!, mount.getString("buildId")!!, mount.getString("publication"))
    assertEquals(RenderTarget.from(shown.toJson()), target)
  }

  private val seen get() = sent.filter { it.what == InlineRenderContract.MSG_ON_SCREEN }

  @Test fun aCardOnTheNextPageIsMountedAheadAndSaidToBeSeenOnce() {
    assertTrue("on the page the user is on", mounts.last().data.getBoolean(InlineRenderContract.KEY_ON_SCREEN))
    host.pageOnScreen = false
    showNext()
    attach()
    assertFalse(mounts.last().data.getBoolean(InlineRenderContract.KEY_ON_SCREEN))
    assertTrue(seen.isEmpty())
    val asked = mounts.size
    repeat(2) {
      host.pageOnScreen = true
      settle()
      host.pageOnScreen = false
      settle()
    }
    assertEquals(MountIdentity.from(mounts.last().data), MountIdentity.from(seen.single().data))
    assertEquals("it is not mounted again", asked, mounts.size)
  }

  @Test fun aCardThatDoesNotDrawAheadIsGivenUpWithoutBlameAndMountedWhenItIsSeen() {
    host.pageOnScreen = false
    showNext()
    embed()
    val asked = mounts.size
    idle(Duration.ofSeconds(9))
    assertTrue("no failure is reported", events.isEmpty())
    assertEquals(asked, mounts.size)
    host.pageOnScreen = true
    settle()
    assertEquals(asked + 1, mounts.size)
    assertTrue(mounts.last().data.getBoolean(InlineRenderContract.KEY_ON_SCREEN))
  }

  @Test fun virtualClickOnlyTargetsAnExposedControlOfTheCurrentMount() {
    val original = mounts.last()
    val button = CardControl(12, "Confirm", "android.widget.Button", Rect(10, 40, 110, 80),
      clickable = true, enabled = true, selected = false, checkable = false, checked = false)
    fun announce() = reply(InlineRenderContract.MSG_CONTROLS, original) {
      putParcelableArrayList("controls", arrayListOf(button.encode()))
    }
    announce()
    pass(1)
    host.viewTreeObserver.dispatchOnPreDraw()
    val view = host.getChildAt(1) as CardAccessibility
    val provider = view.accessibilityNodeProvider!!
    fun click() = provider.performAction(button.id, AccessibilityNodeInfo.ACTION_CLICK, null)
    assertEquals("Confirm", provider.createAccessibilityNodeInfo(button.id)!!.contentDescription)
    assertTrue(click())
    settle()
    val request = sent.single { it.what == InlineRenderContract.MSG_CLICK_CONTROL }
    assertEquals(MountIdentity.from(original.data), MountIdentity.from(request.data))
    assertEquals(button.id, request.data.getInt("control"))
    host.visiblePart = Rect(0, 100, 400, 300)
    host.viewTreeObserver.dispatchOnPreDraw()
    assertFalse(click())
    showNext()
    attach()
    announce()
    assertEquals(View.INVISIBLE, view.visibility)
    assertFalse(click())
  }

  @Test fun aScriptActingWithoutATouchIsRefused() {
    val answer = scriptActs()
    assertFalse(answer.getBoolean("ok"))
    assertEquals("USER_GESTURE_REQUIRED", answer.getString("code"))
    assertTrue(ran.isEmpty())
  }

  @Test fun aTapAdmitsOneAction() {
    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    assertTrue(scriptActs().getBoolean("ok"))
    assertEquals("USER_GESTURE_REQUIRED", scriptActs().getString("code"))
    assertEquals(listOf("open"), ran)
  }

  @Test fun aFingerDownOrATouchTheListTookToScrollAdmitsNothing() {
    touch(MotionEvent.ACTION_DOWN)
    assertEquals("USER_GESTURE_REQUIRED", scriptActs().getString("code"))
    touch(MotionEvent.ACTION_CANCEL)
    assertEquals("USER_GESTURE_REQUIRED", scriptActs().getString("code"))
  }

  @Test fun theCardWindowsProofAdmitsOneAction() {
    val proof = activation()
    assertTrue(scriptActs(activation = proof).getBoolean("ok"))
    assertEquals("USER_GESTURE_REQUIRED", scriptActs(activation = proof).getString("code"))
    assertEquals(listOf("open"), ran)
  }

  @Test fun nothingIsAdmittedBeforeTheCardIsMounted() {
    host.show(card.copy(projectRevision = 2L), NshSurface.FEED, ground)
    settle()
    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    assertEquals("USER_GESTURE_REQUIRED", scriptActs(activation = activation()).getString("code"))
    attach()
    assertEquals("the tap came before the card", "USER_GESTURE_REQUIRED", scriptActs().getString("code"))
    assertTrue(ran.isEmpty())
  }

  @Test fun mountingTheSameCardAgainOrLosingTheServiceForgetsTheTap() {
    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    val before = mounts.last()
    host.show(card.copy(projectRevision = 2L), NshSurface.FEED, ground)
    settle()
    attach()
    assertEquals("CARD_REPLACED", scriptActs(before, activation()).getString("code"))
    assertEquals("USER_GESTURE_REQUIRED", scriptActs().getString("code"))

    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    val connection = shadowOf(activity.application).boundServiceConnections.single()
    connection.onServiceDisconnected(ComponentName("org.agentos.nshgenui", "org.agentos.nshgenui.InlineRenderService"))
    pass(2)
    attach()
    assertEquals("USER_GESTURE_REQUIRED", scriptActs().getString("code"))
    assertTrue(ran.isEmpty())
  }

  @Test fun aTouchDoesNotCarryOverToTheNextCard() {
    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    val first = mounts.last()
    showNext()
    attach()
    assertEquals("CARD_REPLACED", scriptActs(first, activation()).getString("code"))
    assertEquals("USER_GESTURE_REQUIRED", scriptActs().getString("code"))
    assertTrue(ran.isEmpty())
  }

  @Test fun whatAnEarlierMountStillSendsDoesNotReachTheNextCard() {
    val first = mounts.last()
    showNext()
    val shown = surfacePackage()
    attach(shown)
    val late = surfacePackage()
    attach(late, first)
    reply(MOUNT_REPLY, first) { putBoolean("ok", false); putString("code", "ARTIFACT_NOT_FOUND") }
    reply(MOUNT_ERROR, first) { putString("code", "RUNTIME_ERROR") }
    reply(CONTENT_SIZE, first) { putInt("heightPx", 240) }
    assertEquals(listOf("mounted feed:b"), events)
    assertTrue(late.released)
    assertFalse(shown.released)
    assertEquals(shown, shownSurface)
    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    assertTrue("the next card stays mounted", scriptActs().getBoolean("ok"))
  }

  @Test fun anEarlierMountOfTheSameCardIsToldApartToo() {
    val first = mounts.last()
    host.show(card.copy(projectRevision = 2L), NshSurface.FEED, ground)
    settle()
    val late = surfacePackage()
    attach(late, first)
    reply(MOUNT_REPLY, first) { putBoolean("ok", false); putString("code", "MOUNT_FAILED") }
    assertTrue(late.released)
    assertTrue(events.isEmpty())
  }

  @Test fun aReplyThatDoesNotNameItsMountIsDropped() {
    for (missing in listOf("presentationRef", "instanceId", "mountId")) {
      reply(MOUNT_REPLY) { remove(missing); putBoolean("ok", false); putString("code", "MOUNT_FAILED") }
    }
    assertTrue(events.isEmpty())
  }

  @Test fun aSurfaceWithoutActionsSaysSo() {
    host.actions = null
    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    assertEquals("ACTION_UNSUPPORTED", scriptActs().getString("code"))
  }

  @Test fun whatIsDoneToTheCardAsAWholeIsToldToWhoAskedBeforeItWasMounted() {
    assertFalse(mounts.last().data.getBoolean(InlineRenderContract.KEY_REPORTS_TOUCHES))
    val told = mutableListOf<String>()
    host.touches = object : NshGenUiHostView.Touches {
      override fun onTap() { told += "tap" }
      override fun onLongPress() { told += "long press" }
    }
    val before = mounts.last()
    showNext()
    assertTrue(mounts.last().data.getBoolean(InlineRenderContract.KEY_REPORTS_TOUCHES))
    attach()
    reply(InlineRenderContract.MSG_TAP)
    reply(InlineRenderContract.MSG_LONG_PRESS)
    assertEquals(listOf("tap", "long press"), told)

    reply(InlineRenderContract.MSG_LONG_PRESS, before)
    assertEquals("the card before it is gone", 2, told.size)
    host.concealed = true
    settle()
    reply(InlineRenderContract.MSG_LONG_PRESS)
    assertEquals("and a card on its way somewhere is not held", 2, told.size)
  }

  @Test fun heightAndErrorsNeedNoTouch() {
    reply(CONTENT_SIZE) { putInt("heightPx", 240) }
    reply(MOUNT_ERROR) { putString("code", "RUNTIME_ERROR") }
    assertEquals(listOf("height feed:a 240", "waiting feed:a"), events)
  }

  /** What of it there is room for is up to the owner. */
  @Test fun aHighCardTellsAllOfItsHeight() {
    val density = activity.resources.displayMetrics.density
    for (dp in listOf(800, 1200)) reply(CONTENT_SIZE) { putInt("heightPx", (dp * density).toInt()) }
    assertEquals(listOf("height feed:a 800", "height feed:a 1200"), events)
  }

  @Test fun newDataIsPushedWithoutMountingAgain() {
    val before = mounts.size
    host.show(card.copy(paramsJson = """{"n":2}"""), NshSurface.FEED, ground)
    settle()
    assertEquals(before, mounts.size)
    assertEquals("""{"n":2}""", sent.last { it.what == PUSH_DATA }.data.getString("dataJson"))
  }

  @Test fun aNewPublicationOfTheSameProjectMountsAgainWithItsData() {
    host.show(card.copy(publication = "e:1"), NshSurface.FEED, ground)
    settle()
    attach()
    val first = mounts.last()
    events.clear()
    host.show(card.copy(paramsJson = """{"n":2}""", publication = "e:2"), NshSurface.FEED, ground)
    settle()
    assertEquals("""{"n":2}""", mounts.last().data.getString("paramsJson"))
    assertTrue(sent.none { it.what == PUSH_DATA })
    assertEquals(MountIdentity.from(first.data), MountIdentity.from(releases.last().data))

    val late = surfacePackage()
    attach(late, first)
    assertTrue(late.released)
    assertTrue(events.isEmpty())
    assertEquals("CARD_REPLACED", scriptActs(first, activation()).getString("code"))
    attach()
    assertEquals(listOf("mounted feed:a"), events)
  }

  @Test fun aCardGoesFromLightToDarkAndBackWithoutEverBeingGone() {
    pass(1)
    assertEquals(ground, CardGround.from(mounts.last().data))
    val (before, ended, surface) = Triple(mounts.size, releases.size, cardSurface)
    val night = CardGround(dark = true, argb = 0xE0000000.toInt())
    for (next in listOf(night, ground)) {
      host.show(card, NshSurface.FEED, next)
      assertUnveiled("nothing covers it, not for a moment")
      settle()
      // The night's lets the wallpaper through: it is painted below the card, and the card's own window has none.
      assertEquals(if (next == night) night.copy(argb = 0) else next, CardGround.from(sent.last { it.what == GROUND }.data))
      assertEquals("it stays as it is", listOf(before, ended), listOf(mounts.size, releases.size))
      assertTrue(cardSurface === surface)
      assertEquals("and is seen whole", whole, cardSurface.clipBounds)
    }
  }

  @Test fun aCardIsToldTheAppearanceThatChangedWhileItIsMounted() {
    showNext()
    val night = CardGround(dark = true, argb = 0xFF1B1B1B.toInt())
    host.show(next, NshSurface.FEED, night)
    assertVeiled("in the color of the night", night.argb)
    embed()
    assertEquals(night, CardGround.from(sent.last { it.what == GROUND }.data))
    firstFrame()
    assertEquals(listOf("mounted feed:b"), events)
  }

  @Test fun aChatCardFollowsTheWindowsColorWhileItStaysMounted() {
    val tint = 0xE0000000.toInt()
    val opaque = 0xFF121212.toInt()
    fun show() = host.show(card, NshSurface.CHAT, NshSurface.CHAT.groundInChat(chatDark = true, systemDark = false))
    val follow: () -> Unit = { show(); settle() }
    ChatWindowGround.paint(activity.window, tint)
    show()
    settle()
    val shown = surfacePackage()
    attach(shown)
    // A color that lets the blur through is painted below the card alone: the card's own window has none.
    assertEquals(CardGround(dark = true, argb = 0), CardGround.from(mounts.last().data))
    val mount = mounts.last()
    val before = mounts.size
    val released = releases.size

    ChatWindowGround.follow(follow)
    // The system stops blurring (battery saver), then blurs again.
    for (color in listOf(opaque, tint)) {
      ChatWindowGround.paint(activity.window, color)
      assertEquals(color, (activity.window.decorView.background as ColorDrawable).color)
      val sentGround = sent.last { it.what == GROUND }.data
      assertEquals(CardGround(dark = true, argb = if (color == opaque) opaque else 0), CardGround.from(sentGround))
      assertEquals(MountIdentity.from(mount.data), MountIdentity.from(sentGround))
    }
    assertEquals("the card is not mounted again", before, mounts.size)
    assertEquals(released, releases.size)
    assertFalse(shown.released)
    assertEquals(shown, shownSurface)

    ChatWindowGround.unfollow(follow)
    val messages = sent.size
    ChatWindowGround.paint(activity.window, opaque)
    settle()
    assertEquals(messages, sent.size)
  }

  @Test fun aPreviewOfHomeInChatLooksAsHomeDoes() {
    ChatWindowGround.paint(activity.window, 0xFF121212.toInt())
    val window = 0xFF121212.toInt()
    for (chatDark in listOf(true, false)) for (systemDark in listOf(true, false)) {
      assertEquals(CardGround(systemDark, window), NshSurface.FEED.groundInChat(chatDark, systemDark))
      // A Panel stands on Home's ground, which Chat draws under its picture: not on the window's color.
      assertEquals(CardGround(systemDark, 0), NshSurface.PANELS.groundInChat(chatDark, systemDark))
    }
    assertEquals(CardGround(dark = true, argb = window), NshSurface.CHAT.groundInChat(chatDark = true, systemDark = false))
    assertFalse(NshSurface.CHAT.groundInChat(chatDark = false, systemDark = true).dark)
  }

  /** Chat draws one frame around every card of its own, in the color of a reply, and the card's layer lies in a hole of both. */
  @Test fun aCardOfTheChatStandsOnTheFrameChatDrawsAroundIt() {
    // Light: Surface/600 on Surface/400. Dark: Surface/100 on the dark tint.
    for ((window, frame, both) in listOf(Triple(0x3DFFFFFF, 0x7AFFFFFF, 0x9AFFFFFF.toInt()), Triple(0xE0000000.toInt(), 0x0FFFFFFF, 0xE2111111.toInt()))) {
      ChatWindowGround.paint(activity.window, window)
      assertEquals(Integer.toHexString(both), Integer.toHexString(NshSurface.CHAT.groundInChat(chatDark = false, systemDark = false, frame = frame).argb))
      assertEquals("a preview of Home has no frame of Chat's", window, NshSurface.FEED.groundInChat(chatDark = false, systemDark = false, frame = frame).argb)
    }
    val solid = 0xFF121212.toInt()
    assertEquals(solid, 0 over solid)
    assertEquals(solid, solid over 0x3DFFFFFF)
    assertEquals(0, 0 over 0)
  }

  /**
   * What the window has around the card it has under the card too, and only the hole for the card takes it away. So a
   * ground that lets something through is painted below the card, once, and by the veil where it covers the hole.
   */
  @Test fun aGroundThatLetsTheWindowThroughIsPaintedInTheHoleAlone() {
    host.show(next, NshSurface.FEED, glass)
    settle()
    assertEquals("the card's own window has none, so its picture can lie on the window as that is", CardGround(dark = false, argb = 0), CardGround.from(mounts.last().data))
    assertEquals("the frame around the card has it already", View.INVISIBLE, veil.visibility)

    keepFrameTime()
    attach()
    nextFrame()
    assertEquals("the card comes in from what it stands on", View.VISIBLE, veil.visibility)
    veilDraws().let { drawn ->
      assertEquals(glass.argb, drawn.ground)
      assertEquals("where the hole is", whole, drawn.groundIn)
    }
    pass(1)
    assertUnveiled("it is in")

    picture(Color.RED)
    host.concealed = true
    nextFrame()
    veilDraws().let { drawn ->
      assertEquals("its picture lies on the window as that is", Color.RED, drawn.picture)
      assertNull(drawn.ground)
    }
    assertEquals(0, (veil.background as ColorDrawable).color)

    val before = sent.count { it.what == GROUND }
    host.show(next, NshSurface.FEED, glass.copy(argb = 0xB3FFFFFF.toInt()))
    settle()
    assertEquals("another shade of it is nothing to the card's window", before, sent.count { it.what == GROUND })
    host.show(next, NshSurface.FEED, ground)
    settle()
    assertEquals("one nothing shows through is the card's too", ground, CardGround.from(sent.last { it.what == GROUND }.data))
  }

  private fun outdated() = reply(MOUNT_REPLY) { putBoolean("ok", false); putString("code", InlineRenderContract.ARTIFACT_OUTDATED) }
  private fun untilItAsksAgain() = idle(Duration.ofSeconds(3))

  @Test fun aBundleTheRenderHostLostIsCompiledAgain() {
    showNext()
    reply(MOUNT_REPLY) { putBoolean("ok", false); putString("code", InlineRenderContract.ARTIFACT_NOT_FOUND) }
    awaitAsked(1)
    assertTrue(gateway.asked.single().input.getBoolean("missing"))
    untilItAsksAgain()
    attach()
    assertEquals(listOf("waiting feed:b", "mounted feed:b"), events)
  }

  private fun missing() = reply(MOUNT_REPLY) { putBoolean("ok", false); putString("code", InlineRenderContract.ARTIFACT_NOT_FOUND) }

  @Test fun aBundleNobodyCanMakeAgainIsGivenUpAtOnce() {
    gateway.answer = """{"ok":true,"result":{"recompiling":false,"compiled":false}}"""
    showNext()
    val before = mounts.size
    missing()
    awaitEvents("waiting feed:b", "failed feed:b ARTIFACT_NOT_FOUND")
    pass(40)
    assertEquals("not once more", before, mounts.size)

    // The card scrolls out and back in.
    host.clear()
    settle()
    listen()
    events.clear()
    showNext()
    pass(40)
    assertEquals(setOf("failed feed:b ARTIFACT_NOT_FOUND"), events.toSet())
    assertEquals(before, mounts.size)
    awaitAsked(1)

    host.show(card, NshSurface.FEED, ground)
    settle()
    attach()
    pass(600)
    showNext()
    assertEquals("an update may have changed that", "feed:b", mounts.last().data.getString("presentationRef"))
  }

  @Test fun aBundleThatIsThereByNowIsMountedAgain() {
    gateway.answer = """{"ok":true,"result":{"recompiling":false,"compiled":true}}"""
    showNext()
    outdated()
    awaitAsked(1)
    untilItAsksAgain()
    attach()
    assertEquals(listOf("waiting feed:b", "mounted feed:b"), events)
  }

  @Test fun theNextCardDoesNotInheritSpentRetries() {
    showNext()
    repeat(20) { if (events.none { it.startsWith("failed") }) { outdated(); untilItAsksAgain() } }
    assertEquals("failed feed:b ARTIFACT_OUTDATED", events.last())
    events.clear()
    host.show(card.copy(presentationRef = "feed:c"), NshSurface.FEED, ground)
    settle()
    val before = mounts.size
    outdated()
    untilItAsksAgain()
    assertEquals(before + 1, mounts.size)
    assertEquals(listOf("waiting feed:c"), events)
  }

  @Test fun aCardThatIsBeingCompiledAgainIsLateAndNotFailed() {
    showNext()
    val before = mounts.size
    outdated()
    assertEquals(before, mounts.size)
    assertEquals(listOf("waiting feed:b"), events)
    untilItAsksAgain()
    assertEquals(before + 1, mounts.size)
    attach()
    assertEquals(listOf("waiting feed:b", "mounted feed:b"), events)

    host.show(card.copy(projectRevision = 3L), NshSurface.FEED, ground)
    settle()
    events.clear()
    repeat(20) { if (events.none { it.startsWith("failed") }) { outdated(); untilItAsksAgain() } }
    assertEquals("failed feed:a ARTIFACT_OUTDATED", events.last())
  }

  /** The view asks on a thread of its own. */
  private fun awaitAsked(count: Int) {
    val deadline = System.currentTimeMillis() + 5_000
    while (gateway.asked.size < count && System.currentTimeMillis() < deadline) Thread.sleep(5)
    Thread.sleep(50)
    assertEquals(count, gateway.asked.size)
  }

  /** A refused project is reported on a thread of its own, and its answer comes back to this one. */
  private fun awaitEvents(vararg expected: String) {
    val deadline = System.currentTimeMillis() + 5_000
    while (events.size < expected.size && System.currentTimeMillis() < deadline) { Thread.sleep(5); settle() }
    assertEquals(expected.toList(), events)
  }

  private fun boom() = reply(MOUNT_ERROR) { putString("code", "RUNTIME_ERROR"); putString("message", "boom") }
  private val stable = """{"presentationRef":"feed:b","projectId":"taku.sample","projectRevision":1,"artifactKey":"key-1","buildId":"bld-1","params":{"n":0}}"""

  @Test fun aCardIsShownOnlyOnceItHasDrawn() {
    showNext()
    embed()
    assertTrue("mounted is not drawn", events.isEmpty())
    firstFrame()
    firstFrame()
    assertEquals(listOf("mounted feed:b"), events)
    val deadline = System.currentTimeMillis() + 5_000
    while (gateway.settled.none { it.input.getString("presentationRef") == "feed:b" } && System.currentTimeMillis() < deadline) Thread.sleep(5)
    val report = gateway.settled.last()
    assertEquals("drawn", report.input.getString("outcome"))
    assertEquals("bld-2", report.input.getString("buildId"))
    assertEquals("key-2", report.input.getString("artifactKey"))
    assertFalse(report.onMainThread)
  }

  private val cardSurface get() = host.getChildAt(0)
  private val veil get() = host.getChildAt(host.childCount - 1)
  private fun assertVeilUp(why: String, color: Int = ground.argb) {
    assertEquals(why, View.VISIBLE, veil.visibility)
    assertEquals(why, 1f, veil.alpha)
    assertEquals(why, color, (veil.background as ColorDrawable).color)
  }
  private fun assertVeiled(why: String, color: Int = ground.argb) {
    assertVeilUp(why, color)
    assertSurfaceUntouched()
  }
  private fun assertUnveiled(why: String) {
    assertEquals(why, View.INVISIBLE, veil.visibility)
    assertSurfaceUntouched()
  }
  private fun assertSurfaceUntouched() {
    assertTrue(cardSurface is SurfaceView)
    assertEquals(listOf(1f, 1f, 1f), listOf(cardSurface.alpha, cardSurface.scaleX, cardSurface.scaleY))
  }
  /** Frames come at the pace of the clock; otherwise Robolectric runs an animation to its end at once. */
  private fun keepFrameTime() {
    ShadowChoreographer.setFrameDelay(Duration.ofMillis(FRAME_MS))
    ShadowChoreographer.setPaused(true)
  }
  private fun drawFrames(count: Int) = repeat(count) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FRAME_MS)) }

  @Test fun aCardIsUnveiledFromItsFirstFrameAndTakesTouchesMeanwhile() {
    keepFrameTime()
    showNext()
    embed()
    assertVeiled("not a frame before it has drawn")

    firstFrame()
    drawFrames(2)
    assertVeilUp("what stood in for it leaves first")
    drawFrames(4)
    assertTrue("on its way: ${veil.alpha}", veil.alpha > 0f && veil.alpha < 1f)
    assertSurfaceUntouched()
    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    assertTrue(scriptActs().getBoolean("ok"))

    drawFrames(12)
    assertUnveiled("it has entered")

    host.clear()
    assertVeilUp("the next card in this view enters too")
  }

  private val nothing = Rect()
  private val whole = Rect(0, 0, 400, 300)
  private val surfaceOfCard get() = cardSurface as SurfaceView

  /**
   * The card's window gives back what scrolls the page, and the platform then starts it here anew, with the time at which
   * the finger went down.
   */
  @Config(sdk = [35], shadows = [TokenSurfaceView::class, TouchableSurfacePackage::class, TouchableWindow::class, RecordedHandovers::class, ValidLayer::class, RecordedCrops::class])
  @Test fun aTouchTheCardsWindowGaveBackStaysHereAndIsNoTap() {
    RecordedHandovers.count = 0
    val first = SystemClock.uptimeMillis()
    gesture(first, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL)
    assertEquals("the card has it first", 1, RecordedHandovers.count)
    settle()
    gesture(first, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    assertEquals("and does not get it twice", 1, RecordedHandovers.count)
    assertEquals("USER_GESTURE_REQUIRED", scriptActs().getString("code"))
    gesture(SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN)
    assertEquals("the next touch is another", 2, RecordedHandovers.count)
  }

  private fun gesture(downAt: Long, vararg actions: Int, on: NshGenUiHostView = host) = actions.forEach { action ->
    MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, 50f, 50f, 0).let { on.dispatchTouchEvent(it); it.recycle() }
  }

  @Config(sdk = [35], shadows = [TokenSurfaceView::class, TouchableSurfacePackage::class, TouchableWindow::class, RecordedHandovers::class, ValidLayer::class, RecordedCrops::class])
  @Test fun aTouchOneCardGaveBackIsNotGivenToTheCardItIsOnByThen() {
    val beside = NshGenUiHostView(activity)
    beside.actions = host.actions
    activity.addContentView(beside, FrameLayout.LayoutParams(400, 300))
    beside.show(next, NshSurface.FEED, ground)
    settle()
    giveSurface(beside)
    settle()
    assertEquals("feed:b", MountIdentity.from(mounts.last().data)!!.presentationRef)
    attach()

    RecordedHandovers.count = 0
    val first = SystemClock.uptimeMillis()
    gesture(first, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL)
    assertEquals(1, RecordedHandovers.count)
    settle()
    gesture(first, MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, on = beside)
    assertEquals("it stays with the page", 1, RecordedHandovers.count)
    assertEquals("and is no tap on that card", "USER_GESTURE_REQUIRED", scriptActs().getString("code"))
    settle()
    gesture(SystemClock.uptimeMillis(), MotionEvent.ACTION_DOWN, on = beside)
    assertEquals("which has the next one", 2, RecordedHandovers.count)
  }

  /** Whether anything of a layer that is as large as this view is left by its last crop. An empty crop is none. */
  private fun leftOfTheLayer(): Rect? {
    val crop = RecordedCrops.crops.last { it.first === surfaceOfCard.surfaceControl }.second!!
    assertFalse("the compositor would not cut off anything", crop.isEmpty)
    return Rect(whole).takeIf { it.intersect(crop) }
  }

  /** The window is about to be drawn, which Robolectric never does, so that it takes no view for one to draw again. */
  private fun nextFrame() {
    settle()
    host.viewTreeObserver.dispatchOnPreDraw()
  }

  /** The clip bounds of a surface view cut off its layer only where the platform's `clip_surfaceviews` is on. */
  @Test fun theSurfaceTakesNoRoomBeforeItsCardIsLetOutAndThenOnlyWhatItsFrameLeaves() {
    fun assertSeen(why: String, part: Rect?) {
      nextFrame()
      assertEquals("$why: the hole", part ?: nothing, cardSurface.clipBounds)
      assertEquals("$why: the layer", part, leftOfTheLayer())
    }
    assertSeen("all of it", whole)
    host.visiblePart = Rect(0, 0, 400, 120)
    assertSeen("what the frame leaves", Rect(0, 0, 400, 120))

    showNext()
    assertSeen("a new card would show through the hole of the one below", null)
    embed()
    host.visiblePart = Rect(0, 0, 400, 200)
    assertSeen("also while its frame opens", null)
    firstFrame()
    assertSeen("let out", Rect(0, 0, 400, 200))
    host.visiblePart = null
    assertSeen("its frame is open", whole)

    val callbacks = shadowOf(surfaceOfCard).fakeSurfaceHolder.callbacks
    callbacks.forEach { it.surfaceDestroyed(surfaceOfCard.holder) }
    nextFrame()
    assertEquals("its session is over", nothing, cardSurface.clipBounds)
  }

  /** Chat's list goes on under the title row and the composer, where its edges blur away. */
  @Test fun aCardThatIsScrolledUnderAnEdgeEndsThere() {
    fun seenBetween(top: Int, bottom: Int): Rect? {
      host.showRows(top, bottom)
      nextFrame()
      return leftOfTheLayer()
    }
    assertEquals("amid the list", whole, seenBetween(-500, 900))
    assertNull("which cuts off nothing", host.visiblePart)
    assertEquals("half under the title row", Rect(0, 130, 400, 300), seenBetween(130, 1530))
    assertEquals("half under the composer", Rect(0, 0, 400, 90), seenBetween(-1300, 90))
    assertEquals("higher than what is between them", Rect(0, 40, 400, 260), seenBetween(40, 260))
    assertNull("gone under the title row", seenBetween(300, 1700))
    assertNull("not yet out from under the composer", seenBetween(-1400, -5))
  }

  /** Chat's title row lets a touch beside its buttons through to what is under it. */
  @Config(sdk = [35], shadows = [TokenSurfaceView::class, TouchableSurfacePackage::class, TouchableWindow::class, RecordedHandovers::class, ValidLayer::class, RecordedCrops::class])
  @Test fun aTouchWhereTheCardIsCutOffIsNotOnTheCard() {
    fun tapAt(y: Float): List<Boolean> {
      settle()
      val at = SystemClock.uptimeMillis()
      return listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_CANCEL).map { action ->
        MotionEvent.obtain(at, at, action, 50f, y, 0).let { event -> host.dispatchTouchEvent(event).also { event.recycle() } }
      }
    }
    host.showRows(130, 260)
    nextFrame()
    RecordedHandovers.count = 0
    for (y in listOf(0f, 129f, 260f, 299f)) assertFalse("$y is not taken", tapAt(y).first())
    assertEquals("nor is the card's window given it", 0, RecordedHandovers.count)
    for ((given, y) in listOf(130f, 259f).withIndex()) {
      assertTrue("$y is", tapAt(y).first())
      assertEquals(given + 1, RecordedHandovers.count)
    }
    host.showRows(300, 1700)
    nextFrame()
    assertFalse("nothing of it is left", tapAt(200f).first())
    host.showRows(-500, 900)
    nextFrame()
    assertTrue("all of it is back", tapAt(0f).first())
    assertEquals(3, RecordedHandovers.count)
  }

  @Test fun aTapWhereTheCardIsCutOffAdmitsNoAction() {
    host.showRows(130, 300)
    nextFrame()
    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    assertEquals("USER_GESTURE_REQUIRED", scriptActs().getString("code"))
    host.showRows(40, 300)
    nextFrame()
    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    assertTrue("a tap on what is seen does", scriptActs().getBoolean("ok"))
  }

  /** The platform shows a new layer and one of a new size as large as its view, before it tells of either. */
  @Test fun aLayerIsCutOffAgainAlongWithEverySizeItGets() {
    val callbacks = shadowOf(surfaceOfCard).fakeSurfaceHolder.callbacks
    host.visiblePart = Rect(0, 0, 400, 120)
    nextFrame()
    RecordedCrops.crops.clear()
    callbacks.forEach { it.surfaceChanged(surfaceOfCard.holder, 0, 400, 340) }
    assertEquals("not a frame later", Rect(0, 0, 400, 120), leftOfTheLayer())

    showNext()
    RecordedCrops.crops.clear()
    shadowOf(surfaceOfCard).fakeSurfaceHolder.callbacks.forEach { it.surfaceCreated(surfaceOfCard.holder) }
    assertNull("a card that was not let out", leftOfTheLayer())
  }

  /** A pin's card goes back into its pill over the cards of the Feed. */
  @Test fun aCardIsGoneAsSoonAsItsFrameLeavesAndBackWithItWithoutMountingAgain() {
    pass(1)
    events.clear()
    val asked = mounts.size
    host.concealed = true
    assertVeilUp("at once")
    nextFrame()
    assertEquals(nothing, cardSurface.clipBounds)
    assertNull(leftOfTheLayer())
    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    assertEquals("nobody touches what is not seen", "USER_GESTURE_REQUIRED", scriptActs().getString("code"))

    host.concealed = false
    pass(1)
    nextFrame()
    assertUnveiled("called back")
    assertEquals(whole, leftOfTheLayer())
    assertEquals(asked, mounts.size)
    assertTrue("nothing new for its owner", events.isEmpty())
  }

  @Test fun aCardThatWasSeenIsBackAtOnceWithoutASecondEntrance() {
    pass(1)
    keepFrameTime()
    host.concealed = true
    assertVeilUp("something is over the page")
    drawFrames(2)
    assertNull(leftOfTheLayer())

    host.concealed = false
    assertUnveiled("in the same frame as its layer")
    nextFrame()
    assertEquals(whole, leftOfTheLayer())
  }

  @Test fun aCardThatIsHiddenWhileItEntersIsWholeWhenItIsBack() {
    keepFrameTime()
    showNext()
    attach()
    drawFrames(5)
    assertEquals("still on its way", View.VISIBLE, veil.visibility)
    host.concealed = true
    assertVeilUp("at once")
    host.concealed = false
    assertUnveiled("it does not enter again")
    drawFrames(20)
    assertUnveiled("nor later")
  }

  /** In a translucent frame the hole would show the card at once, and let it fade while the frame comes in. */
  @Test fun aCardThatHasDrawnWaitsForItsFrameToArrive() {
    host.concealed = true
    showNext()
    attach()
    pass(1)
    assertVeiled("the frame is on its way")
    assertEquals(nothing, cardSurface.clipBounds)
    assertNull(leftOfTheLayer())
    assertTrue(events.isEmpty())
    host.concealed = false
    assertEquals(listOf("mounted feed:b"), events)
    pass(1)
    assertUnveiled("it is there")
    host.concealed = false
    assertEquals("once", listOf("mounted feed:b"), events)
  }

  /** A panel's cards stand on the wallpaper, which the hole in the window has taken away. */
  @Test fun whatIsBehindACardCanBeAPicture() {
    val painted = mutableListOf<Int>()
    host.scenery = object : NshGenUiHostView.Scenery {
      override fun paint(canvas: Canvas) { painted += canvas.width }
    }
    host.show(next, NshSurface.PANELS, CardGround(dark = true, argb = Color.TRANSPARENT))
    settle()
    assertEquals("it covers the card until that has drawn", View.VISIBLE, veil.visibility)
    painted.clear()
    veil.draw(Canvas(Bitmap.createBitmap(host.width, host.height, Bitmap.Config.ARGB_8888)))
    assertEquals("with the picture", listOf(host.width), painted)
    attach()
    pass(1)
    assertUnveiled("drawn")
  }

  private fun layerOf(view: View) = ReflectionHelpers.getField<Int>(view, "mRequestedSubLayer")

  /** The platform keeps cropping a surface view that is used again to the card before. */
  @Test fun everyCardIsDrawnInASurfaceViewOfItsOwn() {
    val first = cardSurface as SurfaceView
    showNext()
    val second = cardSurface as SurfaceView
    assertFalse(first === second)
    assertNull("the one before has left the window", first.parent)
    assertEquals("one surface, accessibility view and veil", 3, host.childCount)
    assertTrue(host.getChildAt(1) is CardAccessibility)
    assertEquals("laid out without the parent's help", listOf(host.width, host.height), listOf(second.width, second.height))
    attach()
    assertEquals(listOf("mounted feed:b"), events)

    val before = releases.size
    shadowOf(first).fakeSurfaceHolder.callbacks.forEach { it.surfaceDestroyed(first.holder); it.surfaceCreated(first.holder) }
    settle()
    assertEquals("what it still reports is not about this card", before, releases.size)
    assertUnveiled("which stays")

    host.clear()
    assertEquals(2, host.childCount)
    assertTrue(host.getChildAt(0) is CardAccessibility)
    assertEquals(View.INVISIBLE, host.getChildAt(0).visibility)
    assertEquals("nothing to show, and no hole in the window", veil, host.getChildAt(1))
    listen()
    showNext()
    assertFalse("nor is it taken up again after a pause", cardSurface === second)
    assertEquals("feed:b", mounts.last().data.getString("presentationRef"))
  }

  @Test fun aNewVersionOfACardStaysInItsSurfaceViewAndAnotherPlaceDoesNot() {
    val first = cardSurface
    val below = layerOf(first)
    host.show(card.copy(projectRevision = 2L), NshSurface.FEED, ground)
    settle()
    assertTrue(cardSurface === first)
    host.show(card, NshSurface.PANELS, ground)
    assertFalse(cardSurface === first)
    assertEquals("below the window, as every card, so Home's controls and edges stay over it", below, layerOf(cardSurface))
    assertTrue(below < 0)
  }

  @Test fun aHiddenCardTakesNoTouchesAndTheVeilLeavesThemToOneThatEnters() {
    keepFrameTime()
    host.concealed = true
    showNext()
    val reached = mutableListOf<Int>()
    cardSurface.setOnTouchListener { _, event -> reached += event.actionMasked; true }
    fun tap() = touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    tap()
    embed()
    tap()
    assertVeiled("before the first frame")
    firstFrame()
    tap()
    assertVeiled("it has drawn, and its frame is on its way")
    touch(MotionEvent.ACTION_DOWN)
    host.concealed = false
    touch(MotionEvent.ACTION_UP)
    assertTrue("$reached", reached.isEmpty())
    assertEquals("no tap was on the card", "USER_GESTURE_REQUIRED", scriptActs().getString("code"))

    host.viewTreeObserver.dispatchOnPreDraw()
    assertEquals("still on its way", View.VISIBLE, veil.visibility)
    tap()
    assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP), reached)
    assertTrue(scriptActs().getBoolean("ok"))
  }

  @Test fun aCardWhoseSurfaceOrWindowIsLostIsVeiledUntilItDrawsAgain() {
    pass(1)
    assertUnveiled("drawn")
    val surface = cardSurface as SurfaceView
    val callbacks = shadowOf(surface).fakeSurfaceHolder.callbacks
    callbacks.forEach { it.surfaceDestroyed(surface.holder) }
    assertVeiled("its surface is gone")
    callbacks.forEach { it.surfaceCreated(surface.holder) }
    settle()
    embed()
    pass(1)
    assertVeiled("mounted is not drawn")
    firstFrame()
    pass(1)
    assertUnveiled("drawn again")

    val parent = host.parent as FrameLayout
    parent.removeView(host)
    assertVeiled("out of the window")
    parent.addView(host)
    assertVeiled("and back in it")
  }

  @Test fun aCardThatIsLostWhileItEntersStaysVeiled() {
    keepFrameTime()
    showNext()
    attach()
    host.show(card, NshSurface.FEED, ground)
    drawFrames(20)
    assertVeiled("the fade of the card before it is over")
  }

  @Test fun everyCardIsVeiledUntilItDrawsUnlessWhatIsBehindIsToBeSeen() {
    host.show(card, NshSurface.PANELS, ground)
    assertVeiled("a panel")
    host.show(card, NshSurface.FEED, ground)
    assertVeiled("a card of the Feed")
    val night = CardGround(dark = true, argb = 0xFF1B1B1B.toInt())
    host.show(card, NshSurface.FEED, night)
    assertVeiled("mounted again for the night", night.argb)
    host.show(card, NshSurface.FEED, CardGround(dark = false, argb = Color.TRANSPARENT))
    assertUnveiled("what is behind is to be seen")
  }

  @Test fun newDataOrAnotherColorBehindDoesNotVeilTheCardAgain() {
    pass(1)
    host.show(card.copy(paramsJson = """{"n":2}"""), NshSurface.FEED, CardGround(dark = false, argb = 0xFF00FF00.toInt()))
    settle()
    assertUnveiled("it stays mounted")
  }

  @Test fun theVeilTakesAnotherColorBehind() {
    val green = CardGround(dark = false, argb = 0xFF00FF00.toInt())
    showNext()
    host.show(next, NshSurface.FEED, green)
    assertVeiled("before the first frame", green.argb)
  }

  @Test fun withoutAnimationsACardIsThereAtOnce() {
    keepFrameTime()
    ReflectionHelpers.callStaticMethod<Unit>(ValueAnimator::class.java, "setDurationScale", ClassParameter.from(Float::class.javaPrimitiveType, 0f))
    try {
      showNext()
      attach()
      drawFrames(2)
      assertUnveiled("no fade")
    } finally {
      ReflectionHelpers.callStaticMethod<Unit>(ValueAnimator::class.java, "setDurationScale", ClassParameter.from(Float::class.javaPrimitiveType, 1f))
    }
  }

  @Test fun aNewVersionThatNeverDrawsIsReplacedWithTheOneBeforeIt() {
    gateway.stable = stable
    showNext()
    embed()
    boom()
    awaitEvents("rolled back key-1")
    assertEquals("key-1", mounts.last().data.getString("artifactKey"))
    assertEquals("""{"n":0}""", mounts.last().data.getString("paramsJson"))
    attach()
    assertEquals(listOf("rolled back key-1", "mounted feed:b"), events)

    // Its owner still names the refused version, as at every recomposition.
    val before = mounts.size
    showNext()
    assertEquals(before, mounts.size)
    host.show(next.copy(artifactKey = "key-3", buildId = "bld-3"), NshSurface.FEED, ground)
    settle()
    assertEquals("the next version is tried", "key-3", mounts.last().data.getString("artifactKey"))
  }

  @Test fun aFirstVersionThatNeverDrawsFails() {
    showNext()
    reply(MOUNT_REPLY) { putBoolean("ok", false); putString("code", "MOUNT_FAILED") }
    awaitEvents("failed feed:b MOUNT_FAILED")
    val report = gateway.settled.last().input
    assertEquals("refused", report.getString("outcome"))
    assertEquals("MOUNT_FAILED", report.getString("code"))
  }

  private fun pass(seconds: Long) = idle(Duration.ofSeconds(seconds))
  private fun hostDies() {
    shadowOf(activity.application).boundServiceConnections.last().onServiceDisconnected(ComponentName("org.agentos.nshgenui", "org.agentos.nshgenui.InlineRenderService"))
    repeat(4) { settle() }
  }

  @Test fun aCardThatDoesNotDrawInTimeTwiceIsRefused() {
    showNext()
    embed()
    pass(7)
    assertEquals(MOUNT, sent.last { it.what == MOUNT || it.what == RELEASE }.what)
    pass(2)
    assertTrue("the first time may be bad luck", events.isEmpty())
    embed()
    pass(9)
    awaitEvents("failed feed:b FIRST_FRAME_TIMEOUT")
    assertTrue("the render host did answer", renderHost.restarts.isEmpty())
    host.show(card, NshSurface.FEED, ground)
    settle()
    attach()
    events.clear()
    pass(20)
    assertTrue("a card that has drawn has no deadline", events.isEmpty())
  }

  @Test fun aRenderHostThatNeverAnswersIsRestartedOnceAndBlamesNobodyTwice() {
    renderHost.restarting = true
    showNext()
    pass(9)
    val deadline = System.currentTimeMillis() + 5_000
    while (renderHost.restarts.isEmpty() && System.currentTimeMillis() < deadline) { Thread.sleep(5); settle() }
    val asked = renderHost.restarts.single()
    assertEquals("host-1", asked.getString("instanceId"))
    assertEquals(MountIdentity.from(mounts.last().data)!!.key, asked.getString("mountId"))
    val before = mounts.size
    pass(1)
    assertEquals("nothing is sent to a host that is about to end", before, mounts.size)
    hostDies()
    assertEquals("the end that was asked for is no second failure", before + 1, mounts.size)
    attach()
    assertEquals(listOf("mounted feed:b"), events)
  }

  private fun until(what: String, met: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 5_000
    while (!met() && System.currentTimeMillis() < deadline) { Thread.sleep(5); settle() }
    assertTrue(what, met())
  }

  private fun stored(project: NshProject) =
    JSONObject(activity.getSharedPreferences("nsh-mounts", 0).getString(project.attemptKey, "{}")!!)

  /** Another card hangs the render host, which was restarted for that a moment ago and may not be again. */
  @Test fun aCardWaitsForAHungRenderHostAndIsNotBlamedForIt() {
    renderHost.refusal = "RESTARTED_LATELY"
    showNext()
    pass(9)
    until("told that it takes longer") { events.isNotEmpty() }
    val third = card.copy(presentationRef = "feed:c", buildId = "bld-3")
    val before = mounts.size
    val asked = renderHost.restarts.size
    for (project in listOf(next, third, next)) {
      host.show(project, NshSurface.FEED, ground)
      pass(45)
      Thread.sleep(20)
      settle()
    }
    assertEquals("nothing is sent to a host that answers nobody", before, mounts.size)
    assertTrue("which is asked again and again", renderHost.restarts.size > asked + 3)
    assertEquals("the summary stands in", listOf("waiting feed:b", "waiting feed:c", "waiting feed:b"), events)
    for (project in listOf(next, third)) {
      assertFalse(NshMountLedger.get(activity).refused(project))
      assertEquals(0, stored(project).optInt("strikes"))
    }
    assertTrue(gateway.settled.none { it.input.getString("outcome") == "refused" })

    renderHost.refusal = "HOST_RESPONSIVE"
    pass(10)
    until("mounted once the host is back") { mounts.size == before + 1 }
    attach()
    assertEquals("mounted feed:b", events.last())
  }

  @Test fun aHostThatMayRestartAgainDoesSoWithoutAnotherMount() {
    renderHost.refusal = "RESTARTED_LATELY"
    showNext()
    pass(9)
    until("waits") { events.isNotEmpty() }
    val before = mounts.size
    renderHost.restarting = true
    val asked = renderHost.restarts.size
    pass(11)
    until("asked again") { renderHost.restarts.size > asked }
    settle()
    hostDies()
    until("the new process is given the card") { mounts.size == before + 1 }
    attach()
    assertEquals(listOf("waiting feed:b", "mounted feed:b"), events)
  }

  @Test fun aSlowCardInAHostThatIsWellIsStillRefused() {
    showNext()
    pass(9)
    until("mounted again, alone") { renderHost.restarts.size == 1 && mounts.last().data.getString("presentationRef") == "feed:b" && stored(next).optInt("strikes") == 1 }
    settle()
    pass(9)
    awaitEvents("failed feed:b FIRST_FRAME_TIMEOUT")
  }

  @Test fun aCardThatTakesTheRenderHostDownTwiceIsRefusedForGood() {
    showNext()
    embed()
    hostDies()
    assertTrue("once may be another card's doing", events.isEmpty())
    // Also before the render host has answered at all.
    hostDies()
    awaitEvents("failed feed:b RENDER_HOST_CRASHED")
    val before = mounts.size
    repeat(5) { settle() }
    host.clear()
    NshMountLedger.reset()
    val later = NshGenUiHostView(activity)
    assertEquals("it is not mounted again", before, mounts.size)
    assertTrue(NshMountLedger.get(activity).refused(next))
    assertFalse("another build is", NshMountLedger.get(activity).refused(next.copy(buildId = "bld-3")))
    assertFalse("and another publication", NshMountLedger.get(activity).refused(next.copy(publication = "e:9")))
    later.clear()
  }

  @Test fun aCardThatHadDrawnRestsAndIsNeverRefused() {
    var waits = 0
    for (rest in listOf(1L, 10L, 60L)) {
      val before = mounts.size
      hostDies()
      assertEquals("waiting feed:a", events.last())
      waits++
      if (rest > 1) {
        pass(rest - 3)
        assertEquals("not in a loop", before, mounts.size)
      }
      pass(6)
      assertEquals(before + 1, mounts.size)
      attach()
    }
    assertEquals(waits, events.count { it == "waiting feed:a" })
    assertTrue(gateway.settled.none { it.input.getString("outcome") == "refused" })
  }

  @Test fun anEarlierRenderHostsEmptyFrameProvesNothing() {
    showNext()
    reply(MOUNT_REPLY) { putBoolean("ok", true); putParcelable("surfacePackage", surfacePackage()) }
    reply(InlineRenderContract.MSG_FIRST_FRAME)
    assertEquals(listOf("failed feed:b RENDER_HOST_OUTDATED"), events)
    Thread.sleep(50)
    assertTrue(gateway.settled.none { it.input.getString("presentationRef") == "feed:b" })
    assertFalse(NshMountLedger.get(activity).refused(next))
  }

  @Test fun aRefusalOutlivesASilentGateway() {
    gateway.state = null
    gateway.stable = stable
    showNext()
    embed()
    boom()
    awaitEvents("failed feed:b RUNTIME_ERROR")
    gateway.state = "applied"
    val told = CopyOnWriteArrayList<String>()
    NshReceipts.reset()
    NshReceipts.get(activity).observe { event, project, answer -> told += "$event ${project.buildId} ${answer.stable?.buildId}" }
    val deadline = System.currentTimeMillis() + 5_000
    while (told.none { it.startsWith("REFUSED") } && System.currentTimeMillis() < deadline) Thread.sleep(5)
    assertEquals("REFUSED bld-2 bld-1", told.single { it.startsWith("REFUSED") })
  }

  private fun untilItGivesUp() {
    events.clear()
    repeat(20) { if (events.none { it.startsWith("failed") }) { outdated(); untilItAsksAgain() } }
    assertEquals(16, events.size)
    assertTrue(events.last().endsWith("ARTIFACT_OUTDATED"))
  }

  @Test fun anOutdatedCardAsksForItsProjectOnceInAllItsRetriesAndAgainWhenItIsReopened() {
    // Neither card is bound; the second one's project is only named by the card.
    for (ref in listOf("feed:recipe", "feed:rec.connector.gmail.x")) {
      gateway.clear()
      host.show(card.copy(presentationRef = ref), NshSurface.FEED, ground)
      settle()
      untilItGivesUp()
      awaitAsked(1)
      val asked = gateway.asked.single()
      assertEquals("genui/projects/recompile", asked.method)
      assertEquals(setOf("projectId", "projectRevision", "artifactKey"), asked.input.keys().asSequence().toSet())
      assertEquals("taku.sample", asked.input.getString("projectId"))
      assertEquals(1L, asked.input.getLong("projectRevision"))
      assertEquals("key-1", asked.input.getString("artifactKey"))
      assertFalse(asked.onMainThread)

      // Opened again: the compiler is back, and what this asks for is there at the next check.
      host.clear()
      settle()
      listen()
      events.clear()
      host.show(card.copy(presentationRef = ref), NshSurface.FEED, ground)
      settle()
      outdated()
      awaitAsked(2)
      untilItAsksAgain()
      attach()
      assertEquals(listOf("waiting $ref", "mounted $ref"), events)
      awaitAsked(2)
    }
  }

  @Test fun aCardWhoseSurfaceComesBackAsksAgain() {
    showNext()
    untilItGivesUp()
    awaitAsked(1)
    val surface = host.getChildAt(0) as SurfaceView
    val callbacks = shadowOf(surface).fakeSurfaceHolder.callbacks
    callbacks.forEach { it.surfaceDestroyed(surface.holder) }
    callbacks.forEach { it.surfaceCreated(surface.holder) }
    settle()
    outdated()
    awaitAsked(2)
  }

  @Test fun aRequestTheGatewayDidNotTakeIsMadeAgainAtTheNextAnswer() {
    showNext()
    gateway.answer = """{"ok":false,"code":"BUSY"}"""
    outdated()
    awaitAsked(1)
    untilItAsksAgain()
    gateway.answer = """{"ok":true,"result":{"recompiling":true}}"""
    outdated()
    awaitAsked(2)
    untilItAsksAgain()
    outdated()
    awaitAsked(2)
  }

  @Test fun aNewRevisionMountsAgainAndShowingTheSameDoesNothing() {
    val before = mounts.size
    host.show(card.copy(), NshSurface.FEED, ground)
    settle()
    assertEquals(before, mounts.size)
    host.show(card.copy(projectRevision = 2L), NshSurface.FEED, ground)
    settle()
    assertEquals(before + 1, mounts.size)
  }

  @Test fun clearReleasesTheSessionAndTheViewCanBeUsedAgain() {
    host.clear()
    pass(1)
    assertEquals("feed:a", releases.last().data.getString("presentationRef"))
    assertNull(host.listener)
    assertEquals(1, shadowOf(activity.application).unboundServiceConnections.size)

    val before = mounts.size
    listen()
    host.show(card.copy(presentationRef = "feed:b"), NshSurface.FEED, ground)
    settle()
    assertEquals(before + 1, mounts.size)
    assertEquals("feed:b", mounts.last().data.getString("presentationRef"))
  }

  /** On the screen is still the frame with its hole, where only its bare ground would be left. */
  @Test fun aCardThatLeavesIsKeptUntilTheWindowIsSeenWithoutIt() {
    val before = releases.size
    val parent = host.parent as FrameLayout
    parent.removeView(host)
    settle()
    assertEquals(before, releases.size)
    assertTrue(shadowOf(activity.application).unboundServiceConnections.isEmpty())

    parent.addView(host)
    settle()
    assertEquals("back before that, it is mounted anew", 2, mounts.size)
    idle(Duration.ofSeconds(1))
    assertEquals("and only the one that left is over", MountIdentity.from(mounts.first().data), MountIdentity.from(releases.last().data))
    assertEquals(before + 1, releases.size)
    assertEquals(1, shadowOf(activity.application).unboundServiceConnections.size)
  }

  @Test fun leavingTheWindowReleasesTheSession() {
    (host.parent as FrameLayout).removeView(host)
    pass(1)
    assertEquals("feed:a", releases.last().data.getString("presentationRef"))
    assertEquals(1, shadowOf(activity.application).unboundServiceConnections.size)
  }

  private val pictures get() = sent.filter { it.what == InlineRenderContract.MSG_PICTURE }

  /** The render service answering the request for the picture of the mounted card, all of it in [color]. */
  private fun picture(color: Int) = reply(InlineRenderContract.MSG_PICTURE, pictures.last()) {
    putBoolean("ok", true)
    putParcelable("picture", Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888).apply { eraseColor(color) })
  }

  /** What the veil draws into the window: the picture it has of the card, by its color, and what it leaves free for the card's layer. */
  private class Drawn(width: Int, height: Int) : Canvas(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)) {
    var picture: Int? = null
    var over: Rect? = null
    var leftFree: Rect? = null
    override fun drawBitmap(bitmap: Bitmap, src: Rect?, dst: Rect, paint: Paint?) {
      picture = bitmap.getPixel(0, 0)
      over = Rect(dst)
    }
    override fun clipOutRect(rect: Rect): Boolean {
      leftFree = Rect(rect)
      return true
    }
    /** The ground it paints itself, where the window has none. */
    var ground: Int? = null
    var groundIn: Rect? = null
    private var clip: Rect? = null
    override fun clipRect(rect: Rect): Boolean = true.also { clip = Rect(rect) }
    override fun drawColor(color: Int) {
      ground = color
      groundIn = clip
    }
  }
  private fun veilDraws() = Drawn(host.width, host.height).also(veil::draw)

  /** The blur under a menu, a card that dissolves and a page that is scaled down are all drawn by the window, which has no card in it. */
  @Test fun aCardKeptOutOfSightIsSeenAsItsPicture() {
    assertTrue("nobody needs one yet", pictures.isEmpty())
    idle(Duration.ofSeconds(1))
    assertEquals("one is at hand once the card has come to rest", MountIdentity.from(mounts.last().data), MountIdentity.from(pictures.single().data))
    picture(Color.RED)
    pass(1)
    assertUnveiled("the card itself is seen")

    host.concealed = true
    nextFrame()
    assertEquals(View.VISIBLE, veil.visibility)
    val drawn = veilDraws()
    assertEquals("in the window, where the card's layer is not", Color.RED, drawn.picture)
    assertEquals("all of it", whole, drawn.over)
    assertNull(drawn.leftFree)
    assertNull("and its layer is cut off", leftOfTheLayer())
    assertEquals("the same session", 1, mounts.size)

    host.concealed = false
    nextFrame()
    assertUnveiled("back")
    assertEquals(whole, leftOfTheLayer())
  }

  @Test fun aPictureThatMayBeOutOfDateIsTakenAgainWhenItIsSeen() {
    idle(Duration.ofSeconds(1))
    picture(Color.RED)
    host.concealed = true
    settle()
    assertEquals("young enough", 1, pictures.size)
    host.concealed = false
    touch(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)
    host.concealed = true
    settle()
    assertEquals("the user did something to the card", 2, pictures.size)
    assertEquals("the one before it stands in meanwhile", Color.RED, veilDraws().picture)
    picture(Color.BLUE)
    assertEquals(Color.BLUE, veilDraws().picture)
    idle(Duration.ofSeconds(5))
    assertEquals("nothing asks while nothing changes", 2, pictures.size)
  }

  /** Chat blurs and fades its list under the title row and the composer; Home does under the status bar. */
  @Test fun whatAnEdgeCutsOffOfACardIsItsPicture() {
    idle(Duration.ofSeconds(1))
    picture(Color.RED)
    host.showRows(100, 200)
    nextFrame()
    assertEquals(Rect(0, 100, 400, 200), leftOfTheLayer())
    assertEquals(View.VISIBLE, veil.visibility)
    val drawn = veilDraws()
    assertEquals("above and below what is sharp", Color.RED, drawn.picture)
    assertEquals("where the card's own layer is", Rect(0, 100, 400, 200), drawn.leftFree)
    host.showRows(-10, 900)
    nextFrame()
    assertUnveiled("all of the card is its layer again")
  }

  @Test fun aCardWithoutAPictureEndsAtItsEdgeAsBefore() {
    host.showRows(100, 200)
    nextFrame()
    assertEquals(Rect(0, 100, 400, 200), leftOfTheLayer())
    assertUnveiled("nothing to draw around it")
    assertEquals("but one is asked for at once", 1, pictures.size)
  }

  /** A list of Panels shows each small: the layer of a card is neither scaled nor cut off by the tile around it. */
  @Test fun aStillCardIsMountedForItsPictureAlone() {
    events.clear()
    host.still = true
    nextFrame()
    assertNull("nothing of its layer is seen", leftOfTheLayer())
    assertTrue("not until the picture is there", events.isEmpty() && releases.isEmpty())
    picture(Color.RED)
    assertEquals(listOf("mounted feed:a"), events)
    assertEquals("the render host has its memory back", MountIdentity.from(mounts.last().data), MountIdentity.from(releases.single().data))
    assertEquals(Color.RED, veilDraws().picture)
    idle(Duration.ofSeconds(20))
    host.pageOnScreen = false
    host.pageOnScreen = true
    settle()
    assertEquals("it needs no session any more", 1, mounts.size)
    val at = SystemClock.uptimeMillis()
    val down = MotionEvent.obtain(at, at, MotionEvent.ACTION_DOWN, 50f, 50f, 0)
    assertFalse("a touch is its row's", host.dispatchTouchEvent(down))
    down.recycle()

    host.show(card.copy(paramsJson = """{"n":2}"""), NshSurface.FEED, ground)
    settle()
    assertEquals("new data is a new picture", 2, mounts.size)
    assertEquals("""{"n":2}""", mounts.last().data.getString("paramsJson"))
    assertEquals("the old one stands in", Color.RED, veilDraws().picture)
    attach()
    idle(Duration.ofSeconds(1))
    picture(Color.BLUE)
    assertEquals(Color.BLUE, veilDraws().picture)
    assertEquals(2, releases.size)

    host.still = false
    settle()
    assertEquals("live again", 3, mounts.size)
  }

  /** One presentation has one session: a Panel on Home loses it to the same Panel's detail in Chat, and was never told. */
  @Test fun aCardAnotherViewTookComesBackWhenThatLetsGo() {
    val lost = mounts.last()
    reply(InlineRenderContract.MSG_TAKEN, lost)
    assertEquals("its owner has the space meanwhile", listOf("waiting feed:a"), events)
    assertVeiled("nothing of it is at hand")
    idle(Duration.ofSeconds(30))
    assertEquals("it does not take the card back from the view the user is at", 1, mounts.size)

    reply(InlineRenderContract.MSG_FREE, lost)
    assertEquals(2, mounts.size)
    attach()
    pass(20)
    assertUnveiled("shown again")
    assertEquals("waiting feed:a, mounted feed:a", events.joinToString())
    reply(InlineRenderContract.MSG_FREE, lost)
    assertEquals("only once", 2, mounts.size)
  }

  @Test fun aCardAnotherViewTookShowsItsPictureAndComesBackWithTheUser() {
    idle(Duration.ofSeconds(1))
    picture(Color.RED)
    events.clear()
    reply(InlineRenderContract.MSG_TAKEN)
    assertTrue("nothing to tell its owner: the card is still seen", events.isEmpty())
    assertEquals(Color.RED, veilDraws().picture)
    host.onWindowFocusChanged(false)
    settle()
    assertEquals(1, mounts.size)
    host.onWindowFocusChanged(true)
    settle()
    assertEquals("the user is back at this window", 2, mounts.size)
    host.onWindowFocusChanged(true)
    settle()
    assertEquals(2, mounts.size)
  }

  @Test fun aCardThatIsNotSeenWaitsForTheUserAfterItIsFree() {
    host.pageOnScreen = false
    val lost = mounts.last()
    reply(InlineRenderContract.MSG_TAKEN, lost)
    reply(InlineRenderContract.MSG_FREE, lost)
    assertEquals("nobody looks at it", 1, mounts.size)
    host.pageOnScreen = true
    settle()
    assertEquals(2, mounts.size)
  }

  /** The render host ended the card for a reason of its own, as when the Agent closed it there. */
  @Test fun aSessionTheRenderHostHasNoMoreIsMountedAgain() {
    host.show(card.copy(paramsJson = """{"n":2}"""), NshSurface.FEED, ground)
    settle()
    reply(PUSH_DATA) { putBoolean("ok", false); putString("code", "VIEW_NOT_MOUNTED") }
    idle(Duration.ofMillis(400))
    assertEquals(2, mounts.size)
    assertEquals("with what it shows now", """{"n":2}""", mounts.last().data.getString("paramsJson"))
    reply(PUSH_DATA) { putBoolean("ok", true) }
    idle(Duration.ofMillis(400))
    assertEquals("any other answer is none to act on", 2, mounts.size)
  }

  private companion object {
    const val FRAME_MS = 16L
    const val MOUNT = InlineRenderContract.MSG_MOUNT
    const val MOUNT_REPLY = InlineRenderContract.MSG_MOUNT_REPLY
    const val PUSH_DATA = InlineRenderContract.MSG_PUSH_DATA
    const val GROUND = InlineRenderContract.MSG_GROUND
    const val RELEASE = InlineRenderContract.MSG_RELEASE
    const val CONTENT_SIZE = InlineRenderContract.MSG_CONTENT_SIZE
    const val HOST_ACTION = InlineRenderContract.MSG_HOST_ACTION
    const val HOST_ACTION_REPLY = InlineRenderContract.MSG_HOST_ACTION_REPLY
    const val MOUNT_ERROR = InlineRenderContract.MSG_MOUNT_ERROR
  }
}
