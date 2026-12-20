package org.agentos.agent.home

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.home.assistant.TakuLiveDraftModel
import org.agentos.live.panel.DraftPanel
import org.agentos.live.panel.DraftWriter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class TakuLiveDraftModelTest {
  private val ask = DraftPanel.Ask(listOf("改成绿色"), "<div id=\"panel\"><b id=\"t\">a</b></div>", "<b id=\"t\">a</b>")

  @Test
  fun `the phone's model is asked with the draft rules and answers whole`() = runTest {
    val calls = ArrayList<Pair<String, JSONObject>>()
    val model = TakuLiveDraftModel({ action, params -> calls += action to params; JSONObject().put("text", "<div id=\"panel\">ok</div>").put("model", "taku-credits/x") }, StandardTestDispatcher(testScheduler))
    assertEquals("<div id=\"panel\">ok</div>", model.write(ask) { error("the answer comes whole") })
    val (action, sent) = calls.single()
    assertEquals("generateUi", action)
    assertEquals(DraftWriter.RULES, sent.getString("instructions"))
    assertEquals(DraftWriter.words(ask), sent.getString("prompt"))
    assertEquals("taku-live-draft-1", sent.getString("catalogVersion"))
    assertEquals(36, sent.getString("requestId").length)
    assertTrue("within what the gateway takes", DraftWriter.RULES.length < 60_000)
  }

  @Test
  fun `building sends the approved draft and requests with the build instructions`() = runTest {
    val revision = DraftPanel.Revision(requireNotNull(ask.current), ask.requests)
    val built = revision.html + "<script>run()</script>"
    val model = TakuLiveDraftModel({ action, params ->
      assertEquals("generateUi", action)
      assertEquals(DraftWriter.BUILD, params.getString("instructions"))
      assertEquals(DraftWriter.built(revision), params.getString("prompt"))
      assertEquals(TakuLiveDraftModel.CATALOG, params.getString("catalogVersion"))
      JSONObject().put("text", built)
    }, StandardTestDispatcher(testScheduler))
    assertEquals(built, model.build(revision))
  }

  @Test
  fun `it waits while the phone writes another interface, and gives up in words`() = runTest {
    var left = 3
    val model = TakuLiveDraftModel({ _, _ -> if (left-- > 0) throw GatewayException("rate_limited", "UI generation is in progress. Please wait") else JSONObject().put("text", "<div>late</div>") }, StandardTestDispatcher(testScheduler))
    assertEquals("<div>late</div>", model.write(ask) {})

    val stuck = TakuLiveDraftModel({ _, _ -> throw GatewayException("rate_limited", "UI generation is in progress. Please wait") }, StandardTestDispatcher(testScheduler))
    assertEquals("the phone's model is busy writing something else", (runCatching { stuck.write(ask) {} }.exceptionOrNull() as IOException).message)
  }

  @Test
  fun `a refusal says what the user can do about it`() = runTest {
    fun refused(code: String, message: String) = TakuLiveDraftModel.reason(GatewayException(code, message))
    assertTrue(refused("GATEWAY_ERROR", "Bind a Magpie routing group to this scene first").startsWith("no model is chosen for writing interfaces."))
    assertEquals("the phone's model service is not answering", refused("GATEWAY_UNAVAILABLE", "x"))
    assertEquals("the phone's model did not write it (UPSTREAM: 402 no credits)", refused("UPSTREAM", "402 no credits"))
  }
}
