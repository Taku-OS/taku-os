package org.agentos.agent.home

import org.agentos.agent.home.onboarding.OnboardingAction
import org.agentos.agent.home.onboarding.OnboardingCompletion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingCompletionTest {
  private var pending: OnboardingCompletion.Notice? = null
  private val completion = OnboardingCompletion { pending = it }.apply { setForeground(true) }
  private var opened = 0

  @Test fun exploreGoesStraightHomeUnlessTheUserExplicitlyReplayedSetup() {
    completion.finish(completion.visit, OnboardingAction.EXPLORE, replay = false, open = null)
    assertNull(pending)
    completion.finish(completion.visit, OnboardingAction.EXPLORE, replay = true, open = null)
    val notice = checkNotNull(pending)
    assertEquals("Connect your apps later to see upcoming plans and messages here.", notice.description(false))
    assertEquals("Your Feed is ready. Hold a card to pin it or ask Taku.", notice.description(true))
    completion.dismiss(notice, confirmed = true)
    assertNull(pending)
  }

  @Test fun replayCannotPassOffARejectedOrUnconfirmedSuggestionAsComplete() {
    completion.finish(completion.visit, OnboardingAction.SUGGEST, replay = true, open = null)
    assertNull(pending)
  }

  @Test fun onlyAnExplicitConfirmationPresentsTheAcceptedTaskOnce() {
    completion.finish(completion.visit, OnboardingAction.SUGGEST, replay = false) { opened++ }
    val notice = checkNotNull(pending)
    assertEquals(0, opened)
    assertTrue(completion.dismiss(notice, confirmed = true))
    assertFalse(completion.dismiss(notice, confirmed = true))
    assertEquals(1, opened)
    assertNull(pending)
    completion.setForeground(false)
    completion.setForeground(true)
    assertNull(pending)
  }

  @Test fun backOrScrimReturnsToTheFeedAndLateTapsCannotCloseTheNextRun() {
    completion.finish(completion.visit, OnboardingAction.SUGGEST, replay = false) { opened++ }
    val old = checkNotNull(pending)
    completion.dismiss(old, confirmed = false)
    assertNull(pending)
    completion.finish(completion.visit, OnboardingAction.EXPLORE, replay = true, open = null)
    val replay = checkNotNull(pending)
    completion.dismiss(old, confirmed = true)
    assertSame(replay, pending)
    assertEquals(0, opened)
  }

  @Test fun leavingHomeDropsTheDialogAndInvalidatesAnInFlightReceipt() {
    val owner = completion.visit
    completion.finish(owner, OnboardingAction.SUGGEST, replay = false) { opened++ }
    val old = checkNotNull(pending)
    completion.setForeground(false)
    completion.dismiss(old, confirmed = true)
    assertNull(pending)
    completion.setForeground(true)
    completion.finish(owner, OnboardingAction.SUGGEST, replay = false) { opened++ }
    assertNull(pending)
    assertEquals(0, opened)
  }
}
