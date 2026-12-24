package org.agentos.agent.home

import org.agentos.agent.home.onboarding.OnboardingDelivery
import org.agentos.agent.home.onboarding.OnboardingException
import org.agentos.agent.home.onboarding.OnboardingSuggestion
import org.agentos.agent.home.onboarding.SuggestionReceipt
import org.agentos.agent.home.onboarding.SuggestionRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class OnboardingDeliveryTest {
  private val plan = OnboardingSuggestion.PLAN_DAY
  private var saved: SuggestionRequest? = null
  private var threads = 0
  private val sends = mutableListOf<SuggestionRequest>()
  private fun SuggestionRequest.receipt(state: String, task: String? = null) =
    SuggestionReceipt(threadId, requestId, state, task)

  private fun delivery(
    send: (SuggestionRequest) -> SuggestionReceipt? = { null },
    lookup: (SuggestionRequest) -> SuggestionReceipt? = { null },
  ) = OnboardingDelivery(
    createThread = { "new-${++threads}" },
    persist = { saved = it },
    send = { request ->
      assertEquals(saved, request)
      sends += request
      send(request)
    },
    lookup = lookup,
  )

  private fun pending(action: () -> Unit) {
    assertEquals("SUGGESTION_PENDING", assertThrows(OnboardingException::class.java, action).code)
  }

  @Test fun lostReplyAndFailedProgressWriteRecoverTheSameTaskAcrossRestart() {
    val first = delivery(lookup = { it.receipt("queued", "42") }).submit(plan, null)
    val again = delivery(lookup = { it.receipt("queued", "42") }).submit(plan, saved)
    assertEquals(first, again)
    assertEquals(1, threads)
    assertEquals(listOf(first.request), sends)
    assertEquals("42", first.taskId)
  }

  @Test fun uncertainDeliveryNeverSubmitsAgainOrSilentlySwitchesChips() {
    pending { delivery().submit(plan, null) }
    pending { delivery(lookup = { it.receipt("deliveryUnknown") }).submit(plan, saved) }
    pending { delivery().submit(OnboardingSuggestion.COMMUTE, saved) }
    pending { delivery(lookup = { it.receipt("queued") }).submit(plan, saved) }
    pending { delivery(lookup = { it.receipt("missing").copy(threadId = "another") }).submit(plan, saved) }
    pending { delivery(lookup = { it.receipt("queued", "42").copy(requestId = "another") }).submit(plan, saved) }
    assertEquals(1, threads)
    assertEquals(1, sends.size)
  }

  @Test fun onlyConfirmedMissingCanRetryAndReusesTheExactKey() {
    pending { delivery(lookup = { it.receipt("missing") }).submit(plan, null) }
    val retried = delivery(send = { it.receipt("accepted", "73") }, lookup = { it.receipt("missing") })
      .submit(plan, saved)
    assertEquals(1, threads)
    assertEquals(listOf(retried.request, retried.request), sends)
  }

  @Test fun noSubmissionUnlessItsIdentityIsDurableEvenOnRetry() {
    val blocked = OnboardingDelivery(
      createThread = { "new" },
      persist = { throw OnboardingException("SUGGESTION_UNAVAILABLE", "disk unavailable") },
      send = { error("must not send") },
      lookup = { it.receipt("missing") },
    )
    for (previous in listOf(null, SuggestionRequest(plan, "earlier"))) {
      assertEquals("SUGGESTION_UNAVAILABLE", assertThrows(OnboardingException::class.java) {
        blocked.submit(plan, previous)
      }.code)
    }
  }

  @Test fun explicitRejectionLeavesOnboardingOpenAndReleasesOnlyThisAttempt() {
    val failure = assertThrows(OnboardingException::class.java) {
      delivery(send = { it.receipt("notSent") }).submit(plan, null)
    }
    assertEquals("SUGGESTION_UNAVAILABLE", failure.code)
    assertNull(saved)
    val accepted = delivery(send = { it.receipt("queued", "3") }).submit(OnboardingSuggestion.CATCH_UP, saved)
    assertEquals(OnboardingSuggestion.CATCH_UP, accepted.request.suggestion)
    assertEquals(2, threads)
  }
}
