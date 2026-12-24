package org.agentos.agent.home.ui.cards

import org.agentos.agent.home.feed.CardPlacement
import org.agentos.agent.home.feed.LiveStatus

/** What a person can do to a card by hand. Each is a repository operation an Agent has too. */
internal enum class CardAction { Remove, Unpin, PinToTop, AskTaku, Discard, Undo, Finalise, Retry, Change, MoveToPage, MoveToFeed }

/**
 * The long-press menu of one card: [leading] at the card's left edge (what takes it away), [actions] at its right
 * with the primary one last, [more] on a second row.
 */
internal data class CardMenuPlan(val leading: CardAction, val actions: List<CardAction>, val more: List<CardAction>)

/** Which actions a card gets. Decided by what the card can do now, never by a kind of card. */
internal object CardMenus {
  /** There is something to go back to: a rewrite on its way, an earlier draft, or the formal version behind the draft. */
  fun canUndo(writing: Boolean, drafts: Int, hasFormal: Boolean): Boolean = writing || drafts > 1 || drafts == 1 && hasFormal

  /** Finalising needs a draft that has been written and is not already being corrected. */
  fun canFinalise(live: LiveStatus?): Boolean = live != null && live.draft && !live.writing && !live.finalizing

  fun plan(live: LiveStatus?, canUndo: Boolean, fromPin: Boolean, placement: CardPlacement): CardMenuPlan =
    if (live?.draft == true) CardMenuPlan(
      leading = if (fromPin) CardAction.Unpin else CardAction.Discard,
      actions = listOfNotNull(CardAction.Undo.takeIf { canUndo }, CardAction.Finalise.takeIf { canFinalise(live) }),
      more = listOfNotNull(CardAction.Discard.takeIf { fromPin }, CardAction.Change),
    ) else CardMenuPlan(
      leading = if (fromPin) CardAction.Unpin else CardAction.Remove,
      actions = listOfNotNull(CardAction.PinToTop.takeIf { !fromPin }, CardAction.AskTaku, CardAction.Retry.takeIf { live?.retry == true }),
      more = listOf(CardAction.Change, if (placement == CardPlacement.PAGE) CardAction.MoveToFeed else CardAction.MoveToPage),
    )

  /** The status capsule opens onto the draft's own actions, in the menu's order of weight. Empty: nothing to open. */
  fun capsule(live: LiveStatus?, canUndo: Boolean): List<CardAction> =
    if (live?.retry == true) listOf(CardAction.Retry)
    else if (live?.draft != true) emptyList()
    else listOfNotNull(CardAction.Undo.takeIf { canUndo }, CardAction.Discard, CardAction.Finalise.takeIf { canFinalise(live) })
}
