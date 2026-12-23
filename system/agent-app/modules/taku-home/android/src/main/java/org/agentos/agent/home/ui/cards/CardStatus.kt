package org.agentos.agent.home.ui.cards

import org.agentos.agent.home.feed.LiveStatus

/** What is happening to a card, as the status capsule names it. */
internal enum class CardPhase { Writing, Draft, Finalising, Finalised, Failed, Consent, Unavailable, Blocked, Opening, NotOpened }

/** One line of status: the phase and the card's title, with the [reason] when something came to nothing. */
internal data class CardStatusLine(val cardId: String, val phase: CardPhase, val title: String, val draft: Boolean, val reason: String? = null,
  /** What the work is about, and since when it has been going on (elapsed real time). */
  val note: String? = null, val since: Long? = null, val hasFormal: Boolean = true) {
  /** The AI is at work on the card. */
  val busy get() = phase == CardPhase.Writing || phase == CardPhase.Finalising || phase == CardPhase.Opening
}

/**
 * What the shell remembers between two feed states, so it can say what just happened: which live card changed last,
 * which one has just been finalised and which one has just failed. The two "just" marks are cleared by whoever holds
 * this, after [CardStatus.FINALISED_MS] and [CardStatus.FAILED_MS].
 */
internal data class CardStatusMemory(
  val last: Map<String, LiveStatus> = emptyMap(),
  val recent: String? = null,
  val finalised: String? = null,
  val failed: String? = null,
) {
  fun observe(live: Map<String, LiveStatus>): CardStatusMemory {
    if (live == last) return this
    var recent = recent?.takeIf { it in live }
    var finalised = finalised?.takeIf { live[it]?.draft == false }
    var failed = failed?.takeIf { live[it]?.run { failure != null || notOpened != null } == true }
    for ((id, status) in live) {
      val before = last[id]
      if (before == status) continue
      recent = id
      // Only a draft that was being corrected sets. Discarding a draft also returns to the formal card, unchanged.
      if (before != null && before.draft && before.finalizing && !status.draft) finalised = id
      if (status.failure != null && status.failure != before?.failure) failed = id
      if (status.notOpened != null && status.notOpened != before?.notOpened) failed = id
    }
    return CardStatusMemory(live, recent, finalised, failed)
  }
}

/** What stands in the place of a card nothing has been admitted for. It never shows the request, which would pass for content. */
internal data class CardAbsence(val title: String, val reason: String?, val actions: List<CardAction>)

internal object CardStatus {
  /** Only a job that is there counts as work, so a place nobody is working on says that nothing came of it. */
  fun absence(live: LiveStatus?, words: CardWords): CardAbsence =
    if (live?.writing == true || live?.finalizing == true) CardAbsence(words.writing,null,emptyList())
    else CardAbsence(words.notWritten,live?.failure,listOfNotNull(CardAction.Remove,CardAction.Retry.takeIf { live?.retry == true }))

  /** How long "Finalised" stays. */
  const val FINALISED_MS = 2_000L
  /** How long a failure is said before the capsule goes back to what the card is. */
  const val FAILED_MS = 6_000L
  /** The same with a retry in the capsule: long enough to read it and reach for it. The card's menu keeps the retry. */
  const val RETRY_MS = 30_000L
  /** A wait this long says how long it has been. */
  const val PATIENCE_MS = 3_000L

  fun failedMs(status: LiveStatus?) = if (status?.retry == true) RETRY_MS else FAILED_MS

  fun phase(id: String, status: LiveStatus?, memory: CardStatusMemory): CardPhase? = when {
    status == null -> null
    // What was just pressed is answered first.
    status.opening -> CardPhase.Opening
    memory.failed == id && status.notOpened != null -> CardPhase.NotOpened
    status.sourcePhase == "needsConsent" -> CardPhase.Consent
    status.sourcePhase == "blocked" -> CardPhase.Blocked
    status.sourcePhase == "unavailable" -> CardPhase.Unavailable
    status.writing -> CardPhase.Writing
    status.finalizing -> CardPhase.Finalising
    // Its operations do nothing until a retry, so this is not said once and forgotten.
    status.unattached -> CardPhase.Failed
    memory.failed == id && status.failure != null -> CardPhase.Failed
    memory.finalised == id && !status.draft -> CardPhase.Finalised
    status.draft -> CardPhase.Draft
    else -> null
  }

  /**
   * The card the capsule is about: the card whose page is showing; on the Feed the live card that changed last, if
   * it is there and has something to say, else the first draft in it. Elsewhere none.
   */
  fun subject(pageCard: String?, onFeed: Boolean, feed: List<String>, live: Map<String, LiveStatus>, memory: CardStatusMemory): String? {
    if (pageCard != null) return pageCard.takeIf { phase(it, live[it], memory) != null }
    if (!onFeed) return null
    memory.recent?.takeIf { it in feed && phase(it, live[it], memory) != null }?.let { return it }
    return feed.firstOrNull { phase(it, live[it], memory) != null }
  }

  fun line(subject: String?, live: Map<String, LiveStatus>, memory: CardStatusMemory, title: (String) -> String): CardStatusLine? {
    val id = subject ?: return null
    val status = live[id] ?: return null
    val phase = phase(id, status, memory) ?: return null
    return CardStatusLine(id, phase, title(id), status.draft || status.unattached, if (phase == CardPhase.NotOpened) status.notOpened else status.failure.takeIf { phase == CardPhase.Failed },
      status.note.takeUnless { status.opening }, status.since, status.hasFormal)
  }

  /** The pager pages whose card is a draft: drawn as rings in the page indicator. [pageCards] is the card id of each page, or null. */
  fun draftPages(pageCards: List<String?>, live: Map<String, LiveStatus>): Set<Int> =
    pageCards.indices.filterTo(LinkedHashSet()) { index -> pageCards[index]?.let { live[it]?.draft } == true }
}
