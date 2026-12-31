package org.agentos.agent.home.feed

import android.app.Instrumentation
import android.content.Context
import android.content.Intent as AndroidIntent
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.home.assistant.HomeComposer
import org.json.JSONArray
import org.json.JSONObject

/** Exercise the same Feed state the UI collects, including SQLite restore and real main-loop timers. */
class HomeChecks : Instrumentation() {
  private lateinit var mode: String
  private val id = "memory.invite.test.1"

  override fun onCreate(args: Bundle?) {
    super.onCreate(args)
    mode = args?.getString("mode") ?: "regressions"
    start()
  }

  private fun card(key: String, expires: Long): JSONObject = JSONObject("""
    {"schema":"taku.feed-card/1","id":"$key","source":{"id":"agent","app":"Memory","package":"org.agentos.memory"},
     "rank":1.31,"createdAt":1,"expiresAt":$expires,"summary":"Meeting",
     "pin":{"label":"Meeting","icon":{"kind":"pixel","glyph":"chat"}},
     "ui":{"catalog":"taku-nsh-1","brief":"An invitation that clashes with a plan.",
      "params":{"state":{"decisions":[{"decisionId":"d-test","decisionRevision":1}]}}},
     "actions":{}}
  """)

  private fun snapshot(vararg cards: JSONObject): JSONObject = JSONObject()
    .put("cards", JSONArray(cards.toList())).put("retained", JSONArray().put(id).put("memory.invite.test.2"))

  private fun await(label: String, ready: () -> Boolean) {
    val limit = SystemClock.elapsedRealtime() + 8000
    while (!ready()) {
      check(SystemClock.elapsedRealtime() < limit) { label }
      Thread.sleep(25)
    }
  }

  private fun checkReads() {
    val context = targetContext
    val now = System.currentTimeMillis()
    val card = card(id, now + 90_000)
    val first = CompletableDeferred<JSONObject>()
    val second = CompletableDeferred<JSONObject>()
    val calls = AtomicInteger()
    val repo = FeedRepository(context,emptyList()) {
      when(calls.incrementAndGet()) {
        1 -> first.await()
        2 -> second.await()
        else -> snapshot(card)
      }
    }
    await("cold call") { calls.get()==1 }
    repo.ensureLoaded()
    check(repo.snapshot().getBoolean("loading") && repo.state.value.emptyState==null)
    // A provider call on a cold process must wait through reset for the current response.
    val pin = java.util.concurrent.FutureTask {
      repo.awaitInvitations()
      repo.pin(id, FeedOrigin.AGENT)
    }
    val worker = Thread(pin).apply { start() }
    await("provider waiting for first live response") { worker.state == Thread.State.TIMED_WAITING || pin.isDone }
    check(!pin.isDone)
    // Reset before the old reply, then block the replacement too. A third read must still complete.
    repo.reset(FeedOrigin.AGENT)
    await("reset requests another snapshot") { calls.get()==2 }
    check(repo.state.value.loading)
    runOnMainSync { repo.onHomeResume() }
    await("two suspended reads do not starve a refresh") { !repo.state.value.loading && repo.card(id)!=null }
    check(pin.get(2,TimeUnit.SECONDS).getBoolean("pinned"))
    repo.unpin(id,FeedOrigin.AGENT)
    first.complete(snapshot())
    second.complete(snapshot())
    waitForIdleSync()
    check(repo.card(id)!=null)
    repo.reset(FeedOrigin.AGENT)
    await("reset while populated reloads without external events") { calls.get()>=4 && repo.card(id)!=null }

    val release = CompletableDeferred<Unit>()
    val waiting = AtomicInteger()
    val transient = FeedRepository(context,emptyList()) {
      if(waiting.incrementAndGet()>1) release.await()
      snapshot(card)
    }
    await("visible before swipe") { transient.card(id)!=null }
    runOnMainSync { transient.onHomeResume() }
    await("display hidden while refreshing") { waiting.get()>1 && transient.card(id)==null }
    transient.remove(id,FeedOrigin.GUI)
    release.complete(Unit)
    await("refresh finished") { !transient.state.value.loading }
    check(transient.isRemoved(id) && transient.state.value.cards.none { it.id==id })
    transient.restore(id,FeedOrigin.GUI)
  }

  private fun checkAsk() {
    val context=targetContext
    val first=card(id,System.currentTimeMillis()+60_000)
    first.getJSONObject("ui").getJSONObject("params").getJSONObject("state").getJSONArray("decisions")
      .put(JSONObject().put("decisionId","d-second").put("decisionRevision",1))
    val answer=java.util.concurrent.atomic.AtomicReference(snapshot(first))
    val repo=FeedRepository(context,emptyList()) { answer.get() }
    await("visible before ask") { repo.card(id)!=null }
    fun stale() {
      val failure=runCatching { runBlocking { FeedActions.askAbout(context,id,FeedOrigin.GUI,repo) } }.exceptionOrNull()
      check((failure as? FeedException)?.code=="CARD_CHANGED") { "Stale invitation escaped: $failure" }
    }
    // The UI still has its old copy. The independent authority no longer permits this operation.
    answer.set(snapshot())
    stale()
    check(AgentGateway.creates==0 && AgentGateway.writes==0)
    val revised=JSONObject(first.toString())
    revised.getJSONObject("ui").getJSONObject("params").getJSONObject("state").getJSONArray("decisions").getJSONObject(1).put("decisionRevision",2)
    answer.set(snapshot(revised))
    stale()
    check(AgentGateway.creates==0 && AgentGateway.writes==0)
    answer.set(snapshot(first))
    AgentGateway.onCall={ if(it=="createThread")answer.set(snapshot()) }
    stale()
    check(AgentGateway.creates==1 && AgentGateway.writes==0)
    answer.set(snapshot(first))
    AgentGateway.onCall={ if(it=="composer/handoff") {
      answer.set(snapshot())
      throw GatewayException("GATEWAY_UNAVAILABLE","Lost response")
    } }
    stale()
    check(AgentGateway.creates==2 && AgentGateway.writes==1) { "A stale draft was retried" }
    // A lost response with still-current permission retains the same idempotent retry.
    answer.set(snapshot(first))
    var checks = 0
    val composer = HomeComposer(context, AgentGateway(context.contentResolver), kotlinx.coroutines.Dispatchers.IO)
    val thread = UUID.randomUUID().toString()
    var committed = ""
    AgentGateway.onCall = { method ->
      if (method == "composer/handoff" && AgentGateway.writes == 2) {
        committed = runBlocking { composer.read(thread) }.revision
        throw java.io.IOException("Reply interrupted")
      }
    }
    val current = requireNotNull(repo.card(id))
    val draft = runBlocking {
      composer.handoff(thread, UUID.randomUUID().toString(), current.summary) {
        checks++
        repo.validateAsk(current)
      }
    }
    check(draft.text == current.summary && committed.isNotEmpty() && draft.revision == committed)
    check(checks == 2 && AgentGateway.writes == 3)
    AgentGateway.onCall = {}

    // Refreshing the same invitation during thread creation must not strand an empty thread.
    AgentGateway.onCall = { method ->
      if (method == "createThread") {
        runOnMainSync { repo.onHomeResume() }
        await("identical refresh while opening Ask") { !repo.state.value.loading && repo.card(id) != null }
      }
    }
    val result = runBlocking { FeedActions.askAbout(context, id, FeedOrigin.GUI, repo) }
    AgentGateway.onCall = {}
    check(AgentGateway.writes == 4)
    val handed = runBlocking { composer.read(result.getString("threadId")) }
    check(handed.text == result.getString("draft") && handed.text == current.summary)
    check(targetContext.getSharedPreferences("expected", Context.MODE_PRIVATE).edit()
      .putString("thread", handed.threadId).putString("revision", handed.revision).commit())

    // A different secondary citation can have exactly the same overlap and summary.
    answer.set(snapshot(revised))
    runOnMainSync { repo.onHomeResume() }
    await("updated secondary citation") { !repo.state.value.loading && repo.card(id) != null }
    answer.set(snapshot(first))
    val changed = runCatching { runBlocking { repo.validateAsk(current) } }.exceptionOrNull()
    check((changed as? FeedException)?.code == "CARD_CHANGED")
  }

  private fun readDraft(): String {
    val expected = targetContext.getSharedPreferences("expected", Context.MODE_PRIVATE)
    val composer = HomeComposer(targetContext, AgentGateway(targetContext.contentResolver), kotlinx.coroutines.Dispatchers.IO)
    val draft = runBlocking { composer.read(requireNotNull(expected.getString("thread", null))) }
    check(draft.revision == expected.getString("revision", null))
    check(draft.text == "Meeting")
    check(draft.pending == null && draft.attachments.isEmpty() && AgentGateway.writes == 0)
    return "Ask Taku draft survived process restart, unchanged revision, no submission"
  }

  private fun checkCleanup() {
    val now = System.currentTimeMillis()
    val keeper = "memory.invite.test.2"
    val second = card(keeper,now+90_000)
    val next = CompletableDeferred<JSONObject>()
    val calls = AtomicInteger()
    val repo = FeedRepository(targetContext,emptyList()) {
      if (calls.incrementAndGet()==1) snapshot(card(id,now+90_000),second) else next.await()
    }
    await("both invitations visible") { repo.card(id)!=null && repo.card(keeper)!=null }
    repo.pin(id,FeedOrigin.GUI)
    FeedStore(targetContext).use { store ->
      val db = store.writableDatabase
      db.execSQL("CREATE TRIGGER fail_invite BEFORE INSERT ON feed_meta WHEN NEW.key='preferences' BEGIN SELECT RAISE(ABORT,'deliberate write failure'); END")
      try {
        runOnMainSync { repo.onHomeResume() }
        val read = java.util.concurrent.FutureTask { repo.awaitInvitations(); repo.card(id) }
        val worker = Thread(read).apply { start() }
        await("provider awaiting cleanup") { worker.state==Thread.State.TIMED_WAITING }
        next.complete(snapshot(second).put("retained",JSONArray().put(keeper)))
        check(read.get(2,TimeUnit.SECONDS)==null && !repo.state.value.loading)
        check(store.restore(linkedMapOf()).pins.contains(id))
      } finally {
        db.execSQL("DROP TRIGGER fail_invite")
      }
      repo.pin(keeper,FeedOrigin.GUI)
      await("retry preserves a newer pin") { store.restore(linkedMapOf()).pins==listOf(keeper) }
      repo.unpin(keeper,FeedOrigin.GUI)
    }
  }

  private fun checkRegistration() {
    val attempts = AtomicInteger()
    val visible = CountDownLatch(1)
    val malformed = card("memory.invite.test.2",System.currentTimeMillis()+90_000).put("summary","x".repeat(300_000))
    val source = MemoryFeed(targetContext, { _, cards, _, _ ->
      if (cards.map { it.id }==listOf(id)) visible.countDown()
    }, { snapshot(malformed,card(id,System.currentTimeMillis()+90_000)) }, {
      if(attempts.incrementAndGet()==1)throw SecurityException("deliberate registration failure")
    })
    runOnMainSync { source.invalidate() }
    check(visible.await(4,TimeUnit.SECONDS) && attempts.get()==2)
  }

  private fun checkPendingAsk(changed: Boolean) {
    val until=System.currentTimeMillis()+60_000
    fun group(token:String) = card(id,until).also {
      it.getJSONObject("ui").getJSONObject("params").getJSONObject("state").put("decisionCount",3000).put("groupRevision",token)
    }
    val waiting=CompletableDeferred<JSONObject>()
    val started=CountDownLatch(1)
    val validating=CountDownLatch(1)
    val block=java.util.concurrent.atomic.AtomicBoolean()
    val repo=FeedRepository(targetContext,emptyList()) {
      if(block.compareAndSet(true,false)){
        started.countDown()
        waiting.await()
      }else{
        if(started.count==0L)validating.countDown()
        snapshot(group("original"))
      }
    }
    await("card ready before creating thread") { repo.card(id)!=null }
    val before=AgentGateway.writes
    AgentGateway.onCall={ method ->
      if(method=="createThread"){
        block.set(true)
        runOnMainSync { repo.onHomeResume() }
        check(started.await(2,TimeUnit.SECONDS))
      }
    }
    val ask=java.util.concurrent.FutureTask {
      runCatching { runBlocking { FeedActions.askAbout(targetContext,id,FeedOrigin.GUI,repo) } }
    }
    try {
      Thread(ask).start()
      check(validating.await(3,TimeUnit.SECONDS))
      check(!ask.isDone)
      waiting.complete(snapshot(group(if(changed)"changed" else "original")))
      val result=ask.get(4,TimeUnit.SECONDS)
      if(changed)check((result.exceptionOrNull() as? FeedException)?.code=="CARD_CHANGED" && AgentGateway.writes==before)
      else { result.getOrThrow(); check(AgentGateway.writes==before+1) }
    }finally{ AgentGateway.onCall={} }
  }

  private fun checkPartialExpiry() {
    val context=targetContext
    val requested=AtomicInteger()
    val deadline=java.util.concurrent.atomic.AtomicLong()
    val repo=FeedRepository(context,emptyList()) {
      val end=System.currentTimeMillis() + (if(requested.incrementAndGet()==1) 900L else 60_000L)
      deadline.set(end)
      snapshot(card(id,end))
    }
    await("first overlap") {repo.card(id)!=null}
    repo.pin(id,FeedOrigin.GUI)
    // Hold the main-loop expiry callback while a regular Feed mutation is committed on a Binder worker.
    val started=CountDownLatch(1)
    val resume=CountDownLatch(1)
    android.os.Handler(android.os.Looper.getMainLooper()).post {
      started.countDown()
      resume.await(3,TimeUnit.SECONDS)
    }
    try {
      check(started.await(1,TimeUnit.SECONDS))
      Thread.sleep((deadline.get()-System.currentTimeMillis()+25).coerceAtLeast(1))
      repo.publishCard(card("ordinary",System.currentTimeMillis()+60_000),FeedOrigin.AGENT)
    } finally {resume.countDown()}
    await("remaining overlap") { requested.get()>1 && repo.card(id)!=null }
    check(repo.state.value.pins.any{it.id==id}) { "partial expiry dropped the pin" }
    val restored=FeedRepository(context,emptyList()) { snapshot(card(id,deadline.get())) }
    await("durable partial-expiry pin") { restored.state.value.pins.any{it.id==id} }
  }

  private fun regressions(): String {
    val context = targetContext
    context.deleteDatabase("home-feed.db")
    val ordinary = "memory.nudge.1"
    val old = "memory.invite.d-legacy.1"
    val until = System.currentTimeMillis() + 60000
    FeedStore(context).use { db ->
      db.restore(linkedMapOf())
      for (key in listOf(ordinary, old)) {
        val parsed = FeedCard.parse(card(key, until))
        db.commit(FeedEvent.mutation(FeedOrigin.AGENT,FeedOperation.PUBLISH,key),null,FeedCardWrite.Put(parsed))
      }
    }
    val first = card(id, until)
    val next = card("memory.invite.test.2", until)
    val reads = AtomicInteger()
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    val returned = CountDownLatch(1)
    val repo = FeedRepository(context, emptyList()) {
      when (reads.incrementAndGet()) {
        1 -> snapshot(first, next)
        2 -> { started.countDown(); release.await(8, TimeUnit.SECONDS); returned.countDown(); snapshot(first, next) }
        3 -> snapshot()
        4 -> error("temporarily unavailable")
        5 -> snapshot(first)
        6 -> snapshot()
        7 -> snapshot(first)
        8 -> snapshot(card(id, System.currentTimeMillis()+600))
        else -> snapshot()
      }
    }
    fun ids() = (repo.state.value.cards + repo.state.value.pins).map { it.id }.toSet()
    await("initial import") { ids()==setOf(ordinary,id,"memory.invite.test.2") }
    check(repo.card(old)==null)
    repo.pin(id,FeedOrigin.GUI)
    runOnMainSync { repo.onHomeResume() }
    check(started.await(2,TimeUnit.SECONDS))
    check(ids()==setOf(ordinary)) { "pending read retained sensitive labels" }
    runOnMainSync { repo.onHomeResume() }
    await("fresh revocation blocked") { reads.get()>=3 }
    release.countDown()
    check(returned.await(1,TimeUnit.SECONDS))
    waitForIdleSync()
    check(ids()==setOf(ordinary)) { "late success republished revoked cards" }
    runOnMainSync { repo.onHomeResume() }
    val unavailable = runCatching { repo.awaitInvitations() }.exceptionOrNull()
    check((unavailable as? FeedException)?.code=="FEED_UNAVAILABLE")
    await("automatic retry/pin") { repo.state.value.pins.any { it.id==id } }
    runOnMainSync { repo.onHomeResume() }
    await("pending") { reads.get()>=6 && id !in ids() }
    runOnMainSync { repo.onHomeResume() }
    await("confirmed repost retains pin") { repo.state.value.pins.any { it.id==id } }
    runOnMainSync { repo.onHomeResume() }
    await("short lease") { repo.state.value.pins.any { it.id==id } }
    await("foreground expiry must update StateFlow without feed/list") { id !in ids() && reads.get()>=9 }
    // Dismiss a new revision, hide the source, then reopen from the same Home database.
    val pinned = FeedRepository(context,emptyList()) { snapshot(first) }
    await("pin survives restart") { pinned.state.value.pins.any { it.id==id } }
    pinned.remove(id,FeedOrigin.GUI)
    val disabled = FeedRepository(context,emptyList()) { snapshot() }
    await("removal on disabled source") { disabled.isRemoved(id) }
    val restored = FeedRepository(context,emptyList()) { snapshot(first) }
    await("same invitation after Home restart") { restored.card(id)!=null }
    check(restored.isRemoved(id) && restored.state.value.cards.none { it.id==id })
    check(restored.state.value.cards.any { it.id==ordinary })
    FeedStore(context).use { db ->
      val saved = linkedMapOf<String,FeedCard>()
      db.restore(saved)
      check(saved.keys==setOf(ordinary)) { "Home persisted a sensitive card" }
    }
    restored.restore(id,FeedOrigin.GUI)
    checkReads()
    checkAsk()
    checkPendingAsk(false)
    checkPendingAsk(true)
    checkRegistration()
    checkCleanup()
    checkPartialExpiry()
    // Use an actual process boundary. An in-process fake cannot catch unmarshalling a
    // Home-only ResultReceiver subclass in Memory, even for an empty response.
    val live = FeedRepository.get(context)
    await("signed Memory reply") { !live.state.value.loading }
    check(live.state.value.error == null) { "Memory IPC failed. Install the matching Memory APK first." }
    check(!live.snapshot().getBoolean("loading") && live.snapshot().isNull("error"))
    return "signed IPC, migration, isolation, blocked read, revoked pair, late result, retry, pinned repost, foreground expiry, restart, dismissal, cold start, reset, two suspended reads, swipe during refresh, stale Ask, stale handoff, authorized retry, registration retry, malformed neighbor, failed cleanup, pending Ask both revisions, partial expiry"
  }

  private fun live(): String {
    val repo=FeedRepository.get(targetContext)
    await("live Home invitation") { repo.state.value.cards.any { it.id.startsWith(MemoryFeed.PREFIX) } }
    val actual=repo.state.value.cards.filter { it.id.startsWith(MemoryFeed.PREFIX) }
    check(actual.size==1)
    val card=actual.single()
    check(card.actions["detail"]?.intent is Intent.OpenApp && card.actions["draft"]?.intent is Intent.OpenApp)
    if (mode == "pages") {
      checkPages(card)
      return "foreground Home opened the detail and editable draft in Memory"
    }
    val data=Bundle()
    data.putString("card",card.json.toString())
    sendStatus(1,data)
    if(mode=="withdraw") {
      repo.pin(card.id,FeedOrigin.GUI)
      await("pinned card did not retract") { repo.state.value.pins.isEmpty() && repo.card(card.id)==null }
    }
    return card.summary
  }

  // Android can silently block startActivity from a background fixture. Check
  // the actual foreground window, not just the dispatch result or event cursor.
  private fun checkPages(card: FeedCard) {
    // Keep a Memory Settings task behind Home. Back from either card action
    // must return to Home instead of exposing that earlier Memory screen.
    targetContext.startActivity(AndroidIntent().setClassName(MemoryFeed.PACKAGE, "${MemoryFeed.PACKAGE}.MemoryActivity")
      .putExtra("page", "settings").addFlags(AndroidIntent.FLAG_ACTIVITY_NEW_TASK))
    await("existing Memory task") { uiAutomation.rootInActiveWindow?.packageName == MemoryFeed.PACKAGE }
    val host = startActivitySync(AndroidIntent(targetContext, android.app.Activity::class.java)
      .addFlags(AndroidIntent.FLAG_ACTIVITY_NEW_TASK))
    fun hasDraft(node: AccessibilityNodeInfo): Boolean = node.isEditable && !node.text.isNullOrBlank() ||
      (0 until node.childCount).any { index -> node.getChild(index)?.let(::hasDraft) == true }
    try {
      for (action in listOf("detail", "draft")) {
        await("test Home foreground") { host.hasWindowFocus() }
        runBlocking { FeedActions.dispatch(host, card.id, action, JSONObject(), FeedOrigin.GUI) }
        await("visible Memory $action") {
          val root = uiAutomation.rootInActiveWindow
          root?.packageName == MemoryFeed.PACKAGE && root.childCount > 0 && hasDraft(root) == (action == "draft")
        }
        check(uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
        await("Back from $action returns to Home") { host.hasWindowFocus() }
      }
    } finally { runOnMainSync { host.finish() } }
  }

  override fun onStart() {
    val result=Bundle()
    try {
      check(android.os.Build.HARDWARE=="ranchu" && targetContext.packageName=="org.agentos.memoryhomechecks")
      AgentGateway.preferences = targetContext.getSharedPreferences("composer", Context.MODE_PRIVATE)
      result.putString("passed", when (mode) {
        "regressions" -> regressions()
        "read-draft" -> readDraft()
        "live", "withdraw", "pages" -> live()
        else -> error("Unknown test mode $mode")
      })
      finish(-1,result)
    } catch (error: Throwable) {
      result.putString("failure",android.util.Log.getStackTraceString(error))
      finish(0,result)
    }
  }
}
