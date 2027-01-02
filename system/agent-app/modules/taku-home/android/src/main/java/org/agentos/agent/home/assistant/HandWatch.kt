package org.agentos.agent.home.assistant

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * Notices the user's own finger while a Live call shares the screen. A window of one pixel in the corner asks Android
 * to be told whenever a touch begins anywhere else. It learns neither where nor what follows, and stands in nobody's
 * way. Main thread.
 */
internal class HandWatch(private val service: AccessibilityService, private val touched: () -> Unit) {
  private val windows = service.getSystemService(WindowManager::class.java)
  private var view: View? = null

  fun start() {
    if (view != null) return
    val watcher = @SuppressLint("ViewConstructor") object : View(service) {
      @SuppressLint("ClickableViewAccessibility")
      override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE && event.flags and FROM_A_SERVICE == 0) touched()
        return false
      }
    }
    val params = WindowManager.LayoutParams(1, 1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSPARENT).apply {
      gravity = Gravity.TOP or Gravity.LEFT
      fitInsetsTypes = 0
      layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
      title = "TakuLiveHands"
    }
    try {
      windows.addView(watcher, params)
      view = watcher
    } catch (failure: RuntimeException) {
      // A finger still cancels the gesture that is under way.
      android.util.Log.w("TakuLiveScreen", "the user's touch cannot be noticed", failure)
    }
  }

  fun stop() {
    val watcher = view ?: return
    view = null
    runCatching { windows.removeViewImmediate(watcher) }
  }

  private companion object {
    /** `MotionEvent.FLAG_IS_ACCESSIBILITY_EVENT`, which Android sets on the gestures of accessibility services: our own. */
    const val FROM_A_SERVICE = 0x800
  }
}
