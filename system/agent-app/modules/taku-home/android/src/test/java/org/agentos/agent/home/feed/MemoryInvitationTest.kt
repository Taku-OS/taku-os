package org.agentos.agent.home.feed

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.fail
import org.junit.Test

/** Schedule-conflict cards as Memory's FeedCards writes them must reach Home with their citations. */
class MemoryInvitationTest {
  private val id = "memory.invite.7"
  private val citations = """{"groupRevision":"g1","decisionCount":2,"decisions":[{"decisionId":"d1","decisionRevision":3}]}"""

  private fun card(ui: JSONObject) = JSONObject("""
    {"schema":"taku.feed-card/1","id":"$id","source":{"id":"agent","app":"Taku Memory","package":"org.agentos.memory"},
     "expiresAt":1797480000000,"summary":"Schedule conflict","pin":{"label":"Schedule conflict","icon":{"kind":"pixel","glyph":"chat"}},
     "ui":$ui,"actions":{"detail":{"label":"View plan","intent":{"type":"open-app","package":"org.agentos.memory","uri":"taku-memory://conflict/d1/3/detail"}}}}
  """)

  private fun ui(params: String, state: String? = null) = JSONObject("""
    {"catalog":"taku-nsh-1","project":{"projectId":"taku.memory.message","projectRevision":1,"artifactKey":"taku-memory-message-v2","params":$params}}
  """).apply { if (state != null) put("state", JSONObject(state)) }

  private fun rejects(input: JSONObject, retained: Set<String> = setOf(id)) {
    try { MemoryInvitation.parse(input, retained) } catch (_: Exception) { return }
    fail("accepted $input")
  }

  @Test fun citationsAreReadFromTheProjectsState() {
    val parsed = MemoryInvitation.parse(card(ui("""{"state":$citations}""")), setOf(id))
    assertEquals(listOf("d1" to 3L, "g1" to 2L), MemoryInvitation.references(parsed))
    val revised = MemoryInvitation.parse(card(ui("""{"state":${citations.replace("g1", "g2")}}""")), setOf(id))
    assertNotEquals(MemoryInvitation.references(parsed), MemoryInvitation.references(revised))
  }

  @Test fun citationsBesideTheProjectAreStillRead() {
    val parsed = MemoryInvitation.parse(card(ui("{}", state = citations)), setOf(id))
    assertEquals(listOf("d1" to 3L, "g1" to 2L), MemoryInvitation.references(parsed))
  }

  @Test fun aCardHomeCannotCheckAgainIsRefused() {
    val valid = card(ui("""{"state":$citations}"""))
    rejects(valid, retained = emptySet())
    rejects(card(ui("{}")))
    rejects(JSONObject(valid.toString()).apply { remove("expiresAt") })
    rejects(JSONObject(valid.toString()).put("id", "memory.nudge.7"), setOf("memory.nudge.7"))
    rejects(JSONObject(valid.toString()).apply { getJSONObject("source").put("package", "com.example") })
  }
}
