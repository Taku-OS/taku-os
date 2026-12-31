package org.agentos.agent.home

import android.view.View
import android.view.ViewGroup
import org.agentos.agent.home.assistant.LiveInkMark
import org.agentos.agent.home.ui.assistant.LiveInkView
import org.agentos.agent.home.ui.assistant.WorkingGlowOverlay
import org.agentos.agent.home.ui.effects.WorkingGlowClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The marks a Live model draws: a layer of the one overlay window, apart from its glow and its light field. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class WorkingGlowOverlayTest {
  private val overlay = WorkingGlowOverlay::class.java.getDeclaredConstructor(android.content.Context::class.java)
    .apply { isAccessible = true }.newInstance(RuntimeEnvironment.getApplication())
  private val call = Any()
  private val home = Any()
  private val mark = LiveInkMark(listOf(10f to 10f, 40f to 40f), 5f, "primary")
  private val label = LiveInkMark(listOf(10f to 10f), 20f, "#ff0000", "Tap here")

  private fun <T> field(name: String): T? {
    @Suppress("UNCHECKED_CAST")
    return WorkingGlowOverlay::class.java.getDeclaredField(name).apply { isAccessible = true }.get(overlay) as T?
  }
  private val window get() = field<ViewGroup>("root")
  private val ink get() = window?.let { root -> (0 until root.childCount).map(root::getChildAt).filterIsInstance<LiveInkView>().singleOrNull() }
  private val glowing get() = field<WorkingGlowClock>("clock")!!.working

  @Test fun marksShowWithoutTheGlowAndTakeTheWindowWithThem() {
    overlay.requestInk(call, emptyList())
    assertNull("nothing to show opens no window", window)
    overlay.requestInk(call, listOf(mark, label))
    assertEquals(listOf(mark, label), ink!!.marks)
    assertFalse("a mark is no sign of work", glowing)
    assertNull(field<View>("lightField"))
    overlay.requestInk(call, emptyList())
    assertNull("the last layer takes the window with it at once", window)
  }

  @Test fun eachOwnersMarksAndLightsEndOnTheirOwn() {
    overlay.requestInk(call, listOf(mark))
    overlay.requestInk(home, listOf(label))
    overlay.requestLightField(home, true, .5f)
    overlay.request(home, true)
    assertEquals(listOf(mark, label), ink!!.marks)
    assertTrue(glowing)
    overlay.release(call)
    assertEquals(listOf(label), ink!!.marks)
    overlay.requestInk(home, emptyList())
    assertNull(ink)
    assertNotNull("the light field and the glow still show", window)
    assertTrue(glowing && field<View>("lightField") != null)
  }

  @Test fun theGlowEndsWithoutTakingTheMarks() {
    overlay.request(home, true)
    overlay.requestInk(call, listOf(mark))
    overlay.release(home)
    assertFalse(glowing)
    assertEquals(listOf(mark), ink!!.marks)
  }

  @Test fun aColourNobodyKnowsIsDrawnInTheUsualOne() {
    assertEquals(android.graphics.Color.RED, LiveInkView.color("#ff0000"))
    assertEquals(LiveInkView.color("primary"), LiveInkView.color("sort of teal"))
  }
}
