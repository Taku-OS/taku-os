package org.agentos.agent.home.ui

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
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

/** What Home takes for a tap and for a long press over something that has its own touches. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class GesturesTest {
  private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private val told = mutableListOf<String>()

  @Before fun show() {
    activity.get().setContent { Box(Modifier.fillMaxSize().longPressOver(onTap = { told += "tap" }) { told += "long press" }) }
    idle(100)
  }

  @After fun close() {
    activity.pause().stop().destroy()
    idle(100)
  }

  private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
  private fun touch(holdMs: Long, last: Int) {
    val down = SystemClock.uptimeMillis()
    for (action in intArrayOf(MotionEvent.ACTION_DOWN, last)) {
      MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, 160f, 300f, 0).let { activity.get().dispatchTouchEvent(it); it.recycle() }
      // Compose waits for a long press in real time, which the looper's clock does not move.
      if (action == MotionEvent.ACTION_DOWN) repeat((holdMs / 10).toInt()) { Thread.sleep(10); idle(10) }
      idle(100)
    }
  }

  @Test fun aReleaseIsATap() {
    touch(50, MotionEvent.ACTION_UP)
    assertEquals(listOf("tap"), told)
  }

  @Test fun aTouchTheWindowLostIsNone() {
    touch(50, MotionEvent.ACTION_CANCEL)
    assertEquals(emptyList<String>(), told)
  }

  @Test fun aFingerThatStaysIsALongPress() {
    touch(1000, MotionEvent.ACTION_UP)
    assertEquals(listOf("long press"), told)
  }
}
