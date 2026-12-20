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
    val pair = TakuLiveHandoffRequest.parse(request("pair").put("code", secret), null)
    assertEquals(secret, pair.code)
    assertFalse(pair.toString().contains(secret))
    for (action in listOf("connect", "panel", "getInvite", "transfer", "invite", "reclaim")) {
      denied("INVALID_ARGUMENT", request(action).put("code", secret))
    }
    denied("INVALID_ARGUMENT", request("pair"))
    denied("INVALID_ARGUMENT", request("pair").put("code", " "))
    denied("INVALID_ARGUMENT", request("pair").put("code", "x".repeat(129)))
    // Sound no longer travels between devices, so there is no consent to carry, and no standby to ask for.
    denied("INVALID_ARGUMENT", request("pair").put("code", secret).put("mic", true))
    denied("INVALID_ARGUMENT", request("invite").put("mic", false))
    denied("INVALID_ARGUMENT", request("connect").put("mic", true))
    denied("INVALID_ARGUMENT", request("standby"))
    assertEquals("invite", TakuLiveHandoffRequest.parse(request("invite"), null).action)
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
    denied("INVALID_ARGUMENT", request("pair").put("code", "test").put("context", "open calculator"))
    denied("INVALID_ARGUMENT", request("cancelInvite").put("mic", false))
    assertEquals("reclaim", TakuLiveHandoffRequest.parse(request("reclaim"), null).action)
  }

  @Test fun aDecisionMustNameTheOfferTargetSessionAndBooleanChoice() {
    fun offer() = request("confirm").put("targetId", "peer").put("confirmationId", "decision")
    for (muted in listOf(true, false)) {
      val body = offer().put("muted", muted)
      val valid = TakuLiveHandoffRequest.parse(body, null)
      assertEquals(muted, valid.muted)
      assertEquals("peer", valid.targetId)
      assertEquals("decision", valid.confirmationId)
      denied("SESSION_CHANGED", body, "now")
      denied("SESSION_CHANGED", body.put("sessionId", "past"), "now")
      assertEquals(muted, TakuLiveHandoffRequest.parse(body.put("sessionId", "now"), "now").muted)
      assertEquals(muted, TakuLiveHandoffRequest.parse(request("mutePreference").put("muted", muted), null).muted)
    }
    denied("INVALID_ARGUMENT", offer())
    denied("INVALID_ARGUMENT", offer().put("muted", "false"))
    denied("INVALID_ARGUMENT", offer().put("muted", false).put("targetId", ""))
    denied("INVALID_ARGUMENT", offer().put("muted", false).put("confirmationId", JSONObject.NULL))
    denied("INVALID_ARGUMENT", offer().put("muted", false).put("app", "unexpected"))
    denied("INVALID_ARGUMENT", request("transfer").put("muted", false))
    denied("INVALID_ARGUMENT", request("reclaim").put("muted", false))
    denied("INVALID_ARGUMENT", request("cancel").put("muted", false))
    denied("INVALID_ARGUMENT", request("mutePreference").put("muted", 1))
    assertEquals("request-1", TakuLiveHandoffRequest.parse(request("cancel").put("confirmationId", "request-1"), null).confirmationId)
  }
}
