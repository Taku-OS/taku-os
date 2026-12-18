package org.agentos.agent.home

import org.agentos.agent.home.assistant.LocalAppKind
import org.agentos.agent.home.assistant.LocalAppReceipt
import org.agentos.agent.home.assistant.SessionStreamState
import org.agentos.agent.home.assistant.ThreadProjection
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** Issue #32 G1: the island shows readable text, never Markdown source such as table pipes or app receipts. */
class IslandTextTest {
  private val thread = "11111111-1111-4111-8111-111111111111"

  /** One thread's stream, fed the given (method, params) events in order. */
  private fun stream(vararg events: Pair<String, String>): SessionStreamState {
    val state = SessionStreamState(thread)
    (listOf("session/snapshot" to """{"thread":{"id":"$thread","turns":[]}}""") + events).forEachIndexed { seq, (method, params) ->
      state.apply(JSONObject().put("schema", SessionStreamState.SCHEMA).put("brokerEpoch", "e1")
        .put("threadId", thread).put("seq", seq.toLong()).put("method", method).put("params", JSONObject(params)))
    }
    return state
  }

  @Test fun tablesBecomeReadableRows() {
    val text = ThreadProjection.plainText("""
      ## 建议
      - 多喝水
      > 注意防晒

      | 设置 | 建议 |
      | --- | :---: |
      | 亮度 | 自动 |
    """.trimIndent())
    assertEquals("建议\n• 多喝水\n注意防晒\n\n设置 · 建议\n亮度 · 自动", text)
    assertFalse(text.contains("|"))
  }

  @Test fun onlyAnExactTrailingWebAppReceiptIsHidden() {
    val receipt = "taku-web-app:notes-1@" + "a3".repeat(32)
    assertEquals("Ready", ThreadProjection.plainText("Ready\r\n$receipt\r\n"))
    assertEquals("", ThreadProjection.plainText(receipt))
    assertEquals(receipt, ThreadProjection.plainText("```text\n$receipt"))
    assertEquals("$receipt\nMore", ThreadProjection.plainText("$receipt\nMore"))
    assertEquals("See $receipt", ThreadProjection.plainText("See $receipt"))
    assertEquals(receipt.dropLast(1), ThreadProjection.plainText(receipt.dropLast(1)))
  }

  @Test fun codeAndInlineMarkupStayAsBefore() {
    assertEquals("Use a **bold**".let { ThreadProjection.plainText(it) }, "Use a bold")
    assertEquals("| not a table", ThreadProjection.plainText("| not a table"))
  }

  /** An app kit receipt is the chat card's; the island shows the reply around it and names the app. */
  @Test fun anAppReceiptIsNeverIslandText() {
    val pkg = "org.agentos.localapp.figurine.f" + "ab".repeat(16)
    val started = arrayOf("turn/started" to """{"turnId":"t1","turn":{"id":"t1","status":"inProgress"}}""")
    val writing = "item/agentMessage/delta" to """{"turnId":"t1","itemId":"m1","delta":"**Princess** figurine is ready.\ntaku-figurine-app:org.agentos.local"}"""
    val streaming = ThreadProjection.latest(stream(*started, writing), emptySet())!!
    assertEquals("Princess figurine is ready.", streaming.headline)
    assertNull(streaming.localApp)
    val done = ThreadProjection.latest(stream(*started, writing,
      "item/completed" to """{"turnId":"t1","item":{"id":"m1","type":"agentMessage","phase":"final_answer","text":"**Princess** figurine is ready.\ntaku-figurine-app:$pkg"}}""",
      "turn/completed" to """{"turnId":"t1","turn":{"id":"t1","status":"completed"}}"""), emptySet())!!
    assertEquals("Princess figurine is ready.", done.reply)
    assertEquals("Princess figurine is ready.", done.headline)
    assertEquals(LocalAppReceipt(LocalAppKind.Figurine, pkg), done.localApp)
  }

  /** While a reply streams, a line that only starts like a receipt shows once what follows rules one out, as in the chat. */
  @Test fun ordinaryTextIsNeverTakenForAReceiptInProgress() {
    val started = "turn/started" to """{"turnId":"t1","turn":{"id":"t1","status":"inProgress"}}"""
    fun delta(text: String) = "item/agentMessage/delta" to JSONObject().put("turnId", "t1").put("itemId", "m1").put("delta", text).toString()
    assertEquals("Ready.", ThreadProjection.latest(stream(started, delta("Ready.\ntaku-")), emptySet())!!.headline)
    assertEquals("Ready.\ntaku-", ThreadProjection.latest(stream(started, delta("Ready.\ntaku- ")), emptySet())!!.headline)
  }

  /** An answer that is only a receipt has its app as the result, not the progress said before it. */
  @Test fun aReceiptOnlyAnswerIsNotReplacedByProgress() {
    val pkg = "org.agentos.localapp.menu.m" + "cd".repeat(16)
    val done = ThreadProjection.latest(stream(
      "turn/started" to """{"turnId":"t1","turn":{"id":"t1","status":"inProgress"}}""",
      "item/completed" to """{"turnId":"t1","item":{"id":"c1","type":"agentMessage","phase":"commentary","text":"Building the menu app"}}""",
      "item/completed" to """{"turnId":"t1","item":{"id":"m1","type":"agentMessage","phase":"final_answer","text":"taku-menu-app:$pkg"}}""",
      "turn/completed" to """{"turnId":"t1","turn":{"id":"t1","status":"completed"}}"""), emptySet())!!
    assertNull(done.reply)
    assertNull(done.headline)
    assertEquals(LocalAppReceipt(LocalAppKind.Menu, pkg), done.localApp)
  }

}
