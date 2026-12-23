package org.agentos.agent.home.ui.cards

import android.content.Context
import android.util.Log
import org.json.JSONObject
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.agentos.agent.home.cards.LiveCards
import org.agentos.agent.home.feed.CardPlacement
import org.agentos.agent.home.feed.FeedException
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.feed.LiveStatus

/** The text prompt that is open: to change card [cardId], or to write a new one when it is null. */
internal data class CardPrompt(val cardId: String?, val title: String?)

/**
 * Shaping cards by hand: the home shell's state for it (the open prompt, the status capsule, what just happened)
 * and the operations behind the card menu. Every operation is the [LiveCards] or [FeedRepository] call that Taku
 * Live and Agents use; a refusal is said in [notice], never dropped.
 */
@Stable
internal class CardShaping(private val context: Context, private val repo: FeedRepository, private val scope: CoroutineScope) {
  var prompt by mutableStateOf<CardPrompt?>(null)
    private set
  var memory by mutableStateOf(CardStatusMemory())
    private set
  /** What went wrong with the last thing asked by hand, for a few seconds. */
  var notice by mutableStateOf<String?>(null)
    private set
  /** The card the status capsule is about, as the screen last worked it out. The aurora rests on it. */
  var focus by mutableStateOf<String?>(null)
  /** The status capsule is open on its actions. */
  var expanded by mutableStateOf(false)
  /** The card whose consent sheet is open: one at a time on the whole screen. */
  var consenting: String? = null
  /** A card made by hand on a page of its own that the pager has yet to turn to. */
  var reveal by mutableStateOf<String?>(null)

  private val words get() = CardWords.of(context)
  private val cards get() = LiveCards.get(context)
  /** A card asked for by hand whose first draft has not arrived. */
  private var awaited: String? = null
  private var finalisedJob: Job? = null
  private var failedJob: Job? = null
  private var noticeJob: Job? = null

  init {
    scope.launch { repo.state.collect { observe(it.live) } }
  }

  private fun observe(live: Map<String, LiveStatus>) {
    val before = memory
    val next = before.observe(live)
    memory = next
    if (next.finalised != null && next.finalised != before.finalised) finalisedJob = expire(finalisedJob, CardStatus.FINALISED_MS) {
      if (memory.finalised == next.finalised) memory = memory.copy(finalised = null)
    }
    if (next.failed != null && (next.failed != before.failed || live[next.failed]?.failure != before.last[next.failed]?.failure)) {
      failedJob = expire(failedJob, CardStatus.failedMs(live[next.failed])) { if (memory.failed == next.failed) memory = memory.copy(failed = null) }
    }
    // However it was asked for: by hand, by voice or by an Agent.
    if (before.last.any { (id, was) -> (was.writing || was.finalizing) && live[id]?.run { writing || finalizing } != true && repo.web.stopped(id) }) say(words.stopped)
    // A first draft that never arrives takes its card away with it, and the reason too: say at least that much.
    awaited?.let { id ->
      val status = live[id]
      if (status == null) { awaited = null; if (reveal == id) reveal = null; say(words.notWritten) } else if (!status.writing) awaited = null
    }
  }

  private fun expire(previous: Job?, afterMs: Long, clear: () -> Unit): Job {
    previous?.cancel()
    return scope.launch { delay(afterMs); clear() }
  }

  internal fun say(text: String) {
    notice = text
    noticeJob = expire(noticeJob, NOTICE_MS) { notice = null }
  }

  private inline fun <T> attempt(block: () -> T): T? = try {
    block()
  } catch (refused: FeedException) {
    Log.w(TAG, "${refused.code}: ${refused.message}")
    say(words.error(refused.code, refused.message))
    null
  }

  /** There is something to undo for [id]. */
  fun canUndo(id: String): Boolean = repo.live(id)?.let { CardMenus.canUndo(it.writing, it.versions.size, it.ready != null) } == true

  fun manageSources(id: String) {
    attempt { repo.web.call("feed/manageSources",JSONObject().put("id",id),origin=FeedOrigin.GUI) }
  }

  fun toggleSelection(id: String) {
    val selected = repo.web.selectedFeed() != id
    attempt {
      repo.web.call("feed/select",JSONObject().put("id",id).put("selected",selected),origin=FeedOrigin.GUI)
      say(if (selected) "已选中这张卡片" else "已取消选择")
    }
  }

  fun change(id: String) {
    expanded = false
    prompt = CardPrompt(id, repo.card(id)?.pin?.label?.takeIf(String::isNotBlank) ?: words.panel)
  }

  fun newPanel() {
    expanded = false
    prompt = CardPrompt(null, null)
  }

  fun closePrompt() { prompt = null }

  /**
   * Sends what was typed: a new card, or a change to the prompt's card. Returns null when it was taken (the prompt
   * closes), else why it was not, for the prompt to show.
   */
  fun submit(text: String): String? {
    val open = prompt ?: return null
    return try {
      val answer = cards.request(text, open.cardId, null, null, FeedOrigin.GUI)
      if (answer.optBoolean("created")) {
        val id = answer.getString("id")
        awaited = id
        // A new card is placed on a page of its own unless the request said otherwise: turn to it.
        if (repo.card(id)?.placement == CardPlacement.PAGE) reveal = id
      }
      prompt = null
      null
    } catch (refused: FeedException) {
      Log.w(TAG, "${refused.code}: ${refused.message}")
      words.error(refused.code, refused.message)
    }
  }

  fun retry(id: String) {
    expanded = false
    attempt { cards.retry(id, FeedOrigin.GUI) }
  }

  fun undo(id: String) {
    if (awaited == id) awaited = null
    attempt { cards.undo(id, FeedOrigin.GUI) }
  }

  fun discard(id: String) {
    if (awaited == id) awaited = null
    expanded = false
    attempt { cards.discard(id, FeedOrigin.GUI) }
  }

  fun finalize(id: String) {
    expanded = false
    attempt { cards.hydrate(id, FeedOrigin.GUI) }
  }

  fun place(id: String, placement: CardPlacement) {
    val moved = attempt { repo.livePlace(id, placement, FeedOrigin.GUI) } ?: return
    if (placement == CardPlacement.PAGE && moved.optString("placement") == CardPlacement.PAGE.wire) reveal = id
  }

  private companion object {
    const val TAG = "TakuHome"
    const val NOTICE_MS = 4_000L
  }
}
