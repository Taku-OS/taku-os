package org.agentos.agent.home.steward

import android.content.Context
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewParent
import android.widget.FrameLayout
import com.facebook.react.uimanager.TouchTargetHelper
import kotlin.math.abs

/** Arbitrate only drags beginning on a swipeable RN tile, before either pager or tray claims them. */
internal class MyProjectsTouchHost(context: Context) : FrameLayout(context) {
  private val slop = ViewConfiguration.get(context).scaledTouchSlop
  private var downX = 0f
  private var downY = 0f
  private var rowParent: ViewParent? = null
  private var canClose = false
  private var ownsDrag = false

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        reset()
        downX = event.x
        downY = event.y
        val root = getChildAt(0) as? ViewGroup
        if (root != null) {
          val path = TouchTargetHelper.findTargetPathAndCoordinatesForTouch(downX, downY, root, FloatArray(2))
          for (target in path) {
            val view = target.getView() ?: continue
            val id = view.getTag(com.facebook.react.R.id.view_tag_native_id) as? String ?: continue
            if (id.startsWith("steward-swipe-open:") || id.startsWith("steward-swipe-row:")) {
              rowParent = view.parent
              canClose = id.startsWith("steward-swipe-open:")
              break
            }
          }
        }
      }
      MotionEvent.ACTION_MOVE -> if (!ownsDrag && rowParent != null) {
        val dx = event.x - downX
        val dy = event.y - downY
        if (abs(dx) > slop * 0.4f && abs(dx) > abs(dy) * 1.1f && (dx < 0 || canClose)) {
          // AndroidView dispatches an unconsumed MOVE in Initial. Starting at the row protects
          // both RN ScrollViews and makes interop consume before the pager sees the same MOVE.
          rowParent?.requestDisallowInterceptTouchEvent(true)
          ownsDrag = true
        } else if (abs(dx) >= slop || abs(dy) >= slop) {
          rowParent = null
        }
      }
      MotionEvent.ACTION_POINTER_DOWN -> if (!ownsDrag) rowParent = null
    }
    val handled = super.dispatchTouchEvent(event)
    if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) reset()
    return handled
  }

  private fun reset() {
    // ViewGroups clear their own flag on UP/CANCEL. Notify AndroidViewHolder directly after delivery.
    if (ownsDrag) parent?.requestDisallowInterceptTouchEvent(false)
    rowParent = null
    ownsDrag = false
    canClose = false
  }
}
