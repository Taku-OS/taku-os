package org.agentos.agent.home.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/**
 * What a reader that skips what is not visible gets of a view inside an `AndroidView`, with an accessibility
 * service on as Taku's observation service always is: nothing by itself, and the view once it is [keepReadable].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class EmbeddedViewAccessibilityTest {
  // Robolectric leaves its windows not visible unless told, and then no node in them is visible, whoever is asked.
  private val windowsSeen: String? = System.setProperty(WINDOWS_SEEN, "true")
  private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private var shown by mutableStateOf(true)

  @Before fun serviceOn() = service(true)

  private fun service(on: Boolean) {
    val manager = shadowOf(activity.get().getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager)
    manager.setEnabled(on)
    manager.setEnabledAccessibilityServiceList(if (on) listOf(AccessibilityServiceInfo()) else emptyList())
  }

  @After fun close() {
    activity.pause().stop().destroy()
    idle()
    if (windowsSeen == null) System.clearProperty(WINDOWS_SEEN) else System.setProperty(WINDOWS_SEEN, windowsSeen)
  }

  private fun idle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))

  /** The view of a card, and around it what Compose puts there. */
  private fun embed(prepare: (View) -> Unit): View {
    lateinit var card: View
    activity.get().setContent {
      Box(Modifier.fillMaxSize()) {
        if (shown) AndroidView(factory = { context -> TextView(context).apply { text = "Second" }.also { card = it; prepare(it) } }, modifier = Modifier.size(120.dp))
      }
    }
    idle()
    return card
  }

  private fun holderSeen(card: View): Boolean {
    val holder = card.parent as View
    val info = holder.createAccessibilityNodeInfo()
    assertNotNull(info)
    return info.isVisibleToUser
  }

  @Test fun `Compose hides the holder of an embedded view while a service is on`() {
    val card = embed {}
    assertFalse(holderSeen(card))
    service(false)
    assertTrue(holderSeen(card))
  }

  @Test fun `a view that is kept readable has a holder that is seen`() {
    val card = embed(::keepReadable)
    assertTrue(holderSeen(card))
    assertTrue("Second".contentEquals(card.createAccessibilityNodeInfo().text))
  }

  @Test fun `a view that is embedded again is still readable`() {
    val first = embed(::keepReadable)
    shown = false
    idle()
    shown = true
    idle()
    val again = (activity.get().window.decorView).let { root -> findText(root) }
    assertNotNull(again)
    assertNotSame(first, again)
    assertTrue(holderSeen(again!!))
  }

  @Test fun `a holder that is not shown is not said to be seen`() {
    val card = embed(::keepReadable)
    (card.parent as View).visibility = View.INVISIBLE
    idle()
    assertFalse(holderSeen(card))
  }

  private fun findText(view: View): View? {
    if (view is TextView && view.text.contentEquals("Second")) return view
    if (view is android.view.ViewGroup) for (index in 0 until view.childCount) findText(view.getChildAt(index))?.let { return it }
    return null
  }

  private companion object {
    const val WINDOWS_SEEN = "robolectric.areWindowsMarkedVisible"
  }
}
