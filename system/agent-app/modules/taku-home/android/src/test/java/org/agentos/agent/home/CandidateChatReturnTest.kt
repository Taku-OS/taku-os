package org.agentos.agent.home.assistant

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CandidateChatReturnTest {
  private val bound = CandidateChatReturn("chat", 3L, "1000", false)

  private fun status(id: String = "1001", state: String = "completed", turn: String = "turn",
    thread: String = "chat", runtimeThread: String = thread, turnStarted: Boolean = true): JSONObject =
    JSONObject().put("thread", JSONObject().put("id", thread))
      .put("task", JSONObject().put("id", id).put("state", state).put("turnStarted", turnStarted))
      .put("runtime", JSONObject().put("threadId", runtimeThread).put("turnId", turn))

  @Test fun whatsappPackageComesFromTheSystemForegroundComponent() {
    assertTrue(isWhatsAppForeground("com.whatsapp/.Conversation"))
    assertTrue(isWhatsAppForeground("com.whatsapp.w4b/.Conversation"))
    assertFalse(isWhatsAppForeground("com.whatsapp.fake/.Conversation"))
    assertFalse(isWhatsAppForeground("org.agentos.agent/.MainActivity"))
  }

  @Test fun aFinishedTurnCanReturnEvenIfRunningWasNeverObserved() {
    assertEquals("turn", bound.returnedTurn(status()))
    assertNull(bound.returnedTurn(status(id = "1000")))
    assertEquals("turn", bound.copy(ownsPreviousTask = true).returnedTurn(status(id = "1000")))
  }

  @Test fun returnWaitsForItsOwnCompletedTaskAndRuntimeTurn() {
    assertNotNull(bound.returnedTask(status(state = "running")))
    assertNull(bound.returnedTurn(status(state = "running")))
    assertNull(bound.returnedTurn(status(state = "cancelled")))
    assertNull(bound.returnedTurn(status(thread = "other")))
    assertNull(bound.returnedTurn(status(runtimeThread = "other")))
    assertNull(bound.returnedTurn(status(turnStarted = false)))
    assertNull(bound.returnedTurn(status(turn = "")))
  }
}
