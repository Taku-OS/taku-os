package org.agentos.agent.home

import org.agentos.agent.home.assistant.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TryOnToolTest {
  @Test fun semanticModesUseOneEnvelope() {
    fun parse(raw: String) = TryOnTool.parse(JSONObject(raw))
    assertEquals(TryOnMode.Choose, parse("""{"mode":"choose"}""")?.mode)
    assertEquals(true, parse("""{"mode":"character"}""")?.screen)
    assertEquals(OutfitTarget.Suit, parse("""{"mode":"outfit","target":"suit"}""")?.target)
    assertNull(parse("""{"mode":"meeting"}"""))
    assertNull(parse("""{"mode":"meeting","brief":"interview"}"""))
    assertNull(parse("""{"mode":"meeting","screen":true,"target":"jacket"}"""))
    for (bad in listOf("{}", """{"mode":"outfit","screen":false}""", """{"mode":"character","target":"shirt"}""",
      """{"mode":"meeting","target":"suit"}""", """{"mode":"meeting","apply":true}""",
      """{"mode":"outfit","invocationId":"old"}""", """{"mode":"choose","screen":true}""",
      """{"mode":"outfit","confirmed":true}""", """{"mode":"outfit","jpeg":"abc"}""")) {
      assertNull(bad, parse(bad))
    }
  }
}
