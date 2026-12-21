package org.agentos.agent.home.assistant

import android.content.Context
import android.content.Intent
import org.agentos.agent.home.cards.LiveCards
import org.agentos.agent.home.feed.CardPlacement
import org.agentos.agent.home.feed.FeedException
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.panels.PanelNavigation
import org.agentos.live.skydive.HomeAsk
import org.agentos.live.skydive.SkydiveRejected

/**
 * `@taku panel`: shapes cards with the user by voice. Everything it does is an operation of [LiveCards] and the Feed
 * repository, the same ones the home screen and `feed/draft` use; this only decides which card the user's words are
 * about. That is the card whose page is on screen, else the card the user pointed into; with neither, a new one is
 * started on a page of its own and the phone goes there.
 *
 * [tell] gives the model a line about what came of a request or what the user did by hand.
 */
internal class TakuLivePanels(
  private val cards: LiveCards,
  private val repo: FeedRepository,
  private val tell: (String) -> Unit,
  /** Bring the page of this card to the front. */
  private val open: (String) -> Unit,
  /** The card whose page the user is looking at, or null. */
  private val shown: () -> String? = { PanelNavigation.state.value.let { now -> now.selectedPanelId?.takeIf { it in now.visible } } },
) {
  /** What this session shaped: finalised when it ends instead of after the wait. */
  private val shaped = LinkedHashSet<String>()

  init {
    cards.listener = { _, said -> tell(said) }
  }

  /** A new card when [fresh] or when none is in view, else a change to the one that is. */
  fun write(request: String, fresh: Boolean): String = guarded {
    val current = if (fresh) null else current()
    val result = cards.draft(request, current, if (current == null) CardPlacement.PAGE else null, null, FeedOrigin.GUI)
    val id = result.getString("id")
    shaped += id
    if (current == null) {
      open(id)
      "A new panel is being made on its own page of the home screen. It is a draft that works as soon as it is there, and it is " +
        "checked and finalised by itself a little after the last change. Wait for what the user says next."
    } else "The panel \"${title(id)}\" is being changed in place. Wait for what the user says next."
  }

  fun undo(): String = guarded {
    val id = current() ?: throw SkydiveRejected(NONE)
    cards.undo(id, FeedOrigin.GUI)
    "The panel is back to how it was before."
  }

  /** Removes the card in view: a draft that was never finalised is dropped, anything else leaves the Feed. */
  fun close(): String = guarded {
    val id = current() ?: throw SkydiveRejected(NONE)
    val title = title(id)
    if (repo.live(id)?.formal == null) cards.discard(id, FeedOrigin.GUI) else { cards.stop(id); repo.remove(id, FeedOrigin.GUI) }
    shaped -= id
    "The panel \"$title\" is removed."
  }

  /** Finalise now instead of after the wait. */
  fun done(): String = guarded {
    val id = current() ?: throw SkydiveRejected(NONE)
    if (repo.live(id)?.isDraft != true) return@guarded "The panel \"${title(id)}\" is finalised already. Nothing to do."
    cards.finalize(id, FeedOrigin.GUI)
    "The panel \"${title(id)}\" is being checked and finalised. It keeps working meanwhile. You will be told when it is done."
  }

  /** The order among the pages of placed cards, or null when [ask] is not about one of them. */
  fun reorder(ask: HomeAsk.Panel): String? {
    val pages = repo.state.value.pages
    fun find(title: String) = pages.singleOrNull { it.pin.label.equals(title.trim(), ignoreCase = true) } ?: pages.singleOrNull { it.pin.label.contains(title.trim(), ignoreCase = true) }
    val moved = find(ask.title) ?: return null
    val before = when {
      ask.first -> pages.first()
      ask.before != null -> find(ask.before) ?: throw SkydiveRejected("no panel is called \"${ask.before.take(40)}\". They are: ${pages.joinToString { it.pin.label }}")
      else -> null
    }
    if (before?.id == moved.id) return "The panel ${moved.pin.label} is already there."
    val rest = pages.map { it.id } - moved.id
    val at = before?.let { rest.indexOf(it.id) } ?: rest.size
    repo.orderPages(rest.take(at) + moved.id + rest.drop(at))
    return "The panel ${moved.pin.label} is now " + (before?.let { "before ${it.pin.label}." } ?: "the last one.")
  }

  /** The session is over. The cards stay; what is still a draft is finalised now. */
  fun shut() {
    cards.listener = null
    cards.settle(shaped.filter { repo.live(it)?.isDraft == true }, FeedOrigin.GUI)
    shaped.clear()
  }

  /** The card on the page in view, else the one the user pointed into. */
  private fun current(): String? {
    val live = repo.state.value.live
    return shown()?.takeIf { repo.card(it) != null && repo.state.value.pages.any { page -> page.id == it } }
      ?: live.entries.lastOrNull { it.value.selection != null }?.key
  }

  private fun title(id: String) = repo.card(id)?.pin?.label.orEmpty()

  private inline fun guarded(run: () -> String): String = try { run() } catch (refused: FeedException) {
    throw SkydiveRejected(when (refused.code) {
      "NOTHING_TO_UNDO" -> "there is nothing earlier to go back to"
      "BUSY" -> "the panel is still being written; ask again when it is there"
      else -> refused.message ?: refused.code
    })
  }

  internal companion object {
    const val NONE = "no panel is in view. The user opens its page or presses and holds a part of a card first, or asks for a new one"

    /** Opens the home screen on the page of [id]. */
    fun opener(context: Context): (String) -> Unit = { id ->
      runCatching {
        context.startActivity(
          Intent(PanelNavigation.ACTION_OPEN_PANEL).setClassName(context.packageName, "org.agentos.agent.home.HomeActivity")
            .putExtra(PanelNavigation.EXTRA_PANEL_ID, id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
      }
    }
  }
}
