package org.agentos.agent.home

import org.agentos.agent.home.ui.assistant.KeyboardDismissal
import org.junit.Assert.*
import org.junit.Test

class KeyboardDismissalTest {
  private val dismissal = KeyboardDismissal()

  private fun observe(drawn: Boolean, settlesShown: Boolean, editing: Boolean = true, listening: Boolean = false) =
    dismissal.observe(editing, drawn, settlesShown, listening)

  private fun openKeyboard() {
    assertFalse(observe(drawn = false, settlesShown = false))
    assertFalse(observe(drawn = false, settlesShown = true))
    assertFalse(observe(drawn = true, settlesShown = true))
  }

  @Test fun firstFrameOfASystemShownKeyboardIsNotADismissal() {
    assertFalse(observe(drawn = false, settlesShown = false))
    assertFalse("shown insets arrive before the animation", observe(drawn = true, settlesShown = true))
    assertFalse("frame 0 is reported hidden", observe(drawn = false, settlesShown = true))
    assertFalse(observe(drawn = true, settlesShown = true))
    // The same keyboard still closes the field when the user puts it away.
    assertFalse(observe(drawn = true, settlesShown = false))
    assertTrue(observe(drawn = false, settlesShown = false))
  }

  @Test fun closingAnAppShownKeyboardDismissesOnceWhenItIsGone() {
    openKeyboard()
    assertFalse("still sliding away", observe(drawn = true, settlesShown = false))
    assertTrue(observe(drawn = false, settlesShown = false))
    assertFalse(observe(drawn = false, settlesShown = false))
  }

  @Test fun closingTheKeyboardDuringItsFirstFrameStillDismisses() {
    assertFalse(observe(drawn = true, settlesShown = true))
    assertFalse(observe(drawn = false, settlesShown = true))
    assertTrue(observe(drawn = false, settlesShown = false))
  }

  @Test fun aKeyboardThatNeverAppearedIsNotDismissed() {
    assertFalse(observe(drawn = false, settlesShown = false))
    assertFalse(observe(drawn = false, settlesShown = true))
    assertFalse(observe(drawn = false, settlesShown = false))
  }

  @Test fun losingFocusOrClosingTheFieldForgetsTheKeyboard() {
    openKeyboard()
    assertFalse(observe(drawn = true, settlesShown = false, editing = false))
    assertFalse(observe(drawn = false, settlesShown = false, editing = false))
    assertFalse("focus returns before the keyboard does", observe(drawn = false, settlesShown = false))
    openKeyboard()
    assertTrue(observe(drawn = false, settlesShown = false))
  }

  @Test fun listeningKeepsTheFieldOpenUntilTheKeyboardIsClosedAfterwards() {
    openKeyboard()
    assertFalse(observe(drawn = false, settlesShown = false, listening = true))
    assertFalse("dictation ends and the keyboard comes back", observe(drawn = false, settlesShown = true))
    assertFalse(observe(drawn = true, settlesShown = true))
    assertTrue(observe(drawn = false, settlesShown = false))
  }
}
