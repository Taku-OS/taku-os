package org.agentos.agent.home.steward

import android.content.Context
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class MyProjectsTouchHostTest {
  private val context: Context get() = RuntimeEnvironment.getApplication()
  private val trace = mutableListOf<String>()
  private lateinit var host: MyProjectsTouchHost
  private lateinit var row: View
  private var time = 0L

  @Before fun layoutPage() {
    val pagerParent = object : FrameLayout(context) {
      override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        trace += "pager:$disallowIntercept"
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
      }
    }
    host = MyProjectsTouchHost(context)
    val tray = object : FrameLayout(context) {
      override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        trace += "tray:$disallowIntercept"
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
      }
    }
    row = View(context).apply {
      id = View.generateViewId()
      setTag(com.facebook.react.R.id.view_tag_native_id, "steward-swipe-row:id")
      setOnTouchListener { _, event ->
        trace += MotionEvent.actionToString(event.actionMasked)
        true
      }
    }
    tray.id = View.generateViewId()
    tray.addView(row, 300, 120)
    host.addView(tray)
    pagerParent.addView(host)
    val exact = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
    pagerParent.measure(exact, exact)
    pagerParent.layout(0, 0, 400, 400)
  }

  private fun touch(action: Int, x: Float, y: Float = 50f) {
    val event = MotionEvent.obtain(0L, ++time, action, x, y, 0)
    host.dispatchTouchEvent(event)
    event.recycle()
  }

  @Test fun earlyLeftMoveLocksBothAncestorsBeforeDeliveryAndUpReleasesThem() {
    touch(MotionEvent.ACTION_DOWN, 180f)
    touch(MotionEvent.ACTION_MOVE, 180f - ViewConfiguration.get(context).scaledTouchSlop * 0.6f)
    touch(MotionEvent.ACTION_UP, 120f)
    assertEquals(listOf("ACTION_DOWN", "tray:true", "pager:true", "ACTION_MOVE", "ACTION_UP", "pager:false"), trace)
  }

  @Test fun largeFirstMoveIsProtectedAndCancelAllowsNextRightSwipeHome() {
    touch(MotionEvent.ACTION_DOWN, 180f)
    touch(MotionEvent.ACTION_MOVE, 110f, 65f)
    touch(MotionEvent.ACTION_CANCEL, 110f)
    touch(MotionEvent.ACTION_DOWN, 110f)
    touch(MotionEvent.ACTION_MOVE, 190f)
    touch(MotionEvent.ACTION_UP, 190f)
    assertEquals(listOf("ACTION_DOWN", "tray:true", "pager:true", "ACTION_MOVE", "ACTION_CANCEL", "pager:false",
      "ACTION_DOWN", "ACTION_MOVE", "ACTION_UP"), trace)
  }

  @Test fun onlyAnOpenRowOwnsRightwardDrags() {
    row.setTag(com.facebook.react.R.id.view_tag_native_id, "steward-swipe-open:id")
    touch(MotionEvent.ACTION_DOWN, 120f)
    touch(MotionEvent.ACTION_MOVE, 190f)
    assertEquals(listOf("ACTION_DOWN", "tray:true", "pager:true", "ACTION_MOVE"), trace)
  }

  @Test fun pageBackgroundTapAndVerticalTrayScrollLeaveInterceptionAvailable() {
    touch(MotionEvent.ACTION_DOWN, 375f)
    touch(MotionEvent.ACTION_MOVE, 210f)
    touch(MotionEvent.ACTION_UP, 210f)
    touch(MotionEvent.ACTION_DOWN, 180f)
    touch(MotionEvent.ACTION_UP, 180f)
    touch(MotionEvent.ACTION_DOWN, 180f)
    touch(MotionEvent.ACTION_MOVE, 177f, 100f)
    touch(MotionEvent.ACTION_MOVE, 100f, 101f)
    assertEquals(listOf("ACTION_DOWN", "ACTION_UP", "ACTION_DOWN", "ACTION_MOVE", "ACTION_MOVE"), trace)
  }
}
