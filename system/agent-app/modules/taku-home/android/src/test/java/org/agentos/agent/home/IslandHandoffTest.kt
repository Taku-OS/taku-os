package org.agentos.agent.home

import kotlinx.coroutines.runBlocking
import org.agentos.agent.home.assistant.*
import org.agentos.agent.home.assistant.IslandHandoff.IslandAnswer
import org.agentos.agent.home.assistant.IslandHandoff.Outcome
import org.agentos.localapp.LocalAppKind
import org.agentos.localapp.LocalAppReceipt
import org.junit.Assert.*
import org.junit.Test

class IslandHandoffTest {
  private fun home(threadId: String? = null, islandRequested: Boolean = false, cardExpanded: Boolean = false,
                   working: Boolean = false, needsUser: Boolean = false, entryOpen: Boolean = false,
                   microphoneBusy: Boolean = false, liveTalk: Boolean = false, preparingSubmission: Boolean = false) =
    IslandHandoff.Home(threadId, islandRequested, cardExpanded, working, needsUser, entryOpen, microphoneBusy,
      liveTalk, preparingSubmission)

  private fun busy(home: IslandHandoff.Home, thread: String = "chat") {
    try { IslandHandoff.admit(home, thread); fail("Home was replaced while busy: $home") }
    catch (e: AssistantException) { assertEquals("HOME_BUSY", e.code) }
  }

  private fun turn(id: String, active: Boolean, failed: Boolean = false) =
    TurnView(id, "Plan a weekend", active, failed, null, if (active) null else "Here is the plan", emptyList(), emptyList())

  private fun step(handoff: Handoff, threadId: String?, turn: TurnView?, task: String?, taskId: String?, error: String?, now: Long = 0) =
    IslandHandoff.step(handoff, threadId, turn, task, taskId, error, now)

  @Test fun anIdleOrSameThreadHomeAcceptsTheHandoff() {
    assertEquals(IslandHandoff.Admission.HANDED_OFF, IslandHandoff.admit(home(), "chat"))
    assertEquals(IslandHandoff.Admission.HANDED_OFF, IslandHandoff.admit(home(threadId = "other"), "chat"))
    // Opened from the island card earlier: same thread, island hidden.
    assertEquals(IslandHandoff.Admission.HANDED_OFF, IslandHandoff.admit(home(threadId = "chat", working = true), "chat"))
  }

  @Test fun collapseAlreadyShowsTheThread() {
    assertEquals(IslandHandoff.Admission.ALREADY_SHOWN,
      IslandHandoff.admit(home(threadId = "chat", islandRequested = true, cardExpanded = true, working = true), "chat"))
  }

  @Test fun whateverHomeIsDoingWins() {
    busy(home(threadId = "other", working = true))
    busy(home(threadId = "other", needsUser = true))
    busy(home(threadId = "other", islandRequested = true, cardExpanded = true))
    busy(home(entryOpen = true))
    busy(home(microphoneBusy = true))
    busy(home(threadId = "chat", liveTalk = true))
  }

  @Test fun onlyConversationIdsAreAccepted() {
    for (bad in listOf("", " ", "a b", "x".repeat(129), "../thread")) {
      try { IslandHandoff.admit(home(), bad); fail("accepted $bad") }
      catch (e: AssistantException) { assertEquals("INVALID_ARGUMENT", e.code) }
    }
    assertTrue(IslandHandoff.validThread("019a2b3c-thread_1:2.x"))
  }

  @Test fun aHandoffCannotReplaceAComposerPreparingItsSubmission() {
    busy(home(preparingSubmission = true))
    busy(home(threadId = "chat", preparingSubmission = true))
    assertEquals(IslandHandoff.Admission.ALREADY_SHOWN,
      IslandHandoff.admit(home(threadId = "chat", islandRequested = true, preparingSubmission = true), "chat"))
  }

  @Test fun theAwaitedTurnRevealsOnlyOnceItFinishes() {
    val handoff = Handoff("chat", turnId = "t2")
    assertEquals(Outcome.WAIT, step(handoff, "chat", null, null, null, null).outcome)
    assertEquals(Outcome.WAIT, step(handoff, "chat", turn("t2", true), "running", "9", null).outcome)
    // The previous reply the stream shows first is not this turn's result.
    assertEquals(Outcome.WAIT, step(handoff, "chat", turn("t1", false), "running", "9", null).outcome)
    assertEquals(Outcome.REVEAL, step(handoff, "chat", turn("t2", false), "completed", "9", null).outcome)
  }

  private val id = "ab".repeat(16)
  private val figurinePackage = "org.agentos.localapp.figurine.f$id"
  private val figurineReply = turn("t2", false).copy(localApp = LocalAppReceipt(LocalAppKind.Figurine, figurinePackage))

  @Test fun aMenuReplyRevealsAtOnceWithoutAskingTheAssistant() {
    val menu = turn("t2", false).copy(localApp = LocalAppReceipt(LocalAppKind.Menu, "org.agentos.localapp.menu.m$id"))
    val step = step(Handoff("chat", turnId = "t2"), "chat", menu, "completed", "9", null, now = 5_000)
    assertEquals(Outcome.REVEAL, step.outcome)
    assertNull(step.handoff)
  }

  @Test fun aFigurineReplyWaitsForItsReminderFromWhenItIsFirstSeenFinished() {
    val waiting = step(Handoff("chat", turnId = "t2"), "chat", figurineReply, "completed", "9", null, now = 5_000)
    assertEquals(Outcome.WAIT, waiting.outcome)
    assertEquals(IslandReminder(figurinePackage, 5_000 + IslandHandoff.REMINDER_GRACE_MS), waiting.handoff?.reminder)
    // Later states keep that deadline, so the session's state never restarts the wait.
    val later = step(waiting.handoff!!, "chat", figurineReply, "completed", "9", null, now = 9_000)
    assertEquals(Outcome.WAIT, later.outcome)
    assertEquals(waiting.handoff, later.handoff)
    // A question or a new failure still opens the card while the reminder is awaited.
    assertEquals(Outcome.REVEAL, step(waiting.handoff!!, "chat", figurineReply, "needs_user", "9", null, now = 9_000).outcome)
    // An interrupted figurine reply names no app: its card opens as any other reply's.
    assertEquals(Outcome.REVEAL, step(Handoff("chat", turnId = "t2"), "chat", turn("t2", false), "completed", "9", null).outcome)
  }

  // Retest of Astra R1 #1: a new request in the same conversation must end the wait for the old reply.
  @Test fun aWaitForTheReminderEndsOnceTheSessionNoLongerShowsThatReply() {
    val waiting = step(Handoff("chat", turnId = "t2"), "chat", figurineReply, "completed", "9", null, now = 5_000).handoff!!
    assertTrue(IslandHandoff.awaitsReminder(waiting, "chat", figurineReply))
    val otherFigurine = figurineReply.copy(localApp = LocalAppReceipt(LocalAppKind.Figurine, "org.agentos.localapp.figurine.f${"cd".repeat(16)}"))
    val moved = listOf(
      "a new request cleared the turn" to Pair("chat", null),
      "the next turn is running" to Pair("chat", turn("t3", true)),
      "the next turn finished with the same app" to Pair("chat", figurineReply.copy(turnId = "t3")),
      "the reply now names another app" to Pair("chat", otherFigurine),
      "the reply is running again" to Pair("chat", figurineReply.copy(active = true)),
      "another conversation" to Pair("other", figurineReply),
    )
    for ((why, view) in moved) {
      assertFalse(why, IslandHandoff.awaitsReminder(waiting, view.first, view.second))
      // Even a question or a new failure no longer opens the old reply's card.
      for ((task, error) in listOf("running" to null, "needs_user" to null, "failed" to "TASK_FAILED")) {
        val next = step(waiting, view.first, view.second, task, "10", error, now = 6_000)
        assertEquals("$why, $task", Outcome.DROP, next.outcome)
        assertNull(why, next.handoff)
      }
    }
  }

  @Test fun theAssistantsAnswerSettlesTheWait() {
    val deadline = 15_000L
    fun answer(value: String, now: Long = 6_000) = IslandHandoff.reminder(IslandAnswer.Island(value), deadline, now)
    fun failure(code: String, now: Long = 6_000) = IslandHandoff.reminder(IslandAnswer.Failure(code), deadline, now)
    assertEquals(Outcome.DROP, answer("reminder"))
    assertEquals(Outcome.DROP, answer("viewed"))
    assertEquals(Outcome.REVEAL, answer("card"))
    assertEquals(Outcome.WAIT, answer("pending"))
    assertEquals(Outcome.CLAIM, answer("pending", now = deadline))
    // A reminder that arrives late, but before the deadline, is still the island's message.
    assertEquals(Outcome.DROP, answer("reminder", now = deadline - 1))
    // An Assistant that has no figurine/island never posts one: the card opens now, not in 10 s.
    assertEquals(Outcome.REVEAL, failure("UNSUPPORTED_ACTION"))
    assertEquals(Outcome.REVEAL, failure("UNKNOWN_METHOD"))
    assertEquals(Outcome.WAIT, failure("BUSY"))
    assertEquals(Outcome.WAIT, failure("GATEWAY_UNAVAILABLE"))
    assertEquals(Outcome.WAIT, failure("FIGURINE_ISLAND_UNAVAILABLE"))
    assertEquals(Outcome.CLAIM, failure("GATEWAY_UNAVAILABLE", now = deadline))
    assertEquals(Outcome.CLAIM, failure("FIGURINE_ISLAND_UNAVAILABLE", now = deadline))
  }

  @Test fun aClaimTheGatewayCannotTakeIsRetriedAFewTimes() {
    assertEquals(Outcome.DROP, IslandHandoff.claim(IslandAnswer.Island("reminder"), 1))
    assertEquals(Outcome.DROP, IslandHandoff.claim(IslandAnswer.Island("viewed"), 1))
    assertEquals(Outcome.REVEAL, IslandHandoff.claim(IslandAnswer.Island("card"), 1))
    assertEquals(Outcome.REVEAL, IslandHandoff.claim(IslandAnswer.Failure("UNSUPPORTED_ACTION"), 1))
    for (attempt in 1 until IslandHandoff.CLAIM_ATTEMPTS)
      assertEquals(Outcome.CLAIM, IslandHandoff.claim(IslandAnswer.Failure("BUSY"), attempt))
    assertEquals(Outcome.REVEAL, IslandHandoff.claim(IslandAnswer.Failure("BUSY"), IslandHandoff.CLAIM_ATTEMPTS))
    // The Assistant could not write the island's state yet (#296): a later claim records it.
    for (attempt in 1 until IslandHandoff.CLAIM_ATTEMPTS)
      assertEquals(Outcome.CLAIM, IslandHandoff.claim(IslandAnswer.Failure("FIGURINE_ISLAND_UNAVAILABLE"), attempt))
    assertEquals(Outcome.REVEAL,
      IslandHandoff.claim(IslandAnswer.Failure("FIGURINE_ISLAND_UNAVAILABLE"), IslandHandoff.CLAIM_ATTEMPTS))
  }

  /**
   * One wait for a reminder against a scripted Assistant, on a clock only the wait advances, while
   * [awaited] says the session still shows the reply.
   */
  private class Wait(private val answers: (claim: Boolean, now: Long) -> IslandAnswer, private val callTime: Long = 0,
                     private val awaited: (now: Long) -> Boolean = { true }) {
    var now = 0L
    val asks = mutableListOf<Pair<Boolean, Long>>()
    val sleeps = mutableListOf<Long>()
    fun run(): Outcome = runBlocking {
      awaitIslandReminder(IslandReminder("org.agentos.localapp.figurine.f${"ab".repeat(16)}", IslandHandoff.REMINDER_GRACE_MS),
        { awaited(now) }, { claim -> asks += claim to now; answers(claim, now).also { now += callTime } }, { now },
        { sleeps += it; now += it })
    }
    val polls get() = asks.count { !it.first }
    val claims get() = asks.filter { it.first }.map { it.second }
  }

  @Test fun anUnpublishedReminderIsClaimedOnceAtTheDeadline() {
    val wait = Wait({ claim, _ -> IslandAnswer.Island(if (claim) "card" else "pending") })
    assertEquals(Outcome.REVEAL, wait.run())
    assertEquals(10, wait.polls)
    assertEquals(listOf(IslandHandoff.REMINDER_GRACE_MS), wait.claims)
    assertTrue(wait.sleeps.all { it <= IslandHandoff.REMINDER_POLL_MS })
  }

  @Test fun aReminderPostedDuringTheWaitOrAtTheClaimLeavesTheIslandToIt() {
    val early = Wait({ _, now -> IslandAnswer.Island(if (now >= 3_000) "reminder" else "pending") })
    assertEquals(Outcome.DROP, early.run())
    assertEquals(4, early.polls)
    assertTrue(early.claims.isEmpty())
    // Posted just before Home claims: the claim's answer says so and Home shows nothing.
    val atClaim = Wait({ claim, _ -> IslandAnswer.Island(if (claim) "reminder" else "pending") })
    assertEquals(Outcome.DROP, atClaim.run())
    val viewed = Wait({ _, _ -> IslandAnswer.Island("viewed") })
    assertEquals(Outcome.DROP, viewed.run())
    assertEquals(listOf(false to 0L), viewed.asks)
  }

  @Test fun anAssistantWithoutTheMethodGetsTheCardAtOnce() {
    val wait = Wait({ _, _ -> IslandAnswer.Failure("UNSUPPORTED_ACTION") })
    assertEquals(Outcome.REVEAL, wait.run())
    assertEquals(listOf(false to 0L), wait.asks)
    assertTrue(wait.sleeps.isEmpty())
  }

  @Test fun theDeadlineHoldsEvenWhenEveryAnswerIsSlow() {
    // Each pending answer takes 3 s: the wait still claims once the 10 s are up, not 1 s later.
    val wait = Wait({ claim, _ -> IslandAnswer.Island(if (claim) "card" else "pending") }, callTime = 3_000)
    assertEquals(Outcome.REVEAL, wait.run())
    assertEquals(listOf(0L, 4_000L, 8_000L), wait.asks.filter { !it.first }.map { it.second })
    assertEquals(listOf(11_000L), wait.claims)
  }

  @Test fun aBusyClaimIsRetriedWithBackoffAndAGatewayThatStaysDownGetsTheCard() {
    var busy = 2
    val retried = Wait({ claim, _ ->
      if (!claim) IslandAnswer.Island("pending") else if (busy-- > 0) IslandAnswer.Failure("BUSY") else IslandAnswer.Island("reminder")
    })
    assertEquals(Outcome.DROP, retried.run())
    assertEquals(listOf(10_000L, 10_500L, 11_500L), retried.claims)

    val down = Wait({ _, _ -> IslandAnswer.Failure("GATEWAY_UNAVAILABLE") })
    assertEquals(Outcome.REVEAL, down.run())
    assertEquals(10, down.polls)
    assertEquals(listOf(10_000L, 10_500L, 11_500L, 13_500L), down.claims)
  }

  @Test fun aClaimTheAssistantCouldNotWriteIsRetriedUntilItIsRecorded() {
    var unwritten = 2
    val recovered = Wait({ claim, _ ->
      if (!claim) IslandAnswer.Island("pending")
      else if (unwritten-- > 0) IslandAnswer.Failure("FIGURINE_ISLAND_UNAVAILABLE") else IslandAnswer.Island("card")
    })
    assertEquals(Outcome.REVEAL, recovered.run())
    assertEquals(listOf(10_000L, 10_500L, 11_500L), recovered.claims)
    // Unwritten while Home asks too, then the retried claim finds the reminder posted.
    var claims = 0
    val reminded = Wait({ claim, _ ->
      if (claim && ++claims > 1) IslandAnswer.Island("reminder") else IslandAnswer.Failure("FIGURINE_ISLAND_UNAVAILABLE")
    })
    assertEquals(Outcome.DROP, reminded.run())
    assertEquals(10, reminded.polls)
    assertEquals(listOf(10_000L, 10_500L), reminded.claims)
  }

  @Test fun onlyTheFourthClaimTheAssistantCouldNotWriteGetsTheCard() {
    val unwritten = Wait({ claim, _ ->
      if (claim) IslandAnswer.Failure("FIGURINE_ISLAND_UNAVAILABLE") else IslandAnswer.Island("pending")
    })
    assertEquals(Outcome.REVEAL, unwritten.run())
    assertEquals(listOf(10_000L, 10_500L, 11_500L, 13_500L), unwritten.claims)
  }

  // Retest of Astra R1 #1: a wait whose reply the session no longer shows asks nothing more and
  // never claims the island for the old app.
  @Test fun aWaitForAReplyTheSessionLeftNeitherAsksNorClaims() {
    val moved = Wait({ _, _ -> IslandAnswer.Island("pending") }, awaited = { now -> now < 3_000 })
    assertEquals(Outcome.DROP, moved.run())
    assertEquals(listOf(0L, 1_000L, 2_000L), moved.asks.map { it.second })
    assertTrue(moved.claims.isEmpty())
    // Left between the deadline and a retried claim: that claim is not sent.
    val beforeRetry = Wait({ claim, _ -> if (claim) IslandAnswer.Failure("BUSY") else IslandAnswer.Island("pending") },
      awaited = { now -> now < 10_500 })
    assertEquals(Outcome.DROP, beforeRetry.run())
    assertEquals(listOf(10_000L), beforeRetry.claims)
  }

  @Test fun aQueuedTaskWaitsForTheFirstTurnThatStarts() {
    val queued = Handoff("chat", taskId = "9")
    val idle = step(queued, "chat", turn("t1", false), "queued", "9", null)
    assertEquals(Outcome.WAIT, idle.outcome)
    assertNull(idle.handoff?.turnId)
    val armed = step(queued, "chat", turn("t2", true), "running", "9", null)
    assertEquals("t2", armed.handoff?.turnId)
    assertEquals(Outcome.REVEAL, step(armed.handoff!!, "chat", turn("t2", false), "completed", "9", null).outcome)
  }

  // Retest of f6a0913f: a send left before its turn was known must not miss a turn that finishes
  // before Home first sees it running.
  @Test fun theFirstTurnAfterTheKnownOnesIsAwaitedEvenIfAlreadyFinished() {
    val left = Handoff("chat", knownTurnIds = setOf("t1"))
    assertEquals(Outcome.WAIT, step(left, "chat", turn("t1", false), "completed", null, null).outcome)
    assertEquals(Outcome.REVEAL, step(left, "chat", turn("t2", false), "completed", "9", null).outcome)
    val running = step(left, "chat", turn("t2", true), "running", "9", null)
    assertEquals("t2", running.handoff?.turnId)
    // A new conversation had no earlier turns at all.
    assertEquals(Outcome.REVEAL,
      step(Handoff("chat", knownTurnIds = emptySet()), "chat", turn("t1", false), "completed", null, null).outcome)
  }

  @Test fun knownTurnsAreValidatedAndBounded() {
    assertNull(IslandHandoff.knownTurns(null))
    assertEquals(setOf("t1", "t2"), IslandHandoff.knownTurns(listOf("t1", "t2", "t1")))
    for (bad in listOf(listOf<Any?>(1), listOf<Any?>("a b"), List(IslandHandoff.MAX_KNOWN_TURNS + 1) { "t$it" })) {
      try { IslandHandoff.knownTurns(bad); fail("accepted $bad") }
      catch (e: AssistantException) { assertEquals("INVALID_ARGUMENT", e.code) }
    }
  }

  @Test fun aQuestionOrANewFailureRevealsButAnOldErrorDoesNot() {
    val handoff = Handoff("chat", turnId = "t2", errorAtStart = "TURN_FAILED")
    assertEquals(Outcome.REVEAL, step(handoff, "chat", turn("t2", true), "needs_user", "9", "TURN_FAILED").outcome)
    assertEquals(Outcome.WAIT, step(handoff, "chat", turn("t2", true), "running", "9", "TURN_FAILED").outcome)
    assertEquals(Outcome.REVEAL, step(handoff, "chat", turn("t2", true), "failed", "9", "TASK_FAILED").outcome)
    assertEquals(Outcome.REVEAL, step(Handoff("chat", turnId = "t2"), "chat", turn("t2", false, failed = true), "running", "9", "TURN_FAILED").outcome)
  }

  @Test fun anEarlierCancelledTaskDoesNotEndTheHandoff() {
    // Review #1: the running turn was known, so no task id was handed over.
    val handoff = Handoff("chat", turnId = "t2")
    assertEquals(Outcome.WAIT, step(handoff, "chat", null, "cancelled", "4", null).outcome)
    assertEquals(Outcome.REVEAL, step(handoff, "chat", turn("t2", false), "cancelled", "4", null).outcome)
  }

  @Test fun aCancelledTaskOrAnotherThreadOpensNothing() {
    val handoff = Handoff("chat", taskId = "9")
    assertEquals(Outcome.DROP, step(handoff, "chat", null, "cancelled", "9", null).outcome)
    assertEquals(Outcome.WAIT, step(handoff, "chat", null, "cancelled", "8", null).outcome)
    assertEquals(Outcome.DROP, step(handoff, "other", null, "running", "9", null).outcome)
  }

  private fun dismisses(islandRequested: Boolean = true, revealPending: Boolean = false, afterScreenOff: Boolean = false,
                        expansionAtScreenOff: Long = 4, expansionRequest: Long = 4) =
    IslandHandoff.homeResetDismisses(islandRequested, revealPending, afterScreenOff, expansionAtScreenOff, expansionRequest)

  @Test fun unlockToHomeKeepsAReplyThatIsStillWaitingToBeDrawn() {
    // The turn finished on a dark or locked screen: the reveal is pending when Home resumes.
    assertFalse(dismisses(revealPending = true, afterScreenOff = true, expansionRequest = 5))
    // It was already pending (shade open) when the screen went dark.
    assertFalse(dismisses(revealPending = true, afterScreenOff = true))
    // A Home press before SystemUI could draw it is not a dismissal of a card nobody saw.
    assertFalse(dismisses(revealPending = true))
  }

  @Test fun unlockToHomeKeepsAReplyDeliveredJustBeforeHomeResumed() {
    // ACTION_USER_PRESENT won the race: the card is drawn, revealPending already cleared.
    assertFalse(dismisses(afterScreenOff = true, expansionRequest = 5))
  }

  @Test fun homeStillPutsAwayACardTheUserHasSeen() {
    // The card that was up when the screen went dark.
    assertTrue(dismisses(afterScreenOff = true))
    // A Home press with the card showing, however recently it opened.
    assertTrue(dismisses())
    assertTrue(dismisses(expansionRequest = 5))
    // Nothing requested: nothing to dismiss.
    assertFalse(dismisses(islandRequested = false))
    assertFalse(dismisses(islandRequested = false, afterScreenOff = true, expansionRequest = 5))
  }
}
