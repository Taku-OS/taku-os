package org.agentos.agent.home.feed

import android.content.Context
import java.time.ZoneId
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.shared.nsh.NshProject
import org.agentos.agent.shared.nsh.NshReceipts
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable

/** What the shell renders. [cards] excludes pinned, removed and leaving cards. */
data class FeedState(
  val cards: List<FeedCard> = emptyList(),
  val pins: List<FeedCard> = emptyList(),
  val leaving: Set<String> = emptySet(),
  /** Card body heights (dp), as the bodies last measured them. */
  val heights: Map<String, Float> = emptyMap(),
  /** How wide the content of controls is (dp), likewise. */
  val widths: Map<String, Float> = emptyMap(),
  val loading: Boolean = false,
  val endReached: Boolean = false,
  val error: String? = null,
  val revision: Long = 0,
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
  context: Context,
  private val sources: List<FeedSource>,
  composeBody: (JSONObject) -> JSONObject = { AgentGateway(context.applicationContext.contentResolver).call("genui/cards/compose", it) },
  /** The time cards end by, in epoch milliseconds. */
  private val clock: () -> Long = System::currentTimeMillis,
  readInvitations: (suspend () -> JSONObject)? = null,
) {
  private val lock = Object()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val store = FeedStore(context)
  private var preferences: FeedPreferences
  private val published = LinkedHashMap<String, FeedCard>()
  private var eventHead: Long

  private val loaded = LinkedHashMap<String, FeedCard>()
  private val cursors = HashMap<String, String?>()
  private val exhausted = HashSet<String>()
  private val leaving = LinkedHashSet<String>()
  private val heights = HashMap<String, Float>()
  private val widths = HashMap<String, Float>()
  private var loading = false
  private var memoryLoading = true
  private var memoryError = false
  // An ID that was visible can still be dismissed while its text is hidden for refresh.
  private val knownInvitations = mutableSetOf<String>()
  /** Bumped by [reset]; a page load started under an older generation discards its result. */
  private var generation = 0L
  private var error: String? = null
  private var revision = 0L
  private val main = Handler(Looper.getMainLooper())
  /** The end [ended] waits for, the earliest of the cards held; null while none of them ends. */
  private var nextEnd: Long? = null
  private val ended = Runnable(::dropEnded)

  private val _state = MutableStateFlow(FeedState())
  val state: StateFlow<FeedState> = _state.asStateFlow()
  private val _leaves = MutableSharedFlow<LeaveRequest>(extraBufferCapacity = 16)
  val leaves: SharedFlow<LeaveRequest> = _leaves.asSharedFlow()

  /** Set by the shell while a feed page is visible; committed removals then animate. */
  @Volatile var animator: ((String) -> Boolean)? = null

  private val memory = MemoryFeed(context, ::replaceInvitations, readInvitations)

  /**
   * Memory sends invitations again at every refresh and Home stores none. What was sent before under an ID,
   * and as which publication, lasts as long as this process, and so does the body it was given.
   */
  private class Invitation(val content: String, val shown: FeedCard)
  private val invitations = HashMap<String, Invitation>()
  private val receipts = NshReceipts.get(context)
  private val composer = FeedComposer(scope, ::withoutBody, { memory.permitsDesign(it) }, composeBody, ::attachBody)

  init {
    try {
      preferences = store.restore(published)
      eventHead = store.head()
      if (sources.isEmpty()) {
        // Push-only live Feed: retire legacy sample preferences without touching published cards.
        val next = preferences.copy(
          pins = preferences.pins.filter { it in published || it.startsWith(MemoryFeed.PREFIX) },
          removed = LinkedHashSet(preferences.removed.filter { it in published || it.startsWith(MemoryFeed.PREFIX) }), defaultsApplied = true,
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
    memory.start()
    composer.start()
    receipts.observe(::onReceipt)
    resumeAdoptions()
  }

  fun onHomeResume() {
    // The timer stood still while the phone slept.
    dropEnded()
    memory.invalidate()
    composer.retryNow()
    receipts.flush()
  }

  // ---- Bodies the Agent designs -------------------------------------------------------

  private fun withoutBody(): List<FeedCard> = synchronized(lock) {
    val now = clock()
    (published.values + loaded.values).filter { it.body == null && it.id !in preferences.removed && !it.expired(now) && FeedDesign.of(it) != null }
      .sortedByDescending { it.rank }
  }

  /**
   * Taku Assistant compiled a body for [asked]. It goes on the card only if that is still the very same
   * publication; the card may have left or been published again since, and what replaced it asks for itself.
   * False when it does not.
   */
  private fun attachBody(asked: FeedCard, answer: JSONObject): Boolean {
    val project = answer.getJSONObject("project").put("accountGeneration", answer.getLong("accountGeneration"))
    synchronized(lock) {
      val card = published[asked.id] ?: loaded[asked.id] ?: return false
      if (card.publication != asked.publication || answer.optString("publication") != card.publication || card.body != null) return false
      if (FeedDesign.of(card)?.fits(project) != true) return false
      replaceBody(card, project)?.let(::adopt)
    }
    publish()
    return true
  }

  // Under lock.
  private fun replaceBody(card: FeedCard, project: JSONObject?): FeedCard? {
    val next = card.withBody(project)
    val durable = card.id in published
    store.replaceBody(next, durable)
    widths.remove(card.id)
    if (durable) published[card.id] = next else {
      loaded[card.id] = next
      invitations[card.id]?.let { invitations[card.id] = Invitation(it.content, next) }
    }
    revision++
    return next.takeIf { it.body != null }
  }

  /** Tells Taku Assistant that [card] shows its designed body. The store has noted that this is still to be answered. */
  private fun adopt(card: FeedCard) {
    val body = card.body ?: return
    if (FeedDesign.of(card) != null) adopt(JSONObject(body.toString()).put("publication", card.publication))
  }

  private fun adopt(body: JSONObject) {
    NshProject.parse(body)?.let { receipts.send(NshReceipts.Event.ADOPTED, it, accountGeneration = body.optLong("accountGeneration")) }
  }

  /** Bodies that were put on their cards by an earlier process, which may have ended before it could say so. */
  private fun resumeAdoptions() {
    for ((cardId, body) in store.adoptions()) {
      val card = synchronized(lock) { published[cardId] }
      val publication = body.optString("publication")
      if (card != null && card.publication == publication && card.body?.optString("buildId") == body.optString("buildId")) adopt(body)
      else store.forgetAdoption(cardId, body.optString("buildId"), publication)
    }
  }

  /** On the receipts' thread, and again if this process ends right after. */
  private fun onReceipt(event: NshReceipts.Event, project: NshProject, answer: NshReceipts.Answer) {
    val cardId = project.presentationRef.takeIf { it.startsWith(REF_PREFIX) }?.removePrefix(REF_PREFIX) ?: return
    when (event) {
      NshReceipts.Event.ADOPTED -> {
        store.forgetAdoption(cardId, project.buildId, project.publication)
        // Another account signed in, or the build is gone: the card is asked for again.
        if (!answer.applied) takeBack(cardId, project, null)
      }
      NshReceipts.Event.REFUSED -> takeBack(cardId, project, answer.stable)
      NshReceipts.Event.DRAWN -> Unit
    }
  }

  /**
   * [ended] is not shown on [cardId] any more: [stable] takes its place where it was made for the same
   * design, and otherwise the summary does until the next design. A body its publisher brought itself stays
   * named by the card; the ledger of mounts keeps it from being mounted again.
   */
  private fun takeBack(cardId: String, ended: NshProject, stable: NshProject?) {
    synchronized(lock) {
      val card = published[cardId] ?: loaded[cardId] ?: return
      val body = card.body ?: return
      if (card.publication.orEmpty() != ended.publication || body.optString("buildId") != ended.buildId) return
      val design = FeedDesign.of(card) ?: return
      val earlier = stable?.takeIf { it.design == design.fingerprint }?.let {
        JSONObject().put("presentationRef", it.presentationRef).put("projectId", it.projectId).put("projectRevision", it.projectRevision)
          .put("artifactKey", it.artifactKey).put("buildId", it.buildId).put("design", it.design).put("accountGeneration", body.optLong("accountGeneration"))
      }
      replaceBody(card, earlier)
    }
    composer.takenBack(cardId)
    publish()
  }

  private fun replaceInvitations(request: Long, cards: List<FeedCard>, retained: Set<String>?, pending: Boolean) {
    synchronized(lock) {
      if (!memory.current(request)) return
      memoryLoading = pending
      memoryError = !pending && retained == null
      val previous = loaded.keys.filter { it.startsWith(MemoryFeed.PREFIX) }
      if (retained != null) knownInvitations.retainAll(retained)
      knownInvitations.addAll(cards.map { it.id })
      previous.forEach { loaded.remove(it) }
      if (retained != null) invitations.keys.retainAll(retained)
      cards.forEach { card -> loaded[card.id] = invitation(card) }
      val ids = cards.map { it.id }
      for (id in previous) if (id !in ids) {
        leaving.remove(id)
        forgetSizes(id)
      }
      // Withdrawal must complete even when persisting a placement choice fails.
      if (retained != null) cleanInvitationPreferences(request, retained, 1_000)
      revision++
      show()
      if (!pending) lock.notifyAll()
    }
    composer.wake()
  }

  // Under lock. The same content is the same publication; anything else is another one, with a name of its own.
  private fun invitation(card: FeedCard): FeedCard {
    val content = card.json.toString()
    val earlier = invitations[card.id]
    if (earlier?.content == content) return earlier.shown
    val shown = card.withPublication(store.nextInvitationPublication()).withFittingBody(earlier?.shown?.body)
    invitations[card.id] = Invitation(content, shown)
    widths.remove(card.id)
    if (shown.body != null) {
      store.replaceBody(shown, durable = false)
      adopt(shown)
    }
    return shown
  }

  // Called under lock. A later refresh owns cleanup. An intervening pin or
  // dismissal must be included when retrying, so never replay a saved copy.
  private fun cleanInvitationPreferences(request: Long, retained: Set<String>, backoff: Long) {
    if (!memory.current(request)) return
    fun keep(id: String) = !id.startsWith(MemoryFeed.PREFIX) || id in retained
    val next = preferences.copy(pins = preferences.pins.filter(::keep),
      removed = preferences.removed.filterTo(linkedSetOf(), ::keep))
    if (next == preferences) return
    try {
      store.applyDefaults(next)
      preferences = next
    } catch (failure: FeedException) {
      Log.w("TakuHome", "Invitation preference cleanup deferred: ${failure.code}")
      scope.launch {
        delay(backoff)
        synchronized(lock) {
          if (!memory.current(request)) return@synchronized
          val before = preferences
          cleanInvitationPreferences(request, retained, (backoff * 2).coerceAtMost(30_000))
          if (before != preferences) {
            revision++
            show()
          }
        }
      }
    }
  }

  // A trusted provider caller may know the ID before Home has read its first
  // snapshot. Wait only on Binder workers, never on the UI that installs it.
  internal fun awaitInvitations() = synchronized(lock) {
    val deadline = SystemClock.elapsedRealtime() + 5_000
    while (memoryLoading && Looper.myLooper() != Looper.getMainLooper()) {
      val remaining = deadline - SystemClock.elapsedRealtime()
      if (remaining <= 0) break
      lock.wait(remaining)
    }
    if (memoryLoading || memoryError)
      throw FeedException("FEED_UNAVAILABLE", "Memory has not supplied a current snapshot")
  }

  fun card(id: String): FeedCard? = synchronized(lock) {
    (published[id] ?: loaded[id])?.takeUnless { id.startsWith(MemoryFeed.PREFIX) && it.expired(clock()) }?.forDeviceZone(ZoneId.systemDefault())
  }

  fun isRemoved(id: String): Boolean = synchronized(lock) { id in preferences.removed }

  fun setHeight(id: String, dp: Float) = measured(heights, id, dp)

  fun setWidth(id: String, dp: Float) = measured(widths, id, dp)

  private fun measured(sizes: HashMap<String, Float>, id: String, dp: Float) {
    synchronized(lock) {
      if (sizes[id] == dp) return
      sizes[id] = dp
      revision++
    }
    publish()
  }

  // Under lock, once the card is gone. A card whose content changes loses its width only: a control would cut its new
  // words off at the old one, while a height is where the next one starts from.
  private fun forgetSizes(id: String) {
    heights.remove(id)
    widths.remove(id)
  }

  fun snapshot(): JSONObject = synchronized(lock) {
    val s = computeState()
    JSONObject()
      .put("revision", revision)
      .put("cards", JSONArray(s.cards.map { summary(it) }))
      .put("pins", JSONArray(s.pins.map { summary(it) }))
      .put("emptyState", s.emptyState?.toJson() ?: JSONObject.NULL)
      .put("removed", JSONArray(preferences.removed.toList()))
      .put("loading", s.loading)
      .put("endReached", s.endReached)
      .put("error", s.error ?: JSONObject.NULL)
      .put("sources", JSONArray(sources.map { src ->
        JSONObject().put("id", src.id).put("exhausted", src.id in exhausted).put("cursor", cursors[src.id] ?: JSONObject.NULL)
      }))
      .put("eventCursor", FeedCursor(store.epoch, eventHead).toString())
  }

  /**
   * Every card the Feed holds, removed ones included, and the projects they name: none of these may be
   * deleted. `eventCursor` says as of when, so that whoever deletes the others can see whether a card was
   * published since.
   */
  fun projects(): JSONObject = synchronized(lock) {
    val held = published.values + loaded.values
    JSONObject().put("cardIds", JSONArray(held.map { it.id }.distinct()))
      .put("projects", JSONArray(held.mapNotNull { it.body }.map { body -> JSONObject(body, arrayOf("projectId", "projectRevision", "artifactKey", "buildId")) }))
      .put("eventCursor", FeedCursor(store.epoch, eventHead).toString())
  }

  private fun summary(card: FeedCard) = JSONObject()
    .put("id", card.id).put("app", card.app).put("source", card.sourceId)
    .put("span", card.span.name.lowercase()).put("surface", card.surface.name.lowercase())
    .put("rank", card.rank).put("summary", card.summary).put("pinned", card.id in preferences.pins)
    .put("pin", card.json.optJSONObject("pin"))
    .put("actions", JSONArray(card.actions.values.map { JSONObject().put("id", it.id).put("label", it.label) }))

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

  /**
   * Removes a card. If the shell is showing it, the card leaves with the dust animation first.
   * [seen]: remove only this publication of it.
   */
  fun remove(id: String, origin: FeedOrigin, seen: SeenCard = SeenCard.ANY): JSONObject {
    val wasVisible: Boolean
    synchronized(lock) {
      if (id in preferences.removed) return JSONObject().put("id", id).put("removed", true).put("changed", false)
      if (published[id] == null && loaded[id] == null && id !in knownInvitations) notFound(id)
      requireSeen(published[id] ?: loaded[id], seen)
      wasVisible = computeState().cards.any { it.id == id }
      val next = preferences.removing(id)
      commit(FeedEvent.mutation(origin, FeedOperation.REMOVE, id).revisionOf(published[id] ?: loaded[id]), next)
      revision++
    }
    val animating = wasVisible && animator?.invoke(id) == true
    if (animating) {
      synchronized(lock) { if (id in preferences.removed) { leaving += id; revision++ } }
      _leaves.tryEmit(LeaveRequest(id, origin))
      scope.launch { delay(LEAVE_TIMEOUT_MS); commitLeave(id) }
    }
    publish()
    return JSONObject().put("id", id).put("removed", true).put("changed", true).put("animated", animating)
  }

  /** Called by the shell when the removal animation no longer needs the live card. */
  fun commitLeave(id: String) {
    synchronized(lock) { if (!leaving.remove(id)) return; revision++ }
    publish()
  }

  fun restore(id: String, origin: FeedOrigin): JSONObject {
    synchronized(lock) {
      if (id !in preferences.removed) {
        if (published[id] == null && loaded[id] == null) notFound(id)
        return JSONObject().put("id", id).put("removed", false).put("changed", false)
      }
      val next = preferences.copy(removed = LinkedHashSet(preferences.removed).apply { remove(id) })
      commit(FeedEvent.mutation(origin, FeedOperation.RESTORE, id), next)
      leaving.remove(id)
      revision++
    }
    publish()
    return JSONObject().put("id", id).put("removed", false).put("changed", true)
  }

  /** Index addresses visible pins; unresolved stored pins retain their relative position. */
  fun pin(id: String, origin: FeedOrigin, index: Int? = null): JSONObject {
    val at: Int
    synchronized(lock) {
      val card = published[id] ?: loaded[id] ?: notFound(id)
      if (id in preferences.removed) throw FeedException("CARD_REMOVED", "restore $id before pinning it")
      requireCurrent(card)
      val shown = shownPins()
      if (id in preferences.pins && index == null) return JSONObject().put("id", id).put("pinned", true).put("changed", false).put("index", shown.indexOf(id))
      val others = shown - id
      at = (index ?: 0).coerceIn(0, others.size)
      val pins = preferences.pins.toMutableList().apply { remove(id) }
      val anchor = others.getOrNull(at)
      pins.add(if (anchor != null) pins.indexOf(anchor) else pins.size, id)
      val next = preferences.copy(pins = pins)
      commit(FeedEvent.mutation(origin, FeedOperation.PIN, id, JSONObject().put("index", at)).revisionOf(published[id] ?: loaded[id]), next)
      revision++
    }
    publish()
    return JSONObject().put("id", id).put("pinned", true).put("changed", true).put("index", at)
  }

  fun unpin(id: String, origin: FeedOrigin): JSONObject {
    synchronized(lock) {
      if (id !in preferences.pins) {
        if (published[id] == null && loaded[id] == null) notFound(id)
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

  /**
   * [unlessRemovedSince]: see [FeedPreferences.publishing]. A publisher that may have to repeat itself says which
   * publication its card [replaces], "" for none. What it published in place of that already is then not published
   * again but answered as it was, and a card that is any other publication by now stays as it is, also when that is
   * of the same build. So does one the user removed, unless its publisher [restores] what it knows to be removed.
   */
  fun publishCard(
    cardJson: JSONObject, origin: FeedOrigin, unlessRemovedSince: Long? = null, replaces: String? = null, restores: Boolean = false,
  ): JSONObject {
    val parsed = FeedCard.parse(cardJson, forcedSource = "agent")
    if (parsed.id.startsWith(MemoryFeed.PREFIX)) throw FeedException("ID_CONFLICT", "Reserved Memory invitation")
    val card: FeedCard
    val replaced: Boolean
    synchronized(lock) {
      if (replaces != null) {
        val buildId = parsed.body?.optString("buildId").orEmpty().ifEmpty { throw FeedException("INVALID_ARGUMENT", "replaces needs a card with ui.project.buildId") }
        val current = published[parsed.id]
        if (current?.body?.optString("buildId") == buildId && current.inPlaceOf == replaces) {
          return JSONObject().put("id", current.id).put("replaced", replaces.isNotEmpty()).put("publication", current.publication)
        }
        if (current?.publication.orEmpty() != replaces) throw FeedException("VERSION_CONFLICT", "${parsed.id} was published again")
      }
      val next = parsed.withPlaceOf(replaces).withFittingBody(published[parsed.id]?.body)
      if (loaded.containsKey(next.id)) throw FeedException("ID_CONFLICT", "${next.id} belongs to source ${loaded[next.id]?.sourceId}")
      replaced = next.id in published
      val placement = preferences.publishing(next, published[next.id], unlessRemovedSince, knowsOfRemoval = replaces == null || restores)
      card = next.withPublication(commit(FeedEvent.mutation(origin, FeedOperation.PUBLISH, next.id), placement, FeedCardWrite.Put(next)).toString())
      published[card.id] = card
      widths.remove(card.id)
      adopt(card)
      leaving.remove(card.id)
      revision++
    }
    publish()
    return JSONObject().put("id", card.id).put("replaced", replaced).put("publication", card.publication)
  }

  fun publishGeneratedCard(cardJson: JSONObject, id: String, origin: FeedOrigin): JSONObject {
    val candidate = FeedCard.parse(cardJson, forcedSource = "agent")
    val publication: String
    synchronized(lock) {
      if (loading || !preferences.defaultsApplied || error != null) throw FeedException("FEED_UNAVAILABLE", "Feed sources are not ready")
      if (id in loaded || id in published || id in preferences.removed) throw FeedException("ID_CONFLICT", "Generated card identity is already in use")
      val now = clock()
      if (candidate.expired(now)) throw FeedException("INVALID_CARD", "Card has already expired")
      val maximum = (published.values.asSequence() + loaded.values.asSequence()).map { it.rank }.filter { it.isFinite() }.maxOrNull()
      val rank = maximum?.let(Math::nextUp) ?: 0.0
      if (!rank.isFinite()) throw FeedException("RANK_EXHAUSTED", "No finite insertion rank is available")
      candidate.json.put("id", id).put("rank", rank).put("createdAt", now).put("pinned", false).remove("inPlaceOf")
      val card = candidate.copy(id = id, rank = rank, createdAt = now, pinnedByDefault = false)
      publication = commit(FeedEvent.mutation(origin, FeedOperation.GENERATE, id), cards = FeedCardWrite.Put(card)).toString()
      published[id] = card.withPublication(publication)
      revision++
    }
    publish()
    return JSONObject().put("id", id).put("replaced", false).put("publication", publication)
  }

  fun retract(id: String, origin: FeedOrigin): JSONObject {
    synchronized(lock) {
      if (id !in published) throw FeedException(if (loaded.containsKey(id)) "NOT_AGENT_CARD" else "NOT_FOUND",
        if (loaded.containsKey(id)) "$id is not an Agent card; use feed/remove" else "no card $id")
      val next = preferences.copy(pins = preferences.pins.filterNot { it == id })
      commit(FeedEvent.mutation(origin, FeedOperation.RETRACT, id), next, FeedCardWrite.Retract(id))
      published.remove(id)
      leaving.remove(id)
      forgetSizes(id)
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
      memoryLoading = true
      memoryError = false
      knownInvitations.clear()
      memory.reset()
      published.clear(); loaded.clear(); cursors.clear(); exhausted.clear(); leaving.clear(); heights.clear(); widths.clear()
      loading = false; error = null
      revision++
    }
    publish()
    loadMore()
    return JSONObject().put("reset", true)
  }

  // A stale summary must never enter the composer through the generic long-press path.
  // Check with Memory outside the monitor, then recheck the displayed version under the lock.
  // The same snapshot can be temporarily absent during invalidation. Wait
  // on an IO worker; Object.wait releases lock so the main callback can publish.
  private suspend fun <T> withInvitation(block: () -> T): T = withContext(Dispatchers.IO) {
    synchronized(lock) {
      awaitInvitations()
      block()
    }
  }

  internal suspend fun validateAsk(card: FeedCard) {
    if (!card.id.startsWith(MemoryFeed.PREFIX)) return
    memory.checkCurrent(card)
    withInvitation {
      if (card.id in preferences.removed || !memory.matches(card, loaded[card.id]))
        throw FeedException("CARD_CHANGED", "The invitation changed while opening the conversation")
    }
  }

  internal suspend fun acceptAction(request: FeedActionRequest, origin: FeedOrigin): AcceptedFeedAction {
    if (request !is FeedActionRequest.AskAbout || !request.cardId.startsWith(MemoryFeed.PREFIX))
      return acceptCurrent(request, origin, null)
    val local = withInvitation { card(request.cardId) ?: notFound(request.cardId) }
    memory.checkCurrent(local)
    return withInvitation { acceptCurrent(request, origin, local) }
  }

  private fun acceptCurrent(request: FeedActionRequest, origin: FeedOrigin, expected: FeedCard?): AcceptedFeedAction = synchronized(lock) {
    val card = published[request.cardId] ?: loaded[request.cardId] ?: notFound(request.cardId)
    if (expected != null && !memory.matches(expected, card)) throw FeedException("CARD_CHANGED", "The invitation changed")
    if (request.cardId.startsWith(MemoryFeed.PREFIX) &&
      (request.cardId in preferences.removed || card.expired(clock()))) notFound(request.cardId)
    requireCurrent(card)
    val action: CardAction
    val values: FeedSelectionValues
    when (request) {
      is FeedActionRequest.Declared -> {
        requireSeen(card, request.seen)
        action = card.actions[request.actionId]
          ?: throw FeedException("UNKNOWN_ACTION", "card ${card.id} has no action ${request.actionId}; known: ${card.actions.keys}")
        values = request.values
      }
      is FeedActionRequest.AskAbout -> {
        // Memory supplies a localized, self-contained time range. Hand off
        // exactly the summary we checked, without any private quote or padding.
        val prompt = if (card.id.startsWith(MemoryFeed.PREFIX)) card.summary
          else "About this ${card.app} card from my home feed: ${card.summary}\n\n"
        action = CardAction("ask-taku", "Ask Taku", Intent.AskTaku(prompt))
        values = FeedSelectionValues.EMPTY
      }
    }
    if (action.intent == Intent.ConfirmDiningShare) requireDiningShare(card)
    val cursor = commit(FeedEvent.accepted(origin, card.id, action, values, request is FeedActionRequest.AskAbout).revisionOf(card))
    AcceptedFeedAction(card, action, values, cursor)
  }

  /** Nothing is done with a card past its end, also in the moment before the screen has dropped it. */
  private fun requireCurrent(card: FeedCard) {
    if (card.expired(clock())) throw FeedException("CARD_EXPIRED", "${card.id} has ended")
  }

  /** What the user chose on one publication of a card must not happen to the one that replaced it. */
  private fun requireSeen(card: FeedCard?, seen: SeenCard) {
    if (!seen.isStill(card)) throw FeedException("CARD_CHANGED", "The card was published again")
  }

  private fun requireDiningShare(card: FeedCard): Intent.ShareText {
    val share = card.actions["share"]?.intent as? Intent.ShareText
    if (card.actions[Intent.ConfirmDiningShare.ID]?.intent != Intent.ConfirmDiningShare || share == null ||
      card.id in preferences.removed || card.expired(clock())) {
      throw FeedException("CARD_CHANGED", "The reservation card has changed")
    }
    return share
  }

  internal fun recordDiningShareDecision(cardId: String, expected: Intent.ShareText, requested: FeedCursor, confirmed: Boolean) {
    synchronized(lock) {
      val card = published[cardId] ?: loaded[cardId] ?: notFound(cardId)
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

  private fun commit(event: FeedEvent, preferences: FeedPreferences? = null, cards: FeedCardWrite? = null): FeedCursor {
    val requested = preferences ?: this.preferences
    val now = clock()
    val next = requested.copy(pins = requested.pins.filterNot { id ->
      val card = if (cards is FeedCardWrite.Put && cards.card.id == id) cards.card else published[id] ?: loaded[id]
      !id.startsWith(MemoryFeed.PREFIX) && card?.expired(now) == true
    })
    val cursor = store.commit(event, next, cards)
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

  private fun computeState(now: Long = clock()): FeedState {
    // One card per id: an Agent card shadows a source card with the same id that a later page
    // brought in (publishing only rejects ids already loaded). Rows are keyed by id.
    val all = (published.values + loaded.values.filter { it.id !in published }).filterNot { it.expired(now) }
    val zone = ZoneId.systemDefault()
    val presentation = projectFeedCards(all.map { it.forDeviceZone(zone) }, preferences, leaving)
    return FeedState(presentation.cards, presentation.pins, presentation.leaving, HashMap(heights), HashMap(widths),
      loading || memoryLoading, sources.all { it.id in exhausted },
      error ?: if (memoryError) "MEMORY_UNAVAILABLE" else null, revision)
  }

  private fun publish() {
    synchronized(lock) { show() }
    composer.wake()
  }

  /**
   * Under lock: tells the shell what there is to show now, and waits for the next card among it to end. `feed/list`
   * leaves a card out from the moment it ends; without the wait the screen would keep it until something else changes.
   */
  private fun show() {
    val now = clock()
    _state.value = computeState(now)
    val next = (published.values.asSequence() + loaded.values.asSequence()).mapNotNull { it.expiresAt }.filter { it > now }.minOrNull()
    if (next == nextEnd) return
    main.removeCallbacks(ended)
    nextEnd = next
    if (next != null) main.postDelayed(ended, next - now)
  }

  /** Takes the cards that have ended off the screen. One that has not yet, by a clock that was set back, is waited for again. */
  private fun dropEnded() {
    synchronized(lock) {
      nextEnd = null
      val now = clock()
      if (_state.value.run { cards + pins }.any { it.expired(now) }) revision++
    }
    publish()
  }

  companion object {
    private const val TAG = "TakuHomeFeed"
    private const val REF_PREFIX = "feed:"
    /** Bound chained pages with no visible cards. */
    const val MAX_EMPTY_PAGES = 8
    private const val LEAVE_TIMEOUT_MS = 2_000L

    @Volatile private var instance: FeedRepository? = null

    fun get(context: Context): FeedRepository = instance ?: synchronized(this) {
      instance ?: FeedRepository(context.applicationContext, emptyList()).also { instance = it }
    }
  }
}
