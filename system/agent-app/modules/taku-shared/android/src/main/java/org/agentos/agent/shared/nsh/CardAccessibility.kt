package org.agentos.agent.shared.nsh

import android.content.Context
import android.graphics.Rect
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import org.agentos.genui.CardControl

/**
 * Android can report a child on SurfaceView but return null when a service follows it
 * into the embedded window. Expose the renderer's labels in the local window too.
 * This view takes no touch events. Physical taps still go to the original surface.
 */
internal class CardAccessibility(context: Context, private val click: (Int) -> Unit) : View(context) {
  private val clip = Rect()
  private var controls = emptyMap<Int, CardControl>()
  private val nodes = object : ExploreByTouchHelper(this) {
    override fun getVirtualViewAt(x: Float, y: Float): Int =
      controls.values.lastOrNull { visible(it).contains(x.toInt(), y.toInt()) }?.id ?: INVALID_ID

    override fun getVisibleVirtualViews(ids: MutableList<Int>) {
      for (control in controls.values) if (!visible(control).isEmpty) ids.add(control.id)
    }

    override fun onPopulateNodeForVirtualView(id: Int, node: AccessibilityNodeInfoCompat) {
      val control = controls[id]
      node.contentDescription = control?.label.orEmpty()
      node.setBoundsInParent(control?.let(::visible) ?: Rect())
      if (control == null) return
      node.className = control.role
      node.isEnabled = control.enabled
      node.isSelected = control.selected
      node.isCheckable = control.checkable
      node.isChecked = control.checked
      node.isClickable = control.clickable
      if (control.clickable && control.enabled) node.addAction(ACTION_CLICK)
    }

    override fun onPerformActionForVirtualView(id: Int, action: Int, args: Bundle?): Boolean {
      val control = controls[id] ?: return false
      if (action != ACTION_CLICK || !control.enabled || !control.clickable || visible(control).isEmpty) return false
      click(id)
      return true
    }
  }

  init {
    ViewCompat.setAccessibilityDelegate(this, nodes)
  }

  private fun visible(control: CardControl) = Rect().apply {
    if (!getLocalVisibleRect(this) || !intersect(clip) || !intersect(control.bounds)) setEmpty()
  }

  fun show(part: Rect) {
    if (clip == part) return
    clip.set(part)
    if (controls.isNotEmpty()) nodes.invalidateRoot()
  }

  fun update(items: List<CardControl>) {
    controls = items.associateBy { it.id }
    visibility = if (controls.isEmpty()) INVISIBLE else VISIBLE
    nodes.invalidateRoot()
  }

  override fun dispatchHoverEvent(event: MotionEvent): Boolean = nodes.dispatchHoverEvent(event)
}
