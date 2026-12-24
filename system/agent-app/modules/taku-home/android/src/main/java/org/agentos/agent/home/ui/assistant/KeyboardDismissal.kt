package org.agentos.agent.home.ui.assistant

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
