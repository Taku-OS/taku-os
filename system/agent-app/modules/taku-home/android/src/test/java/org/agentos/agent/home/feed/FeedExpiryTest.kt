package org.agentos.agent.home.feed

import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** A card leaves the screen when it ends, which is when `feed/list` leaves it out, and nothing is done with it after. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class FeedExpiryTest {
  private var now = 1_800_000_000_000L
  private val feed = FeedRepository(RuntimeEnvironment.getApplication(), emptyList(), composeBody = { throw AssertionError("no design") }, clock = { now })

  private fun publish(id: String, endsIn: Long?, pinned: Boolean = false) = feed.publishCard(JSONObject("""
    {"schema":"taku.feed-card/1","id":"$id","source":{"id":"agent","app":"Taku"},"summary":"$id","pinned":$pinned,
     "pin":{"label":"$id","icon":{"kind":"pixel","glyph":"plane"}},
     "actions":{"open":{"label":"Open","intent":{"type":"none"}}},
     "ui":{"catalog":"taku-nsh-1","body":"summary"}}
  """).apply { if (endsIn != null) put("expiresAt", now + endsIn) }, FeedOrigin.AGENT)

  /** Time goes by, for the clock and for whoever waits. */
  private fun pass(millis: Long) {
    now += millis
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis))
  }
  private fun shown() = feed.state.value.cards.map { it.id }.sorted()
  private fun pins() = feed.state.value.pins.map { it.id }
  private fun listed() = feed.snapshot().let { list -> (0 until list.getJSONArray("cards").length()).map { list.getJSONArray("cards").getJSONObject(it).getString("id") }.sorted() }
  private fun refusal(act: () -> Unit) = assertThrows(FeedException::class.java) { act() }.code

  @Test fun theScreenDropsACardWhenItEnds() {
    publish("stays", null)
    publish("soon", 30_000)
    publish("later", 60_000)
    val before = feed.state.value.revision
    pass(29_999)
    assertEquals(listOf("later", "soon", "stays"), shown())
    pass(1)
    assertEquals("without anything else happening", listOf("later", "stays"), shown())
    assertEquals("what the Agent reads is what the user sees", listed(), shown())
    assertTrue("a change like any other", feed.state.value.revision > before)
    pass(30_000)
    assertEquals("and the next one at its own time", listOf("stays"), shown())
  }

  @Test fun calendarMovesImmediatelyEvenIfTheAgentIsOffline() {
    val original = FeedCard.parse(JSONObject("""
      {"schema":"taku.feed-card/1","id":"rec.connector.google-calendar.test","source":{"id":"agent","app":"Calendar"},
       "displayTimeZone":"Asia/Shanghai","eventStartMillis":1798688340000,"summary":"Sync 11:39",
       "pin":{"label":"11:39","value":"11:39","icon":{"kind":"pixel","glyph":"bolt"}},
       "ui":{"catalog":"taku-nsh-1","project":{"projectId":"p","projectRevision":1,"artifactKey":"a"}}}
    """))
    val local = original.forDeviceZone(java.time.ZoneId.of("Europe/Paris"))
    assertTrue(local.summary.startsWith("Dec 31 04:39 · Europe/Paris"))
    assertTrue(local.summary.contains("[Asia/Shanghai] Sync 11:39"))
    assertEquals("Dec 31 04:39", local.pin.detail)
    assertEquals(null, local.pin.value)
    assertEquals("summary", local.json.getJSONObject("ui").getString("body"))
    assertNotNull(original.forDeviceZone(java.time.ZoneId.of("Asia/Shanghai")).body)
  }

  @Test fun aPinGoesWithItsCard() {
    publish("gate", 30_000, pinned = true)
    assertEquals(listOf("gate"), pins())
    pass(30_000)
    assertEquals(emptyList<String>(), pins())
    assertEquals(0, feed.snapshot().getJSONArray("pins").length())
  }

  @Test fun aCardPublishedAgainEndsWhenItSaysNow() {
    publish("gate", 60_000)
    publish("gate", 10_000)
    pass(10_000)
    assertEquals("earlier", emptyList<String>(), shown())

    publish("gate", 10_000)
    publish("gate", 60_000)
    pass(10_000)
    assertEquals("later", listOf("gate"), shown())
    publish("gate", null)
    pass(600_000)
    assertEquals("never", listOf("gate"), shown())
  }

  @Test fun nothingIsDoneWithACardThatHasEnded() {
    publish("gate", 30_000)
    // The wait is late, as it is after the phone slept: the screen still has the card.
    now += 30_000
    assertEquals(listOf("gate"), shown())
    assertEquals(emptyList<String>(), listed())
    assertEquals("CARD_EXPIRED", refusal { feed.pin("gate", FeedOrigin.GUI, 0) })
    assertEquals("CARD_EXPIRED", refusal { runBlocking { feed.acceptAction(FeedActionRequest.Declared("gate", "open", FeedSelectionValues.EMPTY, SeenCard.ANY), FeedOrigin.GUI) } })
    assertEquals("CARD_EXPIRED", refusal { runBlocking { feed.acceptAction(FeedActionRequest.AskAbout("gate"), FeedOrigin.GUI) } })
    assertEquals(emptyList<String>(), pins())
    assertNotNull("its publisher still reads and withdraws it", feed.card("gate"))

    feed.onHomeResume()
    assertEquals("Home looks again when it comes back", emptyList<String>(), shown())
    assertTrue(feed.retract("gate", FeedOrigin.AGENT).getBoolean("retracted"))
  }

  @Test fun aCardStaysUntilTheClockSaysItHasEnded() {
    publish("gate", 30_000)
    // The clock was set back while the wait ran on.
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30_000))
    assertEquals(listOf("gate"), shown())
    assertTrue(feed.pin("gate", FeedOrigin.GUI, 0).getBoolean("pinned"))
    pass(30_000)
    assertEquals(emptyList<String>(), pins())
  }
}
