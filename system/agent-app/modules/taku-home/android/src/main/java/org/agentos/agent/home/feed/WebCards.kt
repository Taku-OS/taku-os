package org.agentos.agent.home.feed

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.GatewayException
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The same DB and Feed projection as native cards. Old APKs ignore both the switch and rows. */
internal class WebCards(
  private val context: android.content.Context,
  private val store: FeedStore,
  private val repository: FeedRepository,
  private val reviewDocument: (JSONObject) -> JSONObject,
  loadSources: () -> JSONArray,
  private val changed: () -> Unit,
) {
  @Volatile var onReceipt: ((String,String)->Unit)? = null
  @Volatile var enabled = store.webEnabled()
    private set

  private fun row(id: String) = repository.live(id)?.webRow

  private fun update(row: JSONObject, origin: FeedOrigin = FeedOrigin.GUI, operation: FeedOperation = FeedOperation.STATE) {
    repository.commitWeb(row,operation,origin)
  }

  @Synchronized fun reset() {
    runs.values.forEach { it.job?.cancel() }
    drafts.clear()
    failures.clear()
    asks.clear()
    progress.clear()
    selected = null
  }

  private val runs: java.util.concurrent.ConcurrentMap<String,CardRun> = java.util.concurrent.ConcurrentHashMap()
  private val drafts: java.util.concurrent.ConcurrentMap<String,CardDraft> = java.util.concurrent.ConcurrentHashMap()
  /** Why the last run of a card came to nothing, until the next one. */
  private val failures: java.util.concurrent.ConcurrentMap<String,String> = java.util.concurrent.ConcurrentHashMap()

  fun run(id: String): CardRun? = runs[id]
  fun draft(id: String): CardDraft? = drafts[id]
  /** A new card that is being written and is not there yet. */
  fun arriving(id: String) = id in runs && row(id) == null
  /** The last request about [id] was stopped before it was done. */
  @Synchronized fun stopped(id: String) = progress[id]?.optString("status") == "cancelled"
  fun failure(id: String): String? = failures[id]

  /** [run] takes the card over from whatever was changing it. [draft] is what it will write, if it writes a layout. */
  fun start(run: CardRun, draft: CardDraft?) {
    runs.put(run.id,run)?.job?.cancel()
    failures.remove(run.id)
    if (draft == null) drafts.remove(run.id) else drafts[run.id] = draft
    changed()
  }

  fun enter(run: CardRun, step: CardRun.Step, note: String? = null) {
    if (runs[run.id] !== run) return
    run.enter(step,note)
    changed()
  }

  /** The job of [run] is over, in whatever way. [failure] is why it came to nothing. */
  fun finish(run: CardRun, failure: String?) {
    if (!runs.remove(run.id,run)) return
    // What was admitted stays until its page is there. What was not goes at once.
    if (drafts[run.id]?.revision == null) drafts.remove(run.id)
    if (failure != null) failures[run.id] = failure
    changed()
  }

  /** Stops the job that is changing [id] and forgets what it had written. */
  fun cancel(id: String) {
    runs[id]?.job?.cancel()
    drafts.remove(id)
    failures.remove(id)
  }

  /** The draft's page has read the size the author chose. A new card takes its place in the Feed accordingly. */
  fun sized(id: String, size: String) {
    val draft = drafts[id] ?: return
    if (draft.size == size || CardSize.entries.none { it.wire == size }) return
    draft.size = size
    if (row(id) == null) repository.livePending(id,CardSize.entries.first { it.wire == size }.span)
  }

  /** Has operations and nothing that performs them. Presses wait in the queue until something does. */
  fun unattached(row: JSONObject) = row.getJSONObject("card").let { needsLogic(it) && it.isNull("script") }

  /** A card with no row yet: being written, or why it was not. */
  fun status(pending: LiveCard): LiveStatus = runs[pending.id]?.let { status(it,false) }
    ?: LiveStatus(false,false,false,false,pending.failure,null,retry=pending.failure != null)

  private fun status(run: CardRun, hasFormal: Boolean) = LiveStatus(false,hasFormal,run.step != CardRun.Step.ATTACHING,
    run.step == CardRun.Step.ATTACHING,null,null,note=run.note,since=run.since,preview=run.id in drafts)

  @Synchronized operator fun contains(id: String) = row(id) != null || id in progress
  @Synchronized fun get(id: String): JSONObject? = row(id)?.let { JSONObject(it.toString()) }

  // Document and history are immutable between revisions. Copy only mutable
  // runtime values before a transaction, so rollback leaves memory unchanged.
  @Synchronized private fun runtimeCopy(id: String): JSONObject? = row(id)?.let { row ->
    JSONObject().also { copy ->
      row.keys().forEach { key ->
        val value = row.get(key)
        copy.put(key,if (key !in RUNTIME && key != "state") value else when (value) {
          is JSONObject -> JSONObject(value.toString())
          is JSONArray -> JSONArray(value.toString())
          else -> value
        })
      }
    }
  }

  @Synchronized fun deadlines(id: String, revision: String): JSONObject? =
    row(id)?.takeIf { it.optString("revision") == revision }?.optJSONObject("deadlines")?.let { JSONObject(it.toString()) }

  @Synchronized fun record(id: String, revision: String, field: String, value: JSONObject) {
    val row = (if (field == "ledger" || field == "status") row(id) else runtimeCopy(id)) ?: return
    if (!enabled || row.optBoolean("removed") || row.optString("revision") != revision) return
    // A page says on itself what it cannot do, and the receipt repeats it. The rest of it works.
    if (field == "status" && value.optString("phase") == "ready" && !plain(row.getJSONObject("card"))) {
      val unmet = row.getJSONObject("card").optJSONArray("unmet")
      if (unmet != null && unmet.length() > 0) {
        val reason = unmet.optJSONObject(0)?.optString("reason").orEmpty().ifBlank { unmet.optString(0) }
        value.put("phase","blocked").put("message","未能满足："+reason.take(150))
      }
    }
    val previous = row.optJSONObject(field)
    if (field == "status" && (previous?.optString("phase") != value.optString("phase") ||
        value.optString("phase") == "failed" && previous?.optString("message") != value.optString("message")))
      android.os.Handler(android.os.Looper.getMainLooper()).post { changed() }
    row.put(field,JSONObject(value.toString()))
    // The committed page is there, so the draft that stood for it goes.
    if (field == "status" && value.optString("phase") != SUBMITTED) drafts[id]?.let { if (it.revision == revision) drafts.remove(id,it) }
    if (field == "status" || field == "ledger") acknowledge(id,row) else update(row)
  }

  fun status(row: JSONObject): LiveStatus? {
    val now = cardStatus(row)
    val ask = asks[row.getString("id")]?.takeUnless { row.optBoolean("removed") } ?: return now
    return (now ?: LiveStatus(false,true,false,false,null,null))
      .run { if (ask.failure == null) copy(opening=true,since=ask.since) else copy(notOpened=ask.failure) }
  }

  private fun cardStatus(row: JSONObject): LiveStatus? {
    if (row.optBoolean("removed")) return null
    val id = row.getString("id")
    runs[id]?.let { return status(it,true) }
    if (unattached(row)) return LiveStatus(false,true,false,false,failures[id] ?: UNATTACHED,null,retry=true,unattached=true)
    failures[id]?.let { return LiveStatus(false,true,false,false,it,null,retry=true) }
    val status = row.optJSONObject("status")
    val phase = status?.optString("phase")
    if (phase == null || phase == "unmounted") return null
    return LiveStatus(false,true,false,false,status.optString("message").takeIf { phase == "failed" },null,
      sourcePhase = phase.takeIf { it in setOf("needsConsent","unavailable","blocked") },preview=id in drafts)
  }

  private val mounted = HashMap<String,Pair<String,(JSONObject)->Unit>>()
  private val progress = object : LinkedHashMap<String,JSONObject>() {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String,JSONObject>) = size > 100
  }
  private fun acknowledge(id: String,row: JSONObject) {
    val receipt = progress[id] ?: return
    if (receipt.optString("revision") != row.optString("revision")) return
    val status = row.optJSONObject("status") ?: return
    val phase = status.optString("phase")
    if (phase == SUBMITTED || phase == "unmounted") return
    val elapsed = android.os.SystemClock.elapsedRealtime() - receipt.getLong("startedElapsedMs")
    if (!receipt.has("mountedMs")) receipt.put("mountedMs",elapsed)
    val needs = row.getJSONObject("card").getJSONObject("needs")
    val ledger = row.optJSONObject("ledger")
    val frames = needs.keys().asSequence().count { ledger?.optJSONObject(it)?.has("firstFrameMs") == true }
    if ((frames > 0 || needs.length() == 0 && phase in setOf(WAITING,CONNECTING,"ready")) && !receipt.has("firstContentMs"))
      receipt.put("firstContentMs",elapsed)
    if (phase == "ready") {
      // A page may read a source in a press only. Its status waits for what it has asked for.
      if (frames < needs.length() && !plain(row.getJSONObject("card"))) return
      if (!receipt.has("readyMs")) receipt.put("readyMs",elapsed)
    }
    if (receipt.optString("status") !in setOf("submitted","blocked")) return
    val changed = receipt.optJSONArray("changed")?.strings().orEmpty()
    val result = when (status.optString("phase")) {
      // Applied is said only of a change that was seen, in the picture or in where the card is. Of a page that its text is another one.
      "ready" -> if (receipt.optBoolean("created") || "look" in changed || "page" in changed || "placement" in changed) "applied" else "unchanged"
      "needsConsent","unavailable","blocked" -> "blocked"
      "failed" -> "failed"
      else -> return
    }
    if (receipt.optString("status") == result) return
    val missing = receipt.optJSONArray("unmet")
    val detail = when {
      result == "unchanged" -> if (changed.any { it in FUNCTION }) "卡片的功能已更改，外观没有变化 · " else "卡片看起来没有变化 · "
      result != "applied" || receipt.optBoolean("created") -> ""
      "page" in changed -> "卡片已改写，外观未比对 · "
      "look" !in changed -> "卡片已移动 · "
      "text" in changed -> "预览文字已更改 · "
      else -> "预览外观已更改 · "
    }
    val reason = detail + status.getString("message") + if (missing != null && missing.length() > 0) " · 未能满足：$missing" else ""
    receipt.put("status",result).put("reason",reason)
    android.os.Handler(android.os.Looper.getMainLooper()).post { onReceipt?.invoke(id,reason) }
  }

  /** A new card is on screen as being written from the moment it is asked for. */
  fun begin(id: String, title: String, placement: String) {
    if (enabled) repository.liveBegin(title,CardPlacement.entries.single { it.wire == placement },id)
  }
  /** Nothing came of a new card. It stays with its [failure] until dismissed, or goes when there is none. */
  fun ended(id: String, failure: String?) { if (row(id) == null) repository.liveWriting(id,false,failure?.takeIf { enabled }) }

  @Synchronized fun progress(id: String, update: JSONObject) {
    if (update.optString("status") != "accepted" && progress[id]?.optString("requestId") != update.optString("requestId")) return
    if (update.optString("status") == "accepted") {
      update.put("startedElapsedMs",android.os.SystemClock.elapsedRealtime())
    } else {
      val previous = progress[id] ?: return
      for (key in listOf("startedElapsedMs","mountedMs","firstContentMs","readyMs")) update.put(key,previous.opt(key))
    }
    progress[id] = JSONObject(update.toString())
    row(id)?.let { acknowledge(id,it) }
    update.put("status",progress[id]?.optString("status"))
  }
  private var selected: String? = null

  @Synchronized fun visibleFeed(): Set<String> = if (!enabled) emptySet() else mounted.keys.filterTo(linkedSetOf()) { id ->
    val row = row(id)
    row != null && !row.optBoolean("removed") && row.optString("placement") == "feed" &&
      row.optString("revision") == mounted[id]?.first
  }

  @Synchronized fun selectedFeed() = selected?.takeIf { it in visibleFeed() }

  @Synchronized fun mount(id: String, revision: String, callback: (JSONObject)->Unit): AutoCloseable {
    val slot = Pair(revision,callback)
    mounted[id] = slot
    return AutoCloseable {
      synchronized(this) {
        if (mounted.remove(id,slot)) {
          if (selected == id) selected = null
          android.os.Handler(android.os.Looper.getMainLooper()).post { changed() }
          row(id)?.takeIf { it.optString("revision") == revision }
            ?.put("status",JSONObject().put("phase","unmounted").put("message","未在屏幕上显示"))
        }
      }
    }
  }
  @Synchronized fun signal(id: String, revision: String, event: JSONObject) {
    if (!enabled || row(id)?.optString("revision") != revision) return
    mounted[id]?.takeIf { it.first == revision }?.second?.invoke(event)
  }
  private val directory by lazy {
    loadSources().let { items -> (0 until items.length()).map { items.getJSONObject(it) }.associateBy { it.getString("id") } }
  }

  val described: Collection<JSONObject> get() = directory.values

  fun knows(source: String) = source in directory

  fun source(id: String) = directory[id] ?: throw FeedException("INVALID_CARD","此数据源尚不可用：$id",
    "Source IDs are exactly: "+directory.keys.joinToString()+". A card that uses only its own inputs, buttons, random numbers or a timer needs no source: \"needs\":{} and outputs with an id instead of data-field.",id,"source")

  fun sourceMode(need: JSONObject): String {
    val modes = source(need.getString("source")).getJSONArray("modes").strings()
    return if (need.optBoolean("snapshot") || need.optString("mode") == "read") "read"
    else modes.first { it != "read" }
  }

  /** The renderer's component catalog. Read from the installed renderer, so it always matches the code that draws it. */
  val components: JSONArray get() {
    val installed = runCatching { context.packageManager.getPackageInfo(WebPreview.PACKAGE,0).lastUpdateTime }.getOrNull() ?: return JSONArray()
    catalog?.takeIf { it.first == installed }?.let { return it.second }
    return runCatching {
      context.createPackageContext(WebPreview.PACKAGE,0).assets.open("components.json").bufferedReader().use { JSONArray(it.readText()) }
    }.getOrDefault(JSONArray()).also { catalog = installed to it }
  }
  @Volatile private var catalog: Pair<Long,JSONArray>? = null

  /** The parts of an author's reply, by the parser that will show it: whole, html, css, size, rest, controls and names. */
  fun read(reply: String): JSONObject = reviewDocument(JSONObject().put("read",reply))

  /** The parts of a plain page out of an author's reply, without what a card may never have. */
  fun page(reply: String): JSONObject = reviewDocument(JSONObject().put("page",reply))

  fun warmPreview() = runCatching { WebPreview.warm(context) }.getOrNull()

  fun layoutSchema() = org.agentos.agent.home.cards.AuthorRoute.schema(directory.values)

  /** What an author needs of each source. That args takes nothing else is said once, in front of the list. */
  fun sources() = "args takes the properties of argsSchema and no others.\n"+directory.values.joinToString("\n") { spec ->
    JSONObject().put("id",spec.getString("id")).put("title",spec.getString("title"))
      .put("argsSchema",undecorated(spec.getJSONObject("argsSchema")).apply { remove("additionalProperties") })
      .put("valueSchema",undecorated(spec.getJSONObject("valueSchema")))
      .put("examples",spec.getJSONArray("examples")).toString()
  }

  /** A schema without the names it gives fields and codes for display. A property may itself be called title. */
  private fun undecorated(schema: JSONObject): JSONObject = JSONObject().also { copy ->
    schema.keys().forEach { key ->
      val part = schema.get(key)
      when {
        // The description of a value with a name is for the parts too. One without a name was written for authors.
        key in listOf("title","oneOf","prefixItems") || key == "description" && schema.opt("title") is String -> Unit
        key == "properties" && part is JSONObject -> copy.put(key,JSONObject().also { all -> part.keys().forEach { all.put(it,undecorated(part.getJSONObject(it))) } })
        key == "items" && part is JSONObject -> copy.put(key,undecorated(part))
        else -> copy.put(key,part)
      }
    }
  }

  fun canReuseBehavior(old: JSONObject, next: JSONObject): Boolean {
    val previous = old.getJSONObject("card")
    if (previous.isNull("script") || previous.optString("script").isBlank() || !next.isNull("script")) return false
    if (!same(previous.getJSONObject("needs"),next.getJSONObject("needs"))) return false
    fun contract(doc: JSONObject) = JSONObject(doc.getJSONObject("actions").toString()).apply {
      keys().forEach { getJSONObject(it).remove("label") }
    }
    return same(contract(previous),contract(next)) && old.optJSONObject("review")?.has("targets") == true
  }

  private fun same(a: Any?, b: Any?): Boolean = when {
    a is JSONObject && b is JSONObject -> a.length() == b.length() &&
      a.keys().asSequence().all { b.has(it) && same(a.get(it),b.get(it)) }
    a is JSONArray && b is JSONArray -> a.length() == b.length() &&
      (0 until a.length()).all { same(a.get(it),b.get(it)) }
    else -> a == b
  }

  // Only the host reads the directory. Send neither its results nor the
  // resolved package back to the author or to the WebView.
  private fun navigation(doc: JSONObject, installed: () -> JSONArray? = { runCatching { installedApps() }.getOrNull() }): JSONObject {
    val resolved = JSONObject()
    val actions = doc.getJSONObject("actions")
    val apps by lazy(installed)
    actions.keys().forEach { key ->
      val action = actions.getJSONObject(key)
      val capability = action.getString("capability")
      if (capability == "send") {
        val app = action.getJSONObject("args").getString("package")
        if (runCatching { context.packageManager.getApplicationInfo(app,0) }.isFailure)
          resolved.put(key,JSONObject().put("reason","未安装 $app，无法发送"))
        return@forEach
      }
      if (capability !in setOf("open-app","open-url")) return@forEach
      val target = JSONObject()
      resolved.put(key,target)
      try {
        val args = action.optJSONObject("args") ?: JSONObject()
        if (capability == "open-app") {
          val label = args.optString("label").trim()
          val pkg = if (label.isEmpty()) args.optString("package") else {
            val list = apps ?: throw FeedException("UNAVAILABLE","请先授权读取已安装应用")
            (0 until list.length()).map(list::getJSONObject).singleOrNull {
              it.optBoolean("launchable") && label.equals(it.optString("label"),ignoreCase=true)
            }?.getString("package") ?: throw FeedException("UNAVAILABLE","找不到唯一可打开的应用")
          }
          target.put("package",pkg)
        } else target.put("url",args.optString("url"))
        FeedActions.navigation(context,capability,target)
      } catch (failure: FeedException) {
        target.put("reason",failure.message)
      }
    }
    return resolved
  }

  /** Sample data answers whatever is asked, so arguments the source will refuse on the phone are refused here, by the schema it publishes. */
  private fun checkArgs(alias: String, need: JSONObject, source: JSONObject) {
    val schema = source.optJSONObject("argsSchema") ?: return
    val fields = schema.getJSONObject("properties")
    val given = if (need.isNull("args")) JSONObject() else need.optJSONObject("args")
    fun accepted(field: JSONObject, value: Any): Boolean = when {
      field.has("const") -> value == field.get("const")
      field.getString("type") == "integer" -> value is Int && value >= field.optInt("minimum",0)
      else -> value is String && value.length in field.optInt("minLength",0)..field.optInt("maxLength",Int.MAX_VALUE) &&
        (!field.has("pattern") || Regex(field.getString("pattern")).matches(value))
    }
    val wrong = if (given == null) "args" else schema.getJSONArray("required").strings().firstOrNull { !given.has(it) }
      ?: given.keys().asSequence().firstOrNull { !fields.has(it) || !accepted(fields.getJSONObject(it),given.get(it)) } ?: return
    throw FeedException("INVALID_CARD","数据源 ${source.getString("id")} 的参数不对：$wrong",
      if (fields.length() == 0) "This source takes no arguments: \"args\":{}." else "args matches this schema: $schema",JSONObject().put(alias,need).toString(),"source-args:"+source.getString("id"))
  }

  /**
   * Whether [after] looks different from [before], by every pixel of both with the same readings and the values that are
   * [saved]. Null when one of them could not be drawn, which is no evidence of a change.
   */
  private fun looksDifferent(before: JSONObject, after: JSONObject, saved: JSONObject?): Boolean? {
    if (CardSize.of(before) != CardSize.of(after)) return true
    fun picture(doc: JSONObject) = java.util.concurrent.CompletableFuture.supplyAsync {
      runCatching {
        val initial = JSONObject(doc.getJSONObject("initial").toString())
        saved?.keys()?.forEach { if (initial.has(it)) initial.put(it,saved.get(it)) }
        val input = drawable(doc).put("initial",initial).put("look",true)
        // A large card is as tall as its content, so the picture is as tall as such a card can be.
        input.optJSONObject("viewport")?.takeUnless { CardSize.of(doc).square }?.put("height",720)
        reviewDocument(input).getString("picture")
      }.getOrNull()
    }
    val first = picture(before)
    val second = picture(after).join() ?: return null
    return first.join()?.let { it != second }
  }

  /** The file with sample readings and the room its size has. */
  private fun drawable(doc: JSONObject): JSONObject {
    val needs = doc.getJSONObject("needs")
    val samples = JSONObject()
    needs.keys().forEach { alias ->
      val need = needs.getJSONObject(alias)
      val source = source(need.getString("source"))
      if (sourceMode(need) !in source.getJSONArray("modes").strings())
        throw FeedException("INVALID_CARD","数据源不支持这种读取方式",fault="source-mode")
      checkArgs(alias,need,source)
      samples.put(alias,source.optJSONArray("examples") ?: throw FeedException("UNAVAILABLE","请更新数据源服务"))
    }
    val input = JSONObject(doc.toString()).put("samples",samples)
    // A document from before sizes is checked on the page it was made for.
    val size = CardSize.of(doc)
    if (doc.has("size")) {
      val room = size.width - (if (ownsPadding(doc)) 0 else 2*CardSize.PADDING)
      val chrome = (if (needs.length() > 0) CardSize.SOURCE_LINE else 0) + (if (hostActions(doc).isEmpty()) 0 else CardSize.ACTION)
      val under = if (chrome > 0 && ownsPadding(doc)) chrome+CardSize.PADDING else chrome
      input.put("viewport",JSONObject().put("width",room).put("height",if (size.square) room-under else 400))
    }
    input.remove("reuseTargets")
    return input
  }

  private fun preview(doc: JSONObject, old: JSONObject? = null): JSONObject {
    val input = drawable(doc)
    val targets = navigation(doc)
    val unmet = JSONArray(doc.getJSONArray("unmet").toString())
    targets.keys().forEach { key ->
      val reason = targets.getJSONObject(key).optString("reason")
      if (reason.isNotBlank()) unmet.put(JSONObject().put("actionId",key)
        .put("request",doc.getJSONObject("actions").getJSONObject(key).getString("label")).put("reason",reason))
    }
    if (old != null && canReuseBehavior(old,doc)) {
      input.put("script",old.getJSONObject("card").getString("script"))
        .put("reuseTargets",old.getJSONObject("review").getJSONArray("targets"))
    }
    val report = reviewDocument(input).put("navigation",targets).put("unmet",unmet)
    if (old != null) {
      val shown = JSONObject(doc.toString())
      if (report.optBoolean("reused")) shown.put("script",input.get("script"))
      report.put("look",looksDifferent(old.getJSONObject("card"),shown,old.optJSONObject("state")))
    }
    return report
  }

  fun reveal(id: String) = org.agentos.agent.home.assistant.TakuLivePanels.opener(context)(id)

  @Synchronized fun state(id: String, rev: String, values: JSONObject? = null, version: Long? = null, origin: FeedOrigin = FeedOrigin.GUI): JSONObject {
    val row = row(id) ?: missing()
    // A page that is replaced by an edit hands over the last it stored as it goes.
    val replaced = values != null && version == null && plain(row.getJSONObject("card")) && row.optJSONObject("previous")?.optString("revision") == rev
    if (!enabled || row.optBoolean("removed") || row.getString("revision") != rev && !replaced) throw FeedException("CONFLICT","卡片已更改")
    val data = JSONObject(row.getJSONObject("state").toString())
    if (values != null) {
      if (version != null && row.optLong("stateRevision") != version) throw FeedException("CONFLICT","数据已更改")
      // Only a page takes a value away, by null.
      values.keys().forEach { if (plain(row.getJSONObject("card")) && values.isNull(it)) data.remove(it) else data.put(it,values.get(it)) }
      require(data.toString().toByteArray().size <= 65536)
      val next = row.optLong("stateRevision")+1
      val nextRow = JSONObject().also { copy -> row.keys().forEach { copy.put(it,row.get(it)) } }
      update(nextRow.put("state",data).put("stateRevision",next),origin)
    }
    return JSONObject().put("values",data).put("version",checkNotNull(row(id)).optLong("stateRevision"))
  }

  @Synchronized fun timer(id: String, revision: String, key: String, at: Long?, origin: FeedOrigin = FeedOrigin.GUI): JSONObject {
    val row = runtimeCopy(id) ?: missing()
    if (!enabled || row.optBoolean("removed") || row.optString("revision") != revision)
      throw FeedException("CONFLICT","卡片已更改")
    if (key.length !in 1..80 || at != null && at <= 0) throw FeedException("INVALID_ARGUMENT","计时器名称或时间无效")
    val timers = row.optJSONObject("deadlines") ?: JSONObject()
    if (at == null) timers.remove(key)
    else {
      if (timers.length() >= 32 && !timers.has(key)) throw FeedException("BUSY","计时器数量已达上限")
      timers.put(key,at)
    }
    update(row.put("deadlines",timers),origin)
    signal(id,revision,JSONObject().put("event","reschedule"))
    return JSONObject().put("key",key).put("at",at ?: JSONObject.NULL)
  }

  @Synchronized fun takeDue(id: String, revision: String, key: String, at: Long): Boolean {
    val row = runtimeCopy(id) ?: return false
    val timers = row.optJSONObject("deadlines") ?: return false
    if (!enabled || row.optBoolean("removed") || row.optString("revision") != revision ||
        timers.optLong(key) != at || at > System.currentTimeMillis()) return false
    timers.remove(key)
    update(row)
    return true
  }

  private val running = mutableSetOf<String>()

  /** Never open offscreen data leases. A concurrent mount defers to the same FIFO. */
  private fun resumeLocal(id: String) {
    val row = row(id) ?: return
    val doc = row.getJSONObject("card")
    if (!enabled || id in mounted || id in running || row.optBoolean("removed") ||
        doc.isNull("script") || doc.getJSONObject("needs").length() != 0) return
    val event = row.optJSONArray("pending")?.optJSONObject(0) ?: return
    val revision = row.getString("revision")
    val version = row.optLong("stateRevision")
    val snapshot = JSONObject(doc.toString()).put("initial",JSONObject(row.getJSONObject("state").toString()))
    val action = JSONObject().put("event",event).put("version",version)
    running.add(id)
    java.util.concurrent.ForkJoinPool.commonPool().execute {
      val values = runCatching {
        WebPreview.review(context,snapshot,action).getJSONObject("values").also {
          require(it.toString().toByteArray().size <= 65536)
        }
      }.getOrNull()
      synchronized(this) {
        running.remove(id)
        val current = runtimeCopy(id) ?: return@synchronized
        if (!enabled || current.optBoolean("removed") || current.optString("revision") != revision) return@synchronized
        val pending = current.optJSONArray("pending") ?: return@synchronized
        val token = event.getString("eventId")
        if (pending.optJSONObject(0)?.optString("eventId") != token) return@synchronized
        if (values != null && current.optLong("stateRevision") == version) {
          pending.remove(0)
          rememberEvent(id,current.put("state",values).put("stateRevision",version+1),token)
          signal(id,revision,JSONObject().put("event","state").put("values",values).put("version",version+1))
          resumeLocal(id)
        }
        signal(id,revision,JSONObject().put("event","drain"))
      }
    }
  }

  /** What a page turned out to need once it was open: its sources, or the room of a large card. It stays the same revision. */
  @Synchronized fun amend(id: String, revision: String, field: String, value: Any) {
    val row = get(id) ?: return
    val doc = row.getJSONObject("card")
    if (!enabled || row.optBoolean("removed") || row.optString("revision") != revision || same(doc.opt(field),value)) return
    doc.put(field,value)
    repository.commitWeb(row,FeedOperation.FINALIZE,FeedOrigin.GUI)
  }

  /** What a page asked for in a press that Home saw: checked, done and recorded like the declared actions of other cards. */
  fun effect(id: String, revision: String, kind: String, what: String) {
    if (!enabled || row(id)?.optString("revision") != revision) throw FeedException("CONFLICT","卡片已更改")
    if (what.isBlank()) throw FeedException("INVALID_ARGUMENT","操作没有内容")
    when (kind) {
      "open" -> {
        val url = "://" in what
        val action = JSONObject().put("capability",if (url) "open-url" else "open-app").put("args",JSONObject().put(if (url) "url" else "label",what))
        val apps = if (url) null else installedApps(PRESS_WAIT_MS)
        val target = navigation(JSONObject().put("actions",JSONObject().put(kind,action))) { apps }.getJSONObject(kind)
        if (target.has("reason")) throw FeedException("UNAVAILABLE",target.getString("reason"))
        FeedActions.web(context,action.getString("capability"),target)
      }
      "ask" -> ask(id,JSONObject().put("prompt",what))
      "share" -> FeedActions.shareSheet(context,what)
      else -> throw FeedException("UNKNOWN_ACTION","此卡片没有该操作")
    }
    synchronized(this) { runtimeCopy(id)?.let { rememberEvent(id,it,UUID.randomUUID().toString()) } }
  }

  /** A question of a card that is on its way to the conversation, or why it did not get there. */
  private class Ask(val since: Long, val failure: String? = null)
  private val asks: java.util.concurrent.ConcurrentMap<String,Ask> = java.util.concurrent.ConcurrentHashMap()

  /** Opening the conversation can take seconds. The card says so meanwhile, and a second press opens nothing more. */
  private fun ask(id: String, args: JSONObject): JSONObject {
    val mine = Ask(android.os.SystemClock.elapsedRealtime())
    synchronized(asks) {
      if (asks[id]?.failure == null && id in asks) throw FeedException("BUSY","正在打开对话")
      asks[id] = mine
    }
    fun show() { android.os.Handler(android.os.Looper.getMainLooper()).post { changed() } }
    show()
    try {
      return FeedActions.web(context,"assistant",args).also { asks.remove(id,mine) }
    } catch (failure: Exception) {
      val code = (failure as? FeedException)?.code
      asks.replace(id,mine,Ask(mine.since,when (code) {
        "GATEWAY_UNAVAILABLE","RUNTIME_UNAVAILABLE","THREAD_UNAVAILABLE" -> "助理暂时不可用（$code）"
        else -> failure.message ?: code ?: "没有说明原因"
      }))
      throw failure
    } finally { show() }
  }

  private val offered = mutableSetOf<String>()

  /** True once for each version of a card that was asked for since Home started: its consent sheet may open by itself. */
  @Synchronized fun offersConsent(id: String, revision: String) = progress[id]?.optString("revision") == revision && offered.add(revision)

  /**
   * Allows all of [asked], requests by name, through [consent]. Returns those that were not, with the reason. A source
   * that is allowed for one scope only has the last one asked for.
   */
  fun allow(asked: Map<String,JSONObject>, consent: (JSONObject) -> Unit): Map<String,JSONObject> {
    val failed = LinkedHashMap<String,JSONObject>()
    for ((source,needs) in asked.entries.groupBy { it.value.getString("source") }) {
      val args = needs.last().value.optJSONObject("args")
      var scoped = false
      val refusal = runCatching {
        scoped = source(source).optBoolean("scoped")
        consent(JSONObject().put("source",source).put("operation","grant").put("args",args))
      }.exceptionOrNull()
      for ((name,need) in needs) {
        val reason = if (refusal != null) "没有允许成功：${refusal.message}"
          else if (scoped && "${need.optJSONObject("args")}" != "$args") "这个来源一次只能允许一个范围"
          else continue
        failed[name] = JSONObject(need.toString()).put("reason",reason)
      }
    }
    return failed
  }

  /** The list, or why there is none. After [waitMs] it is given up, and what comes later is not used. */
  private fun installedApps(waitMs: Long = Long.MAX_VALUE): JSONArray = runBlocking {
    // On a thread of its own: a call that is under way cannot be interrupted, only left.
    val reading = CoroutineScope(Dispatchers.IO).async { runCatching { AgentGateway(context.contentResolver).read(JSONObject().put("source",APPS)) } }
    val answer = try { withTimeoutOrNull(waitMs) { reading.await() } } finally { reading.cancel() }
    if (answer == null || (answer.exceptionOrNull() as? GatewayException)?.code == "BUSY") throw FeedException("UNAVAILABLE","手机正忙，请再试一次")
    val o = answer.getOrNull()
    if (o?.optString("status") in setOf("needsConsent","denied")) throw FeedException("NEEDS_CONSENT","请先授权读取已安装应用")
    o?.optJSONObject("value")?.optJSONArray("apps") ?: throw FeedException("UNAVAILABLE","暂时读不到已安装应用")
  }

  private val launching = mutableSetOf<Pair<String,String>>()

  fun action(id: String, p: JSONObject, rev: String? = null, origin: FeedOrigin = FeedOrigin.GUI): JSONObject {
    val row = runtimeCopy(id) ?: missing()
    val current = row.getString("revision")
    if (!enabled || row.optBoolean("removed") || rev != null && rev != current) throw FeedException("CONFLICT","卡片已更改")
    val name = p.getString("actionId")
    val action = row.getJSONObject("card").getJSONObject("actions").optJSONObject(name)
      ?: throw FeedException("UNKNOWN_ACTION","此卡片没有该操作")
    val capability = action.getString("capability")
    val target = row.optJSONObject("review")?.optJSONObject("navigation")?.optJSONObject(name)
    if (target?.has("reason") == true) throw FeedException("UNAVAILABLE",target.getString("reason"))
    val args = target ?: action.optJSONObject("args") ?: JSONObject()
    val eventId = p.optString("requestId").ifBlank { UUID.randomUUID().toString() }
    require(eventId.length in 1..100)
    if (capability == "script") {
      synchronized(this) {
        val latest = runtimeCopy(id) ?: missing()
        if (!enabled || latest.getString("revision") != current) throw FeedException("CONFLICT","卡片已更改")
        val pending = latest.optJSONArray("pending") ?: JSONArray()
        if (latest.optJSONArray("completed")?.strings()?.contains(eventId) == true)
          return JSONObject().put("eventId",eventId).put("status","completed")
        if (pending.length() >= 32) throw FeedException("BUSY","操作队列已满")
        if ((0 until pending.length()).none { pending.getJSONObject(it).getString("eventId") == eventId }) {
          pending.put(JSONObject().put("event","action").put("name",name).put("eventId",eventId)
            .put("values",p.optJSONObject("values") ?: latest.getJSONObject("state")).put("at",System.currentTimeMillis()))
          update(latest.put("pending",pending),origin,FeedOperation.ACTION)
        }
        resumeLocal(id)
        signal(id,current,JSONObject().put("event","drain"))
      }
      return JSONObject().put("eventId",eventId).put("status","queued")
    }
    synchronized(this) {
      val latest = runtimeCopy(id) ?: missing()
      if (!enabled || latest.getString("revision") != current) throw FeedException("CONFLICT","卡片已更改")
      if (latest.optJSONArray("completed")?.strings()?.contains(eventId) == true)
        return JSONObject().put("eventId",eventId).put("status","alreadyRequested")
      if (!launching.add(id to eventId)) throw FeedException("BUSY","正在请求操作")
    }
    try {
      val result = if (capability == "send") {
        Intent.ShareText(args.getString("package"),args.getString("text"))
        FeedActions.confirmWebShare(context,id,current,name,eventId)
      } else if (capability == "assistant") ask(id,args)
      else FeedActions.web(context,capability,args)
      synchronized(this) { runtimeCopy(id)?.let { rememberEvent(id,it,eventId,origin) } }
      return result.put("eventId",eventId)
    } finally {
      synchronized(this) { launching.remove(id to eventId) }
    }
  }

  private fun rememberEvent(id: String,row: JSONObject,token: String, origin: FeedOrigin = FeedOrigin.GUI) {
    val completed = row.optJSONArray("completed") ?: JSONArray()
    if (completed.length() >= 64) completed.remove(0)
    update(row.put("completed",completed.put(token)).put("lastEvent",token),origin,FeedOperation.ACTION)
  }

  @Synchronized fun next(id: String, rev: String, completed: String? = null): JSONObject? {
    if (id in running) return null
    val row = runtimeCopy(id) ?: return null
    if (!enabled || row.getString("revision") != rev || row.optBoolean("removed")) return null
    val queue = row.optJSONArray("pending") ?: return null
    if (completed != null && queue.optJSONObject(0)?.optString("eventId") == completed) {
      queue.remove(0)
      rememberEvent(id,row,completed)
    }
    return queue.optJSONObject(0)
  }

  fun call(route: String,p: JSONObject, create: Boolean = false, author: String? = null, origin: FeedOrigin = FeedOrigin.AGENT,
    /** What the card was made from, from the parts author alone. A document that brings such a record of its own loses it. */
    admitted: JSONObject? = null, made: JSONObject? = null): JSONObject {
    require(route.startsWith("feed/"))
    val method = if (route == "feed/write" && !p.has("card") && p.has("script")) "attach" else route
    if (!enabled && method != "feed/webMode") throw FeedException("WEB_DISABLED","网页卡片已关闭")
    if (method in setOf("feed/action","feed/input","feed/timer","feed/region") && row(p.optString("id"))?.let { plain(it.getJSONObject("card")) } == true)
      throw FeedException("NOT_AVAILABLE","This card is a plain page. Pressing its buttons and filling in its fields by name is not available yet. Read it with feed/get and feed/state, change it with feed/panel.")
    if (method == "feed/region") {
      val id = p.getString("id")
      val row = get(id) ?: missing()
      val rev = row.getString("revision")
      if (row.optBoolean("removed") || p.has("base") && rev != p.getString("base")) throw FeedException("CONFLICT","卡片已更改")
      val result = CardRegions.execute(context,row,p)
      if (p.getString("operation") in setOf("bind","unbind")) signal(id,rev,JSONObject().put("event","refreshRegions"))
      return result
    }
    if (method == "feed/action") return action(p.getString("id"),p,p.optString("base").ifBlank { null },origin)
    val review = when (method) {
      "feed/write","feed/review" -> {
        val doc = p.getJSONObject("card")
        // Only a page's own author writes one. Nobody checks it, it is sanitised.
        if (author == null || !plain(doc)) validate(doc)
        val existing = p.optString("id").takeIf { it.isNotEmpty() && !create }?.let { get(it) ?: missing() }
        if (existing != null && existing.getString("revision") != p.optString("base")) throw FeedException("CONFLICT","卡片已更改")
        val report = admitted ?: preview(doc,existing)
        if (author != null && existing != null && method == "feed/review") {
          val before = existing.getJSONObject("card")
          if (report.opt("look") == false && FUNCTION.all { it == "script" && report.optBoolean("reused") || same(before.opt(it),doc.opt(it)) })
            throw FeedException("NO_CHANGE","预览没有可见变化，保留了原版",
              "An edit changes what the card shows. Every pixel is as it was. Pictures from the network are not loaded: draw with CSS or an inline SVG, or say in unmet what cannot be done.")
        }
        if (method != "feed/review" && existing != null && needsLogic(doc) && doc.isNull("script")) {
          if (!report.optBoolean("reused")) throw FeedException("REQUIRES_SCRIPT","需要重新连接操作")
          doc.put("script",existing.getJSONObject("card").getString("script"))
        }
        report
      }
      "attach" -> {
        val row = get(p.getString("id")) ?: missing()
        if (row.getString("revision") != p.getString("base")) throw FeedException("CONFLICT","卡片已更改")
        val doc = row.getJSONObject("card").put("script",p.getString("script"))
        validate(doc)
        val report = admitted ?: preview(doc)
        // The layout was written before its behavior, so what the edit changed is known only now. A first version is all new.
        val before = row.optJSONObject("previous")
        report.put("look",if (before == null) true else looksDifferent(before.getJSONObject("card"),doc,row.optJSONObject("state")))
      }
      else -> null
    }
    if (method == "feed/review") return checkNotNull(review)
    val result = synchronized(this) {
      if (method == "feed/webMode") {
        if (p.has("enabled")) {
          val mode = p.getBoolean("enabled")
          repository.commitWebMode(mode,origin)
          enabled = mode
          if (!enabled) reset()
        }
        JSONObject().put("enabled",enabled).put("ids",JSONArray(repository.webIds()))
      } else {
        if (!enabled) throw FeedException("WEB_DISABLED","网页卡片已关闭")
        val id = p.optString("id").ifEmpty { "live."+UUID.randomUUID().toString().take(12) }
        if (author != null && progress[id]?.optString("requestId") != author) throw FeedException("CONFLICT","请求已取消")
        val old = get(id)
        if (method == "feed/get") return (old ?: progress[id]?.let { JSONObject(it.toString()) } ?: missing()).also {
          it.put("run",runs[id]?.json() ?: JSONObject.NULL)
          // Never the card: what an author has written so far, unchecked, without behavior and never recorded as state.
          it.put("preview",drafts[id]?.let { draft -> JSONObject().put("committed",false).put("size",draft.size).put("text",draft.text.value.text) } ?: JSONObject.NULL)
          it.put("ask",asks[id]?.let { ask -> JSONObject().put("status",if (ask.failure == null) "opening" else "failed").put("reason",ask.failure ?: JSONObject.NULL) } ?: JSONObject.NULL)
          val failure = if (id in runs) null else failures[id] ?: repository.live(id)?.failure ?: UNATTACHED.takeIf { _ -> old != null && unattached(old) }
          it.put("failure",failure ?: JSONObject.NULL).put("canRetry",failure != null)
          if (old != null) {
            it.put("selected",id == selectedFeed()).put("visibleFeed",id in visibleFeed())
            it.put("canUndo",it.remove("previous") != null)
            it.put("request",progress[id])
          }
        }
        if (create && (old != null || store.liveCards().any { it.first == id })) throw FeedException("CONFLICT","卡片已存在")
        /** For an edit: whether its picture is another one, when both could be drawn. */
        var different: Boolean? = null
        val row = old ?: JSONObject().put("id",id).put("created",System.currentTimeMillis()).put("placement","page")
        if (p.has("base") && p.getString("base") != row.optString("revision")) throw FeedException("CONFLICT","卡片已更改")
        when (method) {
          "feed/timer" -> {
            val at = when (p.getString("operation")) {
              "schedule" -> p.getLong("at")
              "cancel" -> null
              else -> throw FeedException("INVALID_ARGUMENT","未知计时器操作")
            }
            return timer(id,(old ?: missing()).getString("revision"),p.getString("key"),at,origin)
          }
          "feed/manageSources" -> {
            val revision = (old ?: missing()).getString("revision")
            if (mounted[id]?.first != revision) throw FeedException("NOT_VISIBLE","请先打开卡片")
            if (row.getJSONObject("card").getJSONObject("needs").length() == 0)
              throw FeedException("NO_SOURCES","卡片没有数据来源")
            signal(id,revision,JSONObject().put("event","consent"))
            return JSONObject().put("id",id).put("status","requested")
          }
          "feed/select" -> {
            if (id !in visibleFeed()) throw FeedException("NOT_VISIBLE","请先打开信息流中的卡片")
            selected = if (p.optBoolean("selected",true)) id else selected?.takeUnless { it == id }
            return JSONObject().put("id",id).put("selected",selected == id)
          }
          "feed/input" -> {
            val rev = (old ?: missing()).getString("revision")
            val state = state(id,rev,p.getJSONObject("values"),origin=origin)
            signal(id,rev,state.put("event","state"))
            return state
          }
          "attach" -> {
            val rev = (old ?: missing()).getString("revision")
            require(p.getString("base") == rev)
            val script = p.getString("script")
            require(script.isNotBlank() && script.length <= 48000)
            val file = row.getJSONObject("card")
            if (!needsLogic(file) || !file.isNull("script") && file.optString("script").isNotBlank())
              throw FeedException("CONFLICT","卡片已连接或无需连接")
            file.put("script",script)
            failures.remove(id)
            p.optJSONArray("unmet")?.let { extra ->
              val missing = file.getJSONArray("unmet")
              repeat(extra.length()) { i ->
                if ((0 until missing.length()).none { same(missing.get(it),extra.get(i)) }) missing.put(extra.get(i))
              }
            }
            repository.commitWeb(row,FeedOperation.FINALIZE,origin)
            resumeLocal(id)
            signal(id,rev,JSONObject().put("event","attach").put("script",script))
            return JSONObject().put("id",id).put("revision",rev).put("status","attaching")
              .put("behaviorMs",review?.opt("behaviorMs")).put("look",review?.opt("look"))
          }
          "feed/state" -> return JSONObject().put("state",(old ?: missing()).getJSONObject("state"))
          "feed/write" -> {
            if (!create && p.has("id") && old == null) missing()
            val doc = JSONObject(p.getJSONObject("card").toString())
            doc.remove(org.agentos.agent.home.cards.PartsAuthor.MADE)
            if (author == null || !plain(doc)) validate(doc)
            if (old?.optBoolean("removed") == true) throw FeedException("CARD_REMOVED","请先恢复卡片")
            review?.remove("reused")
            review?.remove("behaviorMs")
            different = review?.remove("look") as? Boolean
            val previous = old?.optJSONObject("card")
            if (previous != null && different == false && FUNCTION.all { same(previous.opt(it),doc.opt(it)) })
              throw FeedException("NO_CHANGE","预览没有可见变化，保留了原版")
            row.put("review",review)
            doc.put("unmet",checkNotNull(review).getJSONArray("unmet"))
            if (made != null) doc.put(org.agentos.agent.home.cards.PartsAuthor.MADE,org.agentos.agent.home.cards.PartsAuthor.sealed(made,doc))
            val values = JSONObject(doc.getJSONObject("initial").toString())
            // What a person did to the card stays. A value that now starts as something else was asked for anew.
            val began = previous?.optJSONObject("initial")
            old?.optJSONObject("state")?.let { state -> state.keys().forEach { key ->
              if (began == null || !began.has(key) || !values.has(key) || same(began.get(key),values.get(key))) values.put(key,state.get(key))
            } }
            row.put("card",doc).put("state",values)
            // What was asked for, so behavior can be written later without asking again.
            if (author != null) row.put("asked",p.optString("asked"))
          }
          else -> throw FeedException("UNKNOWN_METHOD","不支持此操作")
        }
        if (p.has("placement")) {
          val place = p.getString("placement")
          require(place == "page" || place == "feed")
          row.put("placement",place)
        }
        val original = row(id)
        if (original == null || original.getJSONObject("card").optString("script") != row.getJSONObject("card").optString("script") ||
            !canReuseBehavior(original,JSONObject(row.getJSONObject("card").toString()).apply { remove("script") })) {
          row.remove("pending")
          row.remove("deadlines")
        }
        fun difference(before: JSONObject?,after: JSONObject?,vararg fields: String) =
          fields.filter { before?.optString(it) != after?.optString(it) }
        val changedFields = difference(original,row,"placement","removed") +
          listOfNotNull("look".takeIf { different == true }) +
          listOfNotNull("page".takeIf { plain(row.getJSONObject("card")) && difference(original?.optJSONObject("card"),row.optJSONObject("card"),"title","size","html","css","script").isNotEmpty() }) +
          difference(original?.optJSONObject("review"),row.optJSONObject("review"),"text") +
          difference(original?.optJSONObject("card"),row.optJSONObject("card"),*FUNCTION.toTypedArray())
        repository.commitWeb(row,FeedOperation.DRAFT,origin)
        failures.remove(id)
        if (author != null) {
          progress[id]?.put("revision",row.getString("revision"))
          drafts[id]?.revision = row.getString("revision")
        }
        JSONObject().put("id",id).put("revision",row.getString("revision")).put("placement",row.getString("placement"))
          .put("status","submitted").put("changed",JSONArray(changedFields)).put("unmet",row.getJSONObject("card").getJSONArray("unmet"))
      }
    }
    changed()
    return result
  }

  companion object {
    /** Saved, and waiting for its page to show. */
    const val SUBMITTED = "submitted"
    /** The page is there and has operations nothing performs yet. */
    const val WAITING = "waiting"
    /** The page is loading the behavior the card already has. */
    const val CONNECTING = "connecting"
    const val UNATTACHED = "操作还没有连接，请重试"
    /** What a card can do, apart from how it looks. */
    private val FUNCTION = listOf("needs","actions","presentation","regions","script")
    val RUNTIME = listOf("pending","deadlines","completed","lastEvent","shareDecision")
    private fun missing(): Nothing = throw FeedException("NOT_FOUND","找不到卡片")
    /** The format of a plain page: title, size, html, css and script as its author wrote them. What it stored is the state. */
    const val PAGE = "taku-page-1"
    const val APPS = "apps.installed"
    /** How long opening an app by its name waits for the list of apps. After it the press fails and nothing opens later. */
    private const val PRESS_WAIT_MS = 2_000L
    fun plain(doc: JSONObject) = doc.optString("format") == PAGE
    fun needsLogic(doc: JSONObject) = !plain(doc) && (!doc.isNull("script") && doc.optString("script").isNotBlank() || doc.getJSONObject("actions").let { actions ->
      actions.keys().asSequence().any { actions.getJSONObject(it).getString("capability") == "script" }
    })
    /** Actions Home draws and performs itself, below the document. */
    fun hostActions(doc: JSONObject): List<String> = doc.getJSONObject("actions").let { actions ->
      actions.keys().asSequence().filter { actions.getJSONObject(it).getString("capability") != "script" }.toList()
    }
    /** A sized document with a library component draws to the card's edge and pads itself. */
    fun ownsPadding(doc: JSONObject) = doc.has("size") && "<taku-component" in doc.optString("html")
    /** What a button can do. The author's schema, this check and the refusal's wording all read this list. */
    val CAPABILITIES = listOf("script","open-app","open-url","assistant","send")

    private inline fun expect(fault: String, ok: Boolean, message: String, form: String, part: () -> Any?) {
      if (!ok) throw FeedException("INVALID_CARD",message,form,part()?.toString()?.take(1200),fault)
    }

    fun validate(doc: JSONObject) {
      fun map(name: String, form: String): JSONObject {
        expect(name,doc.opt(name) is JSONObject,"$name 应为对象",form) { JSONObject().put(name,doc.opt(name)) }
        return doc.getJSONObject(name)
      }
      fun JSONObject.text(name: String) = opt(name) as? String ?: ""
      expect("format",doc.opt("format") == "taku-web-1","format 不正确","format is \"taku-web-1\".") { doc.opt("format") }
      expect("bytes",doc.toString().toByteArray().size <= 128*1024,"卡片过大","The whole file is at most 128 KiB.") { null }
      expect("title",doc.text("title").isNotBlank() && doc.text("title").length <= 80,"title 缺失或过长","title is a string of 1 to 80 characters.") { doc.opt("title") }
      expect("html",doc.text("html").isNotBlank(),"html 缺失","html is a non-empty string.") { doc.opt("html") }
      expect("unmet",doc.opt("unmet") is JSONArray,"unmet 应为数组","unmet is an array of {request,reason}, [] when everything is met.") { doc.opt("unmet") }
      val initial = map("initial","initial is an object from input name to starting value, {} when there is none.")
      val actions = map("actions","actions is an object from button name to {capability,label,args}, {} when there is none.")
      val needs = map("needs","needs is an object from alias to {source,args}, {} when the card reads no source.")
      expect("size",!doc.has("size") || CardSize.entries.any { it.wire == doc.opt("size") },"size 只能是 large、medium 或 small",
        "size is \"large\", \"medium\" or \"small\".") { doc.opt("size") }
      if (doc.has("regions") && !doc.isNull("regions")) {
        val form = "regions maps an element id to {kind:\"widget\",provider:\"package/class\"} or {kind:\"workspace\",workspaceId:\"ID\"}, at most two. Use {} when the request supplies no native ID."
        val regions = map("regions",form)
        expect("regions",regions.length() <= 2,"原生区域过多",form) { regions }
        regions.keys().forEach { key ->
          val spec = regions.optJSONObject(key) ?: JSONObject()
          expect("region:$key",key.matches(Regex("[a-zA-Z][a-zA-Z0-9_-]{0,39}")) && when (spec.text("kind")) {
            "widget" -> "/" in spec.text("provider")
            "workspace" -> spec.text("workspaceId").isNotBlank()
            else -> false
          },"无法识别原生区域 $key",form) { JSONObject().put(key,regions.opt(key)) }
        }
      }
      expect("actions",actions.length() <= 32,"操作过多","At most 32 actions.") { null }
      actions.keys().forEach { key ->
        val part = { JSONObject().put(key,actions.opt(key)) }
        expect("action:$key",actions.opt(key) is JSONObject,"操作 $key 应为对象","An action is {capability,label,args}.",part)
        val action = actions.getJSONObject(key)
        val capability = action.text("capability")
        expect("capability:$key",capability in CAPABILITIES,"操作 $key 的 capability 不受支持","capability is one of ${CAPABILITIES.joinToString()}.",part)
        expect("label:$key",action.text("label").length in 1..80,"操作 $key 缺少 label","label is a string of 1 to 80 characters.",part)
        val args = action.optJSONObject("args") ?: JSONObject()
        if (capability == "assistant") expect("prompt",args.text("prompt").isNotBlank(),"委托助理需要明确任务","assistant takes args {\"prompt\":\"explicit task\"}.",part)
        if (capability == "send") expect("send",runCatching { Intent.ShareText(args.getString("package"),args.getString("text")) }.isSuccess,
          "发送操作缺少应用或文字","send takes args {\"package\":\"${Intent.ShareText.PACKAGE}\",\"text\":\"message\"}.",part)
      }
      val size = CardSize.of(doc)
      val most = when (size) { CardSize.LARGE -> 32; CardSize.MEDIUM -> 1; CardSize.SMALL -> 0 }
      if (hostActions(doc).size > most) throw FeedException("CARD_OVERFLOW","${size.wire} 卡片放不下这些系统操作，请改用更大的尺寸",
        "A medium card holds one system action and a small card none. Use \"size\":\"large\".",hostActions(doc).toString(),"size")
      needs.keys().forEach { name ->
        val part = { JSONObject().put(name,needs.opt(name)) }
        expect("alias:$name",name.matches(Regex("[a-zA-Z][a-zA-Z0-9_]{0,39}")),"数据源名称 $name 无效","An alias is letters, digits and _, starts with a letter and has at most 40 characters.",part)
        expect("alias:$name",!initial.has(name),"$name 同时出现在 needs 和 initial","An alias of needs is not also a key of initial.",part)
        expect("need:$name",needs.opt(name) is JSONObject,"数据源 $name 应为对象","A need is {source,args}.",part)
        val need = needs.getJSONObject(name)
        if (need.has("field")) expect("field",Regex("(/([^~/]|~[01])*)*").matches(need.text("field")),"field 不是有效的 JSON Pointer","field starts with /.",part)
        expect("need:$name",need.text("source").isNotBlank(),"数据源 $name 缺少 source","A need is {source,args} with a source ID from the directory.",part)
        expect("snapshot",!need.has("snapshot") || need.opt("snapshot") is Boolean,"snapshot 应为 true 或 false","snapshot is true or false.",part)
      }
    }
  }
}
