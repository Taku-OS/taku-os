package org.agentos.agent.home.assistant

import kotlinx.coroutines.delay
import org.agentos.agent.home.assistant.IslandHandoff.IslandAnswer
import org.agentos.agent.home.assistant.IslandHandoff.Outcome

/**
 * Settles a handoff's [reminder] by the [IslandHandoff] rules: asks the Assistant ([ask] with
 * `claim` false, `figurine/island`) every [IslandHandoff.REMINDER_POLL_MS] until it answers or the
 * deadline passes, then claims the island ([ask] with `claim` true), retrying a claim the gateway
 * could not take. The deadline runs on this wait's own clock ([now], [sleep]), never on session
 * state changes: a reminder that stays `pending` changes nothing there. Returns [Outcome.DROP] or
 * [Outcome.REVEAL]; the caller applies it only to the handoff it started for and cancels the wait
 * when that handoff changes or ends.
 */
internal suspend fun awaitIslandReminder(
  reminder: IslandReminder,
  ask: suspend (claim: Boolean) -> IslandAnswer,
  now: () -> Long,
  sleep: suspend (Long) -> Unit = ::delay,
): Outcome {
  var outcome = Outcome.WAIT
  while (outcome == Outcome.WAIT) {
    // At the deadline Home claims at once: a reminder posted meanwhile is what the claim answers.
    outcome = if (now() >= reminder.deadline) Outcome.CLAIM
      else IslandHandoff.reminder(ask(false), reminder.deadline, now())
    if (outcome == Outcome.WAIT) sleep(minOf(IslandHandoff.REMINDER_POLL_MS, reminder.deadline - now()).coerceAtLeast(0))
  }
  var attempt = 0
  while (outcome == Outcome.CLAIM) {
    if (attempt > 0) sleep(IslandHandoff.CLAIM_BACKOFF_MS shl (attempt - 1))
    outcome = IslandHandoff.claim(ask(true), ++attempt)
  }
  return outcome
}
