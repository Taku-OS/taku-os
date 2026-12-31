package org.agentos.agent.home.feed

import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.home.ui.project
import org.agentos.agent.shared.nsh.NshProject
import org.agentos.agent.shared.nsh.NshReceipts
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Taku Assistant's side of the receipts: what it is told, and what it says to that. */
class SettlingGateway : ContentProvider() {
  val receipts = CopyOnWriteArrayList<JSONObject>()
  /** Null for a gateway that does not answer. */
  @Volatile var answer: (JSONObject) -> JSONObject? = { JSONObject().put("state", "applied").put("project", JSONObject.NULL) }
  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    val receipt = JSONObject(arg!!)
    val result = if (method == "genui/views/settle") answer(receipt) else JSONObject()
    if (method == "genui/views/settle" && result != null) receipts += receipt
    return Bundle().apply { if (result != null) putString("result", JSONObject().put("ok", true).put("result", result).toString()) }
  }
  fun told(event: String) = receipts.filter { it.getString("outcome") == event }
  override fun onCreate() = true
  override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
  override fun getType(uri: Uri): String? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
  override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}

/** Cards published with a brief: on the Feed at once, and with a body once the Agent has designed one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class FeedComposerTest {
  private val gateway = Robolectric.setupContentProvider(SettlingGateway::class.java, "org.agentos.assistant.agent-gateway")
  private val asked = CopyOnWriteArrayList<JSONObject>()
  private val made = AtomicInteger()
  @Volatile private var failure: String? = null
  /** Runs while the design of a card is being made. */
  @Volatile private var meanwhile: () -> Unit = {}
  @Volatile private var answer: (JSONObject) -> JSONObject = ::compiled
  @Volatile private var invitations = memory()
  private val id = "dining.calendar.1"

  private fun memory(on: Boolean = true, generation: Int = 1, vararg cards: JSONObject) = JSONObject().put("cards", JSONArray(cards.toList()))
    .put("retained", JSONArray(cards.map { it.getString("id") })).put("designs", JSONObject().put("on", on).put("generation", generation))

  private fun compiled(request: JSONObject) = made.incrementAndGet().let { n ->
    JSONObject().put("outcome", "compiled").put("accountGeneration", 3).put("publication", request.getString("publication"))
      .put("project", JSONObject().put("presentationRef", "feed:${request.getString("cardId")}").put("projectId", "card-1").put("projectRevision", n)
        .put("artifactKey", "art-$n").put("buildId", "bld-$n").put("design", request.getString("design")))
  }

  private fun feed() = FeedRepository(RuntimeEnvironment.getApplication(), emptyList(), composeBody = { request ->
    asked += request
    failure?.let { throw GatewayException(it, it) }
    meanwhile()
    answer(request)
  }) { invitations }

  private fun card(id: String = this.id, say: String = "Dinner at Nobu", brief: String = "A saved event.", from: String = "org.agentos.assistant") = JSONObject("""
    {"schema":"taku.feed-card/1","id":"$id","source":{"id":"agent","app":"Calendar","package":"$from"},"summary":"$say.","createdAt":7,
     "expiresAt":${System.currentTimeMillis() / 100_000 * 100_000 + 3_600_000},"pin":{"label":"Dinner","icon":{"kind":"pixel","glyph":"chat"}},
     "ui":{"catalog":"taku-nsh-1","brief":"$brief","designGeneration":1,"params":{"restaurant":"$say","days":[{"day":3,"selected":true}],
       "state":{"decisions":[{"decisionId":"d-1","decisionRevision":2}]}}},
     "actions":{"open-calendar":{"label":"View event","intent":{"type":"open-app","package":"com.google.android.calendar","uri":"content://com.android.calendar/events/42"}}}}
  """)

  private fun plain(id: String = this.id) = card(id, from = "org.agentos.memory").apply { put("ui", JSONObject().put("catalog", "taku-nsh-1").put("body", "summary").put("params", getJSONObject("ui").getJSONObject("params"))) }
  private fun FeedRepository.key() = card(id)?.project?.artifactKey

  private fun until(what: String, met: () -> Boolean) {
    val deadline = System.currentTimeMillis() + 5_000
    while (!met() && System.currentTimeMillis() < deadline) { Thread.sleep(5); shadowOf(Looper.getMainLooper()).idle() }
    assertTrue(what, met())
  }

  private fun pause() = repeat(20) { Thread.sleep(5); shadowOf(Looper.getMainLooper()).idle() }

  @Test fun aPublishedCardIsThereAtOnceAndGetsItsBodyLater() {
    val feed = feed()
    failure = "GATEWAY_UNAVAILABLE"
    val publication = feed.publishCard(card(), FeedOrigin.AGENT).getString("publication")
    until("asked") { asked.size == 1 }
    val bare = feed.card(id)!!
    assertEquals("Dinner at Nobu.", bare.summary)
    assertEquals(publication, bare.publication)
    assertNull(bare.project)
    assertTrue(bare.actions.getValue("open-calendar").intent is Intent.OpenApp)
    assertEquals(listOf(id), feed.state.value.cards.map { it.id })

    failure = null
    feed.onHomeResume()
    until("the phone is back") { feed.card(id)!!.project != null }
    val whole = feed.card(id)!!
    assertEquals("art-1", whole.project!!.artifactKey)
    assertEquals("Dinner at Nobu", JSONObject(whole.project!!.paramsJson).getString("restaurant"))
    assertFalse("the buttons are Home's", whole.project!!.paramsJson.contains("View event"))
    assertEquals("the design changed only the body", bare.json.toString(), whole.withBody(null).json.toString())
    until("Taku Assistant is told") { gateway.told("adopted").size == 1 }
    val told = gateway.told("adopted").single()
    assertEquals(listOf("bld-1", publication, 3L), listOf(told.getString("buildId"), told.getString("publication"), told.getLong("accountGeneration")))

    assertEquals("stored with the card", "art-1", feed().key())
  }

  @Test fun aDesignThatTakesItsTimeIsAskedForWhenItWasSaidTo() {
    val feed = feed()
    answer = { JSONObject().put("outcome", "waiting").put("code", "BUSY").put("retryAfterMs", 40) }
    val publication = feed.publishCard(card(), FeedOrigin.AGENT).getString("publication")
    for (times in 1..3) {
      until("asked $times") { asked.size == times }
      pause()
      assertEquals("not before it is due", times, asked.size)
      assertNull("the summary stands in", feed.key())
      if (times == 3) answer = ::compiled
      ShadowSystemClock.advanceBy(Duration.ofMillis(40))
    }
    until("made meanwhile") { feed.key() == "art-1" }
    assertEquals("the same question each time", 1, asked.map { it.toString() }.distinct().size)
    until("Taku Assistant is told") { gateway.told("adopted").size == 1 }
    assertEquals(listOf("bld-1", publication), gateway.told("adopted").single().let { listOf(it.getString("buildId"), it.getString("publication")) })
    ShadowSystemClock.advanceBy(Duration.ofMinutes(1))
    pause()
    assertEquals("and not asked for again", 4, asked.size)
  }

  @Test fun theDesignerIsToldTheShapeAndNotTheText() {
    val feed = feed()
    feed.publishCard(card(), FeedOrigin.AGENT)
    until("asked") { asked.size == 1 }
    val request = asked.single()
    assertEquals("""{"days":[{"day":"number","selected":"true or false"}],"restaurant":"text"}""", request.getJSONObject("data").toString())
    assertFalse(request.toString().contains("Nobu") || request.toString().contains("d-1") || request.has("actions"))
  }

  @Test fun publishedAgainForTheSamePurposeItKeepsItsBody() {
    val feed = feed()
    feed.publishCard(card(), FeedOrigin.AGENT)
    until("designed") { feed.card(id)!!.project != null }
    val second = feed.publishCard(card(say = "Dinner at Odette"), FeedOrigin.AGENT).getString("publication")
    assertEquals("art-1", feed.key())
    assertTrue(feed.card(id)!!.project!!.paramsJson.contains("Odette"))
    until("under its new publication") { gateway.told("adopted").any { it.getString("publication") == second && it.getString("buildId") == "bld-1" } }
    feed.publishCard(card(brief = "Another purpose."), FeedOrigin.AGENT)
    assertNull("a body is not kept for another purpose", feed.key())
    until("another design") { feed.key() == "art-2" }
    // An Agent that publishes what it read back, with another purpose, does not bring the old body along.
    feed.publishCard(JSONObject(feed.card(id)!!.json.toString()).apply { getJSONObject("ui").put("brief", "A third.") }, FeedOrigin.AGENT)
    assertNotEquals("art-2", feed.key())
  }

  @Test fun aBodyForAnEarlierPublicationIsNotShown() {
    val feed = feed()
    meanwhile = {
      meanwhile = {}
      feed.publishCard(card(say = "Dinner at Odette"), FeedOrigin.AGENT)
    }
    feed.publishCard(card(), FeedOrigin.AGENT)
    until("asked for the one that is shown") { feed.key() == "art-2" }
    assertEquals(feed.card(id)!!.publication, asked.last().getString("publication"))
    assertTrue(gateway.receipts.none { it.getString("buildId") == "bld-1" })
  }

  @Test fun whiteSpaceAroundTheBriefIsNoOtherDesign() {
    val feed = feed()
    feed.publishCard(card(brief = "A saved event."), FeedOrigin.AGENT)
    until("designed") { feed.key() == "art-1" }
    feed.publishCard(card(say = "Dinner at Odette", brief = "\\n A saved event. \\n"), FeedOrigin.AGENT)
    pause()
    assertEquals("art-1", feed.key())
    assertEquals(1, asked.size)
    feed.publishCard(card("dining.calendar.2", brief = "A saved event.\\n"), FeedOrigin.AGENT)
    until("asked") { asked.size == 2 }
    for (field in listOf("brief", "design")) assertEquals(field, asked[0].getString(field), asked[1].getString(field))
  }

  @Test fun aBodyTheCardDoesNotTakeDoesNotKeepTheOthersWaiting() {
    val feed = feed()
    val other = "dining.calendar.2"
    answer = { request -> compiled(request).apply { if (request.getString("cardId") == id) getJSONObject("project").put("design", "of something else") } }
    feed.publishCard(card().put("rank", 2.0), FeedOrigin.AGENT)
    until("asked") { asked.size == 1 }
    feed.publishCard(card(other).put("rank", 1.0), FeedOrigin.AGENT)
    until("the card after it has its turn") { feed.card(other)?.project != null }
    pause()
    assertEquals("asked once, and again only after a while", 1, asked.count { it.getString("cardId") == id })
    assertNull(feed.key())
    answer = ::compiled
    feed.onHomeResume()
    until("the next one fits") { feed.key() != null }
  }

  @Test fun theFeedSaysAsOfWhenItHoldsItsProjects() {
    val feed = feed()
    val before = feed.projects().getString("eventCursor")
    assertEquals(before, feed.projects().getString("eventCursor"))
    feed.publishCard(plain(), FeedOrigin.AGENT)
    val after = feed.projects().getString("eventCursor")
    assertNotEquals(before, after)
    assertEquals("the name of what was published last", feed.card(id)!!.publication, after)
  }

  @Test fun aRefusedBodyGivesWayOnlyToOneOfTheSameDesign() {
    val feed = feed()
    val receipts = NshReceipts.get(RuntimeEnvironment.getApplication())
    feed.publishCard(card(), FeedOrigin.AGENT)
    until("designed") { feed.key() == "art-1" }
    val body = feed.card(id)!!.project!!
    val stable = JSONObject(feed.card(id)!!.body.toString()).put("buildId", "bld-0").put("artifactKey", "art-0")
    gateway.answer = { JSONObject().put("state", "applied").put("project", if (it.getString("outcome") == "refused") stable else JSONObject.NULL) }
    receipts.send(NshReceipts.Event.REFUSED, body.copy(buildId = "bld-9", artifactKey = "art-9"))
    receipts.send(NshReceipts.Event.REFUSED, body.copy(publication = "another"))
    receipts.send(NshReceipts.Event.REFUSED, body)
    until("the version before it") { feed.key() == "art-0" }
    assertEquals(3, gateway.told("refused").size)

    answer = { JSONObject().put("outcome", "exhausted").put("code", "RUNTIME_ERROR") }
    stable.put("design", "").put("buildId", "bld-x")
    receipts.send(NshReceipts.Event.REFUSED, feed.card(id)!!.project!!)
    until("none, rather than one made for something else") { feed.key() == null }
    assertNotNull(feed.card(id)!!.actions["open-calendar"])
  }

  @Test fun aDesignThatIsSpentIsNotAskedForAgain() {
    val feed = feed()
    answer = { JSONObject().put("outcome", "exhausted").put("code", "COMPILE_FAILED") }
    feed.publishCard(card(), FeedOrigin.AGENT)
    until("asked") { asked.size == 1 }
    pause()
    feed.onHomeResume()
    pause()
    assertEquals(1, asked.size)
    answer = ::compiled
    feed.publishCard(card(brief = "Another purpose."), FeedOrigin.AGENT)
    until("another design") { feed.key() != null }
  }

  @Test fun anAdoptionNobodyHeardOfIsToldAfterARestart() {
    gateway.answer = { null }
    val feed = feed()
    feed.publishCard(card(), FeedOrigin.AGENT)
    until("designed") { feed.key() == "art-1" }
    pause()
    assertTrue(gateway.receipts.isEmpty())
    // Also when the process ended before the receipt was written: the card's own note is enough.
    RuntimeEnvironment.getApplication().getSharedPreferences("nsh-receipts", 0).edit().clear().commit()
    gateway.answer = { JSONObject().put("state", "applied").put("project", JSONObject.NULL) }
    feed()
    until("told") { gateway.told("adopted").isNotEmpty() }
    assertEquals("bld-1", gateway.told("adopted").first().getString("buildId"))
    pause()
    val before = gateway.receipts.size
    feed()
    pause()
    assertEquals("and that is settled", before, gateway.receipts.size)
  }

  @Test fun aBodyOfAnotherAccountIsTakenBack() {
    gateway.answer = { JSONObject().put("state", "superseded").put("project", JSONObject.NULL) }
    val feed = feed()
    feed.publishCard(card(), FeedOrigin.AGENT)
    until("told") { gateway.told("adopted").isNotEmpty() }
    until("taken back") { feed.key() == null }
  }

  @Test fun aRetractedCardDoesNotComeBackWithItsBody() {
    val feed = feed()
    meanwhile = { feed.retract(id, FeedOrigin.AGENT) }
    feed.publishCard(card(), FeedOrigin.AGENT)
    until("designed too late") { made.get() == 1 }
    pause()
    assertNull(feed.card(id))
    assertTrue(gateway.receipts.isEmpty())
  }

  @Test fun anInvitationKeepsItsBodyAndPublicationAcrossMemorysRefreshes() {
    val invited = "memory.invite.test.1"
    fun card(say: String) = card(invited, say, from = "org.agentos.memory")
    invitations = memory(cards = arrayOf(card("Dinner at Nobu")))
    val feed = feed()
    until("designed") { feed.card(invited)?.project != null }
    val first = feed.card(invited)!!.publication!!
    feed.onHomeResume()
    until("read again") { feed.card(invited)?.project?.artifactKey == "art-1" }
    assertEquals(1, asked.size)
    assertEquals("nothing changed", first, feed.card(invited)!!.publication)
    assertEquals("d-1", feed.card(invited)!!.state.getJSONArray("decisions").getJSONObject(0).getString("decisionId"))
    val project = feed.projects().getJSONArray("projects").getJSONObject(0)
    assertEquals(listOf("card-1", 1, "art-1"), listOf(project.getString("projectId"), project.getInt("projectRevision"), project.getString("artifactKey")))

    invitations = memory(cards = arrayOf(card("Lunch at Nobu")))
    feed.onHomeResume()
    until("the new time") { feed.card(invited)?.summary == "Lunch at Nobu." }
    val second = feed.card(invited)!!
    assertNotEquals(first, second.publication)
    assertEquals("the same design", "art-1", second.project!!.artifactKey)
    val restarted = feed()
    until("read after a restart") { restarted.card(invited) != null }
    assertFalse("no name is used twice", restarted.card(invited)!!.publication in setOf(first, second.publication))
  }

  @Test fun memorysSwitchStopsWhatIsQueuedAndWhatComesBackLate() {
    invitations = memory(on = false, generation = 2)
    val feed = feed()
    feed.publishCard(card(from = "org.agentos.memory"), FeedOrigin.AGENT)
    pause()
    assertTrue("a queued card is not designed once the switch is off", asked.isEmpty())

    invitations = memory(on = true, generation = 3)
    feed.onHomeResume()
    pause()
    assertTrue("nor one from before it was last turned", asked.isEmpty())

    invitations = memory(generation = 1)
    meanwhile = { invitations = memory(on = false, generation = 2) }
    feed.onHomeResume()
    until("asked") { asked.size == 1 }
    pause()
    assertNull("a design that comes back too late is dropped", feed.key())

    feed.publishCard(plain(), FeedOrigin.AGENT)
    feed.onHomeResume()
    pause()
    assertEquals("a card that wants no body costs nothing", 1, asked.size)
    assertNull(feed.key())
    assertNotNull(feed.card(id)!!.actions["open-calendar"])
  }
}
