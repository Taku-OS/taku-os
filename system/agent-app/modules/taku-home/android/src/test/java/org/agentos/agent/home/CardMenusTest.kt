package org.agentos.agent.home

import org.agentos.agent.home.feed.CardPlacement
import org.agentos.agent.home.feed.LiveStatus
import org.agentos.agent.home.ui.cards.CardAction.*
import org.agentos.agent.home.ui.cards.CardMenus
import org.agentos.agent.home.ui.cards.CardWords
import org.junit.Assert.*
import org.junit.Test

/** The one card menu: what it offers follows from what the card can do, not from a kind of card. */
class CardMenusTest {
  private fun live(draft: Boolean, hasFormal: Boolean = false, writing: Boolean = false, finalizing: Boolean = false) =
    LiveStatus(draft, hasFormal, writing, finalizing, null, null)

  @Test fun aCardThatIsNotLiveKeepsItsMenuAndGainsChangeAndMove() {
    val plan = CardMenus.plan(null, canUndo = false, fromPin = false, placement = CardPlacement.FEED)
    assertEquals(Remove, plan.leading)
    assertEquals(listOf(PinToTop, AskTaku), plan.actions)
    assertEquals(listOf(Change, MoveToPage), plan.more)
  }

  @Test fun aFormalLiveCardIsLikeAnyOtherCardAndMovesBackFromItsPage() {
    val plan = CardMenus.plan(live(draft = false, hasFormal = true), canUndo = false, fromPin = false, placement = CardPlacement.PAGE)
    assertEquals(Remove, plan.leading)
    assertEquals(listOf(PinToTop, AskTaku), plan.actions)
    assertEquals(listOf(Change, MoveToFeed), plan.more)
  }

  @Test fun aDraftIsDiscardedUndoneFinalisedAndChanged() {
    val plan = CardMenus.plan(live(draft = true, hasFormal = true), canUndo = true, fromPin = false, placement = CardPlacement.PAGE)
    assertEquals(Discard, plan.leading)
    assertEquals("the primary action comes last", listOf(Undo, Finalise), plan.actions)
    assertEquals(listOf(Change), plan.more)
  }

  @Test fun undoIsOfferedOnlyWhenThereIsSomethingToGoBackTo() {
    assertEquals(listOf(Finalise), CardMenus.plan(live(draft = true), canUndo = false, fromPin = false, placement = CardPlacement.FEED).actions)
    assertFalse("a first draft has nothing behind it", CardMenus.canUndo(writing = false, drafts = 1, hasFormal = false))
    assertTrue("a draft of a formal card goes back to it", CardMenus.canUndo(writing = false, drafts = 1, hasFormal = true))
    assertTrue(CardMenus.canUndo(writing = false, drafts = 2, hasFormal = false))
    assertTrue("a rewrite on its way can be dropped", CardMenus.canUndo(writing = true, drafts = 0, hasFormal = false))
  }

  @Test fun aDraftBeingWrittenOrFinalisedCannotBeFinalisedAgain() {
    assertEquals(listOf(Undo), CardMenus.plan(live(draft = true, writing = true), canUndo = true, fromPin = false, placement = CardPlacement.FEED).actions)
    assertEquals(emptyList<Any>(), CardMenus.plan(live(draft = true, finalizing = true), canUndo = false, fromPin = false, placement = CardPlacement.FEED).actions)
    assertFalse(CardMenus.canFinalise(live(draft = false, hasFormal = true)))
    assertFalse(CardMenus.canFinalise(null))
  }

  @Test fun fromItsPinACardIsUnpinnedAndADraftCanStillBeDiscarded() {
    val formal = CardMenus.plan(null, canUndo = false, fromPin = true, placement = CardPlacement.FEED)
    assertEquals(Unpin, formal.leading)
    assertEquals(listOf(AskTaku), formal.actions)
    val draft = CardMenus.plan(live(draft = true), canUndo = false, fromPin = true, placement = CardPlacement.FEED)
    assertEquals(Unpin, draft.leading)
    assertEquals(listOf(Discard, Change), draft.more)
  }

  @Test fun theStatusCapsuleOpensOntoTheDraftsOwnActions() {
    assertEquals(listOf(Undo, Discard, Finalise), CardMenus.capsule(live(draft = true, hasFormal = true), canUndo = true))
    assertEquals(listOf(Discard, Finalise), CardMenus.capsule(live(draft = true), canUndo = false))
    assertEquals(listOf(Undo, Discard), CardMenus.capsule(live(draft = true, writing = true), canUndo = true))
    assertEquals(emptyList<Any>(), CardMenus.capsule(live(draft = false, hasFormal = true), canUndo = false))
    assertEquals(emptyList<Any>(), CardMenus.capsule(null, canUndo = false))
  }

  @Test fun everyActionAndRefusalHasWordsInBothLanguages() {
    for (words in listOf(CardWords.en, CardWords.zh)) {
      assertEquals(values().size, values().map(words::action).toSet().size)
      assertTrue(words.promptTitle("Timer").contains("Timer"))
      assertEquals(words.promptNew, words.promptTitle(null))
      assertEquals(words.nothingToUndo, words.error("NOTHING_TO_UNDO", "there is nothing earlier to go back to"))
      assertTrue("the reason a model is unavailable is kept", words.error("MODEL_UNAVAILABLE", "no key").endsWith("no key"))
      assertTrue("an unknown refusal keeps its message", words.error("SOMETHING_NEW", "the message").contains("the message"))
      assertTrue(words.error("SOMETHING_NEW", null).contains("SOMETHING_NEW"))
    }
    assertSame(CardWords.zh, CardWords.of("zh"))
    assertSame(CardWords.en, CardWords.of("en"))
    assertSame(CardWords.en, CardWords.of("fr"))
    assertNotEquals(CardWords.en.finalise, CardWords.zh.finalise)
  }

  @Test fun whatFailedCanBeRetriedFromTheCapsuleAndTheMenu() {
    val failed = live(draft = false, hasFormal = true).copy(failure = "x", retry = true)
    assertEquals(listOf(Retry), CardMenus.capsule(failed, canUndo = true))
    assertTrue(Retry in CardMenus.plan(failed, canUndo = false, fromPin = false, placement = CardPlacement.FEED).actions)
  }
}
