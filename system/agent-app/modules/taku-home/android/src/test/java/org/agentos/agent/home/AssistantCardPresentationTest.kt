package org.agentos.agent.home

import org.agentos.agent.home.assistant.*
import org.agentos.agent.home.island.assistantCardHeadline
import org.agentos.agent.home.island.assistantCardListening
import org.agentos.localapp.LocalAppKind
import org.agentos.localapp.LocalAppReceipt
import org.junit.Assert.*
import org.junit.Test

class AssistantCardPresentationTest {
  @Test fun holdSaysListeningOnlyOnceTheMicrophoneRecords() {
    val hold = AssistantState(entry = EntryMode.Voice)
    val preparing = VoiceState(operationId = 1, target = VoiceTarget.Hold, phase = VoicePhase.Preparing)
    val capturing = preparing.copy(phase = VoicePhase.Capturing)
    assertEquals("Starting microphone…", assistantCardHeadline(hold, preparing))
    assertEquals("Starting microphone…", assistantCardHeadline(hold, capturing))
    assertEquals("Taku is listening...", assistantCardHeadline(hold, capturing.copy(levels = listOf(0f))))
  }
  @Test fun holdEntryShowsMicrophoneStartupEvenWithAnOlderReply() {
    val old = TurnView("old", "old headline", false, false, "old question", "old reply", emptyList(), emptyList())
    assertEquals("Starting microphone…", assistantCardHeadline(AssistantState(entry = EntryMode.Voice, turn = old), VoiceState()))
  }
  @Test fun completedTurnUsesTheActualReplyInsteadOfAHeadlineOrGreeting() {
    val turn = TurnView("turn", "summary", false, false, "question", "The actual agent response.", emptyList(), emptyList())
    assertEquals("The actual agent response.", assistantCardHeadline(AssistantState(turn = turn), VoiceState()))
  }
  @Test fun aRefusedLiveTaskSaysWhichOneAndWhyAndOffersNoRetry() {
    for (why in TaskRefusal.entries) for (zh in listOf(false, true)) {
      val state = AssistantState(error = why.code, failedText = "look up\n the weather", draft = "something else")
      val text = assistantCardHeadline(state, VoiceState(), zh)
      assertTrue(text, text.startsWith("“look up the weather”"))
      assertTrue(text, text.length > 30)
      assertNull("neither the task nor an unrelated draft", state.retryText)
    }
    val long = AssistantState(error = TaskRefusal.NoAnswer.code, failedText = "x".repeat(8_000))
    assertTrue(assistantCardHeadline(long, VoiceState()).length < 250)
  }
  @Test fun aReceiptOnlyAnswerSaysItsAppIsReady() {
    val id = "ab".repeat(16)
    fun done(kind: LocalAppKind, pkg: String) = AssistantState(turn = TurnView("turn", "question", false, false, null, null,
      emptyList(), emptyList(), localApp = LocalAppReceipt(kind, pkg)))
    val menu = done(LocalAppKind.Menu, "org.agentos.localapp.menu.m$id")
    assertEquals("Menu App is ready", assistantCardHeadline(menu, VoiceState()))
    assertEquals("菜单 App 已就绪", assistantCardHeadline(menu, VoiceState(), zh = true))
    assertEquals("3D 手办 已就绪", assistantCardHeadline(done(LocalAppKind.Figurine, "org.agentos.localapp.figurine.f$id"), VoiceState(), zh = true))
  }
  @Test fun emptyFinalKeepsListeningAndNeverReusesAnOlderReply() {
    val old = TurnView("old", "old headline", false, false, "old question", "old reply", emptyList(), emptyList())
    val empty = VoiceState(operationId = 1, target = VoiceTarget.Hold, phase = VoicePhase.Closed,
      outcome = VoiceOutcome.Success("  "))
    val state = AssistantState(entry = EntryMode.Voice, turn = old)
    assertTrue(assistantCardListening(state, empty))
    assertEquals("Taku is listening...", assistantCardHeadline(state, empty))
    assertFalse(empty.copy(outcome = VoiceOutcome.Failed("NETWORK_FAILED")).emptySuccess)
  }
  @Test fun retainedHoldShowsProcessingThenTheReplyRatherThanListening() {
    val finished = VoiceState(operationId = 1, target = VoiceTarget.Hold,
      phase = VoicePhase.Closed, outcome = VoiceOutcome.Success("question"))
    val working = AssistantState(entry = EntryMode.Voice, sending = true, pending = "question")
    assertFalse(assistantCardListening(working, finished))
    assertEquals("“question”", assistantCardHeadline(working, finished))
    val turn = TurnView("turn", "summary", false, false, "question", "Actual reply", emptyList(), emptyList())
    val replied = AssistantState(entry = EntryMode.Voice, turn = turn)
    assertFalse("real suggestions must not be hidden on the retained page", assistantCardListening(replied, finished))
    assertEquals("Actual reply", assistantCardHeadline(replied, finished))
  }
  // BUG-0028: a new hold must never bring back the previous finished reply.
  @Test fun aHoldSupersedesOnlyAFinishedTurn() {
    val done = TurnView("old", "old question", false, false, null, "old reply", emptyList(), emptyList())
    assertTrue(AssistantState(turn = done, task = "completed").hasSettledTurn)
    assertTrue("a failed turn's text is not the new hold's answer either",
      AssistantState(turn = done.copy(failed = true), error = "TURN_FAILED").hasSettledTurn)
    assertFalse(AssistantState(turn = done.copy(active = true)).hasSettledTurn)
    assertFalse(AssistantState(turn = done, task = "running").hasSettledTurn)
    assertFalse(AssistantState(turn = done, task = "needs_user").hasSettledTurn)
    assertFalse(AssistantState(turn = done, sending = true).hasSettledTurn)
    assertFalse(AssistantState().hasSettledTurn)
  }
  @Test fun aHoldThatEndsWithoutSendingShowsNoOlderReply() {
    // The previous operation's closed state is still current while the new hold starts, and is
    // the state left by a cancelled or failed hold; the superseded turn is gone from the session.
    val done = TurnView("old", "old question", false, false, null, "old reply", emptyList(), emptyList())
    val before = AssistantState(entry = EntryMode.Voice, turn = done, task = "completed")
    assertTrue(before.hasSettledTurn)
    val hold = before.copy(turn = null) // what starting the hold leaves (AssistantSession.consumeSettledTurn)
    for (outcome in listOf(VoiceOutcome.Cancelled("released"), VoiceOutcome.Success("previous question"))) {
      val closed = VoiceState(operationId = 1, target = VoiceTarget.Hold, phase = VoicePhase.Closed, outcome = outcome)
      assertEquals("old reply", assistantCardHeadline(before, closed)) // the reported symptom
      assertFalse("old reply shown for $outcome", assistantCardHeadline(hold, closed).contains("old reply"))
    }
  }
  @Test fun emptyReplyDoesNotHideAnActualHeadline() {
    val turn = TurnView("turn", "question", false, false, "Actual status", "", emptyList(), emptyList())
    assertEquals("Actual status", assistantCardHeadline(AssistantState(turn = turn), VoiceState()))
  }
}
