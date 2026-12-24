package org.agentos.agent.home.ui.assistant

import android.content.Context
import android.view.View
import android.view.WindowInsets
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowInsetsCompat
import androidx.compose.foundation.layout.WindowInsets as ComposeWindowInsets

/** Calls [onDismiss] when the user closes the keyboard under a field that is being edited. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun KeyboardDismissalEffect(editing: Boolean, listening: Boolean, onDismiss: () -> Unit) {
  val dismissal = remember { KeyboardDismissal() }
  var settlesShown by remember { mutableStateOf(false) }
  AndroidView(factory = { ImeTargetObserver(it) { shown -> settlesShown = shown } }, modifier = Modifier.size(0.dp))
  val drawn = ComposeWindowInsets.isImeVisible
  val focused = LocalWindowInfo.current.isWindowFocused
  LaunchedEffect(drawn, settlesShown, editing, focused) {
    if (dismissal.observe(editing && focused, drawn, settlesShown, listening)) onDismiss()
  }
}

/**
 * Reports whether the keyboard is shown once any running animation ends.
 *
 * While an animation runs, Compose publishes only the target's height, which stays 0 for a floating
 * or hardware-keyboard IME. The insets dispatched to views always carry the target's visibility. A
 * view of its own receives them without replacing the one insets listener Compose has on its view.
 */
private class ImeTargetObserver(context: Context, private val onChange: (Boolean) -> Unit) : View(context) {
  init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    rootWindowInsets?.let(::report)
  }

  override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
    report(insets)
    return insets
  }

  private fun report(insets: WindowInsets) =
    onChange(WindowInsetsCompat.toWindowInsetsCompat(insets).isVisible(WindowInsetsCompat.Type.ime()))
}

/**
 * Tells the user closing the keyboard from the keyboard not being drawn at the moment.
 *
 * Android reports the first frame of every show animation as hidden. When the system, not this app,
 * brings the keyboard up, the shown insets arrive before that frame, so one opening keyboard reads
 * shown → hidden → shown. Only the state the window is heading to says whether it was closed.
 */
internal class KeyboardDismissal {
  private var shown = false

  /**
   * Returns true once per dismissal.
   *
   * @param editing the field is open in the focused window. A window that loses focus loses the
   *   keyboard with it, which is not the user closing it (BUG-0047).
   * @param drawn the keyboard as currently drawn, animation frames included.
   * @param settlesShown whether the keyboard is shown once any running animation ends.
   * @param listening dictation keeps the field open without a keyboard.
   */
  fun observe(editing: Boolean, drawn: Boolean, settlesShown: Boolean, listening: Boolean): Boolean {
    if (!editing) { shown = false; return false }
    if (drawn) shown = true
    if (!shown || drawn || settlesShown || listening) return false
    shown = false
    return true
  }
}
