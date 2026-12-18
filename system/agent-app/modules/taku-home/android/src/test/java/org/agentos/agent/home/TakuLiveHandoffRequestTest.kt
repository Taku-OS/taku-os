package org.agentos.agent.home

import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.TakuLiveHandoffRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TakuLiveHandoffRequestTest {
  private fun request(action: String) = JSONObject().put("action", action)

  private fun denied(code: String, body: JSONObject, current: String? = null) {
    val error = assertThrows(AssistantException::class.java) { TakuLiveHandoffRequest.parse(body, current) }
    assertEquals(code, error.code)
    assertFalse(error.message.orEmpty().contains("secret-test-key"))
  }

  @Test fun onlyPairAcceptsACodeAndTheRequestDoesNotPrintIt() {
    val secret = "secret-test-key"
    val pair = TakuLiveHandoffRequest.parse(request("pair").put("code", secret).put("mic", true), null)
    assertTrue(pair.mic)
    assertEquals(secret, pair.code)
    assertFalse(pair.toString().contains(secret))
    for (action in listOf("connect", "standby", "panel", "getInvite", "transfer", "invite", "reclaim")) {
      denied("INVALID_ARGUMENT", request(action).put("code", secret))
    }
    denied("INVALID_ARGUMENT", request("pair"))
    denied("INVALID_ARGUMENT", request("pair").put("code", " "))
    denied("INVALID_ARGUMENT", request("pair").put("code", "x".repeat(129)))
    denied("INVALID_ARGUMENT", request("pair").put("code", secret).put("mic", "true"))
    denied("INVALID_ARGUMENT", request("connect").put("mic", true))
    assertFalse(TakuLiveHandoffRequest.parse(request("invite"), null).mic)
  }

  @Test fun activeSessionMutationsNeedTheCurrentSessionAndTransferCannotRunAPrompt() {
    val call = request("transfer").put("targetId", "pixel-id")
    denied("SESSION_CHANGED", call, "current")
    denied("SESSION_CHANGED", call.put("sessionId", "old"), "current")
    assertEquals("pixel-id", TakuLiveHandoffRequest.parse(call.put("sessionId", "current"), "current").targetId)
    denied("SESSION_CHANGED", call)
    denied("SESSION_CHANGED", request("reclaim").put("sessionId", JSONObject.NULL))
    denied("INVALID_ARGUMENT", request("transfer").put("app", "Camera"))
    denied("INVALID_ARGUMENT", request("transfer").put("targetId", ""))
    denied("INVALID_ARGUMENT", request("transfer").put("targetId", "Pixel 9"))
    denied("INVALID_ARGUMENT", request("standby").put("confirm", true))
    denied("INVALID_ARGUMENT", request("pair").put("code", "test").put("context", "open calculator"))
    denied("INVALID_ARGUMENT", request("cancelInvite").put("mic", false))
    assertEquals("standby", TakuLiveHandoffRequest.parse(request("standby"), null).action)
  }
}
