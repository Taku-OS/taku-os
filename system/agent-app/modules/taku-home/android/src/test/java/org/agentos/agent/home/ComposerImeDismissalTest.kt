package org.agentos.agent.home

import org.agentos.agent.home.ui.assistant.ComposerImeDismissal
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerImeDismissalTest {
  @Test fun visibilityDuringInputAttachmentIsNotADismissal() {
    val ime = ComposerImeDismissal()
    assertFalse(ime.hiddenAfterShow(visible = true, aboveNavigation = false, listening = false))
    assertFalse(ime.hiddenAfterShow(visible = false, aboveNavigation = false, listening = false))
    assertFalse(ime.hiddenAfterShow(visible = false, aboveNavigation = true, listening = false))
    assertFalse(ime.hiddenAfterShow(visible = true, aboveNavigation = true, listening = false))
    assertFalse(ime.hiddenAfterShow(visible = false, aboveNavigation = true, listening = false))
    assertFalse(ime.hiddenAfterShow(visible = true, aboveNavigation = true, listening = false))
  }

  @Test fun dismissOnlyOnceAfterVisibilityAndInsetHaveBothGone() {
    for (visibilityFirst in listOf(true, false)) {
      val ime = ComposerImeDismissal()
      assertFalse(ime.hiddenAfterShow(true, true, false))
      assertFalse(ime.hiddenAfterShow(!visibilityFirst, visibilityFirst, false))
      assertTrue(ime.hiddenAfterShow(false, false, false))
      assertFalse(ime.hiddenAfterShow(false, false, false))
    }
  }

  @Test fun disappearingDuringDictationCannotCloseANewEditor() {
    val ime = ComposerImeDismissal()
    assertFalse(ime.hiddenAfterShow(true, true, false))
    assertFalse(ime.hiddenAfterShow(false, false, true))
    assertFalse(ime.hiddenAfterShow(false, false, false))
    assertFalse(ime.hiddenAfterShow(true, true, false))
    assertTrue(ime.hiddenAfterShow(false, false, false))
  }
}
