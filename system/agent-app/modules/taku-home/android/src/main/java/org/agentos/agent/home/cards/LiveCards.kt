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

/**
 * Shaping cards with the user. A request makes a card or rewrites the one it is about, as a draft the fast model
 * writes and the user can use at once. Finalising has a second model correct the draft against a check of what it
 * actually does, and only a card that passes validation becomes the formal version.
 *
 * Taku Live, the home screen and `feed/draft` all come through here, so a person and an Agent do the same things in
 * the same way. Everything that changes a card is a [FeedRepository] operation; this only decides when to ask a model.
 */
internal class LiveCards(
  private val repo: FeedRepository,
  private val draftModel: () -> CardModel,
  private val finalModels: () -> List<CardModel>,
  private val instructions: (String) -> String,
  /** Has the catalog check a whole card. Throws [FeedException] when it does not pass. */
  private val validate: (JSONObject) -> Unit,
  private val scope: CoroutineScope,
  private val worker: CoroutineDispatcher = Dispatchers.IO,
  private val settleMs: Long = SETTLE_MS,
  private val chinese: () -> Boolean = { java.util.Locale.getDefault().language == "zh" },
) {
  /** What became of a request, in words for whoever asked: the Live model relays them to the user. */
  @Volatile var listener: ((id: String, said: String) -> Unit)? = null

  private val writing = HashMap<String, Job>()
  private val finalizing = HashMap<String, Job>()
  private val settleOnArrival = mutableSetOf<String>()
  private val settling = HashMap<String, Job>()
  /** Requests a rewrite in progress has not answered yet, by card. */
  private val waiting = HashMap<String, List<String>>()

  /**
   * Make a card from [prompt], or change card [id]. Returns at once; the draft arrives through the repository. A
   * request that comes while one is being written replaces it, and both are then written together.
   */
  fun draft(prompt: String, id: String?, placement: CardPlacement?, selected: String?, origin: FeedOrigin): JSONObject {
    val request = prompt.trim().also { if (it.isEmpty() || it.length > MAX_PROMPT) throw FeedException("INVALID_ARGUMENT", "prompt must contain 1 to $MAX_PROMPT characters") }
    val created = id == null
    val card = id ?: repo.liveBegin(request.take(TITLE), placement ?: CardPlacement.PAGE)
    val live = repo.liveAdopt(card)
    if (!created && placement != null && live.shown.placement != placement) repo.livePlace(card, placement, origin)
    synchronized(this) {
      settleOnArrival.remove(card)
      writing.remove(card)?.cancel()
      settling.remove(card)?.cancel()
      // What is being corrected is no longer what will be shown.
      finalizing.remove(card)?.let { it.cancel(); repo.liveFinalizing(card, false) }
      val requests = waiting[card].orEmpty() + request
      waiting[card] = requests
      val base = repo.live(card)?.takeIf { it.stored }
      val pointed = (selected ?: base?.selection?.element)?.take(MAX_SELECTED)
      repo.liveWriting(card, true)
      lateinit var mine: Job
      mine = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
        val content = try {
          content(draftModel().write(instructions(CARD), words(requests, base?.shown?.let(::content), pointed))).also(CardBehaviour::repairDraft)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (error: Exception) {
          finishWriting(card, mine, error.message ?: "the draft model did not answer")
          return@launch
        }
        synchronized(this@LiveCards) {
          if (writing[card] !== mine) return@launch
          writing.remove(card)
          waiting.remove(card)
          val immediate = settleOnArrival.remove(card)
          try {
            repo.liveDraft(card, content, base?.requests.orEmpty() + requests, origin)
            if (immediate) settle(listOf(card), origin) else settleLater(card, origin)
          } catch (invalid: FeedException) {
            repo.liveWriting(card, false, "the draft model wrote a card that cannot be shown (${invalid.message})")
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
    }
    repo.liveWriting(card, false, why)
    listener?.invoke(card, "The panel was not changed: $why. Tell the user in one sentence.")
  }

  /** Drops what is being written, else goes back one draft revision. */
  fun undo(id: String, origin: FeedOrigin): JSONObject {
    val dropped = synchronized(this) {
      settling.remove(id)?.cancel()
      finalizing.remove(id)?.let { it.cancel(); repo.liveFinalizing(id, false) }
      settleOnArrival.remove(id)
      waiting.remove(id)
      writing.remove(id)?.also(Job::cancel)
    }
    if (dropped != null) {
      repo.liveWriting(id, false)
      return JSONObject().put("id", id).put("revisions", repo.live(id)?.drafts?.size ?: 0)
    }
    return repo.liveUndo(id, origin).also { if (repo.live(id)?.drafts?.isNotEmpty() == true) settleLater(id, origin) }
  }

  fun discard(id: String, origin: FeedOrigin): JSONObject {
    stop(id)
    return repo.liveDiscard(id, origin)
  }

  /** Nothing is being asked of a model about [id] any more. */
  fun stop(id: String) = synchronized(this) {
    settleOnArrival.remove(id)
    writing.remove(id)?.cancel()
    settling.remove(id)?.cancel()
    finalizing.remove(id)?.cancel()
    waiting.remove(id)
  }

  /** Starts correcting the draft of [id]. The draft stays in use until a corrected card has passed validation. */
  fun finalize(id: String, origin: FeedOrigin): JSONObject {
    val live = repo.live(id) ?: throw FeedException("NOT_LIVE_CARD", "$id is not a live card")
    if (!live.isDraft || !live.stored) throw FeedException("NO_DRAFT", "$id has no draft")
    synchronized(this) {
      if (writing.containsKey(id)) throw FeedException("BUSY", "$id is still being written")
      settling.remove(id)?.cancel()
      if (finalizing[id]?.isActive == true) return JSONObject().put("id", id).put("started", false)
      repo.liveFinalizing(id, true)
      lateinit var mine: Job
      mine = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
        val draft = live.shown
        var why = if (chinese()) "定稿服务暂时不可用，请稍后重试。" else "The model is unavailable. Try again later."
        var done: JSONObject? = null
        try {
          val check = check(repo.live(id) ?: return@launch)
          val prompt = finalWords(live.requests, content(draft), check)
          var feedback = ""
          models@ for (model in finalModels()) {
            while (true) {
              val answer = try {
                model.write(instructions(FINALIZE), prompt.take(16_000 - feedback.length) + feedback)
              } catch (cancelled: CancellationException) {
                throw cancelled
              } catch (_: Exception) {
                Log.w(TAG, "finalising $id: request failed")
                continue@models
              }
              try {
                val corrected = content(answer)
                withContext(worker) { validated(id, corrected) }
                done = corrected
                break@models
              } catch (cancelled: CancellationException) {
                throw cancelled
              } catch (error: Exception) {
                val issue = (error as? FeedException)?.message?.take(1800) ?: "Expected one JSON card with ui.spec."
                why = validationFailure(issue, chinese())
                if (feedback.isNotEmpty()) break@models
                feedback = "\n\nYour correction failed validation. Fix these problems and return the entire card:\n$issue"
              }
            }
          }
        } finally {
          synchronized(this@LiveCards) { if (finalizing[id] === mine) finalizing.remove(id) }
        }
        // The draft moved on while it was being corrected: the correction is of something that is no longer shown.
        if (repo.live(id)?.shown !== draft) return@launch
        val corrected = done
        if (corrected == null) {
          repo.liveFinalizing(id, false, why)
          listener?.invoke(id, "The panel \"${title(id)}\" stays a draft: $why. It still works as it is. Tell the user in one sentence.")
          return@launch
        }
        try {
          repo.liveFinalize(id, corrected, origin)
          listener?.invoke(id, "The panel \"${title(id)}\" is finalised.")
        } catch (invalid: FeedException) {
          repo.liveFinalizing(id, false, validationFailure(invalid.message ?: invalid.code, chinese()))
        }
      }
      finalizing[id] = mine
      mine.start()
    }
    return JSONObject().put("id", id).put("started", true)
  }

  /** An Agent, or the main assistant itself, hands in the corrected card. Blocking: call from a worker thread. */
  fun finalizeWith(id: String, card: JSONObject, origin: FeedOrigin): JSONObject {
    repo.live(id) ?: throw FeedException("NOT_LIVE_CARD", "$id is not a live card")
    validated(id, card)
    stop(id)
    // Shown as finalising for the moment it takes, so the shell marks the change the same way whoever did it.
    repo.liveFinalizing(id, true)
    return try { repo.liveFinalize(id, card, origin) } catch (invalid: FeedException) { repo.liveFinalizing(id, false, invalid.message); throw invalid }
  }

  /** The session that shaped [ids] is over: what is still a draft is finalised now instead of after the wait. */
  fun settle(ids: Collection<String>, origin: FeedOrigin) {
    for (id in ids) synchronized(this) {
      if (id in writing) settleOnArrival.add(id)
      else if (repo.live(id)?.isDraft == true) {
        try { finalize(id, origin) } catch (e: FeedException) { Log.w(TAG, "settling $id: ${e.code}") }
      }
    }
  }

  private fun settleLater(id: String, origin: FeedOrigin) {
    synchronized(this) {
      settling.remove(id)?.cancel()
      settling[id] = scope.launch {
        delay(settleMs)
        synchronized(this@LiveCards) { settling.remove(id) }
        runCatching { finalize(id, origin) }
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

  private fun title(id: String) = repo.live(id)?.shown?.pin?.label.orEmpty()

  companion object {
    private const val TAG = "TakuLiveCards"
    /** A draft nobody has changed for this long is finalised. */
    const val SETTLE_MS = 30_000L
    const val MAX_PROMPT = 4_000
    const val MAX_SELECTED = 600
    private const val MAX_CHECK = 4_000
    private const val TITLE = 24
    internal fun validationFailure(issue: String, chinese: Boolean): String {
      if (!chinese) return "The correction did not pass validation: $issue"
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
      return "未能定稿，$reason。草稿仍可使用。\n$issue"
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
      if (start < 0 || end <= start) throw IOException("the model wrote nothing that is a card")
      val card = runCatching { JSONObject(text.substring(start, end + 1)) }.getOrNull() ?: throw IOException("the model wrote a card that does not read")
      if (card.optJSONObject("ui")?.optJSONObject("spec") == null) throw IOException("the model wrote a card with nothing to show")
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

    fun finalWords(requests: List<String>, draft: JSONObject, check: String): String =
      (if (requests.isEmpty()) "" else "What the user asked for, oldest first:\n" + requests.joinToString("\n") { "- $it" } + "\n\n") +
        "The draft card:\n$draft\n\nAutomatic check:\n$check"

    @Volatile private var instance: LiveCards? = null

    fun get(context: Context): LiveCards = instance ?: synchronized(this) {
      instance ?: run {
        val app = context.applicationContext
        val texts = HashMap<String, String>()
        val system = SystemCardModel(app)
        LiveCards(
          repo = FeedRepository.get(app),
          draftModel = { org.agentos.agent.home.assistant.SystemTakuLive.draftKey(app)?.let(::OpenRouterCardModel) ?: system },
          finalModels = {
            val key = org.agentos.agent.home.assistant.SystemTakuLive.draftKey(app)
            listOfNotNull(key?.let { OpenRouterCardModel(it, model = OpenRouterCardModel.HELIUM) }, system)
          },
          chinese = { app.resources.configuration.locales[0].language == "zh" },
          instructions = { name -> synchronized(texts) { texts.getOrPut(name) { app.assets.open("feed/contract/$name-instructions.txt").bufferedReader().use { it.readText() } } } },
          validate = { card -> FeedGeneration.validate(app, card) },
          scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        ).also { instance = it }
      }
    }
  }
}
