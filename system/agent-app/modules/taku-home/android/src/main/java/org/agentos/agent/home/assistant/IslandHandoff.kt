package org.agentos.agent.home.assistant

import org.agentos.localapp.LocalAppKind

/**
 * A conversation the full chat left running (BUG-0027): Home follows it with nothing on screen and
 * opens the island card once when the turn has something for the user. [turnId] is the turn the
 * chat was showing as active. When the chat did not know it yet (a queued task, or a message still
 * being sent), [knownTurnIds] are the turns the conversation had before that send: the first other
 * turn is the one to wait for, even if it has already finished. Without them, the first turn seen
 * running is. [errorAtStart] keeps an error the session already showed from counting as this
 * turn's failure. [reminder] is set once that turn ends with an app the Assistant reminds the user
 * of on the island: Home then waits for that reminder instead of opening its own card.
 */
data class Handoff(
  val threadId: String,
  val turnId: String? = null,
  val taskId: String? = null,
  val errorAtStart: String? = null,
  val knownTurnIds: Set<String>? = null,
  val reminder: IslandReminder? = null,
)

/**
 * The Assistant's ready reminder for [packageName] (`figurine/island`) that a handoff waits for,
 * until [deadline] on the `SystemClock.elapsedRealtime` clock.
 */
data class IslandReminder(val packageName: String, val deadline: Long)

/** The pure rules of the chat-to-island handoff; [AssistantSession] applies them. */
object IslandHandoff {
  /** What Home is doing when the chat asks to hand [Handoff.threadId] over. */
  data class Home(
    val threadId: String?,
    /** The session asks the island to show its thread (expanded, full or capsule). */
    val islandRequested: Boolean,
    /** SystemUI is drawing Home's card expanded right now. */
    val cardExpanded: Boolean,
    val working: Boolean,
    val needsUser: Boolean,
    val entryOpen: Boolean,
    val microphoneBusy: Boolean,
    val liveTalk: Boolean,
    val preparingSubmission: Boolean,
  )

  enum class Admission { HANDED_OFF, ALREADY_SHOWN }

  /** Thread and turn ids come from the gateway; anything else is rejected before it can retarget Home. */
  private val threadPattern = Regex("[A-Za-z0-9._:-]{1,128}")

  fun validThread(id: String?): Boolean = id != null && threadPattern.matches(id)

  /** At most this many earlier turns are carried; older ones can never be a new turn anyway. */
  const val MAX_KNOWN_TURNS = 200

  /** The earlier turns the chat reports, or INVALID_ARGUMENT. Null means "not reported". */
  fun knownTurns(ids: List<Any?>?): Set<String>? {
    if (ids == null) return null
    if (ids.size > MAX_KNOWN_TURNS || ids.any { it !is String || !validThread(it) })
      throw AssistantException("INVALID_ARGUMENT", "knownTurnIds must be at most $MAX_KNOWN_TURNS turn ids")
    return ids.map { it as String }.toSet()
  }

  /**
   * Whether Home may follow [threadId]. Whatever Home is already doing wins: a running Home turn,
   * a microphone, typing or a card being read is never replaced. Throws `HOME_BUSY`.
   */
  fun admit(home: Home, threadId: String): Admission {
    if (!validThread(threadId)) throw AssistantException("INVALID_ARGUMENT", "threadId must be a conversation id")
    if (home.threadId == threadId && home.islandRequested) return Admission.ALREADY_SHOWN
    val other = home.threadId != null && home.threadId != threadId
    if (home.preparingSubmission || home.microphoneBusy || home.liveTalk || home.entryOpen ||
        (other && (home.working || home.needsUser || home.cardExpanded)))
      throw AssistantException("HOME_BUSY", "Home is showing another conversation")
    return Admission.HANDED_OFF
  }

  /**
   * Whether Home returning to its default state (a Home press, or Home resuming after the screen
   * went dark) also dismisses the island card. A handed-off result SystemUI has not drawn yet
   * ([revealPending]) is never dismissed that way: nobody has seen it, so it is not the user's
   * dismissal. Resuming after screen-off ([afterScreenOff]) only puts away the card that was up
   * when the screen went dark; one requested since ([expansionRequest] moved on from
   * [expansionAtScreenOff]) is news, including a reveal delivered a moment before Home resumed.
   */
  fun homeResetDismisses(islandRequested: Boolean, revealPending: Boolean, afterScreenOff: Boolean,
    expansionAtScreenOff: Long, expansionRequest: Long): Boolean =
    islandRequested && !revealPending && !(afterScreenOff && expansionRequest != expansionAtScreenOff)

  /**
   * [WAIT]: nothing yet. [REVEAL]: open the card once. [DROP]: open nothing. [CLAIM]: ask the
   * Assistant (`figurine/island` with `claim`) to settle whose message the island shows.
   */
  enum class Outcome { WAIT, REVEAL, DROP, CLAIM }

  /** One evaluation of a pending handoff; [handoff] carries the turn and reminder it now waits for. */
  data class Step(val outcome: Outcome, val handoff: Handoff?)

  /**
   * Decides from the session's current view of the thread at [now] (`elapsedRealtime`). The card
   * opens for a finished reply, a question or approval, or a new failure; a cancelled task opens
   * nothing. An older turn the stream shows before the awaited one starts never counts as its reply.
   * A reply whose app the Assistant reminds the user of on the island ([LocalAppKind.remindsOnIsland])
   * waits for that reminder instead, at most [REMINDER_GRACE_MS]: the reminder is the island's one
   * message for it, which a reply card would otherwise replace. [reminder] and [claim] settle it.
   * Once that wait has started, a view that no longer shows the reply it waits for ([awaitsReminder])
   * ends the handoff with nothing opened: the user or the thread has moved on from that reply.
   */
  fun step(handoff: Handoff, threadId: String?, turn: TurnView?, task: String?, taskId: String?, error: String?, now: Long): Step {
    if (threadId != handoff.threadId) return Step(Outcome.DROP, null)
    if (handoff.reminder != null && !awaitsReminder(handoff, threadId, turn)) return Step(Outcome.DROP, null)
    val known = handoff.knownTurnIds
    val awaited = turn?.takeIf { if (known != null) it.turnId !in known else it.active }
    val armed = if (handoff.turnId == null && awaited != null) handoff.copy(turnId = awaited.turnId) else handoff
    if (task == "needs_user") return Step(Outcome.REVEAL, null)
    if (error != null && error != handoff.errorAtStart) return Step(Outcome.REVEAL, null)
    // Only this send's own task: a thread can still report an earlier task that was cancelled.
    if (task == "cancelled" && handoff.taskId != null && taskId == handoff.taskId && turn?.active != true)
      return Step(Outcome.DROP, null)
    if (armed.turnId != null && turn != null && turn.turnId == armed.turnId && !turn.active) {
      val app = turn.localApp?.takeIf { it.kind.remindsOnIsland } ?: return Step(Outcome.REVEAL, null)
      // The deadline is set once, when the reply is first seen finished; later states keep it.
      if (armed.reminder != null) return Step(Outcome.WAIT, armed)
      return Step(Outcome.WAIT, armed.copy(reminder = IslandReminder(app.packageName, now + REMINDER_GRACE_MS)))
    }
    return Step(Outcome.WAIT, armed)
  }

  /**
   * Whether the session's view ([threadId], [turn]) still shows the reply [handoff] waits for a
   * reminder of: its thread, its turn finished, and the same app. A new request clears the turn, and
   * another turn or app replaces it; then neither a question nor a claim may still act for it.
   */
  fun awaitsReminder(handoff: Handoff, threadId: String?, turn: TurnView?): Boolean {
    val reminder = handoff.reminder ?: return false
    return threadId == handoff.threadId && turn != null && turn.turnId == handoff.turnId && !turn.active &&
      turn.localApp?.packageName == reminder.packageName
  }

  /** How long a handed-off figurine reply waits for the Assistant to post its ready reminder. */
  const val REMINDER_GRACE_MS = 10_000L
  /** How often Home asks `figurine/island` while it waits. */
  const val REMINDER_POLL_MS = 1_000L
  /** Claims at most this often (the first included) while the gateway is busy or reconnecting. */
  const val CLAIM_ATTEMPTS = 4
  /** The wait before the second claim; it doubles before each one after. */
  const val CLAIM_BACKOFF_MS = 500L

  /** What `figurine/island` answered: its `island` value, or the gateway's error code. */
  sealed interface IslandAnswer {
    data class Island(val value: String) : IslandAnswer
    data class Failure(val code: String) : IslandAnswer
  }

  /**
   * Failures a later call may get past: the Assistant is busy or its gateway reconnecting, or it could
   * not write the island's state yet (`FIGURINE_ISLAND_UNAVAILABLE`), which it records on a later call.
   */
  private val transientFailures = setOf("BUSY", "GATEWAY_UNAVAILABLE", "FIGURINE_ISLAND_UNAVAILABLE")

  /**
   * The outcome an answer settles, or null while the Assistant cannot tell yet: the reminder is
   * still `pending`, or the call failed for now. `viewed` and `reminder` mean the Assistant showed
   * its reminder (and the user may have opened it): Home shows nothing. `card` leaves the island to
   * Home's card. An Assistant without `figurine/island` (`UNSUPPORTED_ACTION`, `UNKNOWN_METHOD`),
   * or any other answer, will never settle it, so the card opens at once instead of after the wait.
   */
  private fun IslandAnswer.settled(): Outcome? = when (this) {
    is IslandAnswer.Island -> when (value) {
      "viewed", "reminder" -> Outcome.DROP
      "pending" -> null
      else -> Outcome.REVEAL
    }
    is IslandAnswer.Failure -> if (code in transientFailures) null else Outcome.REVEAL
  }

  /**
   * One answer to Home's question while it waits for [deadline]: [Outcome.WAIT] to ask again,
   * [Outcome.CLAIM] once the wait is over without an answer.
   */
  fun reminder(answer: IslandAnswer, deadline: Long, now: Long): Outcome =
    answer.settled() ?: if (now < deadline) Outcome.WAIT else Outcome.CLAIM

  /**
   * The answer to Home's [attempt]-th claim (1 for the first). A claim the gateway could not take
   * is tried again, up to [CLAIM_ATTEMPTS]; then Home opens its card without the Assistant having
   * recorded the claim, so an Assistant that comes back may still post its reminder as well. That is
   * the cross-process boundary: two messages for one reply rather than none.
   */
  fun claim(answer: IslandAnswer, attempt: Int): Outcome =
    answer.settled() ?: if (attempt < CLAIM_ATTEMPTS) Outcome.CLAIM else Outcome.REVEAL
}
