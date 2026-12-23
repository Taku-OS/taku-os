package org.agentos.agent.home

import org.agentos.agent.home.assistant.ScreenTryOnTurn
import org.junit.Assert.*
import org.junit.Test

class ScreenTryOnTurnTest {
  private fun screen() = ScreenTryOnTurn("gesture", "invocation", 120_000L)

  private fun ScreenTryOnTurn.retained(
    closed: Boolean = true, request: Long = 8L, thread: String? = null, turn: String? = null,
    active: Boolean? = null, working: Boolean = true, task: String? = null, now: Long = 100L,
    open: Boolean = false,
  ) = releaseReason(now, open, closed, request, thread, turn, active, working, task) == null

  @Test fun releaseReasonsSeparateMissingInputFromTerminalAndReplacedTurns() {
    val screen = screen()
    fun reason(closed: Boolean = false, task: String? = null, turn: String? = "first") =
      screen.releaseReason(130_000, false, closed, 8L, "main", turn, true, true, task)
    assertEquals("unclaimed_timeout", reason())
    assertEquals("input_closed", reason(closed = true))
    assertTrue(screen.submit("gesture", "invocation", 8L, "main", "first"))
    assertNull(reason(closed = true))
    assertEquals("turn_replaced", reason(turn = "second"))
    for (task in listOf("failed", "cancelled", "completed"))
      assertEquals("turn_$task", reason(task = task))
  }

  @Test fun dismissingUnsubmittedInputDoesNotBorrowUnrelatedWork() {
    val screen = screen()
    assertTrue(screen.retained(closed = false, working = false))
    assertFalse(screen.retained(working = false))
    assertFalse(screen.retained(thread = "unrelated", turn = "older", active = true))
    assertFalse(screen.submit(null, "invocation", 8L, null, null))
    assertFalse(screen.submit("stale", "invocation", 8L, null, null))
    assertFalse(screen.submit("gesture", "other", 8L, null, null))
    assertFalse(screen.submitted)
  }

  @Test fun aPreviousTurnCannotDiscoverANewUnsubmittedInvocation() {
    val fresh = screen()
    assertFalse(fresh.visibleToAgent(working = true))
    assertTrue(fresh.visibleToAgent(working = false))
    assertTrue(fresh.submit("gesture", "invocation", 8L, "main", "steered"))
    assertTrue(fresh.visibleToAgent(working = true))
  }

  @Test fun sendingAndQueuedWorkSurviveImeDismissAndStopUntilTurnSettles() {
    val screen = screen()
    assertTrue(screen.submit("gesture", "invocation", 8L, null, null))
    assertTrue(screen.retained()) // sending before the first thread exists
    assertTrue(screen.retained(thread = "main", task = "queued"))
    assertTrue(screen.retained(thread = "main", turn = "first", active = true))
    assertTrue(screen.retained(thread = "main", turn = "first", active = true, now = 9_000))
    assertFalse(screen.retained(thread = "main", turn = "first", active = false, task = "running"))
  }

  @Test fun steeringOnlyHoldsTheSameRequestThreadAndTurn() {
    val screen = screen()
    assertTrue(screen.submit("gesture", "invocation", 8L, "main", "first"))
    assertTrue(screen.retained(thread = "main", turn = "first", active = true))
    assertFalse(screen.retained(thread = "other", turn = "first", active = true))
    assertFalse(screen.retained(thread = "main", turn = "second", active = true))
    assertFalse(screen.retained(request = 9L, thread = "main", turn = "first", active = true))
    assertFalse(screen.submit("gesture", "invocation", 9L, "main", "first"))
  }

  @Test fun anUnclaimedLaunchExpiresButTheMatchingInputAndItsTurnKeepTheOriginalScreen() {
    val screen = screen()
    assertTrue(screen.retained(closed = false, now = 119_999))
    assertFalse(screen.retained(closed = false, now = 120_000))
    assertTrue(screen.retained(closed = false, open = true, working = false, now = 246_000))
    assertFalse(screen.retained(closed = true, open = true, working = false, now = 246_000))
    assertTrue(screen.submit("gesture", "invocation", 8L, null, null))
    assertTrue(screen.retained(now = 246_001))
    assertTrue(screen.retained(thread = "main", turn = "first", active = true, now = 490_000))
    assertFalse(screen.retained(thread = "main", turn = "next", active = true, now = 490_001))
    assertFalse(screen.retained(thread = "main", turn = "first", working = false, now = 490_001))
    for (task in listOf("failed", "cancelled", "completed"))
      assertFalse(screen.retained(thread = "main", turn = "first", task = task, now = 490_001))
  }
}
