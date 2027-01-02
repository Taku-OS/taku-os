package org.agentos.agent.home.ui

import android.graphics.Rect
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Keeps what an `AndroidView` shows readable: an NSH card's own options and buttons, each with its name, its
 * state and its click.
 *
 * Compose puts a holder around such a view and reports the holder as not visible to the user while any
 * accessibility service is on, so that TalkBack does not stop on it. A reader that leaves out what is not
 * visible, as `uiautomator dump` and Taku's own screen readers do, then leaves out the view and all that is in
 * it. Taku's observation service is on all the time, so on this phone that was every card: only its frame
 * was read.
 *
 * Compose gives the holder its delegate each time it attaches it, after [view] itself is attached, so the
 * holder is looked at a moment after every attach.
 */
internal fun keepReadable(view: View) {
  val watch = object : View.OnAttachStateChangeListener {
    override fun onViewAttachedToWindow(attached: View) {
      attached.post { if (attached.isAttachedToWindow) (attached.parent as? View)?.let(::reportAsSeen) }
    }

    override fun onViewDetachedFromWindow(detached: View) = Unit
  }
  view.addOnAttachStateChangeListener(watch)
  if (view.isAttachedToWindow) watch.onViewAttachedToWindow(view)
}

private fun reportAsSeen(holder: View) {
  val given = holder.accessibilityDelegate
  if (given !is SeenHolder) holder.accessibilityDelegate = SeenHolder(given ?: View.AccessibilityDelegate())
}

/** Behaves as [target], and says of a holder that is on the screen that it is. */
private class SeenHolder(private val target: View.AccessibilityDelegate) : View.AccessibilityDelegate() {
  override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
    target.onInitializeAccessibilityNodeInfo(host, info)
    if (!info.isVisibleToUser) info.isVisibleToUser = host.windowVisibility == View.VISIBLE && host.isShown && host.getGlobalVisibleRect(Rect())
  }

  override fun performAccessibilityAction(host: View, action: Int, args: Bundle?) = target.performAccessibilityAction(host, action, args)
  override fun sendAccessibilityEvent(host: View, eventType: Int) = target.sendAccessibilityEvent(host, eventType)
  override fun sendAccessibilityEventUnchecked(host: View, event: AccessibilityEvent) = target.sendAccessibilityEventUnchecked(host, event)
  override fun dispatchPopulateAccessibilityEvent(host: View, event: AccessibilityEvent) = target.dispatchPopulateAccessibilityEvent(host, event)
  override fun onPopulateAccessibilityEvent(host: View, event: AccessibilityEvent) = target.onPopulateAccessibilityEvent(host, event)
  override fun onInitializeAccessibilityEvent(host: View, event: AccessibilityEvent) = target.onInitializeAccessibilityEvent(host, event)
  override fun addExtraDataToAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo, extraDataKey: String, arguments: Bundle?) =
    target.addExtraDataToAccessibilityNodeInfo(host, info, extraDataKey, arguments)
  override fun onRequestSendAccessibilityEvent(host: ViewGroup, child: View, event: AccessibilityEvent) =
    target.onRequestSendAccessibilityEvent(host, child, event)
  override fun getAccessibilityNodeProvider(host: View) = target.getAccessibilityNodeProvider(host)
}
