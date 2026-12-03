package org.agentos.agent.home.steward

import org.agentos.agent.home.steward.StewardIslandPlan.AlertGate
import org.agentos.agent.home.steward.StewardIslandPlan.Attention
import org.agentos.agent.home.steward.StewardIslandPlan.Item
import org.agentos.agent.home.steward.StewardIslandPlan.Pending
import org.agentos.agent.home.steward.StewardIslandPlan.Session
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StewardIslandTest {
  private val now = 1_796_000_000_000L

  private fun waiting(id: String, attention: Attention = Attention.APPROVAL, updatedAt: Long = now - 1000) =
    Session("mbp", id, "Title $id", attention, "", updatedAt)

  private fun approval(id: String, approvalId: String = "appr-$id", failed: Boolean = false) =
    Pending(waiting(id, updatedAt = now).copy(summary = "Run npx prisma migrate dev", requestId = approvalId, approvalId = approvalId), failed)

  private fun plan(items: List<Item>, alert: Boolean = false) =
    StewardIslandPlan.plan(items, alert, StewardIslandPlan.MAX_LIFETIME_S)!!

  /**
   * The `taku.island.v2` rules SystemUI's parser applies (system/island IslandPayload.java, docs §5),
   * restated for the fields this app sends; it throws with the parser's error code.
   */
  private fun validate(payload: JSONObject) {
    fun fail(code: String): Nothing = throw AssertionError(code)
    fun keys(value: JSONObject, allowed: String) = value.keys().forEach { if (it !in allowed.split(" ")) fail("unknown_field:$it") }
    fun text(value: JSONObject, field: String, min: Int, max: Int, required: Boolean) {
      if (!value.has(field)) { if (required) fail("missing:$field"); return }
      val raw = value.get(field) as? String ?: fail("expected_string:$field")
      if (raw.codePointCount(0, raw.length) !in min..max) fail("text_length:$field")
    }
    fun key(value: String) { if (!Regex("[a-z][a-z0-9_]{0,31}").matches(value)) fail("invalid_key:$value") }
    val bytes = payload.toString().toByteArray(Charsets.UTF_8).size
    if (bytes > 8192) fail("payload_too_large")
    var depth = 0
    var deepest = 0
    for (c in payload.toString()) { if (c == '{' || c == '[') deepest = maxOf(deepest, ++depth) else if (c == '}' || c == ']') depth-- }
    if (deepest > 8) fail("too_deep")
    keys(payload, "version compact expanded tap cardPosition alert timeoutS staleAfterS")
    assertEquals(2, payload.getInt("version"))
    assertFalse("Taku format takes no category", payload.has("category"))
    val compact = payload.getJSONObject("compact")
    keys(compact, "a b")
    val a = compact.getJSONObject("a")
    keys(a, "type pic animate progress tint contentDescription")
    assertEquals("icon", a.getString("type"))
    key(a.getString("pic"))
    text(a, "contentDescription", 0, 80, false)
    val b = compact.getJSONObject("b")
    keys(b, "type text emphasis")
    assertEquals("text", b.getString("type"))
    text(b, "text", 1, 16, true)
    if (b.has("emphasis") && b.getString("emphasis") !in listOf("normal", "accent", "muted")) fail("invalid_enum")
    val expanded = payload.getJSONObject("expanded")
    keys(expanded, "template title body pic steps progress highlight actions primaryAction tapAction accentColor backgroundColor assistant content")
    assertEquals("basic", expanded.getString("template"))
    text(expanded, "title", 1, 80, true)
    text(expanded, "body", 0, 2000, false)
    if (expanded.has("pic")) key(expanded.getString("pic"))
    assertFalse(expanded.has("steps"))
    val actions = expanded.getJSONArray("actions").let { list -> (0 until list.length()).map { list.getString(it) } }
    if (actions.size > 32) fail("too_many_actions")
    if (actions.toSet().size != actions.size) fail("duplicate_action")
    actions.forEach(::key)
    if (expanded.has("primaryAction") && expanded.getString("primaryAction") !in actions) fail("missing_primary_action")
    key(expanded.getString("tapAction"))
    assertFalse(expanded.has("backgroundColor"))
    val accent = expanded.getString("accentColor")
    if (!Regex("#[0-9A-Fa-f]{6}").matches(accent)) fail("invalid_color")
    if (StewardIslandPlan.contrast(accent, StewardIslandPlan.DEFAULT_BACKGROUND) < 4.5) fail("low_contrast")
    assertTrue(payload.getString("tap") in listOf("expand", "open"))
    assertTrue(payload.getString("cardPosition") in listOf("cover", "below"))
    assertTrue(payload.get("alert") is Boolean)
    assertTrue(payload.getInt("timeoutS") in 1..43200)
  }

  @Test fun runningAndUnknownStatesNeverProduceAnIsland() {
    val inactive = """{"synced":{"mbp":1},"sessions":[
      {"computerId":"mbp","sessionId":"running","status":"running","attention":"approval"},
      {"computerId":"mbp","sessionId":"idle","status":"idle"},
      {"computerId":"mbp","sessionId":"unknown","status":"needs_you"},
      {"computerId":"","sessionId":"invalid","status":"needs_you","attention":"approval"}
    ]}"""
    val sessions = StewardIslandPlan.parseSessions(inactive)
    val items = StewardIslandPlan.merge(sessions, StewardIslandPlan.parseSynced(inactive), emptyMap(), now)
    assertNull(StewardIslandPlan.plan(items, alert = false, timeoutS = 3600))
    val active = StewardIslandPlan.parseSessions("""{"sessions":[
      {"computerId":"mbp","sessionId":"a","title":"Fix charts","status":"needs_you","attention":"question","summary":"A or B?","updatedAt":7}
    ]}""")
    assertEquals(listOf(Session("mbp", "a", "Fix charts", Attention.QUESTION, "A or B?", 7)), active)
  }

  @Test fun anApprovalUsesTheSessionTitleAndTheCommandWithApproveOncePrimary() {
    val row = waiting("a").copy(title = "Add migration for refunds", summary = "Approve migration")
    val island = plan(listOf(Item(row, approval("a"))), alert = true)
    validate(island.payload)
    val expanded = island.payload.getJSONObject("expanded")
    assertEquals("Add migration for refunds", expanded.getString("title"))
    assertEquals("Run npx prisma migrate dev", expanded.getString("body"))
    assertEquals(listOf("Open session", "Approve once"), island.buttons.map { it.label })
    assertEquals("approve_once", expanded.getString("primaryAction"))
    assertEquals("open_session", expanded.getString("tapAction"))
    assertEquals(StewardIslandPlan.Target.APPROVE_ONCE, island.buttons.last().target)
    assertTrue(island.payload.getBoolean("alert"))
  }

  @Test fun aQuestionOnlyOffersReplyAndTargetsTheShownSession() {
    val question = waiting("q", Attention.QUESTION, now).copy(title = "Refine usage charts", summary = "Use A or B?")
    val items = StewardIslandPlan.merge(listOf(waiting("a"), question), mapOf("mbp" to now), emptyMap(), now)
    val island = plan(items)
    validate(island.payload)
    val expanded = island.payload.getJSONObject("expanded")
    assertEquals("Refine usage charts", expanded.getString("title"))
    assertEquals("Use A or B?", expanded.getString("body"))
    assertEquals(listOf("Reply"), island.buttons.map { it.label })
    assertEquals("reply", expanded.getString("primaryAction"))
    assertEquals("reply", expanded.getString("tapAction"))
    assertEquals(StewardIslandPlan.Target.OPEN_SESSION, island.tap.target)
    assertEquals("q", island.lead.session.sessionId)
    assertEquals("2 needs", island.payload.getJSONObject("compact").getJSONObject("b").getString("text"))
  }

  @Test fun approvalsWithoutAnActionableIdOrAfterAnErrorOnlyOpenTheSession() {
    for (detail in listOf(null, approval("a", approvalId = ""), approval("a", failed = true))) {
      assertEquals(listOf("Open session"), plan(listOf(Item(waiting("a"), detail))).buttons.map { it.label })
    }
  }

  @Test fun anApprovalAlreadyWaitingCanUseTheActionFromTheSessionSnapshot() {
    val row = waiting("a").copy(summary = "npm test", requestId = "new-id", approvalId = "new-id")
    val old = mapOf(row.key to approval("a", approvalId = "old-id"))
    val items = StewardIslandPlan.merge(listOf(row), mapOf("mbp" to now), old, now)
    val island = plan(items)
    assertEquals("new-id", island.lead.approvalId)
    assertNull(island.lead.pending)
    assertEquals("npm test", island.payload.getJSONObject("expanded").getString("body"))
    assertEquals(listOf("Open session", "Approve once"), island.buttons.map { it.label })
  }

  @Test fun compactWordsFitTheIsland() {
    for (count in 1..20) {
      val items = (1..count).map { Item(waiting("a$it"), null) }
      val word = plan(items).payload.getJSONObject("compact").getJSONObject("b").getString("text")
      assertTrue(word.length <= StewardIslandPlan.COMPACT_LIMIT)
      if (count == 1) assertEquals("Approve", word)
      if (count > 9) assertEquals("9+ needs", word)
    }
    val reply = plan(listOf(Item(waiting("q", Attention.QUESTION), null)))
    assertEquals("Reply", reply.payload.getJSONObject("compact").getJSONObject("b").getString("text"))
  }

  @Test fun longAndWideTextFitsEveryPayloadLimit() {
    val wide = "🚀".repeat(3000)
    val escaped = "\u0000".repeat(3000)
    for (summary in listOf(wide, escaped, "x".repeat(5000))) {
      val row = waiting("a").copy(title = wide, summary = summary)
      val island = plan(listOf(Item(row, null)))
      validate(island.payload)
      assertTrue(island.title.endsWith("…"))
      assertTrue(island.text.codePointCount(0, island.text.length) <= 140)
    }
    assertEquals("ab…", StewardIslandPlan.clamp("abcdef", 3))
    assertEquals("🚀🚀…", StewardIslandPlan.clamp("🚀🚀🚀🚀", 3))
  }

  @Test fun warmOrangeClearsTheContrastRuleOnTheDefaultDarkMaterial() {
    assertEquals("#121212", StewardIslandPlan.DEFAULT_BACKGROUND)
    assertEquals(7.245, StewardIslandPlan.contrast(StewardIslandPlan.ACCENT, StewardIslandPlan.DEFAULT_BACKGROUND), 0.001)
    assertEquals(21.0, StewardIslandPlan.contrast("#000000", "#FFFFFF"), 0.001)
    validate(plan(listOf(Item(waiting("a"), approval("a")))).payload)
  }

  @Test fun theTwelveHourCapCountsFromTheStartOfTheRequestActivity() {
    assertEquals(43200, StewardIslandPlan.timeoutS(now, now))
    assertEquals(3600, StewardIslandPlan.timeoutS(now - 11 * 3_600_000L, now))
    assertEquals(1, StewardIslandPlan.timeoutS(now - StewardIslandPlan.MAX_LIFETIME_MS + 1, now))
    assertEquals(0, StewardIslandPlan.timeoutS(now - StewardIslandPlan.MAX_LIFETIME_MS, now))
    val items = listOf(Item(waiting("a"), null))
    assertNull(StewardIslandPlan.plan(items, alert = false, timeoutS = 0))
    assertEquals(3600, StewardIslandPlan.plan(items, alert = false, timeoutS = 3600)!!.payload.getInt("timeoutS"))
  }

  @Test fun nativeResolutionRetiresTheLastRequestBeforeTheListCatchesUp() {
    val sessions = StewardIslandPlan.Sessions()
    val first = waiting("a")
    sessions.sync(listOf(first))
    assertTrue(sessions.resolve(first.key))
    assertNull(StewardIslandPlan.plan(StewardIslandPlan.merge(sessions.waiting, null, emptyMap(), now), false, 3600))
    sessions.sync(listOf(first.copy(title = "Same request, renamed")))
    assertTrue(sessions.waiting.isEmpty())
    val next = first.copy(updatedAt = now + 2000)
    sessions.sync(listOf(next))
    assertEquals(next, sessions.waiting.single())
    assertEquals(setOf(next.key), sessions.sync(emptyList()))
    assertTrue(sessions.waiting.isEmpty())
  }

  @Test fun anEventCanLeadTheListButFallsOffWhenTheComputerCatchesUp() {
    val pending = mapOf("mbp/a" to approval("a"))
    fun merge(read: Map<String, Long>?, sessions: List<Session> = emptyList()) =
      StewardIslandPlan.merge(sessions, read, pending, now + 20_000)
    assertTrue(merge(null).single().canApprove)
    assertTrue(merge(mapOf("mbp" to now + 5000)).single().canApprove)
    assertTrue(merge(mapOf("mbp" to now + StewardIslandPlan.PENDING_GRACE_MS)).isEmpty())
    assertTrue(merge(emptyMap()).isEmpty())
    assertTrue(merge(mapOf("mbp" to now + 60_000), listOf(waiting("a"))).single().canApprove)
    assertNull(merge(mapOf("mbp" to now), listOf(waiting("a", Attention.QUESTION))).single().pending)
  }

  @Test fun theAlertRisesOnceForANewRequestAndRespectsTheCooldown() {
    val gate = AlertGate()
    // No requests: no alert.
    assertFalse(gate.update(emptySet(), usable = true, now = now))
    assertFalse(gate.alerting(now))
    // A new request: false → true once, held past SystemUI's 5-second window, then false again.
    assertTrue(gate.update(setOf("mbp/a"), usable = true, now = now))
    assertTrue(gate.alerting(now + 1000))
    assertTrue(gate.alerting(now + 5_500))
    assertFalse(gate.alerting(now + AlertGate.HOLD_MS))
    assertEquals(AlertGate.HOLD_MS - 1000, gate.holdLeft(now + 1000))
    assertNull(gate.holdLeft(now + AlertGate.HOLD_MS))
    assertTrue(gate.claimed("mbp/a", now + 1000))
    // The same request on later updates never rises again.
    assertFalse(gate.update(setOf("mbp/a"), usable = true, now = now + 10_000))
    assertFalse(gate.update(setOf("mbp/a"), usable = true, now = now + 60_000))
    // Another request inside the 30-second cooldown stays quiet (its own card keeps its heads-up).
    val gate2 = AlertGate()
    assertTrue(gate2.update(setOf("a"), usable = true, now = now))
    assertFalse(gate2.update(setOf("a", "b"), usable = true, now = now + 20_000))
    assertFalse(gate2.claimed("b", now + 20_000))
    assertFalse(gate2.alerting(now + 20_000))
    // After the cooldown a new one rises again.
    assertTrue(gate2.update(setOf("a", "b", "c"), usable = true, now = now + 31_000))
    assertTrue(gate2.claimed("c", now + 31_000))
    assertFalse(gate2.claimed("b", now + 31_000))
  }

  @Test fun aLockedPhoneNeverAlertsAndAnswersBringTheRequestBack() {
    val gate = AlertGate()
    assertFalse(gate.update(setOf("a"), usable = false, now = now))
    assertFalse(gate.claimed("a", now))
    // Unlocking later shows the island quietly: the request is no longer new.
    assertFalse(gate.update(setOf("a"), usable = true, now = now + 5000))
    // Answered, then the same session asks again: that is a new request.
    assertFalse(gate.update(emptySet(), usable = true, now = now + 10_000))
    assertTrue(gate.update(setOf("a"), usable = true, now = now + 20_000))
    // Everything idle, then a request inside the cooldown: SystemUI keeps the cooldown across a cancel, so do we.
    gate.reset()
    assertFalse(gate.update(setOf("b"), usable = true, now = now + 30_000))
    assertTrue(gate.update(setOf("b", "c"), usable = true, now = now + 51_000))
  }

  @Test fun thePayloadIsStableSoUnchangedUpdatesAreNotReposted() {
    val items = StewardIslandPlan.merge(listOf(waiting("a")), mapOf("mbp" to now), emptyMap(), now)
    assertEquals(plan(items).payload.toString(), plan(items).payload.toString())
    val parsed = JSONObject(plan(items).payload.toString())
    assertNotNull(parsed.optJSONObject("expanded"))
    assertTrue(parsed.getJSONObject("expanded").getJSONArray("actions") is JSONArray)
  }

  @Test fun providerDrivesIslandIconAndTintForPillAndExpandedCard() {
    val parsed = StewardIslandPlan.parseSessions("""{"sessions":[
      {"computerId":"mbp","sessionId":"c","provider":"codex","title":"Codex run","status":"needs_you","attention":"approval","updatedAt":10},
      {"computerId":"mbp","sessionId":"a","provider":"claude-code","title":"Claude run","status":"needs_you","attention":"question","updatedAt":20},
      {"computerId":"mbp","sessionId":"u","provider":"other","title":"Unknown run","status":"needs_you","attention":"approval","updatedAt":5}
    ]}""")
    assertEquals(listOf("codex", "claude", ""), parsed.map { it.provider })

    val codex = plan(listOf(Item(parsed[0], null)))
    validate(codex.payload)
    assertEquals(StewardIslandPlan.PIC_CODEX, codex.pic)
    val codexA = codex.payload.getJSONObject("compact").getJSONObject("a")
    assertEquals("codex", codexA.getString("pic"))
    assertTrue(codexA.getBoolean("tint"))
    assertFalse("monochrome Codex relies on tinted smallIcon in expanded card", codex.payload.getJSONObject("expanded").has("pic"))

    val claude = plan(listOf(Item(parsed[1], null)))
    validate(claude.payload)
    assertEquals(StewardIslandPlan.PIC_CLAUDE, claude.pic)
    val claudeA = claude.payload.getJSONObject("compact").getJSONObject("a")
    assertEquals("claude", claudeA.getString("pic"))
    assertFalse(claudeA.getBoolean("tint"))
    assertEquals("claude", claude.payload.getJSONObject("expanded").getString("pic"))

    val fallback = plan(listOf(Item(parsed[2], null)))
    validate(fallback.payload)
    assertEquals(StewardIslandPlan.PIC, fallback.pic)
    val fallbackA = fallback.payload.getJSONObject("compact").getJSONObject("a")
    assertEquals("steward", fallbackA.getString("pic"))
    assertTrue(fallbackA.getBoolean("tint"))
    assertFalse(fallback.payload.getJSONObject("expanded").has("pic"))

    // Pending event supplies the provider when the snapshot row does not have it yet.
    val fromPending = plan(listOf(Item(waiting("p"), approval("p").copy(session = approval("p").session.copy(provider = "claude")))))
    assertEquals(StewardIslandPlan.PIC_CLAUDE, fromPending.pic)
    assertEquals("claude", fromPending.payload.getJSONObject("expanded").getString("pic"))
  }
}
