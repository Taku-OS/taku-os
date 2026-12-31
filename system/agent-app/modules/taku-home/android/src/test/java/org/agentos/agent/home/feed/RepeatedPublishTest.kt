package org.agentos.agent.home.feed

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A publisher that does not know whether Home heard it says which publication it replaces and asks again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RepeatedPublishTest {
  private val id = "gate"

  private fun feed() = FeedRepository(RuntimeEnvironment.getApplication(), emptyList(), composeBody = { throw AssertionError("no design") })

  private fun card(build: String, say: String = build) = JSONObject("""
    {"schema":"taku.feed-card/1","id":"$id","source":{"id":"agent","app":"Taku"},"summary":"$say","createdAt":7,
     "pin":{"label":"Gate","icon":{"kind":"pixel","glyph":"plane"}},
     "ui":{"catalog":"taku-nsh-1","project":{"projectId":"plan","projectRevision":1,"artifactKey":"art-$build","buildId":"$build"}}}
  """)

  private fun FeedRepository.publish(build: String, replaces: String?, say: String = build, restores: Boolean = false) =
    publishCard(card(build, say), FeedOrigin.AGENT, replaces = replaces, restores = restores)
  private fun FeedRepository.head() = snapshot().getString("eventCursor")
  private fun refusal(publish: () -> Unit) = assertThrows(FeedException::class.java) { publish() }.code

  @Test fun theSameBuildAgainIsTheSamePublication() {
    val feed = feed()
    val first = feed.publish("one", "")
    val head = feed.head()
    assertTrue(first.similarTo(feed.publish("one", "", say = "told again")))
    assertEquals("no event", head, feed.head())
    assertEquals("one", feed.card(id)!!.summary)

    val second = feed.publish("two", first.getString("publication"))
    assertTrue(second.getBoolean("replaced"))
    val restarted = feed()
    assertTrue("also after a restart", second.similarTo(restarted.publish("two", first.getString("publication"))))
    assertEquals(second.getString("publication"), restarted.head())
  }

  @Test fun aLateBuildReplacesNothing() {
    val feed = feed()
    val first = feed.publish("one", "").getString("publication")
    val newer = feed.publishCard(card("two"), FeedOrigin.AGENT).getString("publication")
    val head = feed.head()
    for (replaces in listOf(first, "")) assertEquals("VERSION_CONFLICT", refusal { feed.publish("late", replaces) })
    assertEquals("VERSION_CONFLICT", refusal { feed.publish("one", "") })
    assertEquals(listOf(newer, head), listOf(feed.card(id)!!.publication, feed.head()))

    feed.retract(id, FeedOrigin.AGENT)
    assertEquals("a card that was withdrawn stays withdrawn", "VERSION_CONFLICT", refusal { feed.publish("late", newer) })
    assertNull(feed.card(id))
  }

  @Test fun aBuildThatIsToldAgainDoesNotBringARemovedCardBack() {
    val feed = feed()
    feed.publish("one", "")
    feed.remove(id, FeedOrigin.GUI)
    feed.publish("one", "")
    assertTrue(feed.isRemoved(id))
  }

  @Test fun aBuildSubmittedBeforeTheRemovalDoesNotBringTheCardBack() {
    val feed = feed()
    val first = feed.publish("one", "").getString("publication")
    feed.remove(id, FeedOrigin.GUI)
    val head = feed.head()
    for (repeated in 1..2) assertEquals("CARD_REMOVED", refusal { feed.publish("late", first) })
    val restarted = feed()
    assertEquals("CARD_REMOVED", refusal { restarted.publish("another", first) })
    assertTrue(feed.isRemoved(id) && restarted.isRemoved(id))
    assertEquals(listOf(first, head), listOf(restarted.card(id)!!.publication, restarted.head()))

    restarted.publish("next", first, restores = true)
    assertTrue("whoever knows of the removal can", !restarted.isRemoved(id))
  }

  @Test fun theSameBuildPublishedByAnotherIsNotTheOneThatWasSent() {
    val feed = feed()
    val first = feed.publish("one", "").getString("publication")
    assertEquals("", feed.card(id)!!.inPlaceOf)
    feed.publish("two", first)
    assertEquals(first, feed().card(id)!!.inPlaceOf)

    val copied = feed.card(id)!!.json.put("summary", "newer")
    val again = feed.publishCard(copied, FeedOrigin.AGENT).getString("publication")
    assertNull("what a publisher writes there says nothing", feed.card(id)!!.inPlaceOf)
    assertEquals("VERSION_CONFLICT", refusal { feed.publish("two", first) })
    assertEquals(listOf("newer", again), listOf(feed.card(id)!!.summary, feed.card(id)!!.publication))
  }

  /** Home adds to a card what it says of its publication, and reads back only what is within the limit with that. */
  @Test fun aCardIsWithinTheLimitAsItIsStored() {
    val limit = 256 * 1024
    val feed = feed()
    val first = feed.publish("one", "").getString("publication")
    val stored = feed.publish("two", first).let { feed.card(id)!!.json.toString().length }
    val second = feed.card(id)!!.publication!!
    val fitting = "x".repeat(limit - stored + "two".length)
    val head = feed.head()
    assertEquals("CARD_TOO_LARGE", refusal { feed.publish("six", second, say = fitting + "x") })
    assertEquals("nothing is stored of it", listOf(second, head), listOf(feed.card(id)!!.publication, feed.head()))
    assertEquals(second, feed().card(id)!!.publication)

    feed.publish("six", second, say = fitting)
    assertEquals(limit, feed.card(id)!!.json.toString().length)
    assertEquals(fitting, feed().card(id)!!.summary)
  }

  @Test fun everyOtherPublisherPublishesEachTime() {
    val feed = feed()
    val first = feed.publish("one", null).getString("publication")
    val second = feed.publish("one", null)
    assertTrue(second.getBoolean("replaced") && second.getString("publication") != first)
    val unnamed = card("one").apply { getJSONObject("ui").getJSONObject("project").remove("buildId") }
    assertEquals("INVALID_ARGUMENT", refusal { feed.publishCard(unnamed, FeedOrigin.AGENT, replaces = "") })
  }

  private fun JSONObject.similarTo(other: JSONObject) = listOf("id", "replaced", "publication").all { get(it) == other.get(it) }
}
