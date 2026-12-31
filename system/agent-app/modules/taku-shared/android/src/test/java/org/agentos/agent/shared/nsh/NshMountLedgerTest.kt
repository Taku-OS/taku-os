package org.agentos.agent.shared.nsh

import android.content.Context
import org.agentos.agent.shared.nsh.NshMountLedger.Verdict
import org.agentos.agent.shared.nsh.NshRenderHost.Health
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class NshMountLedgerTest {
  private val store = RuntimeEnvironment.getApplication().getSharedPreferences("mounts", Context.MODE_PRIVATE)
  private var now = 0L
  private var ledger = NshMountLedger(store) { now }
  private fun card(id: String) = NshProject("feed:$id", "key-$id", "p-$id", 1L, buildId = "bld-$id", publication = "e:1")
  private val a = card("a")
  private val b = card("b")

  @Test fun cardsThatFailTogetherAreCheckedOneAtATime() {
    for (round in 1..5) {
      ledger = NshMountLedger(store) { now }
      ledger.sent(card("x$round"), "x$round")
      ledger.sent(card("y$round"), "y$round")
      assertEquals(Verdict.AGAIN, ledger.failed(card("x$round"), "x$round"))
      assertEquals("also the last one to report", Verdict.AGAIN, ledger.failed(card("y$round"), "y$round"))
    }
    ledger.sent(a, "a1")
    ledger.sent(b, "b1")
    ledger.failed(a, "a1")
    ledger.failed(b, "b1")
    assertTrue(ledger.admits(a))
    ledger.sent(a, "a2")
    assertFalse("the other suspect waits", ledger.admits(b))
    assertFalse("and so does everyone else", ledger.admits(card("c")))
    ledger.drawn(a, "a2")
    assertTrue(ledger.admits(b))
    ledger.sent(b, "b2")
    assertEquals("its first failure of its own", Verdict.AGAIN, ledger.failed(b, "b2"))
    ledger.sent(b, "b3")
    assertEquals(Verdict.REFUSED, ledger.failed(b, "b3"))
    assertTrue(NshMountLedger(store) { now }.refused(b))
    assertFalse(ledger.refused(a))
  }

  @Test fun aSuspectWaitsUntilNothingElseIsBeingMounted() {
    ledger.sent(a, "a1")
    ledger.failed(a, "a1")
    ledger.sent(b, "b1")
    assertFalse(ledger.admits(a))
    ledger.released(b, "b1")
    assertTrue(ledger.admits(a))
  }

  @Test fun oneMountCountsOnceAndLettingGoCountsNothing() {
    ledger.sent(a, "a1")
    assertEquals(Verdict.AGAIN, ledger.failed(a, "a1"))
    assertEquals("the loss after the timeout", Verdict.KNOWN, ledger.failed(a, "a1"))
    repeat(5) {
      ledger.sent(b, "b$it")
      ledger.released(b, "b$it")
      assertEquals(Verdict.KNOWN, ledger.failed(b, "b$it"))
    }
    assertTrue(ledger.admits(b))
    ledger.sent(b, "b9")
    ledger.hostSaid(Health.ENDING, ledger.hostGeneration)
    assertEquals(Verdict.AGAIN, ledger.failed(b, "b9"))
    ledger.sent(b, "b10")
    assertEquals("a restart for another mount's sake was no failure", Verdict.AGAIN, ledger.failed(b, "b10"))
  }

  /** The mount [id] of [project] is left waiting by a render host that turns out to be as [health] says. */
  private fun leftWaiting(project: NshProject, id: String, health: Health): Verdict {
    ledger.sent(project, id)
    return ledger.unanswered(project, id).also { ledger.hostSaid(health, ledger.hostGeneration) }
  }

  @Test fun aHostThatHangsIsHeldOnlyAgainstWhatWasCheckedAloneInAHostThatWasWell() {
    // Never heard of the host: something else may have been hanging it all along.
    assertEquals(Verdict.AGAIN, leftWaiting(a, "a1", Health.UNRESPONSIVE))
    assertFalse(ledger.hostTakesMounts)
    ledger.hostSaid(Health.ENDING, ledger.hostGeneration)
    assertFalse("nothing is given to a process that ends", ledger.hostTakesMounts)
    ledger.hostHeard()
    assertFalse("whatever it still says", ledger.hostTakesMounts)
    ledger.hostGone()

    // A new process each time, with nothing in it but the suspect.
    assertEquals("the first time it is seen to do it", Verdict.AGAIN, leftWaiting(a, "a2", Health.UNRESPONSIVE))
    for (round in 1..5) assertEquals("no ordinary card has a part in it", Verdict.AGAIN, leftWaiting(b, "b$round", Health.UNRESPONSIVE))
    ledger.hostSaid(Health.ENDING, ledger.hostGeneration)
    ledger.hostGone()
    assertEquals("the second time", Verdict.REFUSED, leftWaiting(a, "a3", Health.UNRESPONSIVE))
    assertFalse(ledger.refused(b))
    ledger.hostGone()
    assertTrue(ledger.admits(b))
    ledger.sent(b, "b9")
    ledger.drawn(b, "b9")
    assertFalse(ledger.refused(b))
  }

  @Test fun whatWasSaidOfAnEarlierHostDoesNotHoldBackTheNext() {
    val asked = ledger.hostGeneration
    ledger.hostGone()
    ledger.hostSaid(Health.ENDING, asked)
    assertTrue(ledger.hostTakesMounts)
    ledger.hostSaid(Health.UNRESPONSIVE, ledger.hostGeneration)
    assertFalse("just asked", ledger.hostCheckDue())
    now += 10_000L
    assertTrue(ledger.hostCheckDue())
    assertFalse("one view asks for all", ledger.hostCheckDue())
    ledger.hostHeard()
    assertTrue("an answer is as good", ledger.hostTakesMounts)
  }

  @Test fun aMountCutShortByThisAppsOwnEndIsCheckedAlone() {
    ledger.sent(a, "a1")
    ledger.attached(a, "a1")
    val next = NshMountLedger(store) { now }
    assertFalse(next.refused(a))
    next.sent(b, "b1")
    assertFalse(next.admits(a))
  }

  @Test fun whatHasDrawnIsNotRefusedAndRestsLonger() {
    ledger.sent(a, "a1")
    ledger.drawn(a, "a1")
    val rests = List(5) {
      assertEquals(Verdict.REST, ledger.rested(a))
      ledger.rest(a).also { now += it }
    }
    assertEquals(listOf(1_000L, 10_000L, 60_000L, 300_000L, 300_000L), rests)
    assertEquals(0L, ledger.rest(a))
    ledger.sent(a, "a2")
    assertEquals("not even when it fails before drawing again", Verdict.REST, ledger.refused(a, "a2"))
    now += 1_000_000L
    ledger.rested(a)
    assertEquals(1_000L, ledger.rest(a))
  }
}
