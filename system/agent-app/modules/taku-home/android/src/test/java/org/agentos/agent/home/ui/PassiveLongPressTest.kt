package org.agentos.agent.home.ui

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** The long press that opens the Home menu: on empty space of a page, not where something on it took the finger. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "w400dp-h800dp")
class PassiveLongPressTest {
  private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private var pressed = 0

  @Before fun show() {
    activity.get().setContent {
      Box(Modifier.fillMaxSize().passiveLongPress(Unit) { pressed++ }) { Box(Modifier.size(200.dp).clickable { }) }
    }
    idle(100)
  }

  @After fun close() {
    activity.pause().stop().destroy()
    idle(100)
  }

  private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
  private fun hold(x: Float, y: Float, ms: Long) {
    val down = SystemClock.uptimeMillis()
    for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
      MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).let { activity.get().dispatchTouchEvent(it); it.recycle() }
      // Compose waits for a long press in real time, which the looper's clock does not move.
      if (action == MotionEvent.ACTION_DOWN) repeat((ms / 10).toInt()) { Thread.sleep(10); idle(10) }
      idle(100)
    }
  }

  @Test fun aFingerThatStaysOnEmptySpaceIsOne() {
    hold(300f, 600f, 800)
    assertEquals(1, pressed)
  }

  @Test fun aFingerThatLeavesEarlyIsNone() {
    hold(300f, 600f, 50)
    assertEquals(0, pressed)
  }

  @Test fun aFingerOnAButtonOfThePageIsNone() {
    hold(100f, 100f, 800)
    assertEquals(0, pressed)
  }
}
