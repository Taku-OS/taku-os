package org.agentos.agent.home.feed

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedPresentationTest {
  private fun card(id: String) = FeedCard.parse(JSONObject("""
    {"schema":"taku.feed-card/1","id":"$id","source":{"id":"agent","app":"Notes"},
     "summary":"A note","pin":{"label":"Note","icon":{"kind":"pixel","glyph":"chat"}},
     "ui":{"catalog":"taku-nsh-1","project":{"presentationRef":"feed:$id","projectId":"taku.test.$id","projectRevision":1,"artifactKey":"taku-test-v1"}}}
  """))

  @Test fun moreThanOneThousandDismissalsSurvivePersistenceWithoutResurrectingCards() {
    val cards = (0..1000).map { card("note-$it") }
    val initial = FeedPreferences(pins = listOf("note-0"), defaultsApplied = true)
    val removed = cards.fold(initial) { state, card -> state.removing(card.id) }
    val restored = FeedPreferences.parse(JSONObject(removed.json().toString()))
    assertEquals(1001, restored.removed.size)
    assertTrue(restored.pins.isEmpty())
    assertTrue(projectFeedCards(cards, restored, emptySet()).cards.isEmpty())
    assertEquals(listOf("note-0"), initial.pins)
  }

  @Test fun restoringOrRepublishingDuringRemovalProducesOneVisibleCard() {
    val card = card("note")
    val leaving = setOf(card.id)
    val removed = FeedPreferences().removing(card.id)
    val animated = projectFeedCards(listOf(card), removed, leaving)
    assertEquals(listOf(card), animated.cards)
    assertEquals(leaving, animated.leaving)
    // A delayed animation callback can outlive the authoritative restore/publish mutation.
    val restored = projectFeedCards(listOf(card), removed.copy(removed = emptySet()), leaving)
    assertEquals(listOf(card), restored.cards)
    assertTrue(restored.leaving.isEmpty())
  }

  @Test fun aRemovalItsPublisherHasNotReadIsNotUndoneByPublishingAgain() {
    fun publication(revision: Long) = card("note").apply { json.put("revision", revision) }
    val removed = FeedPreferences().removing("note")
    fun refused(current: FeedCard?, since: Long?) = try {
      assertTrue(removed.publishing(publication(9), current, since).removed.isEmpty())
      false
    } catch (e: FeedException) {
      assertEquals("CARD_REMOVED", e.code)
      true
    }
    assertTrue(refused(publication(4), since = 4))
    // A later publication reached the Feed without its publisher learning so, and was removed there.
    assertTrue(refused(publication(5), since = 4))
    // The publisher knows of the removal, or numbers nothing: publishing brings the card back.
    assertFalse(refused(publication(4), since = 9))
    assertFalse(refused(publication(4), since = null))
    assertFalse(refused(null, since = 4))
    // One that numbers nothing says itself whether it knows.
    assertEquals("CARD_REMOVED", assertThrows(FeedException::class.java) { removed.publishing(publication(9), publication(4), null, knowsOfRemoval = false) }.code)
    val present = FeedPreferences(pins = listOf("note"))
    assertEquals(present, present.publishing(publication(5), publication(4), 4))
  }

  @Test fun republishedPinnedAndRetractedCardsCannotRemainInTheRemovalAnimation() {
    val card = card("note")
    val prefs = FeedPreferences(pins = listOf(card.id))
    val pinned = projectFeedCards(listOf(card), prefs, setOf(card.id))
    assertEquals(listOf(card), pinned.pins)
    assertTrue(pinned.cards.isEmpty())
    assertTrue(pinned.leaving.isEmpty())
    val retracted = projectFeedCards(emptyList(), prefs.removing(card.id), setOf(card.id))
    assertTrue(retracted.cards.isEmpty())
    assertTrue(retracted.leaving.isEmpty())
  }
}
