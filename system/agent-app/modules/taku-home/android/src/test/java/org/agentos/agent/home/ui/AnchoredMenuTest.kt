package org.agentos.agent.home.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import org.agentos.agent.home.design.AnchoredMenu
import org.agentos.agent.home.design.ButtonStyle
import org.agentos.agent.home.design.MenuAction
import org.agentos.agent.home.design.TakuIcons
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.design.menuSpan
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** The buttons under a long-pressed card are all there, whichever column the card is in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "w412dp-h900dp")
class AnchoredMenuTest {
  private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private val density = activity.get().resources.displayMetrics.density
  private val labels = listOf("Remove", "Pin to top", "Ask Taku")

  @After fun close() {
    activity.pause().stop().destroy()
    shadowOf(Looper.getMainLooper()).idle()
  }

  private fun views(view: View = activity.get().window.decorView): List<View> =
    listOf(view) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } } ?: emptyList())

  /** Where each button of the menu under a card from [left] to [right] (dp) is drawn, in dp. */
  private fun buttons(left: Int, right: Int): List<Rect> {
    val anchor = Rect(left * density, 100 * density, right * density, 282 * density)
    activity.get().setContent {
      TakuTheme {
        AnchoredMenu(anchor, listOf(MenuAction("Pin to top", {}), MenuAction("Ask Taku", {}, icon = TakuIcons.Sparkle)), appear = 1f,
          leading = listOf(MenuAction("Remove", {}, ButtonStyle.Frosted)))
      }
    }
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
    val roots = views().filterIsInstance<RootForTest>()
    roots.forEach { it.measureAndLayoutForTest() }
    // The button itself: its label is a node of its own in this tree, narrower than the button.
    val nodes = roots.flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }.filter { SemanticsProperties.Role in it.config }
    return labels.map { label ->
      val node = nodes.single { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } }
      node.boundsInRoot.let { Rect(it.left / density, it.top / density, it.right / density, it.bottom / density) }
    }
  }

  @Test fun aCardNarrowerThanItsButtonsHasEveryOneOfThem() {
    val full = buttons(16, 396)
    assertEquals("Remove at the card's left edge", 16f, full.first().left, 0.5f)
    assertEquals("Ask Taku at its right edge", 396f, full.last().right, 0.5f)
    val widths = full.map { it.width }
    // A label is a few pixels wide here, so half a row is too wide a card. One half as wide as its buttons stands for it.
    val narrow = ((widths.sum() + 2 * 8) / 2).toInt()

    for ((column, card) in listOf("left" to (16 to 16 + narrow), "right" to (396 - narrow to 396), "at the edge" to (0 to narrow))) {
      val shown = buttons(card.first, card.second)
      assertEquals("$column: no button is squeezed or cut off", widths, shown.map { it.width })
      assertTrue("$column: within the gutters $shown", shown.first().left >= 16f - 0.5f && shown.last().right <= 396f + 0.5f)
      assertTrue("$column: in their order, apart $shown", shown.zipWithNext().all { (a, b) -> b.left >= a.right + 8f - 0.5f })
      assertTrue("$column: under the card $shown", shown.all { it.top == shown.first().top && it.top >= 282f + 8f - 0.5f })
    }
    assertEquals("under a card of the left column the row starts with the card", 16f, buttons(16, 16 + narrow).first().left, 0.5f)
    assertEquals("under one of the right column it ends with the card", 396f, buttons(396 - narrow, 396).last().right, 0.5f)
  }

  @Test fun theRowSpansItsAnchorWhereItsButtonsHaveRoom() {
    assertEquals(42..1038, menuSpan(left = 42, right = 1038, needed = 880, screen = 1080, margin = 42))
    assertEquals("a card that is wide enough, wherever it is", 100..1000, menuSpan(100, 1000, 880, 1080, 42))
  }

  @Test fun underANarrowAnchorTheRowIsAsWideAsItsButtonsAndStaysOnTheScreen() {
    assertEquals("left column", 42..922, menuSpan(42, 520, 880, 1080, 42))
    assertEquals("right column", 158..1038, menuSpan(560, 1038, 880, 1080, 42))
    assertEquals("in the middle it starts with its anchor", 100..980, menuSpan(100, 500, 880, 1080, 42))
    assertEquals("at the very edge it keeps the gutter", 42..922, menuSpan(0, 300, 880, 1080, 42))
    assertEquals("and at the other one", 158..1038, menuSpan(800, 1080, 880, 1080, 42))
    assertEquals("more than the screen has is cut to it", 42..1038, menuSpan(560, 1038, 1400, 1080, 42))
  }
}
