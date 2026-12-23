package org.agentos.agent.home

import org.agentos.agent.home.feed.LiveStatus
import org.agentos.agent.home.ui.cards.CardPhase
import org.agentos.agent.home.ui.cards.CardStatus
import org.agentos.agent.home.ui.cards.CardStatusMemory
import org.agentos.agent.home.ui.cards.CardWords
import org.junit.Assert.*
import org.junit.Test

/** Which card the status capsule is about and what it says, from one feed state to the next. */
class CardStatusTest {
  private fun live(draft: Boolean = true, hasFormal: Boolean = false, writing: Boolean = false, finalizing: Boolean = false, failure: String? = null) =
    LiveStatus(draft, hasFormal, writing, finalizing, failure, null)
  private val formal = live(draft = false, hasFormal = true)
  private fun line(id: String?, live: Map<String, LiveStatus>, memory: CardStatusMemory) = CardStatus.line(id, live, memory) { "Title of $it" }

  @Test fun aCardGoesFromWritingToDraftToFinalisingToFinalised() {
    var memory = CardStatusMemory()
    fun step(status: LiveStatus): CardPhase? {
      val live = mapOf("a" to status)
      memory = memory.observe(live)
      return line("a", live, memory)?.phase
    }
    assertEquals(CardPhase.Writing, step(live(writing = true)))
    assertEquals(CardPhase.Draft, step(live()))
    assertEquals(CardPhase.Finalising, step(live(finalizing = true)))
    assertEquals(CardPhase.Finalised, step(formal))
    assertEquals("a", memory.finalised)
    // Whoever holds the memory clears the mark after two seconds; then a formal card says nothing.
    memory = memory.copy(finalised = null)
    assertNull(line("a", mapOf("a" to formal), memory))
    assertEquals(2_000L, CardStatus.FINALISED_MS)
  }

  @Test fun aQuestionSaysThatItIsOpeningAndThenWhyItDidNot() {
    val opening = mapOf("a" to formal.copy(opening = true, since = 5))
    var memory = CardStatusMemory().observe(mapOf("a" to formal)).observe(opening)
    line("a", opening, memory)!!.let { assertEquals(CardPhase.Opening, it.phase); assertTrue(it.busy); assertEquals("正在打开对话", CardWords.zh.phase(it)) }
    val not = mapOf("a" to formal.copy(notOpened = "助理暂时不可用"))
    memory = memory.observe(not)
    line("a", not, memory)!!.let { assertEquals(CardPhase.NotOpened, it.phase); assertEquals("助理暂时不可用", CardWords.zh.hint(it)) }
    assertNull(line("a", not, memory.copy(failed = null)))
    assertEquals("the same reason is said again after another try", "a", memory.copy(failed = null).observe(opening).observe(not).failed)
  }

  @Test fun discardingADraftOfAFormalCardIsNotFinalising() {
    val memory = CardStatusMemory().observe(mapOf("a" to live(hasFormal = true))).observe(mapOf("a" to formal))
    assertNull(memory.finalised)
    assertNull(line("a", mapOf("a" to formal), memory))
  }

  @Test fun aFailureIsSaidWithItsReasonAndThenTheCardIsADraftAgain() {
    val failed = mapOf("a" to live(failure = "the model did not answer"))
    var memory = CardStatusMemory().observe(mapOf("a" to live(finalizing = true))).observe(failed)
    val said = line("a", failed, memory)!!
    assertEquals(CardPhase.Failed, said.phase)
    assertEquals("the model did not answer", said.reason)
    assertEquals(CardWords.en.notFinalised, CardWords.en.phase(said.phase, said.draft))
    assertEquals("the model did not answer", CardWords.en.hint(said))
    memory = memory.copy(failed = null)
    assertEquals(CardPhase.Draft, line("a", failed, memory)!!.phase)
    assertNull(line("a", failed, memory)!!.reason)
  }

  @Test fun aRewriteOfAFormalCardThatFailedLeavesItUnchanged() {
    val failed = mapOf("a" to live(draft = false, hasFormal = true, failure = "no model"))
    val memory = CardStatusMemory().observe(mapOf("a" to live(draft = false, hasFormal = true, writing = true))).observe(failed)
    val said = line("a", failed, memory)!!
    assertEquals(CardWords.zh.notChanged, CardWords.zh.phase(said.phase, said.draft))
    assertNull("and says nothing once the failure has been said", line("a", failed, memory.copy(failed = null)))
  }

  @Test fun aCardOnItsOwnPageIsTheSubjectWhileItsPageIsSelected() {
    val live = mapOf("page" to live(), "feed" to live(writing = true))
    val memory = CardStatusMemory().observe(live)
    assertEquals("page", CardStatus.subject("page", onFeed = false, feed = listOf("feed"), live = live, memory = memory))
    assertNull("a formal card on its page has nothing to say",
      CardStatus.subject("page", onFeed = false, feed = emptyList(), live = mapOf("page" to formal), memory = CardStatusMemory()))
    assertNull("an app page has no card", CardStatus.subject(null, onFeed = false, feed = listOf("feed"), live = live, memory = memory))
  }

  @Test fun onTheFeedTheSubjectIsTheDraftThatChangedLast() {
    val first = mapOf("a" to live(), "b" to live())
    var memory = CardStatusMemory().observe(first)
    val second = first + ("a" to live(writing = true))
    memory = memory.observe(second)
    assertEquals("a", memory.recent)
    assertEquals("a", CardStatus.subject(null, onFeed = true, feed = listOf("b", "a"), live = second, memory = memory))
    val third = second + ("b" to live(finalizing = true))
    memory = memory.observe(third)
    assertEquals("b", CardStatus.subject(null, onFeed = true, feed = listOf("b", "a"), live = third, memory = memory))
  }

  @Test fun aCardThatIsNotOnTheFeedOrHasNothingToSayIsNotItsSubject() {
    val live = mapOf("page" to live(writing = true), "x" to formal, "d" to live())
    val memory = CardStatusMemory().observe(mapOf("d" to live(), "x" to formal)).observe(live)
    assertEquals("page", memory.recent)
    assertEquals("the first draft in the feed stands in", "d", CardStatus.subject(null, onFeed = true, feed = listOf("x", "d"), live = live, memory = memory))
    assertNull(CardStatus.subject(null, onFeed = true, feed = listOf("x"), live = live, memory = memory))
    val gone = memory.observe(mapOf("x" to formal))
    assertNull("a removed card is forgotten", gone.recent)
  }

  @Test fun theLineCarriesTheCardsTitle() {
    val live = mapOf("a" to live())
    assertEquals("Title of a", line("a", live, CardStatusMemory().observe(live))!!.title)
    assertNull(line(null, live, CardStatusMemory()))
    assertNull(line("missing", live, CardStatusMemory()))
  }

  @Test fun draftPagesAreRingsInThePageIndicator() {
    val live = mapOf("draft" to live(), "formal" to formal, "rewriting" to live(hasFormal = true, writing = true))
    assertEquals(setOf(2, 4), CardStatus.draftPages(listOf(null, null, "draft", "formal", "rewriting", "directory-panel"), live))
    assertEquals(emptySet<Int>(), CardStatus.draftPages(emptyList(), live))
  }

  @Test fun aCardWithoutItsOperationsSaysSoUntilRetried() {
    val stuck = mapOf("a" to formal.copy(failure = "not connected", retry = true, unattached = true))
    val memory = CardStatusMemory().observe(stuck).copy(failed = null)
    val said = line("a", stuck, memory)!!
    assertEquals(CardPhase.Failed, said.phase)
    assertEquals("not connected", said.reason)
    assertEquals(CardWords.zh.notFinalised, CardWords.zh.phase(said))
    assertEquals(CardStatus.RETRY_MS, CardStatus.failedMs(stuck["a"]))
    assertEquals(CardStatus.FAILED_MS, CardStatus.failedMs(formal))
  }

  @Test fun workSaysWhatItIsAboutAndSinceWhen() {
    val repairing = mapOf("a" to formal.copy(writing = true, note = "第 2 轮修正：按钮缺少操作", since = 5L))
    val said = line("a", repairing, CardStatusMemory().observe(repairing))!!
    assertTrue(said.busy)
    assertEquals("第 2 轮修正：按钮缺少操作", CardWords.zh.phase(said))
    assertEquals(5L, said.since)
    assertEquals("12 秒", CardWords.zh.elapsed(12))
  }
}
