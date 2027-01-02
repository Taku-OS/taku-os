package org.agentos.agent.home.ui

import androidx.compose.animation.core.VectorConverter
import androidx.compose.ui.unit.IntOffset
import org.agentos.agent.home.feed.CardSpan
import org.agentos.agent.home.feed.FeedCard
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FeedMotionTest {
  private fun card(id: String, span: String = "full", surface: String = "card") = FeedCard.parse(JSONObject("""
    {"schema":"taku.feed-card/1","id":"$id","source":{"id":"agent","app":"Notes"},"summary":"$id",
     "layout":{"span":"$span","surface":"$surface"},"pin":{"label":"$id","icon":{"kind":"pixel","glyph":"chat"}},
     "ui":{"catalog":"taku-nsh-1","project":{"projectId":"taku.test","projectRevision":1,"artifactKey":"key"}}}
  """))

  @Test fun onlySquaresStandSideBySide() {
    val cards = listOf(card("a", "half"), card("b", "half", "control"), card("c", "half"), card("d", "half", "media"), card("e"))
    assertEquals(listOf("a", "b", "c|d", "e"), rows(cards).map { it.key })
    assertEquals(4, feedIndex(cards, "d"))
  }

  @Test fun aSquareFromAConnectorStandsBesideAnyOther() {
    val reminder = FeedCard.parse(JSONObject("""
      {"schema":"taku.feed-card/1","id":"rec.connector.gmail.646473819d1a75e989ac","source":{"id":"agent","app":"Gmail"},
       "summary":"Acme needs the revised quote today.","layout":{"span":"half","surface":"card"},
       "pin":{"label":"Gmail","icon":{"kind":"pixel","glyph":"bolt"}},
       "ui":{"catalog":"taku-nsh-1","project":{"projectId":"proj-1","projectRevision":1,"artifactKey":"art-proj-1"}},
       "actions":{"done":{"label":"Done","intent":{"type":"dismiss"}}}}
    """), forcedSource = "agent")
    assertEquals(CardSpan.HALF, reminder.span)
    val stored = FeedCard.parse(JSONObject(reminder.json.toString()), forcedSource = "agent", allowLegacyRead = true)
    assertEquals("as wide when Home reads it back", CardSpan.HALF, stored.span)
    assertEquals(listOf("a|${reminder.id}", "e"), rows(listOf(card("a", "half"), stored, card("e"))).map { it.key })
  }

  private val arrivals = FeedArrivals()
  private fun update(vararg cards: FeedCard, endReached: Boolean = true) = arrivals.update(rows(cards.toList()), endReached)

  @Test fun aCardIsNewOnceAndOnlyAboveOneThatWasThereWhileOlderOnesLoad() {
    update(card("a"), card("b"), endReached = false)
    assertFalse("the first page", arrivals.lands("a") || arrivals.opens("a"))
    update(card("new"), card("a"), card("b"), card("older"))
    assertFalse("a page loaded below", arrivals.lands("older") || arrivals.opens("older"))
    assertTrue(arrivals.lands("new") && arrivals.opens("new"))
    assertFalse("scrolled away and back", arrivals.lands("new") || arrivals.opens("new"))
  }

  @Test fun theFirstCardOfAnEmptyFeedIsNew() {
    update(endReached = false)
    update()
    update(card("first"))
    assertTrue(arrivals.lands("first") && arrivals.opens("first"))
  }

  @Test fun theFeedAsItIsStoredIsNotNew() {
    update(endReached = false)
    update(card("a", "half"), card("b"))
    assertFalse(arrivals.lands("a") || arrivals.lands("b") || arrivals.opens("a"))
  }

  @Test fun aSquareThatFillsARowIsNewAndTheOneBesideItIsNot() {
    update(card("old", "half"), card("b"))
    update(card("new", "half"), card("old", "half"), card("b"))
    assertTrue(arrivals.lands("new"))
    assertFalse(arrivals.lands("old"))
    assertFalse("the row was there", arrivals.opens("new|old"))
  }

  @Test fun rowsCloseRanksOnlyWhenOneHasGone() {
    update(card("a"), card("b"))
    update(card("new"), card("a"), card("b"))
    assertFalse(arrivals.rowsLeft)
    update(card("new"), card("b"))
    assertTrue(arrivals.rowsLeft)
    assertFalse("the row is only moved", arrivals.lands("b"))
  }

  @Test fun rowsThatMakeRoomGoAStepTooFarAndComeBackEitherWay() {
    val spec = MakeRoom(past = 4f).vectorize(IntOffset.VectorConverter)
    val still = IntOffset.VectorConverter.convertToVector(IntOffset.Zero)
    fun at(ms: Long, from: Int) = IntOffset.VectorConverter.convertFromVector(
      spec.getValueFromNanos(ms * 1_000_000, IntOffset.VectorConverter.convertToVector(IntOffset(0, from)), still, still)).y
    for (way in listOf(-1, 1)) {
      assertEquals(200 * way, at(0, 200 * way))
      assertEquals(-4 * way, at(265, 200 * way))
      assertEquals(0, at(340, 200 * way))
    }
    assertEquals(340_000_000L, spec.getDurationNanos(still, still, still))
  }
}
