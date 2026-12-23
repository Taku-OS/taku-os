package org.agentos.agent.home.cards

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.feed.CardPlacement
import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.FeedException
import org.agentos.agent.home.feed.FeedGeneration
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.feed.LiveCard
import org.json.JSONObject
import java.io.IOException

/** One writer per card. A new request supersedes both streams. Only validated versions reach the repository. */
internal class LiveCards(
  private val repo: FeedRepository,
  private val layoutModel: () -> CardModel,
  private val logicModels: () -> List<CardModel>,
  private val instructions: (String) -> String,
  /** Has the catalog check a whole card. Throws [FeedException] when it does not pass. */
  private val validate: (JSONObject) -> Unit,
  private val scope: CoroutineScope,
  private val worker: CoroutineDispatcher = Dispatchers.IO,
  private val settleMs: Long = SETTLE_MS,
  /** For web cards, of each role: the author, and the one asked once when it has run out of rounds. */
  private val webBehaviors: () -> List<CardModel> = logicModels,
  private val webLayouts: () -> List<Pair<String,CardModel>> = { listOf("system" to layoutModel()) },
  private val webParts: () -> PartsAuthor? = { null },
  private val webPage: () -> PageAuthor? = { null },
  private val webPages: () -> Boolean = { false },
  private val replay: (String, String, JSONObject, FeedOrigin) -> Unit,
) {
  /** What became of a request, in words for whoever asked: the Live model relays them to the user. */
  @Volatile var listener: ((id: String, said: String) -> Unit)? = null

  private val author by lazy { WebAuthor(repo.web,layoutModel,webBehaviors,scope,webLayouts,webParts,webPage,webPages) { id,text -> listener?.invoke(id,text) } }

  fun panel(p: JSONObject,origin: FeedOrigin): JSONObject {
    val verb = p.getString("verb")
    val id = p.optString("id").ifBlank { null }
    if (verb == "create" || verb == "edit") {
      if ((verb == "create") != (id == null)) throw FeedException("INVALID_ARGUMENT","需要明确目标卡片")
      if (p.has("base") && p.getString("base") != repo.web.get(id.orEmpty())?.optString("revision")) throw FeedException("CONFLICT","卡片已更改")
      val placement = if (p.has("placement")) CardPlacement.entries.single { it.wire == p.getString("placement") } else null
      return request(p.getString("request"),id,placement,null,origin)
    }
    if (id == null) throw FeedException("INVALID_ARGUMENT","需要明确目标卡片")
    if (verb !in setOf("remove","place","undo","action")) throw FeedException("INVALID_ARGUMENT","未知操作")
    repo.webOperation("feed/$verb",p,origin)?.let { return it }
    return when (verb) {
      "remove" -> repo.remove(id,origin).also { stop(id) }
      "place" -> repo.livePlace(id,CardPlacement.entries.single { it.wire == p.getString("placement") },origin)
      "undo" -> undo(id,origin)
      else -> throw FeedException("INVALID_ARGUMENT","请使用 feed/action")
    }
  }

  private val writing = HashMap<String, Job>()
  private val attaching = HashMap<String, Job>()
  private val settleOnArrival = mutableSetOf<String>()
  private val settling = HashMap<String, Job>()
  /** Requests a rewrite in progress has not answered yet, by card. */
  private val waiting = HashMap<String, List<String>>()

  /**
   * Make a card from [prompt], or change card [id]. Returns at once; the draft arrives through the repository. A
   * request that comes while one is being written replaces it, and both are then written together.
   */
  fun request(prompt: String, id: String?, placement: CardPlacement?, selected: String?, origin: FeedOrigin): JSONObject {
    val request = prompt.trim().also { if (it.isEmpty() || it.length > MAX_PROMPT) throw FeedException("INVALID_ARGUMENT", "prompt must contain 1 to $MAX_PROMPT characters") }
    if (repo.usesWebAuthor(id)) {
      return author.request(request,id,placement,origin)
    }
    val created = id == null
    val card = id ?: repo.liveBegin(request.take(TITLE), placement ?: placementFor(request) ?: CardPlacement.PAGE)
    val live = repo.liveAdopt(card)
    val destination = placement ?: placementFor(request)
    if (!created && destination != null && live.shown.placement != destination) repo.livePlace(card, destination, origin)
    synchronized(this) {
      settleOnArrival.remove(card)
      writing.remove(card)?.cancel()
      settling.remove(card)?.cancel()
      // What is being corrected is no longer what will be shown.
      attaching.remove(card)?.let { it.cancel(); repo.liveAttaching(card, false) }
      val requests = waiting[card].orEmpty() + request
      waiting[card] = requests
      val base = repo.live(card)?.takeIf { it.stored }
      val pointed = (selected ?: base?.selection?.element)?.take(MAX_SELECTED)
      repo.liveWriting(card, true)
      lateinit var mine: Job
      mine = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
        val (raw, content) = try {
          val prompt = words(requests, base?.skeleton ?: base?.shown?.let(::content), pointed)
          val model = layoutModel()
          suspend fun layout(feedback: String): Pair<JSONObject, JSONObject> {
            val raw = content(model.write(instructions(CARD), prompt + feedback))
            val built = Hydration.skeleton(raw)
            withContext(worker) { validated(card, built) }
            return raw to built
          }
          try { layout("") } catch (cancelled: CancellationException) {
            throw cancelled
          } catch (error: IOException) {
            throw error
          } catch (invalid: Exception) {
            layout("\nFix these skeleton validation errors and return the complete skeleton: " + invalid.message?.take(700))
          }
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (error: Exception) {
          finishWriting(card, mine, if (error is IOException) "布局服务暂时不可用，请重试。" else "布局生成失败：" + (error.message ?: "控件格式有误").take(200))
          return@launch
        }
        synchronized(this@LiveCards) {
          if (writing[card] !== mine) return@launch
          writing.remove(card)
          waiting.remove(card)
          val immediate = settleOnArrival.remove(card)
          try {
            queues.remove(card)
            repo.liveSkeleton(card, content, base?.requests.orEmpty() + requests, origin, raw)
            if (immediate) settle(listOf(card), origin) else settleLater(card, origin)
          } catch (invalid: FeedException) {
            repo.liveWriting(card, false, "布局无法显示 (${invalid.message})")
            listener?.invoke(card, "The panel was not changed: the draft model wrote something that cannot be shown. Tell the user in one sentence.")
          }
        }
      }
      writing[card] = mine
      mine.start()
    }
    return JSONObject().put("id", card).put("created", created)
  }

  private fun finishWriting(card: String, mine: Job, why: String) {
    synchronized(this) {
      if (writing[card] !== mine) return
      writing.remove(card)
      settleOnArrival.remove(card)
      waiting.remove(card)
      repo.liveWriting(card, false, why)
    }
    listener?.invoke(card, "The panel was not changed: $why. Tell the user in one sentence.")
  }

  /** Asks again for what last came to nothing. */
  fun retry(id: String, origin: FeedOrigin): JSONObject {
    if (!repo.usesWebAuthor(id)) return hydrate(id,origin)
    return author.retry(id,origin)
  }

  /** Drops what is being written, else goes back one draft revision. */
  @Synchronized fun undo(id: String, origin: FeedOrigin): JSONObject {
    repo.webOperation("feed/undo",JSONObject().put("id",id),origin)?.let { return it }
    val dropped = run {
      settling.remove(id)?.cancel()
      attaching.remove(id)?.let { it.cancel(); repo.liveAttaching(id, false) }
      settleOnArrival.remove(id)
      waiting.remove(id)
      writing.remove(id)?.also(Job::cancel)
    }
    if (dropped != null) {
      repo.liveWriting(id, false)
      if (repo.live(id)?.needsLogic == true) settleLater(id, origin)
      return JSONObject().put("id", id).put("revisions", repo.live(id)?.versions?.size ?: 0)
    }
    queues.remove(id)
    return repo.liveUndo(id, origin).also { if (repo.live(id)?.versions?.isNotEmpty() == true) settleLater(id, origin) }
  }

  @Synchronized fun discard(id: String, origin: FeedOrigin): JSONObject {
    stop(id)
    return repo.liveDiscard(id, origin)
  }

  /** Nothing is being asked of a model about [id] any more. */
  fun stop(id: String) = synchronized(this) {
    settleOnArrival.remove(id)
    writing.remove(id)?.cancel()
    settling.remove(id)?.cancel()
    attaching.remove(id)?.let { it.cancel(); repo.liveAttaching(id, false) }
    waiting.remove(id)
    queues.remove(id)
    Unit
  }

  private data class Press(val action: String, val values: JSONObject, val origin: FeedOrigin)
  private val queues = mutableMapOf<String, ArrayDeque<Press>>()

  /** The same lookup gates both the renderer and feed/action. Bound values are already written. */
  @Synchronized fun enqueue(id: String, action: String, values: JSONObject, origin: FeedOrigin): Boolean {
    val card = repo.live(id) ?: return false
    if (!card.needsLogic || card.skeleton == null) return false
    if (repo.isRemoved(id)) throw FeedException("CARD_REMOVED", id)
    val entry = card.shown.json.optJSONObject("actions")?.optJSONObject(action) ?: return false
    val queue = queues.getOrPut(id) { ArrayDeque() }
    if (!entry.optBoolean("pending") && queue.isEmpty()) return false
    if (queue.size >= 128) throw FeedException("BUSY", "待处理的操作过多")
    queue.addLast(Press(action, values, origin))
    settle(listOf(id), origin)
    return true
  }

  private fun drain(id: String) {
    val queue = queues[id] ?: return
    while (queue.isNotEmpty()) {
      val next = queue.first()
      val action = repo.card(id)?.json?.optJSONObject("actions")?.optJSONObject(next.action) ?: break
      if (action.optBoolean("pending")) break
      queue.removeFirst()
      if (action.getJSONObject("intent").getString("type") != "none") replay(id, next.action, next.values, next.origin)
    }
    if (queue.isEmpty()) queues.remove(id)
  }

  @Synchronized fun hydrate(id: String, origin: FeedOrigin): JSONObject {
    val live = repo.live(id) ?: throw FeedException("NOT_LIVE_CARD", "$id is not a live card")
    if (!live.needsLogic || !live.stored) throw FeedException("NO_DRAFT", "$id has no pending logic")
    if (id in writing) throw FeedException("BUSY", "$id is still being written")
    settling.remove(id)?.cancel()
    if (id in attaching) return JSONObject().put("id", id).put("started", false)
    repo.liveAttaching(id, true)
    lateinit var mine: Job
    mine = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
      var failure = "连接服务失败，请重试。"
      val skeleton = live.skeleton
      val priority = synchronized(this@LiveCards) { queues[id]?.firstOrNull()?.action ?: live.target?.element?.takeIf { it in live.shown.actions } }
      val prompt = logicWords(live.requests, skeleton ?: content(live.shown), check(live)) +
        (priority?.let { "\nPrioritise control $it." } ?: "")
      var feedback = ""
      try {
        models@ for (model in logicModels()) {
          while (true) {
            var candidate: JSONObject? = null
            try {
              requireNotNull(skeleton) { "旧版卡片需要重新生成布局" }
              model.logic(instructions(FINALIZE), prompt + feedback) { line ->
                val chunk = JSONObject(line)
                val first = candidate == null
                val next = Hydration.attach(candidate ?: Hydration.skeleton(skeleton), chunk, first)
                if (first && chunk.getJSONObject("actions").length() > 0) {
                  withContext(worker) { validated(id, next) }
                  synchronized(this@LiveCards) {
                    if (attaching[id] !== mine || repo.isRemoved(id)) throw CancellationException()
                    if (repo.live(id)?.shown === live.shown && !hasPrefix(live)) {
                      repo.livePrefix(id, next, origin)
                      drain(id)
                    } else requireSamePrefix(id, next)
                  }
                }
                candidate = next
              }
              val ready = requireNotNull(candidate) { "没有收到操作" }
              Hydration.complete(ready)
              withContext(worker) { validated(id, ready) }
              synchronized(this@LiveCards) {
                if (attaching[id] !== mine || repo.isRemoved(id)) return@launch
                requireSamePrefix(id, ready)
                repo.liveReady(id, ready, origin)
                drain(id)
                listener?.invoke(id, "The card is ready.")
              }
              return@launch
            } catch (cancelled: CancellationException) {
              throw cancelled
            } catch (_: IOException) {
              continue@models
            } catch (error: Exception) {
              val issue = (error.message ?: "无效数据").take(1500)
              failure = validationFailure(issue)
              if (feedback.isNotEmpty()) break@models
              feedback = "\nYour logic failed validation. Return all JSON lines again, fixing these problems: $issue"
            }
          }
        }
        synchronized(this@LiveCards) {
          if (attaching[id] === mine) {
            repo.liveAttaching(id, false, failure)
            listener?.invoke(id, failure)
          }
        }
      } finally {
        synchronized(this@LiveCards) { if (attaching[id] === mine) attaching.remove(id) }
      }
    }
    attaching[id] = mine
    mine.start()
    return JSONObject().put("id", id).put("started", true)
  }

  private fun hasPrefix(card: LiveCard) = card.shown.actions.values.any { it.intent is org.agentos.agent.home.feed.Intent.Local || it.intent is org.agentos.agent.home.feed.Intent.Task }

  private fun requireSamePrefix(id: String, next: JSONObject) {
    val live = repo.live(id) ?: throw CancellationException()
    if (!hasPrefix(live)) return
    val current = content(live.shown)
    require(current.getJSONObject("ui").toString() == next.getJSONObject("ui").toString()) { "已连接的数据绑定发生变化" }
    for (key in live.shown.actions.keys) {
      val action = current.getJSONObject("actions").getJSONObject(key)
      if (!action.optBoolean("pending")) require(action.toString() == next.getJSONObject("actions").getJSONObject(key).toString()) { "已连接的操作发生变化 $key" }
    }
  }

  /** The same two artifacts can arrive together, or be supplied by an Agent independently. */
  fun publish(raw: JSONObject, placement: CardPlacement, origin: FeedOrigin, manual: Boolean = false): JSONObject {
    val built = Hydration.skeleton(raw)
    val id = repo.liveBegin(raw.getString("summary"), placement)
    try {
      validated(id, built)
      return repo.liveSkeleton(id, built, emptyList(), origin, raw).also { if (!manual) settleLater(id, origin) }
    } catch (error: Exception) {
      repo.liveWriting(id, false)
      throw error
    }
  }

  fun attach(id: String, card: JSONObject, origin: FeedOrigin): JSONObject {
    val live = repo.live(id) ?: throw FeedException("NOT_LIVE_CARD", "$id is not a live card")
    val built = live.skeleton?.let {
      if (!live.needsLogic) throw FeedException("NO_DRAFT", "Already ready")
      Hydration.attach(Hydration.skeleton(it), card, true).also(Hydration::complete)
    } ?: card
    validated(id, built)
    synchronized(this) {
      if (repo.live(id)?.shown !== live.shown || id in writing) throw FeedException("CARD_CHANGED", "布局已改变")
      if (live.skeleton != null) requireSamePrefix(id, built)
      settling.remove(id)?.cancel()
      attaching.remove(id)?.let { it.cancel(); repo.liveAttaching(id, false) }
      return repo.liveReady(id, built, origin).also { drain(id) }
    }
  }

  /** Touch, done and session end all bypass the debounce, even before layout arrives. */
  fun settle(ids: Collection<String>, origin: FeedOrigin) {
    for (id in ids) synchronized(this) {
      if (repo.isRemoved(id)) return@synchronized
      if (id in writing) settleOnArrival.add(id)
      else if (repo.live(id)?.needsLogic == true) {
        try { hydrate(id, origin) } catch (e: FeedException) { Log.w(TAG, "settling $id: ${e.code}") }
      }
    }
  }

  private fun settleLater(id: String, origin: FeedOrigin) {
    synchronized(this) {
      settling.remove(id)?.cancel()
      settling[id] = scope.launch {
        delay(settleMs)
        synchronized(this@LiveCards) {
          if (settling[id] !== coroutineContext[Job]) return@launch
          settling.remove(id)
          if (!repo.isRemoved(id)) runCatching { hydrate(id, origin) }
        }
      }
    }
  }

  /** Throws unless [content] is a sound card: its envelope and behaviour here, its body by the catalog. */
  private fun validated(id: String, content: JSONObject) {
    val base = repo.live(id)?.shown ?: throw FeedException("NOT_LIVE_CARD", "$id is not a live card")
    val card = LiveCard.card(id, content, base.placement, base.rank, base.createdAt)
    val problems = CardBehaviour.check(card.json)
    if (problems.isNotEmpty()) throw FeedException("INVALID_CARD", problems.take(8).joinToString("; "))
    // The catalog checks bindings against values, so it is shown the state as the card will hold it.
    val now = System.currentTimeMillis()
    val realised = JSONObject(card.json.toString())
    realised.getJSONObject("ui").put("state", CardState(card.json.getJSONObject("ui").optJSONObject("state") ?: JSONObject(), null, now).snapshot(now))
    validate(realised)
  }

  private fun check(live: LiveCard): String {
    val card = live.shown.json
    val behaviour = CardBehaviour.check(card)
    val design = linkedSetOf<String>()
    val trace = runCatching { CardCheck.trace(card, System.currentTimeMillis(), design = design) }.getOrElse { "(the card could not be run: ${it.message})" }
    return buildString {
      if (design.isNotEmpty()) append("Design problems:\n").append(design.joinToString("\n") { "- $it" }).append("\n\n")
      if (live.issues.isNotEmpty()) append("Validation issues:\n").append(live.issues.joinToString("\n") { "- $it" }).append("\n\n")
      if (behaviour.isNotEmpty()) append("Behaviour problems:\n").append(behaviour.joinToString("\n") { "- $it" }).append("\n\n")
      append("What the card showed, before and after each button was pressed twice and three seconds passed:\n").append(trace)
    }.take(MAX_CHECK)
  }


  companion object {
    private const val TAG = "TakuLiveCards"
    /** Coalesce successive spoken edits for this long. */
    const val SETTLE_MS = 1_500L
    const val MAX_PROMPT = 4_000
    const val MAX_SELECTED = 600
    private const val MAX_CHECK = 4_000
    private const val TITLE = 24
    private fun validationFailure(issue: String): String {
      val reason = when {
        "Expected one JSON" in issue -> "模型没有返回完整的卡片"
        "unknown component" in issue -> "卡片使用了不支持的组件"
        "expected string" in issue -> "需要文字的地方使用了其他类型的数据"
        "expected number" in issue -> "数值格式不正确"
        "unsupported property" in issue -> "组件使用了不支持的属性"
        "action" in issue.lowercase() || "on.press" in issue -> "按钮或操作设置有误"
        "state" in issue || "timer" in issue -> "卡片数据或计时设置有误"
        else -> "组件或属性不符合要求"
      }
      return "连接失败，$reason。\n${issue.take(220)}"
    }

    fun placementFor(request: String): CardPlacement? = when {
      Regex("feed|信息流|动态流", RegexOption.IGNORE_CASE).containsMatchIn(request) -> CardPlacement.FEED
      Regex("panel|面板|页面|頁面|单独一页", RegexOption.IGNORE_CASE).containsMatchIn(request) -> CardPlacement.PAGE
      else -> null
    }

    const val CARD = "card"
    const val FINALIZE = "finalize"

    /** What the writer owns of a card: {summary, ui:{catalog,spec,state}, actions}, with the state as it was written. */
    fun content(card: FeedCard): JSONObject = JSONObject()
      .put("summary", card.summary).put("ui", card.json.optJSONObject("ui")).put("actions", card.json.optJSONObject("actions") ?: JSONObject())

    /** The card a model wrote, without the fence or the words some models put around it. */
    fun content(text: String): JSONObject {
      val start = text.indexOf('{')
      val end = text.lastIndexOf('}')
      if (start < 0 || end <= start) throw IllegalArgumentException("the model wrote nothing that is a card")
      val card = runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull() ?: throw IllegalArgumentException("布局不是有效的 JSON")

      return card
    }

    /** What the draft model is asked: a new card, or a change to [current]. */
    fun words(requests: List<String>, current: JSONObject?, selected: String?): String {
      val asked = requests.joinToString("\n") { "- $it" }
      current ?: return if (requests.size == 1) requests.single() else "Make one card from these requests, in order:\n$asked"
      return buildString {
        append("Current card:\n").append(current).append("\n\n")
        selected?.let { append("The user pointed at this element, so the change is about it unless they say otherwise:\n").append(it).append("\n\n") }
        append("Change requested:\n").append(asked).append("\n\n")
        append("Output the complete updated card as one JSON object. Leave everything that was not asked about exactly as it is.")
      }
    }

    fun logicWords(requests: List<String>, draft: JSONObject, check: String): String =
      (if (requests.isEmpty()) "" else "What the user asked for, oldest first:\n" + requests.joinToString("\n") { "- $it" } + "\n\n") +
        "The draft card:\n$draft\n\nAutomatic check:\n$check"

    /** The authors of one role as the setting names them, or the phone's own model when there is no key to ask them with. */
    private fun webAuthors(app: Context, role: String, system: CardModel): List<Pair<String,CardModel>> {
      val key = org.agentos.agent.home.assistant.SystemTakuLive.draftKey(app) ?: return listOf("system" to system)
      return AuthorRoute.parse(org.agentos.agent.home.assistant.SystemTakuLive.webAuthors(app)).filter { it.role == role }.map { route ->
        route.model to OpenRouterCardModel(key,route=route,schema=if (route.reply == "schema") FeedRepository.get(app).web.layoutSchema() else null)
      }
    }

    private var parts: Triple<String,List<AuthorRoute>,PartsAuthor>? = null

    /** The author that works with prepared parts, when the setting names its two models and there is a key. */
    @Synchronized private fun parts(app: Context): PartsAuthor? {
      val key = org.agentos.agent.home.assistant.SystemTakuLive.draftKey(app) ?: return null
      val routes = AuthorRoute.parse(org.agentos.agent.home.assistant.SystemTakuLive.webAuthors(app))
      val choice = routes.firstOrNull { it.role == AuthorRoute.CHOICE } ?: return null
      val words = routes.first { it.role == AuthorRoute.WORDS }
      parts?.takeIf { it.first == key && it.second == listOf(choice,words) }?.let { return it.third }
      val texts = HashMap<String,String>()
      return PartsAuthor(OpenRouterDecisionModel(key,choice),{ schema -> OpenRouterCardModel(key,route=words,schema=schema) },FeedRepository.get(app).web.described,
        choice.patienceMs ?: AuthorRoute.PARTS_MS,words.patienceMs ?: AuthorRoute.PARTS_MS) { name ->
        synchronized(texts) { texts.getOrPut(name) { app.assets.open("parts/$name").bufferedReader().use { it.readText() } } }
      }.also { parts = Triple(key,listOf(choice,words),it) }
    }

    @Volatile private var instance: LiveCards? = null

    fun get(context: Context): LiveCards = instance ?: synchronized(this) {
      instance ?: run {
        val app = context.applicationContext
        val texts = HashMap<String, String>()
        val system = SystemCardModel(app)
        LiveCards(
          repo = FeedRepository.get(app),
          replay = { id, action, values, origin ->
            kotlinx.coroutines.runBlocking { org.agentos.agent.home.feed.FeedActions.dispatch(app, id, action, values, origin, replaying = true) }
          },
          layoutModel = { org.agentos.agent.home.assistant.SystemTakuLive.draftKey(app)?.let(::OpenRouterCardModel) ?: system },
          webBehaviors = { webAuthors(app,AuthorRoute.BEHAVIOR,system).map { it.second } },
          webParts = { parts(app) },
          webPage = {
            org.agentos.agent.home.assistant.SystemTakuLive.draftKey(app)?.let { key ->
              val route = AuthorRoute.parse(org.agentos.agent.home.assistant.SystemTakuLive.webAuthors(app)).first { it.role == AuthorRoute.PAGE }
              PageAuthor(OpenRouterCardModel(key,route=route),FeedRepository.get(app).web.described) { name ->
                synchronized(texts) { texts.getOrPut("page/$name") { app.assets.open("page/$name").bufferedReader().use { it.readText() } } }
              }
            }
          },
          webPages = { org.agentos.agent.home.assistant.SystemTakuLive.webRoute(app) == AuthorRoute.PAGE },
          webLayouts = { webAuthors(app,AuthorRoute.LAYOUT,system) },
          logicModels = {
            val key = org.agentos.agent.home.assistant.SystemTakuLive.draftKey(app)
            listOfNotNull(key?.let { OpenRouterCardModel(it, model = OpenRouterCardModel.HELIUM) }, system)
          },
          instructions = { name -> synchronized(texts) { texts.getOrPut(name) { app.assets.open("feed/contract/$name-instructions.txt").bufferedReader().use { it.readText() } } } },
          validate = { card -> FeedGeneration.validate(app, card) },
          scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        ).also { instance = it }
      }
    }
  }
}
