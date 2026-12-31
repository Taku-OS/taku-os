package org.agentos.agent.home

import android.os.Looper
import android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import org.agentos.agent.home.design.drawBehindSystemBars
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SystemBarsTest {
  private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
  private val window = activity.window

  private fun frame() {
    window.decorView.viewTreeObserver.dispatchOnPreDraw()
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
  }
  private fun assertIcons(why: String, dark: Boolean) {
    frame()
    val bars = WindowCompat.getInsetsController(window, window.decorView)
    assertEquals(why, dark to dark, bars.isAppearanceLightStatusBars to bars.isAppearanceLightNavigationBars)
  }
  /** What React Native's StatusBar does to the window in front. */
  private fun colorStatusBar(style: String) {
    val light = if (style == "dark-content") APPEARANCE_LIGHT_STATUS_BARS else 0
    window.insetsController!!.setSystemBarsAppearance(light, APPEARANCE_LIGHT_STATUS_BARS)
  }

  @Test fun theIconsAreThoseOfTheWindowWhateverAnotherScreenAsksFor() {
    activity.drawBehindSystemBars(dark = false)
    assertIcons("light", dark = true)
    colorStatusBar("light-content")
    assertIcons("the chat is dark, and Home is not", dark = true)

    activity.drawBehindSystemBars(dark = true)
    assertIcons("dark", dark = false)
    colorStatusBar("dark-content")
    assertIcons("still dark", dark = false)

    activity.drawBehindSystemBars(dark = false)
    colorStatusBar("light-content")
    assertIcons("light again", dark = true)
  }
}
