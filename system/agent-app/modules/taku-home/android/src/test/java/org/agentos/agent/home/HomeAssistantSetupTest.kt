package org.agentos.agent.home

import org.agentos.agent.home.assistant.HomeAssistantAccess
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeAssistantSetupTest {
  @Test fun localAndExternalEntryPointsNeedSetupByDefault() {
    for (method in listOf("system/open", "system/capture", "assistant/open", "assistant/live-wake",
        "assistant/live-start", "assistant/chat-voice-start", "assistant/voice-start", "gesture/activate",
        "assistant/voice-finish", "assistant/ask", "assistant/future-command")) {
      assertTrue(method, HomeAssistantAccess.requiresReadyPhone(method, JSONObject()))
    }
  }

  @Test fun inspectionAndCancellationRemainAvailableDuringSetup() {
    for (method in listOf("assistant/get", "assistant/live-get", "assistant/chat-voice-get",
        "assistant/voice-cancel", "assistant/chat-voice-cancel", "assistant/live-stop", "assistant/stop",
        "assistant/collapse", "assistant/dismiss", "assistant/close-input")) {
      assertFalse(method, HomeAssistantAccess.requiresReadyPhone(method, JSONObject()))
    }
  }

  @Test fun onlyGestureCancelIsSafeWithoutSetup() {
    for (action in listOf("prepare", "move", "heartbeat", "end", "invalid")) {
      assertTrue(action, HomeAssistantAccess.requiresReadyPhone("gesture/event", JSONObject().put("action", action)))
    }
    assertTrue(HomeAssistantAccess.requiresReadyPhone("gesture/event", null))
    assertFalse(HomeAssistantAccess.requiresReadyPhone("gesture/event", JSONObject().put("action", "cancel")))
  }
}
