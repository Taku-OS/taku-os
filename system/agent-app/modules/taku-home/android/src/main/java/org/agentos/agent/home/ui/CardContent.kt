package org.agentos.agent.home.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.viewinterop.AndroidView

/** The view a card is made of. Every card body goes through here, because it may hold the focus when it leaves. */
@Composable
internal fun CardContent(factory: (Context) -> View, onRelease: () -> Unit, modifier: Modifier = Modifier) {
  val held = remember { Held() }
  Box(modifier.then(LeaveUnfocused(held)), propagateMinConstraints = true) {
    AndroidView(factory = { context -> factory(context).also { held.view = it } }, onRelease = { onRelease() })
  }
}

private class Held { var view: View? = null }

/**
 * The view gives up the focus before its card leaves, whether the card is removed, replaced or scrolled away.
 *
 * Android answers the removal of a focused view by looking for another one at once. In the middle of a Compose update
 * that search reaches the Feed's list, which then composes rows whose own update is still pending, and Home ends.
 * A node is detached before its children are, so this is the last moment at which nothing has been removed yet.
 */
private data class LeaveUnfocused(val held: Held) : ModifierNodeElement<LeaveUnfocused.Node>() {
  override fun create() = Node(held)
  override fun update(node: Node) { node.held = held }
  override fun InspectorInfo.inspectableProperties() { name = "leaveUnfocused" }

  class Node(var held: Held) : Modifier.Node() {
    override fun onDetach() { held.view?.giveUpFocus() }
  }
}

/** Clears the focus from this view and what is in it, and lets nothing else take it in the same moment. */
internal fun View.giveUpFocus() {
  if (!hasFocus()) return
  // Outside touch mode, clearing the focus starts the search for the next view by itself.
  val root = rootView as? ViewGroup ?: return clearFocus()
  val before = root.descendantFocusability
  root.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
  try { clearFocus() } finally { root.descendantFocusability = before }
}
