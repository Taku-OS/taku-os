package org.agentos.agent.home

import android.graphics.Insets
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.isImeVisible
import org.agentos.agent.home.ui.assistant.KeyboardDismissalEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import androidx.compose.foundation.layout.WindowInsets as ComposeWindowInsets

/** Drives the composed effect only through the window's own callbacks, with a floating (height 0) keyboard. */
@OptIn(ExperimentalLayoutApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class KeyboardDismissalEffectTest {
  private val controller = Robolectric.buildActivity(ComponentActivity::class.java)
  private val window: View get() = controller.get().window.decorView
  private val showAnimation = WindowInsetsAnimation(WindowInsets.Type.ime(), null, 285)
  private var drawn = false
  private var dismissals = 0

  @Before fun openField() {
    controller.setup()
    // As the overlay does; a window that fits its insets keeps keyboard animations from its content.
    controller.get().enableEdgeToEdge()
    controller.get().setContent {
      drawn = ComposeWindowInsets.isImeVisible
      KeyboardDismissalEffect(editing = true, listening = false, onDismiss = { dismissals++ })
    }
    focusWindow(true)
    settleOn(shown = false)
  }

  @After fun close() {
    controller.pause().stop().destroy()
    // Compose's main dispatcher outlives a test; a frame left pending here would never run in the next.
    drawFrames()
  }

  private fun drawFrames() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))

  private fun floatingIme(shown: Boolean) = WindowInsets.Builder()
    .setInsets(WindowInsets.Type.ime(), Insets.NONE)
    .setVisible(WindowInsets.Type.ime(), shown)
    .build()

  private fun settleOn(shown: Boolean) {
    window.dispatchApplyWindowInsets(floatingIme(shown))
    drawFrames()
  }

  private fun animationFrame(shown: Boolean) {
    window.dispatchWindowInsetsAnimationProgress(floatingIme(shown), listOf(showAnimation))
    drawFrames()
  }

  private fun endAnimation() {
    window.dispatchWindowInsetsAnimationEnd(showAnimation)
    drawFrames()
  }

  private fun focusWindow(focused: Boolean) {
    controller.windowFocusChanged(focused)
    drawFrames()
  }

  /** The system brings the keyboard up: shown insets, then a first animation frame reported hidden. */
  private fun showUntilFirstFrame() {
    settleOn(shown = true)
    assertTrue("shown insets reached the composition", drawn)
    window.dispatchWindowInsetsAnimationPrepare(showAnimation)
    window.dispatchWindowInsetsAnimationStart(
      showAnimation, WindowInsetsAnimation.Bounds(Insets.NONE, Insets.NONE))
    animationFrame(shown = false)
    assertFalse("frame 0 reached the composition", drawn)
    assertEquals("frame 0 is not a dismissal", 0, dismissals)
  }

  @Test fun closingDuringFirstFrameDismissesOnce() {
    showUntilFirstFrame()
    settleOn(shown = false)
    assertEquals(1, dismissals)
    endAnimation()
    assertEquals(1, dismissals)
  }

  @Test fun openedKeyboardDismissesOnlyWhenClosedLater() {
    showUntilFirstFrame()
    animationFrame(shown = true)
    endAnimation()
    assertEquals(0, dismissals)
    settleOn(shown = false)
    assertEquals(1, dismissals)
  }

  @Test fun losingWindowFocusDuringFirstFrameKeepsTheFieldOpen() {
    showUntilFirstFrame()
    focusWindow(false)
    settleOn(shown = false)
    endAnimation()
    focusWindow(true)
    assertEquals("the keyboard left with the focus (BUG-0047)", 0, dismissals)

    showUntilFirstFrame()
    settleOn(shown = false)
    assertEquals("the user closes the keyboard that came back", 1, dismissals)
  }
}
