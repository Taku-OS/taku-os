package org.agentos.agent.home.assistant

import android.content.Context
import android.content.Intent
import org.json.JSONObject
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
  /** Sessions accelerate any pending work on the cards they touched. */
  private val shaped = LinkedHashSet<String>()

  init {
    cards.listener = { _, said -> tell(said) }
  }

  /** A new card when [fresh] or when none is in view, else a change to the one that is. */
  fun write(request: String, fresh: Boolean): String = guarded {
    val current = if (fresh) null else current()
    val destination = if (repo.usesWebAuthor(current)) null else LiveCards.placementFor(request)
    if (current != null && destination != null && Regex("^(移到|移回|放到|放回|改成|换成|move to) *(feed|信息流|页面|单独一页|panel|面板)(卡片)?$", RegexOption.IGNORE_CASE).matches(request.trim())) {
      cards.panel(JSONObject().put("verb","place").put("id",current).put("placement",destination.wire), FeedOrigin.GUI)
      open(current)
      return@guarded "Moved the card to ${destination.wire}."
    }
    val id = cards.request(request, current, null, null, FeedOrigin.GUI).getString("id")
    shaped += id
    if (current == null || destination != null) open(id)
    "Making the card in ${repo.card(id)?.placement?.wire}. Inputs work on arrival. Presses wait for logic. Wait for the user."
  }

  private var removed: String? = null

  fun operation(verb: String, value: String, placement: String? = null): String = guarded {
    val id = when (verb) {
      "create" -> null
      "undo" -> removed ?: current() ?: throw SkydiveRejected(NONE)
      else -> current() ?: throw SkydiveRejected(NONE)
    }
    val p = JSONObject().put("verb",verb).put("id",id).put("placement",placement)
    when (verb) {
      "create","edit" -> p.put("request",value)
      "place" -> p.put("placement",value)
      "action" -> p.put("actionId",value)
    }
    val response = cards.panel(p,FeedOrigin.GUI)
    removed = if (verb == "remove") id else null
    if (verb == "create" || verb == "edit") {
      val next = response.getString("id")
      shaped += next
      if (repo.card(next)?.placement == CardPlacement.PAGE) open(next)
    }
    if ((verb == "place" || verb == "undo") && id != null) open(id)
    if (verb == "remove") open(HOME)
    response.toString()
  }

  fun undo(): String = guarded {
    if (removed != null) return@guarded operation("undo","")
    val id = current() ?: throw SkydiveRejected(NONE)
    cards.undo(id, FeedOrigin.GUI)
    "The panel is back to how it was before."
  }

  /** A model's close command navigates away. Only the owner's Remove operation changes visibility. */
  fun close(): String = guarded {
    open(HOME)
    "Returned home. All cards are saved."
  }

  fun done(): String = guarded {
    val id = current() ?: throw SkydiveRejected(NONE)
    repo.web.get(id)?.let { return@guarded it.optJSONObject("status")?.toString() ?: "pending" }
    cards.settle(listOf(id), FeedOrigin.GUI)
    "Attaching any pending logic now."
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

  /** Start any outstanding attachments before releasing the session. */
  fun shut() {
    cards.listener = null
    cards.settle(shaped, FeedOrigin.GUI)
    shaped.clear()
  }

  /** The card on the page in view, else the one the user pointed into. */
  private fun current(): String? {
    val live = repo.state.value.live
    shown()?.takeIf { repo.card(it) != null && repo.state.value.pages.any { page -> page.id == it } }?.let { return it }
    repo.web.selectedFeed()?.let { return it }
    val pointed = live.filterValues { it.selection != null }.keys
    if (pointed.isNotEmpty()) return pointed.singleOrNull()
    val visible = repo.web.visibleFeed()
    if (visible.isNotEmpty()) return visible.singleOrNull()
    return shaped.singleOrNull { repo.live(it)?.format == "taku-feed-1" && repo.card(it)?.placement == CardPlacement.FEED && !repo.isRemoved(it) }
  }


  private inline fun guarded(run: () -> String): String = try { run() } catch (refused: FeedException) {
    throw SkydiveRejected(when (refused.code) {
      "NOTHING_TO_UNDO" -> "there is nothing earlier to go back to"
      "BUSY" -> "the panel is still being written; ask again when it is there"
      else -> refused.message ?: refused.code
    })
  }

  internal companion object {
    const val HOME = "@home"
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
