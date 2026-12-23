package org.agentos.agent.home.feed

import android.content.Context
import android.os.CancellationSignal
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.agentos.agent.home.cards.CardState
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable

/** What the shell renders. [cards] excludes pinned, removed and leaving cards. */
data class FeedState(
  val cards: List<FeedCard> = emptyList(),
  val pins: List<FeedCard> = emptyList(),
  val leaving: Set<String> = emptySet(),
  /** Card body heights (dp) reported by React Native. */
  val heights: Map<String, Float> = emptyMap(),
  val loading: Boolean = false,
  val endReached: Boolean = false,
  val error: String? = null,
  val revision: Long = 0,
  /** Live cards by id: whether each is a draft, being written or being finalised. */
  val live: Map<String, LiveStatus> = emptyMap(),
  /** Cards placed on a page of their own, in page order. Never in [cards]. */
  val pages: List<FeedCard> = emptyList(),
) {
  /** Presentation-only invitation, shared by the GUI and Agent snapshot; never stored as a recommendation. */
  val emptyState: FeedWelcome? get() = if (cards.isEmpty() && pins.isEmpty() && !loading && endReached && error == null) FeedWelcome else null
}

object FeedWelcome {
  const val app = "Taku AI"
  const val title = "How can I help you?"
  const val message = "Ask a question, plan your day, or get something done with Taku."
  const val actionLabel = "Ask Taku"

  fun toJson() = JSONObject().put("type", "ask-taku").put("app", app).put("title", title).put("message", message)
    .put("action", JSONObject().put("label", actionLabel).put("uri", "content://org.agentos.agent.home-assistant")
      .put("method", "assistant/open").put("arg", JSONObject().put("mode", "text")))
}

/** Removal requested while the card may be on screen; the state is already committed while the UI animates. */
data class LeaveRequest(val cardId: String, val origin: FeedOrigin)

class FeedRepository internal constructor(
  private val context: Context, private val sources: List<FeedSource>,
  reviewDocument: (JSONObject) -> JSONObject = { WebPreview.review(context,it) },
  loadSources: () -> JSONArray = {
    org.agentos.agent.home.assistant.AgentGateway(context.contentResolver).call("sources/list").getJSONArray("sources")
  },
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val store = FeedStore(context)
  internal val web = WebCards(context,store,this,reviewDocument,loadSources) { webChanged() }
  // One monitor for the projection, revision checks, Feed commits and cursor waiters.
  @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
  private val lock = web as java.lang.Object
  internal fun usesWebAuthor(id: String?) = web.enabled && (id == null || id in web)
  private fun webChanged() {
    synchronized(lock) { revision++ }
    publish()
  }
  private var preferences: FeedPreferences
  private val published = LinkedHashMap<String, FeedCard>()
  private var eventHead: Long

  private val loaded = LinkedHashMap<String, FeedCard>()
  private val cursors = HashMap<String, String?>()
  private val exhausted = HashSet<String>()
  private val leaving = LinkedHashSet<String>()
  /** Cards written with the user, in the order they were first written. One shadows a published card of its id. */
  private val live = LinkedHashMap<String, LiveCard>()
  private var pageOrder: List<String> = emptyList()
  private class Held(val state: CardState, var revision: Long)
  /** The state of every card that has been looked at or changed since start. */
  private val states = HashMap<String, Held>()
  private var ticker: Job? = null
  private val heights = HashMap<String, Float>()
  private var loading = false
  /** Bumped by [reset]; a page load started under an older generation discards its result. */
  private var generation = 0L
  private var error: String? = null
  private var revision = 0L

  private val _state = MutableStateFlow(FeedState())
  val state: StateFlow<FeedState> = _state.asStateFlow()
  private val _leaves = MutableSharedFlow<LeaveRequest>(extraBufferCapacity = 16)
  val leaves: SharedFlow<LeaveRequest> = _leaves.asSharedFlow()
  private val _changes = MutableSharedFlow<String>(extraBufferCapacity = 64)
  /** Card ids whose JSON changed (for React Native `onCardChanged`). */
  val changes: SharedFlow<String> = _changes.asSharedFlow()
  private val _stateChanges = MutableSharedFlow<String>(extraBufferCapacity = 64)
  /** Card ids whose realised state changed (for React Native `onCardState`). */
  val stateChanges: SharedFlow<String> = _stateChanges.asSharedFlow()

  /** Set by the shell while a feed page is visible; committed removals then animate. */
  @Volatile var animator: ((String) -> Boolean)? = null

  init {
    try {
      preferences = store.restore(published)
      eventHead = store.head()
      // A live card that no longer reads is left in its row and out of the Feed, instead of taking the Feed with it.
      for ((id, json) in store.liveCards()) runCatching { store.readLive(id,json) }
        .onSuccess { live[id] = it }.onFailure { Log.e(TAG, "live card $id does not read", it) }
      val hidden = live.values.filter { it.webRow?.optBoolean("removed") == true }.map { it.id }
      if (hidden.isNotEmpty()) preferences = preferences.copy(removed=preferences.removed + hidden)
      pageOrder = store.pageOrder()
      if (sources.isEmpty()) {
        // Push-only live Feed: retire legacy sample preferences without touching published cards.
        fun retained(id: String) = id in published || id in live
        val next = preferences.copy(
          pins = preferences.pins.filter(::retained),
          removed = LinkedHashSet(preferences.removed.filter(::retained)), defaultsApplied = true,
        )
        store.applyDefaults(next)
        preferences = next
      }
    } catch (e: Exception) {
      store.close()
      if (e is FeedException) throw e
      throw FeedException("STATE_READ_FAILED", "Could not restore Feed state")
    }
    publish()
  }

  fun card(id: String): FeedCard? = synchronized(lock) { find(id) }

  private fun find(id: String): FeedCard? = live[id]?.takeIf { web.enabled || it.webRow == null }?.shown ?: published[id] ?: loaded[id]

  fun isRemoved(id: String): Boolean = synchronized(lock) { id in preferences.removed }

  fun height(id: String): Float? = synchronized(lock) { heights[id] }

  fun setHeight(id: String, dp: Float) {
    synchronized(lock) {
      if (heights[id] == dp) return
      heights[id] = dp
      revision++
    }
    publish()
  }

  fun snapshot(): JSONObject = synchronized(lock) {
    val s = computeState()
    JSONObject()
      .put("revision", revision)
      .put("cards", JSONArray(s.cards.map { summary(it) }))
      .put("pins", JSONArray(s.pins.map { summary(it) }))
      .put("pages", JSONArray(s.pages.map { summary(it) }))
      .put("emptyState", s.emptyState?.toJson() ?: JSONObject.NULL)
      .put("removed", JSONArray(preferences.removed.toList()))
      .put("loading", loading)
      .put("endReached", s.endReached)
      .put("error", error ?: JSONObject.NULL)
      .put("sources", JSONArray(sources.map { src ->
        JSONObject().put("id", src.id).put("exhausted", src.id in exhausted).put("cursor", cursors[src.id] ?: JSONObject.NULL)
      }))
      .put("eventCursor", FeedCursor(store.epoch, eventHead).toString())
  }

  private fun summary(card: FeedCard) = JSONObject()
    .put("id", card.id).put("app", card.app).put("source", card.sourceId)
    .put("span", card.span.name.lowercase()).put("surface", card.surface.name.lowercase())
    .put("rank", card.rank).put("summary", card.summary).put("pinned", card.id in preferences.pins)
    .put("pin", card.json.optJSONObject("pin"))
    .put("actions", JSONArray(card.actions.values.map { JSONObject().put("id", it.id).put("label", it.label) }))
    .put("placement", card.placement.wire)
    .also { o -> live[card.id]?.let { o.put("status", it.phase) } }

  // ---- Paging ------------------------------------------------------------------------

  /**
   * Loads the next page from every non-exhausted source. Safe to call repeatedly. A page that
   * adds nothing visible (all its cards pinned or removed) continues to the next one, up to
   * [MAX_EMPTY_PAGES], so the feed never stops at only its pinned row (issue #32 F2). [FeedState.loading]
   * stays true across those chained pages, so a caller waiting for idle sees the final result.
   */
  fun loadMore() {
    val gen: Long
    synchronized(lock) {
      if (loading || sources.all { it.id in exhausted }) return
      loading = true
      error = null
      gen = generation
    }
    publish()
    scope.launch { loadPages(gen) }
  }

  private fun loadPages(gen: Long) {
    var emptyPages = 0
    while (true) {
      try {
        val pending = synchronized(lock) {
          if (gen != generation) return
          sources.filter { it.id !in exhausted }.map { it to cursors[it.id] }
        }
        val pages = pending.map { (src, cursor) -> src to src.page(cursor) }
        synchronized(lock) {
          // reset() ran while this page was loading: its state is gone and it reloads itself.
          if (gen != generation) return
          for ((src, page) in pages) {
            for (card in page.cards) loaded.putIfAbsent(card.id, card)
            cursors[src.id] = page.next
            if (page.next == null) exhausted += src.id
          }
          if (!preferences.defaultsApplied) {
            val pins = preferences.pins.toMutableList()
            for (card in loaded.values) {
              if (card.pinnedByDefault && card.id !in pins && card.id !in preferences.removed) pins += card.id
            }
            val next = preferences.copy(pins = pins, defaultsApplied = true)
            store.applyDefaults(next)
            preferences = next
          }
        }
      } catch (e: Exception) {
        Log.e(TAG, "feed page failed", e)
        synchronized(lock) {
          if (gen != generation) return
          loading = false; error = (e as? FeedException)?.code ?: "SOURCE_FAILED"; revision++
        }
        publish()
        return
      }
      val again = synchronized(lock) {
        if (gen != generation) return
        val more = !sources.all { it.id in exhausted } && computeState().cards.isEmpty() && emptyPages < MAX_EMPTY_PAGES
        if (!more) loading = false
        revision++
        more
      }
      publish()
      if (!again) return
      emptyPages++
    }
  }

  fun ensureLoaded() {
    if (synchronized(lock) { loaded.isEmpty() && !loading }) loadMore()
  }

  /** Provider and Live share one route. Placement, pins and removal belong to the Feed. */
  internal fun webOperation(method: String, p: JSONObject, origin: FeedOrigin): JSONObject? {
    val id = p.optString("id")
    if (method in setOf("feed/webMode","feed/write","feed/review"))
      return web.call(method,p,origin=origin)
    if (method in setOf("feed/panel","feed/draft","feed/retry","feed/pin","feed/unpin") || id !in web) return null
    return when (method) {
      "feed/place" -> livePlace(id,CardPlacement.entries.single { it.wire == p.getString("placement") },origin,p.optString("base",""))
      "feed/remove" -> remove(id,origin,p.optString("base",""))
      "feed/restore" -> restore(id,origin,p.optString("base",""))
      "feed/undo" -> {
        checkBase(id,p.optString("base",""))
        // Nothing of a run is committed until it attaches: undoing it is stopping it.
        val uncommitted = web.run(id) != null && web.draft(id)?.let { it.revision == null } == true
        web.cancel(id)
        if (uncommitted) JSONObject().put("id",id).put("revision",web.get(id)?.optString("revision")).put("status","applied")
        else liveUndo(id,origin,p.optString("base",""))
      }
      "feed/get" -> web.call(method,p,origin=origin).put("pinned",synchronized(lock) { id in preferences.pins })
      else -> web.call(method,p,origin=origin)
    }
  }

  internal fun commitWebMode(enabled: Boolean, origin: FeedOrigin) {
    val detail = JSONObject().put("webMode",enabled)
    commit(FeedEvent.mutation(origin,FeedOperation.STATE,null,detail),cards=FeedCardWrite.WebMode(enabled))
  }

  /** Called under the same monitor as the revision check. No values or code in the event log. */
  internal fun commitWeb(row: JSONObject, operation: FeedOperation, origin: FeedOrigin) {
    check(Thread.holdsLock(lock))
    val id = row.getString("id")
    val runtimeOnly = operation == FeedOperation.STATE || operation == FeedOperation.ACTION
    var prefs: FeedPreferences? = null
    if (!runtimeOnly && operation != FeedOperation.FINALIZE) {
      if (operation != FeedOperation.UNDO) {
        val before = web.get(id)
        before?.remove("ledger")
        before?.remove("status")
        before?.remove("pending")
        before?.optJSONObject("previous")?.remove("previous")
        row.put("previous",before)
      }
      val hidden = row.optBoolean("removed")
      prefs = if (hidden) preferences.removing(id) else preferences.copy(removed = preferences.removed - id)
      row.put("removed",hidden).put("revision",java.util.UUID.randomUUID().toString()).remove("ledger")
      row.put("status",JSONObject().put("phase",if (operation == FeedOperation.DRAFT) WebCards.SUBMITTED else "unmounted"))
    }
    val documentWrite = if (row.remove("migrate") != true && runtimeOnly) null else {
      val document = JSONObject()
      row.keys().forEach { key ->
        if (key !in WebCards.RUNTIME && key !in setOf("state","stateRevision","status","ledger")) document.put(key,row.get(key))
      }
      val text = document.toString()
      if (text.toByteArray().size > 768*1024) throw FeedException("TOO_LARGE","卡片及历史记录过大")
      FeedCardWrite.Live(id,text)
    }
    val runtime = JSONObject()
    for (key in WebCards.RUNTIME) runtime.put(key,row.opt(key))
    val encoded = runtime.toString()
    if (encoded.toByteArray().size > 768*1024) throw FeedException("TOO_LARGE","待处理操作过多")
    val state = FeedCardWrite.State(id,row.getJSONObject("state").toString(),row.optLong("stateRevision"),encoded)
    val detail = JSONObject().put("placement",row.getString("placement")).put("revision",row.getString("revision"))
    commit(FeedEvent.mutation(origin,operation,id,detail),prefs,documentWrite,state)
    live[id] = if (runtimeOnly) {
      val entry = live.getValue(id)
      val revision = entry.versions.lastOrNull() ?: checkNotNull(entry.ready)
      val current = LiveRevision(revision.card,emptyList(),webRow=row)
      if (entry.versions.isEmpty()) entry.copy(ready=current) else entry.copy(versions=entry.versions.dropLast(1)+current)
    } else LiveCard.web(row)
    if (runtimeOnly) _stateChanges.tryEmit(id)
    else if (operation == FeedOperation.DRAFT || operation == FeedOperation.FINALIZE) _changes.tryEmit(id)
  }

  private fun checkBase(id: String, base: String) {
    val row = live[id]?.webRow ?: return
    if (!web.enabled) throw FeedException("WEB_DISABLED","网页卡片已关闭")
    if (base.isNotEmpty() && row.getString("revision") != base) throw FeedException("CONFLICT","卡片已更改")
  }

  /** Serialize a common lifecycle change using the live revision's content format. */
  private fun persist(id: String, card: LiveCard?, op: FeedOperation, origin: FeedOrigin,
      prefs: FeedPreferences, detail: JSONObject = JSONObject()): JSONObject {
    val result = JSONObject().put("id",id)
    val source = card?.webRow
    if (source != null) {
      val row = JSONObject(source.toString())
      val current = live.getValue(id).webRow!!
      if (op == FeedOperation.UNDO) {
        if (sameDocument(current,row)) {
          for (key in listOf("state","stateRevision","deadlines","pending")) row.put(key,current.opt(key))
        }
        for (key in listOf("completed","lastEvent","shareDecision")) row.put(key,current.opt(key))
      }
      row.put("placement",card.shown.placement.wire).put("removed",id in prefs.removed)
      commitWeb(row,op,origin)
      result.put("revision",row.getString("revision")).put("placement",card.shown.placement.wire)
        .put("removed",id in prefs.removed).put("status","applied")
    } else {
      val write = card?.takeIf { it.stored }?.let { FeedCardWrite.Live(id,it.json().toString()) }
      commit(FeedEvent.mutation(origin,op,id,detail),prefs,write)
      if (card != null) live[id] = card
    }
    revision++
    return result
  }

  private fun sameDocument(a: JSONObject,b: JSONObject) = a.getJSONObject("card").toString() == b.getJSONObject("card").toString()

  /** Removes a card. If the shell is showing it, the card leaves with the dust animation first. */
  fun remove(id: String, origin: FeedOrigin, base: String = ""): JSONObject {
    val result: JSONObject
    val wasVisible: Boolean
    synchronized(lock) {
      checkBase(id,base)
      web.cancel(id)
      // A new card nothing has been written for yet leaves nothing to keep.
      if (id in web && live[id]?.stored == false) {
        live.remove(id)
        revision++
        publish()
        return JSONObject().put("id",id).put("removed",true).put("changed",true).put("animated",false)
      }
      if (id in preferences.removed) return JSONObject().put("id", id).put("removed", true).put("changed", false)
      if (find(id) == null) notFound(id)
      wasVisible = computeState().cards.any { it.id == id }
      val next = preferences.removing(id)
      result = persist(id,live[id],FeedOperation.REMOVE,origin,next)
    }
    if (result.has("revision")) runCatching {
      org.agentos.agent.home.widgets.HomeWidgetHost.get(context).releaseCardWidgets(id)
    }.onFailure { Log.w(TAG,"Widget release failed",it) }
    val animating = wasVisible && animator?.invoke(id) == true
    if (animating) {
      synchronized(lock) { if (id in preferences.removed) { leaving += id; revision++ } }
      _leaves.tryEmit(LeaveRequest(id, origin))
      scope.launch { delay(LEAVE_TIMEOUT_MS); commitLeave(id) }
    }
    publish()
    return result.put("removed",true).put("changed",true).put("animated",animating)
  }

  /** Called by the shell when the removal animation no longer needs the live card. */
  fun commitLeave(id: String) {
    synchronized(lock) { if (!leaving.remove(id)) return; revision++ }
    publish()
  }

  fun restore(id: String, origin: FeedOrigin, base: String = ""): JSONObject {
    val result: JSONObject
    synchronized(lock) {
      checkBase(id,base)
      if (id !in preferences.removed) {
        if (find(id) == null) notFound(id)
        return JSONObject().put("id", id).put("removed", false).put("changed", false)
      }
      val next = preferences.copy(removed = LinkedHashSet(preferences.removed).apply { remove(id) })
      result = persist(id,live[id],FeedOperation.RESTORE,origin,next)
      leaving.remove(id)
    }
    publish()
    return result.put("removed",false).put("changed",true)
  }

  /** Index addresses visible pins; unresolved stored pins retain their relative position. */
  fun pin(id: String, origin: FeedOrigin, index: Int? = null): JSONObject {
    val at: Int
    synchronized(lock) {
      if (find(id) == null) notFound(id)
      if (id in preferences.removed) throw FeedException("CARD_REMOVED", "restore $id before pinning it")
      val shown = shownPins()
      if (id in preferences.pins && index == null) return JSONObject().put("id", id).put("pinned", true).put("changed", false).put("index", shown.indexOf(id))
      val others = shown - id
      at = (index ?: 0).coerceIn(0, others.size)
      val pins = preferences.pins.toMutableList().apply { remove(id) }
      val anchor = others.getOrNull(at)
      pins.add(if (anchor != null) pins.indexOf(anchor) else pins.size, id)
      val next = preferences.copy(pins = pins)
      commit(FeedEvent.mutation(origin, FeedOperation.PIN, id, JSONObject().put("index", at)), next)
      revision++
    }
    publish()
    return JSONObject().put("id", id).put("pinned", true).put("changed", true).put("index", at)
  }

  fun unpin(id: String, origin: FeedOrigin): JSONObject {
    synchronized(lock) {
      if (id !in preferences.pins) {
        if (find(id) == null) notFound(id)
        return JSONObject().put("id", id).put("pinned", false).put("changed", false)
      }
      val next = preferences.copy(pins = preferences.pins.filterNot { it == id })
      commit(FeedEvent.mutation(origin, FeedOperation.UNPIN, id), next)
      revision++
    }
    publish()
    return JSONObject().put("id", id).put("pinned", false).put("changed", true)
  }

  /** Reorder the visible row, preserving unresolved stored pins. */
  fun reorderPins(ids: List<String>, origin: FeedOrigin): JSONObject {
    synchronized(lock) {
      val shown = shownPins()
      if (ids.size != shown.size || ids.toSet() != shown.toSet()) {
        throw FeedException("INVALID_ORDER", "ids must be a permutation of the current pins $shown")
      }
      val shownSet = shown.toHashSet()
      val order = ids.iterator()
      val next = preferences.copy(pins = preferences.pins.map { if (it in shownSet) order.next() else it })
      commit(FeedEvent.mutation(origin, FeedOperation.REORDER_PINS, null, JSONObject().put("ids", JSONArray(ids))), next)
      revision++
    }
    publish()
    return JSONObject().put("pins", JSONArray(ids))
  }

  /** Behaviour and a page of its own belong to live cards, which are stored apart: a build without them must still read every published card. */
  private fun requirePlain(card: FeedCard) {
    if (card.actions.values.any { it.intent is Intent.Local || it.intent is Intent.Task } || card.placement != CardPlacement.FEED) {
      throw FeedException("INVALID_CARD", "local and task actions and layout.placement belong to live cards: use feed/draft, or feed/finalize with the card")
    }
  }

  fun publishCard(cardJson: JSONObject, origin: FeedOrigin): JSONObject {
    val card = FeedCard.parse(cardJson, forcedSource = "agent")
    requirePlain(card)
    val replaced: Boolean
    synchronized(lock) {
      if (loaded.containsKey(card.id)) throw FeedException("ID_CONFLICT", "${card.id} belongs to source ${loaded[card.id]?.sourceId}")
      replaced = card.id in published
      val pins = if (card.pinnedByDefault && card.id !in preferences.pins) listOf(card.id) + preferences.pins else preferences.pins
      val next = preferences.copy(removed = LinkedHashSet(preferences.removed).apply { remove(card.id) }, pins = pins)
      commit(FeedEvent.mutation(origin, FeedOperation.PUBLISH, card.id), next, FeedCardWrite.Put(card))
      published[card.id] = card
      leaving.remove(card.id)
      revision++
    }
    _changes.tryEmit(card.id)
    publish()
    return JSONObject().put("id", card.id).put("replaced", replaced)
  }

  fun publishGeneratedCard(cardJson: JSONObject, id: String, origin: FeedOrigin): JSONObject {
    val candidate = FeedCard.parse(cardJson, forcedSource = "agent")
    requirePlain(candidate)
    synchronized(lock) {
      if (loading || !preferences.defaultsApplied || error != null) throw FeedException("FEED_UNAVAILABLE", "Feed sources are not ready")
      if (id in loaded || id in published || id in preferences.removed) throw FeedException("ID_CONFLICT", "Generated card identity is already in use")
      val now = System.currentTimeMillis()
      if (candidate.expired(now)) throw FeedException("INVALID_CARD", "Card has already expired")
      val maximum = (published.values.asSequence() + loaded.values.asSequence()).map { it.rank }.filter { it.isFinite() }.maxOrNull()
      val rank = maximum?.let(Math::nextUp) ?: 0.0
      if (!rank.isFinite()) throw FeedException("RANK_EXHAUSTED", "No finite insertion rank is available")
      candidate.json.put("id", id).put("rank", rank).put("createdAt", now).put("pinned", false)
      val card = candidate.copy(id = id, rank = rank, createdAt = now, pinnedByDefault = false)
      commit(FeedEvent.mutation(origin, FeedOperation.GENERATE, id), cards = FeedCardWrite.Put(card))
      published[id] = card
      revision++
    }
    _changes.tryEmit(id)
    publish()
    return JSONObject().put("id", id).put("replaced", false)
  }

  fun retract(id: String, origin: FeedOrigin): JSONObject {
    synchronized(lock) {
      if (id !in published) throw FeedException(if (loaded.containsKey(id)) "NOT_AGENT_CARD" else "NOT_FOUND",
        if (loaded.containsKey(id)) "$id is not an Agent card; use feed/remove" else "no card $id")
      val next = preferences.copy(pins = preferences.pins.filterNot { it == id })
      commit(FeedEvent.mutation(origin, FeedOperation.RETRACT, id), next, FeedCardWrite.Retract(id))
      published.remove(id)
      leaving.remove(id)
      revision++
    }
    publish()
    return JSONObject().put("id", id).put("retracted", true)
  }

  fun reset(origin: FeedOrigin): JSONObject {
    synchronized(lock) {
      val next = FeedPreferences(defaultsApplied = sources.isEmpty())
      commit(FeedEvent.mutation(origin, FeedOperation.RESET, null), next, FeedCardWrite.Reset)
      generation++
      published.clear(); loaded.clear(); cursors.clear(); exhausted.clear(); leaving.clear()
      live.clear(); web.reset(); states.clear(); pageOrder = emptyList()
      loading = false; error = null
      revision++
    }
    publish()
    loadMore()
    return JSONObject().put("reset", true)
  }


  // ---- Live cards ---------------------------------------------------------------------

  internal fun webIds() = synchronized(lock) { live.values.filter { it.webRow != null }.map { it.id } }

  /** The titles of the cards that can be changed by asking, by id, the newest first. */
  internal fun liveTitles(): Map<String,String> = synchronized(lock) {
    live.values.filter { (web.enabled || it.webRow == null) && it.id !in preferences.removed }.map { it.shown }
      .sortedByDescending { it.rank }.associate { it.id to it.pin.label }
  }

  internal fun live(id: String): LiveCard? = synchronized(lock) { live[id] }

  /** A new live card, on screen from the first word: [title] stands in until the first draft lands. Nothing is stored yet. */
  internal fun liveBegin(title: String, placement: CardPlacement, id: String = LiveCard.PREFIX + java.util.UUID.randomUUID().toString().take(8)): String {
    synchronized(lock) {
      val pending = LiveCard.pending(id, title.trim().ifEmpty { "…" }.take(40), placement, topRank(), System.currentTimeMillis())
      live[id] = LiveCard(id, pending = pending, writing = true)
      revision++
    }
    _changes.tryEmit(id)
    publish()
    return id
  }

  /** The size of a card still being written is known: it takes that much of a row. */
  internal fun livePending(id: String, span: CardSpan) {
    synchronized(lock) {
      val card = live[id]?.takeIf { !it.stored } ?: return
      live[id] = card.copy(pending = card.pending?.copy(span = span))
      revision++
    }
    publish()
  }

  /** The live card [id], making one of a published or source card first: what it is now becomes its ready version. */
  internal fun liveAdopt(id: String): LiveCard = synchronized(lock) {
    checkBase(id,"")
    live[id] ?: run {
      val card = find(id) ?: notFound(id)
      if (id in preferences.removed) throw FeedException("CARD_REMOVED", "restore $id before changing it")
      LiveCard(id, ready = LiveRevision(card, emptyList())).also { live[id] = it; revision++ }
    }
  }

  /** A rewrite of [id] is on its way, or is not any more. [failure] says why one came to nothing. */
  internal fun liveWriting(id: String, writing: Boolean, failure: String? = null) {
    synchronized(lock) {
      val card = live[id] ?: return
      // Preserve a failed first request with its explanation until dismissed or retried.
      if (!writing && !card.stored && failure == null) live.remove(id) else live[id] = card.copy(writing = writing, failure = if (writing) null else failure,
        // The size was chosen for a card that does not come. What is said instead takes the row.
        pending = card.pending?.let { if (writing) it else it.copy(span = CardSpan.FULL) })
      revision++
    }
    _changes.tryEmit(id)
    publish()
  }

  /** [content] ({summary, ui, actions}) becomes the next draft revision of [id]. */
  internal fun liveSkeleton(id: String, content: JSONObject, requests: List<String>, origin: FeedOrigin, skeleton: JSONObject? = null): JSONObject {
    val revisions: Int
    synchronized(lock) {
      val card = live[id] ?: throw FeedException("NOT_LIVE_CARD", "$id is not a live card")
      val base = card.shown
      val next = LiveCard.card(id, content, base.placement, base.rank, base.createdAt, base.json.optJSONObject("layout")?.optString("span", "full") ?: "full")
      val versions = (card.versions + LiveRevision(next, requests, skeleton)).takeLast(LiveCard.MOST)
      revisions = versions.size
      store(card.copy(versions = versions, pending = null, writing = false, issues = emptyList(), failure = null, selection = null, target = null),
        FeedEvent.mutation(origin, FeedOperation.DRAFT, id, JSONObject().put("revisions", revisions)))
    }
    shownChanged(id)
    return JSONObject().put("id", id).put("revisions", revisions)
  }

  /** One draft revision back. */
  internal fun liveUndo(id: String, origin: FeedOrigin, base: String = ""): JSONObject {
    val result = synchronized(lock) {
      checkBase(id,base)
      val card = live[id] ?: throw FeedException("NOT_LIVE_CARD","找不到卡片")
      if (card.versions.isEmpty() || card.versions.size == 1 && card.ready == null)
        throw FeedException("NOTHING_TO_UNDO","没有可撤销的更改")
      val next = card.copy(versions=card.versions.dropLast(1), issues=emptyList(), failure=null, selection=null, target=null)
      val prefs = when (next.webRow?.optBoolean("removed")) {
        true -> preferences.removing(id)
        false -> preferences.copy(removed=preferences.removed - id)
        null -> preferences
      }
      val detail = JSONObject().put("revisions",next.versions.size)
      val response = persist(id,next,FeedOperation.UNDO,origin,prefs,detail)
      if (id !in preferences.removed) leaving.remove(id)
      response.put("revisions",next.versions.size)
    }
    shownChanged(id)
    return result
  }

  /** Drops the draft. A card that was never finalised goes with it. */
  internal fun liveDiscard(id: String, origin: FeedOrigin): JSONObject {
    if (id in web) throw FeedException("INVALID_ARGUMENT","请使用 remove")
    val removed: Boolean
    synchronized(lock) {
      val card = live[id] ?: throw FeedException("NOT_LIVE_CARD", "$id is not a live card")
      removed = card.ready == null
      if (!removed && card.versions.isEmpty()) throw FeedException("NO_DRAFT", "$id has no draft")
      val event = FeedEvent.mutation(origin, FeedOperation.DISCARD, id, JSONObject().put("removed", removed))
      if (removed) {
        live.remove(id); states.remove(id)
        val next = preferences.copy(pins = preferences.pins.filterNot { it == id }, removed = LinkedHashSet(preferences.removed).apply { remove(id) })
        if (card.stored) commit(event, next, FeedCardWrite.Live(id, null)) else this.preferences = next
        revision++
      } else store(card.copy(versions = emptyList(), writing = false, attaching = false, issues = emptyList(), failure = null, selection = null, target = null), event)
    }
    shownChanged(id)
    return JSONObject().put("id", id).put("removed", removed)
  }

  /** A model is correcting [id], or has stopped. [failure] says why it came to nothing. */
  internal fun liveAttaching(id: String, attaching: Boolean, failure: String? = null) {
    synchronized(lock) {
      val card = live[id] ?: return
      live[id] = card.copy(attaching = attaching, failure = if (attaching) null else failure)
      revision++
    }
    _changes.tryEmit(id)
    publish()
  }

  /** Publish an independently usable prefix of the logic without adding an undo revision. */
  internal fun livePrefix(id: String, content: JSONObject, origin: FeedOrigin) {
    synchronized(lock) {
      val card = live.getValue(id)
      val base = card.shown
      val prefix = LiveCard.card(id, content, base.placement, base.rank, base.createdAt, base.json.getJSONObject("layout").getString("span"))
      val revision = LiveRevision(prefix, card.requests, card.skeleton)
      store(card.copy(versions = card.versions.dropLast(1) + revision),
        FeedEvent.mutation(origin, FeedOperation.DRAFT, id, JSONObject().put("partial", true)))
    }
    shownChanged(id)
  }

  /** [content] becomes the ready version of [id]; its versions are done with. */
  internal fun liveReady(id: String, content: JSONObject, origin: FeedOrigin): JSONObject {
    synchronized(lock) {
      val card = live[id] ?: throw FeedException("NOT_LIVE_CARD", "$id is not a live card")
      val base = card.shown
      val ready = LiveCard.card(id, content, base.placement, base.rank, base.createdAt, base.json.optJSONObject("layout")?.optString("span", "full") ?: "full")
      store(card.copy(ready = LiveRevision(ready, card.requests, card.skeleton), versions = emptyList(), pending = null, writing = false, attaching = false,
        issues = emptyList(), failure = null, selection = null, target = null), FeedEvent.mutation(origin, FeedOperation.FINALIZE, id))
    }
    shownChanged(id)
    return JSONObject().put("id", id).put("ready", true)
  }

  /** Moves a card between the stream and a page of its own. Any card can be placed; doing so makes it a live card. */
  internal fun livePlace(id: String, placement: CardPlacement, origin: FeedOrigin, base: String = ""): JSONObject {
    val result = synchronized(lock) {
      checkBase(id,base)
      val card = liveAdopt(id)
      if (card.shown.placement == placement)
        return JSONObject().put("id",id).put("placement",placement.wire).put("changed",false)
      fun moved(revision: LiveRevision): LiveRevision {
        val json = JSONObject(revision.card.json.toString())
        json.optJSONObject("layout")?.put("placement",placement.wire)
        return LiveRevision(revision.card.copy(placement=placement,json=json),revision.requests,revision.skeleton,revision.webRow)
      }
      val next = card.copy(ready=card.ready?.let(::moved),versions=card.versions.map(::moved),
        pending=card.pending?.let { moved(LiveRevision(it,emptyList())).card })
      persist(id,next,FeedOperation.PLACE,origin,preferences,JSONObject().put("placement",placement.wire))
    }
    _changes.tryEmit(id)
    publish()
    return result.put("placement",placement.wire).put("changed",true)
  }

  /** The pages of placed cards in this order; ids not named keep their place after them. */
  internal fun orderPages(ids: List<String>) {
    synchronized(lock) { store.setPageOrder(ids); pageOrder = ids; revision++ }
    publish()
  }

  /** What validation found in the version of [id] being shown, as its renderer reports it. */
  internal fun liveIssues(id: String, issues: List<String>) {
    synchronized(lock) { live[id]?.let { if (it.issues != issues) live[id] = it.copy(issues = issues) } }
  }

  /** The user pointed at an element of [id], or at nothing. */
  internal fun liveTarget(id: String, target: CardSelection?) {
    synchronized(lock) {
      val card = live[id] ?: return
      if (!card.needsLogic || card.target == target) return
      live[id] = card.copy(target = target)
      revision++
    }
    publish()
  }

  internal fun liveSelect(id: String, selection: CardSelection?) {
    synchronized(lock) {
      val card = live[id] ?: return
      if (card.selection == selection) return
      live[id] = card.copy(selection = selection)
      revision++
    }
    publish()
  }

  private fun store(card: LiveCard, event: FeedEvent) {
    if (card.webRow != null || live[card.id]?.webRow != null) throw FeedException("INVALID_ARGUMENT","请使用网页卡片接口")
    commit(event, cards = FeedCardWrite.Live(card.id, card.json().toString()))
    live[card.id] = card
    revision++
  }

  /** What [id] shows is another version now: its state is carried over to it, and both renderers are told. */
  private fun shownChanged(id: String) {
    synchronized(lock) {
      val held = states.remove(id)
      val card = find(id)
      if (held != null && card != null) {
        val now = System.currentTimeMillis()
        val authored = card.json.optJSONObject("ui")?.optJSONObject("state") ?: JSONObject()
        val next = Held(CardState(authored, held.state.saved(now), now), held.revision + 1)
        states[id] = next
        runCatching { store.commit(FeedEvent.mutation(FeedOrigin.GUI, FeedOperation.STATE, id, JSONObject().put("carried", true).put("stateRevision", next.revision)),
          cards = FeedCardWrite.State(id, next.state.saved(now).toString(), next.revision)) }.onSuccess { eventHead = it.sequence; lock.notifyAll() }
      }
    }
    _changes.tryEmit(id)
    stateChanged(id)
    publish()
  }

  /** Above everything in the stream: a card the user has just asked for is what they are looking at. */
  private fun topRank(): Double =
    (live.values.asSequence().map { it.shown.rank } + published.values.asSequence().map { it.rank } + loaded.values.asSequence().map { it.rank })
      .filter { it.isFinite() }.maxOrNull()?.let(Math::nextUp) ?: 0.0

  // ---- Card state ---------------------------------------------------------------------

  private fun held(card: FeedCard, now: Long): Held = states.getOrPut(card.id) {
    val saved = store.state(card.id)
    val authored = card.json.optJSONObject("ui")?.optJSONObject("state") ?: JSONObject()
    Held(CardState(authored, saved?.first?.let { runCatching { JSONObject(it) }.getOrNull() }, now), saved?.second ?: 0)
  }

  /** `{state, stateRevision}`: the realised state of [id], as its renderer and Agents read it. */
  fun cardState(id: String): JSONObject = synchronized(lock) {
    val card = find(id) ?: notFound(id)
    live[id]?.webRow?.let { return JSONObject().put("state",JSONObject(it.getJSONObject("state").toString()))
      .put("stateRevision",it.optLong("stateRevision")) }
    val now = System.currentTimeMillis()
    val held = held(card, now)
    if (held.state.nextTick(now) != null) tick()
    JSONObject().put("state", held.state.snapshot(now)).put("stateRevision", held.revision)
  }

  /** A bound control, or an Agent, wrote [path] of [id]. */
  fun cardInput(id: String, path: String, value: Any?, origin: FeedOrigin): JSONObject {
    val revision: Long
    synchronized(lock) {
      val card = find(id) ?: notFound(id)
      val now = System.currentTimeMillis()
      val held = held(card, now)
      val before = held.state.snapshot(now).toString()
      if (!held.state.input(path, value, now)) throw FeedException("READ_ONLY_STATE", "$path of $id cannot be written")
      if (held.state.snapshot(now).toString() == before) return JSONObject().put("stateRevision", held.revision).put("changed", false)
      held.revision++
      revision = held.revision
      commit(FeedEvent.mutation(origin, FeedOperation.STATE, id, JSONObject().put("path", path).put("stateRevision", revision)),
        cards = FeedCardWrite.State(id, held.state.saved(now).toString(), revision))
    }
    stateChanged(id)
    return JSONObject().put("stateRevision", revision).put("changed", true)
  }

  private fun stateChanged(id: String) {
    _stateChanges.tryEmit(id)
    tick()
  }

  /** While a timer runs somewhere, says so once a second. Nothing is written: a timer is kept as the time it ends. */
  private fun tick() {
    synchronized(lock) {
      if (ticker?.isActive == true) return
      ticker = scope.launch {
        while (true) {
          val now = System.currentTimeMillis()
          val running = synchronized(lock) { states.mapNotNull { (id, held) -> held.state.nextTick(now)?.let { id to it } } }
          if (running.isEmpty()) return@launch
          delay(running.minOf { it.second }.coerceIn(20, 1_000))
          running.forEach { _stateChanges.tryEmit(it.first) }
        }
      }
    }
  }

  internal fun acceptAction(request: FeedActionRequest, origin: FeedOrigin): AcceptedFeedAction = synchronized(lock) {
    val card = find(request.cardId) ?: notFound(request.cardId)
    val action: CardAction
    val values: FeedSelectionValues
    when (request) {
      is FeedActionRequest.Declared -> {
        action = card.actions[request.actionId]
          ?: throw FeedException("UNKNOWN_ACTION", "card ${card.id} has no action ${request.actionId}; known: ${card.actions.keys}")
        values = request.values
      }
      is FeedActionRequest.AskAbout -> {
        action = CardAction("ask-taku", "Ask Taku", Intent.AskTaku("About this ${card.app} card from my home feed: ${card.summary}\n\n"))
        values = FeedSelectionValues.EMPTY
      }
    }
    if (action.intent == Intent.ConfirmDiningShare) requireDiningShare(card)
    val event = FeedEvent.accepted(origin, card.id, action, values, request is FeedActionRequest.AskAbout)
    val local = action.intent as? Intent.Local
      ?: return@synchronized AcceptedFeedAction(card, action, values, commit(event))
    // The press and what it did to the card are one commit.
    val now = System.currentTimeMillis()
    val held = held(card, now)
    val changed = held.state.act(local.steps, now)
    if (changed) held.revision++
    val cursor = commit(event, also = FeedCardWrite.State(card.id, held.state.saved(now).toString(), held.revision))
    if (changed) stateChanged(card.id)
    AcceptedFeedAction(card, action, values, cursor, held.revision)
  }

  private fun requireDiningShare(card: FeedCard): Intent.ShareText {
    val share = card.actions["share"]?.intent as? Intent.ShareText
    if (card.actions[Intent.ConfirmDiningShare.ID]?.intent != Intent.ConfirmDiningShare || share == null ||
      card.id in preferences.removed || card.expired(System.currentTimeMillis())) {
      throw FeedException("CARD_CHANGED", "The reservation card has changed")
    }
    return share
  }

  internal fun recordDiningShareDecision(cardId: String, expected: Intent.ShareText, requested: FeedCursor, confirmed: Boolean) {
    synchronized(lock) {
      val card = find(cardId) ?: notFound(cardId)
      if (requireDiningShare(card) != expected)
        throw FeedException("CARD_CHANGED", "The reservation card has changed")
      if (!store.isDiningShareRequestPending(cardId, requested))
        throw FeedException("REQUEST_EXPIRED", "This share confirmation has already ended")
      commit(FeedEvent.diningShareResponse(cardId, requested, confirmed))
    }
  }

  internal fun recordDispatch(accepted: AcceptedFeedAction, origin: FeedOrigin): FeedCursor? {
    val event = FeedEvent.dispatched(origin, accepted) ?: return null
    return synchronized(lock) { commit(event) }
  }

  private fun commit(event: FeedEvent, preferences: FeedPreferences? = null, cards: FeedCardWrite? = null, also: FeedCardWrite? = null): FeedCursor {
    val requested = preferences ?: this.preferences
    val now = System.currentTimeMillis()
    val next = requested.copy(pins = requested.pins.filterNot { id ->
      val card = if (cards is FeedCardWrite.Put && cards.card.id == id) cards.card else find(id)
      card?.expired(now) == true
    })
    val cursor = store.commit(event, next, cards, also)
    this.preferences = next
    eventHead = cursor.sequence
    lock.notifyAll()
    return cursor
  }

  internal sealed interface EventRead {
    data class Event(val stored: StoredFeedEvent) : EventRead
    data class Checkpoint(val through: FeedCursor) : EventRead
    data object End : EventRead
  }

  internal fun openEventReader(request: FeedEventRequest): EventReader = synchronized(lock) {
    val through = FeedCursor(store.epoch, eventHead)
    val after = when (val start = request.start) {
      FeedStart.Beginning -> FeedCursor(store.epoch, 0)
      FeedStart.Now -> through
      is FeedStart.After -> start.cursor.also {
        if (it.epoch != store.epoch) throw FeedException("CURSOR_EPOCH_MISMATCH", "cursor belongs to a different Feed database")
        if (it.sequence > eventHead) throw FeedException("CURSOR_AHEAD", "cursor is ahead of committed Feed history")
      }
    }
    EventReader(request, after, through)
  }

  internal inner class EventReader(
    private val request: FeedEventRequest,
    after: FeedCursor,
    through: FeedCursor,
  ) : Closeable {
    val ready: JSONObject = JSONObject().put("type", "ready").put("schema", "taku.feed-event-stream/1")
      .put("after", after.toString()).put("through", through.toString()).put("follow", request.follow)
      .put("legacyImportedCount", store.legacyImportedCount).put("legacyHistoryMayBeIncomplete", store.legacyHistoryMayBeIncomplete)
      .put("leaseMillis", FeedEventStreams.LEASE_MILLIS)
    private var position = after.sequence
    private var highWater = through.sequence
    private var windowComplete = false
    private var batch: List<StoredFeedEvent> = emptyList()
    private var batchIndex = 0
    private val cancellation = CancellationSignal()
    @Volatile private var closed = false

    fun next(): EventRead {
      if (closed) return EventRead.End
      if (windowComplete) {
        if (!request.follow) return EventRead.End
        val deadline = SystemClock.elapsedRealtime() + 10_000
        synchronized(lock) {
          while (!closed && eventHead <= position) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0) return EventRead.Checkpoint(FeedCursor(store.epoch, position))
            lock.wait(remaining)
          }
          if (closed) return EventRead.End
          highWater = eventHead
        }
        windowComplete = false
      }
      if (batchIndex == batch.size) {
        batch = store.events(position, highWater, request.filter, cancellation)
        batchIndex = 0
      }
      if (batch.isEmpty()) {
        position = highWater
        windowComplete = true
        return EventRead.Checkpoint(FeedCursor(store.epoch, highWater))
      }
      val event = batch[batchIndex++]
      position = event.sequence
      return EventRead.Event(event)
    }

    fun chunk(event: StoredFeedEvent, offset: Long): ByteArray {
      if (closed) throw FeedException("STREAM_CLOSED", "Feed stream is closed")
      return store.chunk(event.sequence, offset, cancellation)
    }

    override fun close() {
      closed = true
      cancellation.cancel()
      synchronized(lock) { lock.notifyAll() }
    }
  }

  /** Stored pins that resolve to a live card, in order: what `feed/list` and the pinned row show. */
  private fun shownPins(): List<String> = computeState().pins.map { it.id }

  private fun notFound(id: String): Nothing = throw FeedException("NOT_FOUND", "no loaded card $id; use feed/list or feed/load-more")

  private fun computeState(): FeedState {
    val now = System.currentTimeMillis()
    // One card per id: an Agent card shadows a source card with the same id that a later page
    // brought in (publishing only rejects ids already loaded). Rows are keyed by id.
    // A live card shadows a published or source card of its id: it is that card as the user reshaped it.
    val visibleLive = live.values.filter { web.enabled || it.webRow == null }
    val all = (visibleLive.map { it.shown } + published.values.filter { it.id !in live } +
      loaded.values.filter { it.id !in published && it.id !in live }).filterNot { it.expired(now) }
    val presentation = projectFeedCards(all, preferences, leaving)
    val placed = all.filter { it.placement == CardPlacement.PAGE && it.id !in preferences.removed }
    val pages = pageOrder.mapNotNull { id -> placed.firstOrNull { it.id == id } } + placed.filter { it.id !in pageOrder }
    return FeedState(presentation.cards.filter { it.placement == CardPlacement.FEED }, presentation.pins, presentation.leaving, HashMap(heights),
      loading, sources.all { it.id in exhausted }, error, revision, buildMap {
        for (entry in visibleLive) {
          val row = entry.webRow
          if (row == null) put(entry.id,if (entry.id in web) web.status(entry) else entry.status) else web.status(row)?.let { put(entry.id,it) }
        }
      }, pages)
  }

  private fun publish() {
    synchronized(lock) { _state.value = computeState() }
  }

  companion object {
    private const val TAG = "TakuHomeFeed"
    /** Bound chained pages with no visible cards. */
    const val MAX_EMPTY_PAGES = 8
    private const val LEAVE_TIMEOUT_MS = 2_000L

    @Volatile private var instance: FeedRepository? = null

    fun get(context: Context): FeedRepository = instance ?: synchronized(this) {
      instance ?: FeedRepository(context.applicationContext, emptyList()).also { instance = it }
    }
  }
}
