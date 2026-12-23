package org.agentos.agent.home

import org.agentos.agent.home.assistant.OutfitTarget
import org.agentos.agent.home.assistant.OutfitTool
import org.agentos.agent.home.assistant.SessionStreamState
import org.agentos.agent.home.assistant.ThreadProjection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OutfitToolTest {
  private fun call(args: Any = JSONObject()) = JSONObject().put("jsonrpc", "2.0").put("id", 4)
    .put("method", "tools/call")
    .put("params", JSONObject().put("name", "try_on_outfit").put("arguments", args))

  @Test fun discoveryExposesOneLocalToolWithNoScreenshotOrConfirmationArguments() {
    val list = OutfitTool.handle(call().put("method", "tools/list")) { error("discovery called Home") }!!
      .getJSONObject("result").getJSONArray("tools")
    assertEquals(1, list.length())
    val tool = list.getJSONObject(0)
    assertEquals("try_on_outfit", tool.getString("name"))
    assertTrue(tool.getString("description").contains("MEETING_LOOK_UNAVAILABLE"))
    assertEquals(listOf("target"), tool.getJSONObject("inputSchema").getJSONObject("properties").keys().asSequence().toList())
    assertFalse(tool.getJSONObject("inputSchema").getBoolean("additionalProperties"))
  }

  @Test fun onlyTheFailedNativeMeetingToolCanSignalIndependentReadiness() {
    val turn = SessionStreamState.Turn("current", JSONObject().put("status", "inProgress"))
    val item = JSONObject("""{"id":"call","type":"dynamicToolCall","namespace":"taku_phone",
      "tool":"prepare_meeting_look","status":"failed","success":false,
      "contentItems":[{"type":"inputText","text":"MEETING_LOOK_UNAVAILABLE"}]}""")
    turn.items["call"] = item
    fun projection() = ThreadProjection.view(turn, JSONObject())
    assertTrue(projection().meetingLookUnavailable)
    assertNull(projection().steps.single().outfitTarget)
    for ((field, replacement) in mapOf("namespace" to "other", "tool" to "try_on_outfit",
        "status" to "inProgress", "success" to true, "type" to "mcpToolCall")) {
      val original = item.get(field)
      item.put(field, replacement)
      assertFalse(field, projection().meetingLookUnavailable)
      item.put(field, original)
    }
    val message = item.getJSONArray("contentItems").getJSONObject(0)
    message.put("text", "MEETING_LOOK_ALREADY_OPEN")
    assertFalse(projection().meetingLookUnavailable)
    message.put("text", "MEETING_LOOK_UNAVAILABLE")
    turn.data.put("status", "completed")
    assertFalse(projection().meetingLookUnavailable)
  }

  @Test fun onlyAnExplicitInvocationCanRequestACardOnce() {
    val targets = mutableListOf<OutfitTarget>()
    val open = { target: OutfitTarget -> targets.add(target); "confirming" }
    val response = OutfitTool.handle(call(), open)!!
    assertEquals(4, response.getInt("id"))
    assertFalse(response.getJSONObject("result").getBoolean("isError"))
    assertFalse(response.toString().contains("invocationId"))
    OutfitTool.handle(call(JSONObject().put("target", "jacket")), open)
    assertEquals(listOf(OutfitTarget.Top, OutfitTarget.Jacket), targets)
    assertNull(OutfitTool.handle(call().apply { remove("id") }, open))
    for (arg in listOf("top", JSONObject.NULL, JSONObject().put("target", 42),
        JSONObject().put("target", "cosplay"), JSONObject().put("confirm", true),
        JSONObject().put("invocationId", "another"), JSONObject().put("uri", "content://photo"))) {
      assertTrue(OutfitTool.handle(call(arg), open)!!.has("error"))
    }
    assertEquals(2, targets.size)
    val missing = OutfitTool.handle(call()) { "NO_FRESH_REFERENCE" }!!.getJSONObject("result")
    assertTrue(missing.getBoolean("isError"))
    assertTrue(missing.toString().contains("Do not retry"))
  }

  @Test fun onlyTheActiveNativeToolEventCarriesAValidatedTarget() {
    val turn = SessionStreamState.Turn("t", JSONObject().put("status", "inProgress"))
    val item = JSONObject().put("type", "mcpToolCall").put("server", "taku_outfit").put("tool", "try_on_outfit")
      .put("arguments", JSONObject().put("target", "shirt")).put("id", "call").put("status", "inProgress")
    turn.items["call"] = item
    fun step() = ThreadProjection.view(turn, JSONObject()).steps.single()
    assertEquals(OutfitTarget.Shirt, step().outfitTarget)
    assertEquals("Checking the outfit on screen", step().text)
    item.put("server", "other")
    assertNull(step().outfitTarget)
    item.put("server", "taku_outfit").put("type", "dynamicToolCall")
    assertNull(step().outfitTarget)
    item.put("type", "mcpToolCall").put("status", "completed")
    assertNull(step().outfitTarget)
    item.put("status", "inProgress").put("_streamCompleted", true)
    assertNull(step().outfitTarget)
  }
}
