package org.agentos.agent.home.ui

import android.content.ComponentName
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.view.MotionEvent
import android.view.SurfaceControlViewHost
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.shared.nsh.NshGenUiHostView
import org.agentos.genui.InlineRenderContract
import org.agentos.genui.MountIdentity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

/** The menu of a tapped pin over the real Feed repository. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class CardMenuTest {
  private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private val scope = MainScope()
  private val repo = FeedRepository(activity.get(), emptyList()) { JSONObject("""{"cards":[]}""") }
  private val controller = HomeController(activity.get(), repo, ReactCardPool(activity.get()), scope)

  private fun publish(revision: Int, summary: String) = repo.publishCard(JSONObject("""
    {"schema":"taku.feed-card/1","id":"note","source":{"id":"agent","app":"Notes"},"summary":"$summary","pinned":true,
     "pin":{"label":"Note","icon":{"kind":"pixel","glyph":"chat"},"trailing":{"icon":"play","actionId":"play"}},
     "actions":{"play":{"label":"Play","intent":{"type":"none"}}},
     "ui":{"catalog":"taku-nsh-1","project":{"projectId":"taku.test","projectRevision":$revision,"artifactKey":"key-$revision"}}}
  """), FeedOrigin.GUI)

  private fun settle() {
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
    // Compose lays out while drawing when its own size stays, and Robolectric does not draw.
    views().filterIsInstance<RootForTest>().forEach { it.measureAndLayoutForTest() }
  }
  private fun views(view: View = activity.get().window.decorView): List<View> =
    listOf(view) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } } ?: emptyList())
  private fun host() = views().filterIsInstance<NshGenUiHostView>().singleOrNull()
  private fun shows(text: String) = views().filterIsInstance<RootForTest>()
    .flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }
    .any { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } }

  @Before fun openPin() {
    publish(1, "Rain today.")
    controller.openMenu("note", fromPin = true)
    activity.get().setContent { TakuTheme { CardMenu(controller, null, menuScrim(controller).value, 0f) } }
    settle()
  }

  @After fun close() {
    activity.pause().stop().destroy()
    scope.cancel()
    settle()
  }

  @Test fun thePreviewFollowsTheCardWhenItIsPublishedAgain() {
    assertTrue(shows("Rain today."))
    repo.setHeight("note", 120f)
    settle()
    val density = activity.get().resources.displayMetrics.density
    assertEquals(120f, host()!!.height / density, 1f)

    publish(2, "Dry now.")
    settle()
    assertTrue(shows("Dry now.") && !shows("Rain today."))
    repo.setHeight("note", 200f)
    settle()
    assertEquals(200f, host()!!.height / density, 1f)
    assertNotNull(controller.menu)
  }

  /** Frames in the time they take; otherwise an animation is over within one turn of the looper. */
  private fun frames(count: Int) = repeat(count) {
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
    views().filterIsInstance<RootForTest>().forEach { it.measureAndLayoutForTest() }
  }

  /** What is seen of the live card and the edge around it are never more than the frame [place]d for it. */
  private fun assertWithinItsFrame(width: Float) {
    val density = activity.get().resources.displayMetrics.density
    val part = host()!!.visiblePart!!
    assertTrue("$part", part.width() < host()!!.width && part.width() + 24 * density <= width + 1f)
  }

  @Test fun theCardComesOutOfItsPillAndGoesBackIntoIt() {
    ShadowChoreographer.setPaused(true)
    ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    controller.closeMenu()
    frames(5)
    assertNotNull("on its way back", host())
    frames(60)
    assertNull("in its pill again", host())
    assertNull(controller.expandedPin)

    controller.placePin("note", Rect(100f, 40f, 220f, 104f))
    controller.openMenu("note", fromPin = true)
    frames(3)
    assertEquals("the pill has become the card", "note", controller.expandedPin)
    val laidOut = host()!!.height
    assertWithinItsFrame(200 * activity.get().resources.displayMetrics.density)
    assertTrue("its surface would lie over the cards of the Feed", host()!!.concealed)
    frames(60)
    assertNull("all of it, once it is open", host()!!.visiblePart)
    assertTrue(!host()!!.concealed)
    assertEquals("the live card is laid out once", laidOut, host()!!.height)

    controller.closeMenu()
    frames(1)
    assertTrue("gone before its frame has moved", host()!!.concealed)
    frames(4)
    controller.openMenu("note", fromPin = true)
    frames(1)
    assertTrue("still on its way", host()!!.concealed)
    frames(60)
    assertNotNull("called out again on its way", host())
    assertTrue(!host()!!.concealed)
    assertEquals("note", controller.expandedPin)
    // Compose's dispatcher outlives the test and must not be left waiting for a frame.
    controller.closeMenu()
    frames(60)
    ShadowChoreographer.setPaused(false)
  }

  /** Stands in for the render service: mounts what the open card asks for, which has drawn at once. */
  private fun draw() {
    val renderService = Messenger(object : Handler(Looper.getMainLooper()) {
      override fun handleMessage(msg: Message) {
        if (msg.what != InlineRenderContract.MSG_MOUNT) return
        val mount = MountIdentity.from(msg.data)!!
        for (what in listOf(InlineRenderContract.MSG_MOUNT_REPLY, InlineRenderContract.MSG_FIRST_FRAME)) msg.replyTo.send(Message.obtain(null, what).apply {
          data = Bundle().apply {
            mount.writeTo(this)
            putBoolean("ok", true)
            putInt(InlineRenderContract.KEY_CAPABILITY_VERSION, InlineRenderContract.CAPABILITY_VERSION)
            putParcelable("surfacePackage", Shadow.newInstanceOf(SurfaceControlViewHost.SurfacePackage::class.java))
          }
        })
      }
    })
    shadowOf(activity.get().application).setComponentNameAndServiceForBindService(
      ComponentName("org.agentos.nshgenui", "org.agentos.nshgenui.InlineRenderService"), renderService.binder)
    val surface = host()!!.getChildAt(0) as SurfaceView
    shadowOf(surface).fakeSurfaceHolder.callbacks.forEach { it.surfaceCreated(surface.holder) }
    settle()
    // The window has its hole from the next frame on, and Robolectric draws none.
    host()!!.viewTreeObserver.dispatchOnPreDraw()
  }

  /** On Android 15 a mount takes the input channel of its window, and Robolectric windows have none. */
  @Config(sdk = [34], shadows = [EmbeddableSurfaceView::class])
  @Test fun theOpenCardIsTouchedWhereItsPillHadAButtonOnceItIsSeen() {
    val touched = mutableListOf<Float>()
    val density = activity.get().resources.displayMetrics.density
    host()!!.getChildAt(0).setOnTouchListener { _, event -> if (event.actionMasked == MotionEvent.ACTION_DOWN) touched += event.rawX; true }
    // Along the middle of where the pill was: under the pinned row, 64 high.
    val across = (40..260 step 10).map { it * density }
    val along = IntArray(2).also(activity.get().findViewById<View>(android.R.id.content)::getLocationInWindow)[1] + (136 + 32) * density
    fun touchAll() {
      for (x in across) for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
        val at = SystemClock.uptimeMillis()
        MotionEvent.obtain(at, at, action, x, along, 0).let { activity.get().window.decorView.dispatchTouchEvent(it); it.recycle() }
      }
    }
    touchAll()
    settle()
    assertEquals("nobody sees it yet", 0, touched.size)
    assertNotNull("and what lies behind it is not touched instead", controller.menu)
    draw()
    touchAll()
    assertEquals(across.size, touched.size)
  }

  @Test fun thePreviewClosesWhenItsCardIsWithdrawn() {
    repo.retract("note", FeedOrigin.GUI)
    settle()
    assertNull(controller.menu)
    assertNull(host())
  }

  @Test fun thePreviewClosesWhenItsCardIsNoLongerPinned() {
    repo.unpin("note", FeedOrigin.GUI)
    settle()
    assertNotNull("the card itself is still in the Feed", repo.card("note"))
    assertNull(controller.menu)
  }
}
