package org.agentos.agent.home.onboarding

import java.util.UUID

/** Only a fixed chip can start a request. No editable draft, attachments or screen context. */
internal data class SuggestionRequest(
  val suggestion: OnboardingSuggestion,
  val threadId: String,
  val requestId: String = UUID.randomUUID().toString(),
) {
  val text: String get() = when (suggestion) {
    OnboardingSuggestion.CATCH_UP -> "Catch me up on today's important messages and upcoming events."
    OnboardingSuggestion.PLAN_DAY -> "Help me plan my day around my schedule and priorities."
    OnboardingSuggestion.COMMUTE -> "Help me plan my commute. Ask me for any missing route details."
  }
}

internal data class SuggestionReceipt(
  val threadId: String?,
  val requestId: String?,
  val state: String?,
  val taskId: String?,
)

internal data class AcceptedSuggestion(val request: SuggestionRequest, val taskId: String)

/**
 * The repository serializes GUI and provider taps. Save the request identity before IPC, and
 * keep it until the onboarding step is durably completed. A lost reply or failed progress write
 * must never generate a second send. Only a verified missing receipt permits a same-ID retry.
 */
internal class OnboardingDelivery(
  private val createThread: () -> String,
  private val persist: (SuggestionRequest?) -> Unit,
  private val send: (SuggestionRequest) -> SuggestionReceipt?,
  private val lookup: (SuggestionRequest) -> SuggestionReceipt?,
) {
  fun submit(suggestion: OnboardingSuggestion, previous: SuggestionRequest?): AcceptedSuggestion {
    if (previous != null && previous.suggestion != suggestion) pending()
    val request = previous ?: SuggestionRequest(suggestion, createThread())
    fun matches(receipt: SuggestionReceipt?) =
      receipt?.threadId == request.threadId && receipt.requestId == request.requestId

    val prior = previous?.let(lookup)
    val receipt = if (previous == null || matches(prior) && prior?.state == "missing") {
      // Recommit before a retry, too. SharedPreferences updates memory even on a failed disk write.
      persist(request)
      val sent = send(request)
      if (matches(sent) && sent?.state in setOf("queued", "accepted", "notSent")) sent else lookup(request)
    } else prior
    if (!matches(receipt) || receipt == null) pending()
    if (receipt.state == "notSent") {
      persist(null)
      throw OnboardingException("SUGGESTION_UNAVAILABLE", "The assistant declined the request")
    }
    if (receipt.state !in setOf("queued", "accepted") || receipt.taskId.isNullOrBlank()) pending()
    return AcceptedSuggestion(request, receipt.taskId)
  }

  private fun pending(): Nothing =
    throw OnboardingException("SUGGESTION_PENDING", "Check the previous suggestion before starting another")
}
