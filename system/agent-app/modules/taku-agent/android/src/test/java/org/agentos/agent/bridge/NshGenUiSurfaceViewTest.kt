package org.agentos.agent.bridge

import android.app.Activity
import android.graphics.Rect
import android.view.View
import android.widget.FrameLayout
import expo.modules.kotlin.AppContext
import org.agentos.agent.shared.nsh.NshGenUiHostView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** A card under the blurred edges of the conversation, and of the grid of Panels. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class NshGenUiSurfaceViewTest {
  private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
  /** The views only hold on to it, and its constructor needs a running React Native. */
  private val appContext = Class.forName("sun.misc.Unsafe").let { unsafe ->
    unsafe.getMethod("allocateInstance", Class::class.java).invoke(ReflectionHelpers.getStaticField(unsafe, "theUnsafe"), AppContext::class.java) as AppContext
  }
  private val density = activity.resources.displayMetrics.density
  private val edges = EdgeBlurView(activity, appContext).apply { topSharp = 100f / density; bottomSharp = 500f / density }
  private val card = NshGenUiSurfaceView(activity, appContext)
  private val host get() = card.getChildAt(0) as NshGenUiHostView

  /** Shows the card as [kind], 300 px high and [top] px below the upper end of what is blurred, up to the next frame. */
  private fun show(kind: String, top: Int) {
    card.surfaceKind = kind
    card.presentationRef = "chat:t:1"
    card.artifactKey = "art-1"
    if (card.parent == null) {
      edges.addView(card)
      activity.setContentView(edges, FrameLayout.LayoutParams(400, 600))
    }
    card.update()
    fun View.place(top: Int, height: Int) {
      measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
      layout(0, top, 400, top + height)
    }
    edges.place(0, 600)
    card.place(top, 300)
    card.viewTreeObserver.dispatchOnPreDraw()
  }

  @Test fun aCardInChatEndsAtTheEdgesOfTheConversation() {
    show("chat", top = 40)
    assertEquals("under the title row", Rect(0, 60, 400, 300), host.visiblePart)
    show("chat", top = 150)
    assertNull("between the edges", host.visiblePart)
    show("chat", top = 350)
    assertEquals("under the composer", Rect(0, 0, 400, 150), host.visiblePart)
  }

  @Test fun aCardAnywhereElseIsNotCutOff() {
    for (kind in listOf("panels", "feed", "inline")) for (top in listOf(40, 350, 590)) {
      show(kind, top)
      assertNull("$kind at $top", host.visiblePart)
    }
  }

  @Test fun aCardThatLeavesChatIsWholeAgain() {
    show("chat", top = 40)
    assertEquals(Rect(0, 60, 400, 300), host.visiblePart)
    show("panels", top = 40)
    assertNull(host.visiblePart)
    show("chat", top = 40)
    assertEquals(Rect(0, 60, 400, 300), host.visiblePart)
  }
}
