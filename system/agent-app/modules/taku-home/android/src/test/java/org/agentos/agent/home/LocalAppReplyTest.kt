package org.agentos.agent.home

import java.io.File
import org.agentos.agent.home.assistant.LocalAppKind
import org.agentos.agent.home.assistant.LocalAppReceipt
import org.agentos.agent.home.assistant.LocalAppReply
import org.agentos.agent.home.assistant.localAppReply
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Agent UI's receipt cases (`src/model/localAppReply.cases.json`), which its own test runs too. */
class LocalAppReplyTest {
  private val shared: JSONObject by lazy {
    val start = File("").absoluteFile
    val file = generateSequence(start) { it.parentFile }
      .flatMap { sequenceOf(File(it, "src/model/localAppReply.cases.json"), File(it, "system/agent-app/src/model/localAppReply.cases.json")) }
      .firstOrNull { it.isFile } ?: error("localAppReply.cases.json not found above $start")
    JSONObject(file.readText())
  }

  private fun expected(expect: JSONObject) = LocalAppReply(expect.getString("text"), expect.optJSONObject("localApp")?.let {
    LocalAppReceipt(LocalAppKind.entries.single { kind -> kind.name.lowercase() == it.getString("kind") }, it.getString("packageName"))
  })

  @Test fun theSharedReceiptCases() {
    val cases = shared.getJSONArray("cases")
    for (i in 0 until cases.length()) {
      val case = cases.getJSONObject(i)
      assertEquals(case.getString("name"), expected(case.getJSONObject("expect")),
        localAppReply(case.getString("text"), case.getBoolean("active"), case.getBoolean("interrupted")))
    }
  }

  @Test fun anIncompleteReceiptIsHiddenOnlyWhileStreamingAndNeverNamesAnApp() {
    val sweeps = shared.getJSONArray("partialReceiptSweeps")
    for (i in 0 until sweeps.length()) {
      val sweep = sweeps.getJSONObject(i)
      val before = sweep.getString("before")
      val receipt = sweep.getString("receipt")
      for (length in 1 until receipt.length) {
        val text = before + receipt.take(length)
        assertEquals("${sweep.getString("name")} at $length", LocalAppReply(if (sweep.getBoolean("hidden")) before else text),
          localAppReply(text, sweep.getBoolean("active"), sweep.getBoolean("interrupted")))
      }
    }
  }
}
