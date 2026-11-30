package org.agentos.agent.home.assistant

import org.json.JSONObject
import org.agentos.agent.home.island.PollSendObservation
import org.agentos.agent.home.island.PollSendOwner
import org.agentos.agent.home.island.PollSendStatusDemand
import org.agentos.agent.home.island.pollSendPresentation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OptionSharePollValidationTest {
  @Test fun groupMustBeSelectedInWhatsApp() {
    val error = runCatching { share().copy(pollRecipient = null).validatePoll() }.exceptionOrNull() as AssistantException
    assertEquals("INVALID_POLL_TARGET", error.code)
  }

  @Test fun duplicateDisplayLabelsCannotCreatePoll() {
    val error = runCatching { share("FIRST").validatePoll() }.exceptionOrNull() as AssistantException
    assertEquals("INVALID_POLL_OPTIONS", error.code)
  }

  @Test fun canonicalYelpCandidatesNeedNoStreetAddressToCreatePoll() {
    share().validatePoll()
  }

  @Test fun pollFormRejectsTextTheNativeJournalCannotRegister() {
    for (label in listOf("Second ", " Second", "Second\u2028Branch", "Second\u2029Branch", "Second\u0000Branch")) {
      val error = runCatching { share(label).validatePoll() }.exceptionOrNull() as AssistantException
      assertEquals("INVALID_POLL_OPTIONS", error.code)
    }
    for (separator in listOf('\u2028', '\u2029')) {
      val error = runCatching { share().copy(pollQuestion = "Where${separator}today?").validatePoll() }.exceptionOrNull() as AssistantException
      assertEquals("INVALID_POLL_QUESTION", error.code)
      val recipientError = runCatching { PollRecipient.selected("12345@g.us", "Group${separator}name") }.exceptionOrNull() as AssistantException
      assertEquals("POLL_RECIPIENT_UNAVAILABLE", recipientError.code)
    }
  }

  @Test fun onlyAnActiveVisiblePollKeepsReadingItsJournal() {
    val share = share()
    val poll = PollPreparationSource("source", share.options, share.pollTarget, share.pollQuestion, share.id)
    val idle = AssistantState(threadId = "execution", island = IslandMode.Expanded, pollPreparation = true, pollSource = poll)
    val idleDemand = PollSendStatusDemand.from(idle)!!
    assertTrue(idleDemand.shouldRead(ready = true, receipt = null, attempts = 0))
    assertFalse(idleDemand.shouldRead(ready = true, receipt = null, attempts = 3))
    for (status in listOf("registered", "bound", "unknown"))
      assertFalse(idleDemand.shouldRead(ready = true, receipt = PollSendReceipt(status, null), attempts = 1))
    val active = PollSendStatusDemand.from(idle.copy(sending = true))!!
    assertTrue(active.shouldRead(ready = true, receipt = PollSendReceipt("unknown", null), attempts = 4))
    assertFalse(active.shouldRead(ready = false, receipt = null, attempts = 0))
    assertFalse(active.shouldRead(ready = true, receipt = PollSendReceipt("sent", null), attempts = 1))
    assertNull(PollSendStatusDemand.from(idle.copy(island = IslandMode.Hidden)))
  }

  @Test fun aNativeAnchorIsRequiredToReportDelivery() {
    val result = JSONObject().put("intentId", "intent").put("groupName", "Group")
      .put("status", "sent").put("sent", true)
    val envelope = JSONObject().put("ok", true).put("result", result)
    assertNull(PollSendReceipt.from(envelope, "intent", "Group"))
    result.put("anchor", "message-id")
    assertTrue(PollSendReceipt.from(envelope, "intent", "Group")!!.sent)
    assertNull(PollSendReceipt.from(envelope, "another-intent", "Group"))
    result.put("status", "unknown").put("sent", false)
    assertFalse(PollSendReceipt.from(envelope, "intent", "Group")!!.notSent)
  }

  @Test fun pollIslandPublishesValidAndDistinctActionsForEachRecoverableStatus() {
    val share = share()
    val source = PollPreparationSource("source", share.options, share.pollTarget, share.pollQuestion, share.id)
    val state = AssistantState(threadId = "execution", island = IslandMode.Expanded, pollPreparation = true, pollSource = source)
    val owner = PollSendOwner.from(state)!!
    fun actions(status: String) = pollSendPresentation(state, PollSendObservation(owner, PollSendReceipt(status, null)))!!.actions

    assertEquals(listOf("poll_continue" to "Retry sending"), actions("registered"))
    assertEquals(listOf("poll_continue" to "Retry sending"), actions("bound"))
    assertEquals(listOf("poll_check" to "Check delivery"), actions("unknown"))
    assertTrue(actions("sent").isEmpty())
    assertTrue((actions("registered") + actions("unknown")).all { (id, _) ->
      id.matches(Regex("[a-z][a-z0-9_]{0,31}"))
    })
  }

  @Test fun directPollReceiptWinsOverTheStatusReadFromBeforeTheClick() {
    val share = share()
    val source = PollPreparationSource("source", share.options, share.pollTarget, share.pollQuestion, share.id)
    val state = AssistantState(threadId = "execution", island = IslandMode.Expanded, pollPreparation = true, pollSource = source)
    val owner = PollSendOwner.from(state)!!
    val beforeClick = PollSendObservation(owner, PollSendReceipt("registered", null))
    val binding = PollSendRestoration.binding(source)
    val acknowledgement = JSONObject(binding.toString()).put("executionThreadId", state.threadId)
      .put("contentHash", PollSendRestoration.hash(binding)).put("status", "sent").put("sent", true).put("anchor", "message-id")
    val unconfirmed = PollSendObservation(owner, PollSendReceipt("unknown", null))

    val sent = pollSendPresentation(state.copy(pollOperationReceipt = acknowledgement), beforeClick)!!
    assertEquals("Sent to “Group”.", sent.body)
    assertTrue(sent.actions.isEmpty())
    val checking = pollSendPresentation(state.copy(sending = true, pollRetryOperation = "operation"), unconfirmed)!!
    assertEquals("Checking delivery…", checking.body)
    assertTrue(checking.working)
    assertTrue(checking.actions.isEmpty())
  }

  @Test fun onlyOlderConfirmedPollsMayBePruned() {
    val share = share()
    val source = PollPreparationSource("source", share.options, share.pollTarget, share.pollQuestion, share.id)
    val confirmed = (1..36).associate { n ->
      val thread = "confirmed-$n"
      thread to PollSendResumeStore.record(thread, source).put("confirmedAt", n).toString()
    }
    val unresolved = (1..40).associate { n ->
      val thread = "unresolved-$n"
      thread to PollSendResumeStore.record(thread, source).toString()
    }
    val mismatched = "mismatched" to PollSendResumeStore.record("wrong", source).put("confirmedAt", 40).toString()
    assertEquals(listOf("confirmed-4", "confirmed-3", "confirmed-2", "confirmed-1"),
      PollSendResumeStore.confirmedRefsToPrune(confirmed + unresolved + mismatched))
  }

  @Test fun previewShowsTheExactQuestionThatWillBeSent() {
    val share = share().copy(id = "01234567-89ab-4123-8456-123456789abc", pollQuestion = " Where should we eat? ")
    assertEquals("Where should we eat?〔Taku·0123456789AB〕", share.wireQuestion)
    assertEquals(share.wireQuestion, share.json().getString("wireQuestion"))
  }

  @Test fun pollTasksSupplyExactIntentOnlyCommands() {
    val share = share()
    val source = PollPreparationSource("source", share.options, share.pollTarget, share.pollQuestion, share.id)
    val commandPrefix = "content call --uri content://org.agentos.assistant.open-access --method dining/poll/"
    fun commands(inspectOnly: Boolean) = pollSendRequest(source, inspectOnly).lineSequence()
      .filter { it.startsWith(commandPrefix) }.toList()
    fun expected(vararg methods: String) = methods.map { method ->
      "$commandPrefix$method --arg '{\"intentId\":\"${share.id}\"}'"
    }

    assertEquals(expected("send-status", "send-bind", "send", "send-inspect"), commands(false))
    assertEquals(expected("send-status", "send-inspect"), commands(true))
  }

  @Test fun previousInspectionRequestMatchesOnlyItsExactPollPrompt() {
    val share = share()
    val source = PollPreparationSource("source", share.options, share.pollTarget, share.pollQuestion, share.id)
    val previous = """The user chose Check delivery for the existing WhatsApp poll.
This is read-only. Call dining/poll/send-status and dining/poll/send-inspect with intentId "${share.id}" and the current execution thread. Never bind, create, edit, send, or discard a poll or message. Describe delivery as confirmed only when the native API reports sent:true, status:sent and a message anchor. If still unknown, report that outcome."""

    assertTrue(matchesPollSendRequest(previous, source, inspectOnly = true))
    assertTrue(isPollDraft(previous, source))
    assertFalse(matchesPollSendRequest(previous, source, inspectOnly = false))
    assertFalse(isPollDraft("$previous\nSend it again.", source))
    assertFalse(isPollDraft(previous, source.copy(sendIntentId = "another-intent")))
  }

  private fun share(second: String = "Second") = OptionShare(
    generation = 1, threadId = "thread", pollRecipient = PollRecipient.selected("12345@g.us", "Group"),
    options = ReplyOptions("reply", "candidates", "turn", 1L, "a".repeat(64), "Restaurants", "",
      listOf(candidate("first", "First"), candidate("second", second))),
  )

  private fun candidate(id: String, label: String) =
    ReplyOption(id, label, "", "", listOf(OptionFact("rating", "4.0", "Yelp", "", "")))
}
