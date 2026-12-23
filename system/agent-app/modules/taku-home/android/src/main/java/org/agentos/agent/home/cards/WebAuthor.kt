package org.agentos.agent.home.cards

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.feed.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Model inputs are author instructions and source schemas. Never include observations, runtime state or screenshots. */
internal class WebAuthor(
  private val web: WebCards,
  fast: () -> CardModel,
  /** Who writes behavior, then who is asked once when that one has run out of rounds. The same goes for [layouts]. */
  private val behaviors: () -> List<CardModel>,
  private val scope: CoroutineScope,
  private val layouts: () -> List<Pair<String,CardModel>> = { listOf("system" to fast()) },
  /** Asked first when there is one. What it cannot make goes to [layouts]. */
  private val parts: () -> PartsAuthor? = { null },
  /** Writes a card as one plain page, or null without a key. [pages] says whether new cards are for it. */
  private val page: () -> PageAuthor? = { null },
  private val pages: () -> Boolean = { false },
  private val notify: (String,String) -> Unit,
) {
  init { web.onReceipt = notify }
  /** What was asked of a card, to ask it again when it came to nothing. */
  private class Asked(val prompt: String, val target: String?, val placement: String)
  private val asked = object : LinkedHashMap<String,Asked>() {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String,Asked>) = size > 100
  }

  @Synchronized fun request(prompt: String, target: String?, destination: CardPlacement?, origin: FeedOrigin = FeedOrigin.AGENT): JSONObject =
    write(prompt,target ?: "live."+UUID.randomUUID().toString().take(12),target != null,destination?.wire,origin)

  /** Asks again for what last came to nothing: only the behavior of a card that is there without it, else the whole request. */
  @Synchronized fun retry(id: String, origin: FeedOrigin): JSONObject {
    if (web.run(id) != null) throw FeedException("BUSY","还在进行，请稍候")
    val row = web.get(id)
    if (row != null && row.optBoolean("removed")) throw FeedException("CARD_REMOVED","请先恢复卡片")
    if (row != null && web.unattached(row)) return Work(id,row,row.getString("placement"),row.optString("asked"),origin).run(null) { connect() }
    val last = asked[id]?.takeIf { web.failure(id) != null || row == null } ?: throw FeedException("NOTHING_TO_RETRY","没有可以重试的内容")
    return write(last.prompt,id,last.target != null,last.placement,origin)
  }

  private fun write(prompt: String, id: String, exists: Boolean, destination: String?, origin: FeedOrigin): JSONObject {
    // More about a card that is still on its way: it is written once, from all that was said. Held so that it cannot arrive meanwhile.
    if (exists) synchronized(web) {
      val first = asked[id]
      if (web.arriving(id) && first != null) return write(first.prompt+"\n"+prompt,id,false,destination ?: first.placement,origin)
    }
    val old = web.get(id)
    if (exists && old == null) throw FeedException("NOT_FOUND","没有这个卡片")
    val place = destination ?: old?.getString("placement") ?: "feed"
    asked[id] = Asked(prompt,id.takeIf { exists },place)
    // A card stays what it is: a page is changed as a page, and every other card by the authors it had.
    val plain = if (old != null) WebCards.plain(old.getJSONObject("card")) else pages() && page() != null
    return Work(id,old,place,prompt,origin).run(CardDraft()) { if (plain) page() else layout() }
  }

  /** One job on one card, from the request to its receipt. */
  private inner class Work(val id: String, val old: JSONObject?, val place: String, val prompt: String, val origin: FeedOrigin) {
    private val base = old?.getString("revision")
    private val started = android.os.SystemClock.elapsedRealtime()
    private val receipt = UUID.randomUUID().toString()
    private val run = CardRun(id)
    private var draft: CardDraft? = null
    private var published: String? = null
    private val calls = JSONArray()
    private val result = JSONObject().put("id",id).put("requestId",receipt).put("status","accepted")
      .put("created",old == null).put("placement",place)

    fun run(draft: CardDraft?, work: suspend Work.() -> Unit): JSONObject {
      this.draft = draft
      if (old == null) web.begin(id,prompt,place)
      web.progress(id,result)
      val accepted = JSONObject(result.toString())
      result.put("modelCalls",calls)
      var failure: String? = null
      val job = scope.launch(start = CoroutineStart.LAZY) {
        try {
          // One deadline for the whole job. It can pass while a write is being saved, and what is saved stands.
          if (withTimeoutOrNull(JOB_MS) { work(); true } == null) {
            if (!saved()) throw FeedException("DEADLINE","${JOB_MS/1000} 秒内没有"+(if (published == null) "写好" else "连接好操作")+"，请重试")
            submitted()
          }
        }
        catch (error: Exception) {
          // Only a job that was stopped from outside ends without a word here. One that something in it gave up has failed.
          if (error is CancellationException) ensureActive()
          val reason = plainly(error as? FeedException)
          failure = reason
          report(if ((error as? FeedException)?.code == "NO_CHANGE") "unchanged" else "failed",reason)
          if (old == null && published == null) web.ended(id,reason)
        }
      }
      run.job = job
      web.start(run,draft)
      // Whatever ends the job ends the run with it, so nothing can go on claiming that it works.
      job.invokeOnCompletion { cause ->
        // Undone, taken away or replaced. The receipt of a request that replaced this one is not touched.
        if (cause is CancellationException) web.progress(id,JSONObject(result.toString()).put("status","cancelled")
          .put("reason",if (published == null) "已停止，没有写入卡片" else "已停止").put("revision",published ?: base))
        web.finish(run,failure)
        if (old == null && published == null && cause is CancellationException && web.run(id) == null) web.ended(id,null)
      }
      // A new card is watched from its first character.
      if (old == null) web.reveal(id)
      job.start()
      return accepted
    }

    private fun report(status: String, reason: String) {
      val update = JSONObject(result.toString()).put("status",status).put("reason",reason)
        .put("revision",published ?: base).put("unmet",web.get(id)?.optJSONObject("card")?.optJSONArray("unmet") ?: JSONArray())
      web.progress(id,update)
      if (update.getString("status") == status) notify(id,reason)
    }

    private fun elapsed() = android.os.SystemClock.elapsedRealtime()-started

    /** Why nothing came of it, for the person who asked. What the gate said about each file is in the receipt's modelCalls. */
    private fun plainly(error: FeedException?): String = when {
      error == null -> "生成内容无法验证，请重试"
      error.code !in REFUSED -> error.message.orEmpty()
      published == null -> "试了几次，写出的内容都没有通过检查"
      else -> "试了几次，写出的操作都没有通过检查"
    }

    /** The card as this job was to leave it is in the store. */
    private fun saved(): Boolean = web.get(id)?.let {
      !web.unattached(it) && it.getString("revision").let { now -> now == published || delivering && now != base }
    } == true

    private var delivering = false

    /** Answers that were waited for in vain in this step. */
    private var waits = 0

    /** Why the latest attempt of this step came to nothing. */
    private lateinit var last: FeedException

    /**
     * One step, layout or behavior: its first author writes and repairs, and the second is asked once when that one has
     * run out of rounds and there is time for its usual answer. Throws the last refusal when nothing was admitted.
     */
    private suspend fun <M,T: Any> write(authors: List<M>, step: CardRun.Step, rounds: String, resort: String, attempt: suspend (M,Int) -> T?): T {
      last = FeedException(UNREACHABLE,"没有可用的模型，请检查模型设置")
      val author = authors.firstOrNull() ?: throw last
      waits = 0
      for (round in 0..REPAIRS) {
        if (waits >= WAITS) break
        if (round > 0) web.enter(run,step,"第 $round 轮修正："+last.message.orEmpty().take(60))
        result.put(rounds,round)
        attempt(author,round)?.let { return it }
      }
      val second = authors.getOrNull(1)
      if (second != null && JOB_MS-elapsed() >= RESORT_MS) {
        web.enter(run,step,"换一个模型再写")
        result.put(resort,true)
        attempt(second,REPAIRS+1)?.let { return it }
      }
      throw last
    }

    private suspend fun generate(stage: String, stats: JSONObject, model: CardModel, call: suspend () -> String): String {
      stats.put("stage",stage)
      val start = android.os.SystemClock.elapsedRealtime()
      try {
        val patience = model.patienceMs ?: return call()
        return withTimeoutOrNull(patience) { call() } ?: throw java.io.IOException("no answer in time")
      } catch (cancel: CancellationException) { stats.put("cancelled",true); throw cancel }
      catch (error: java.io.IOException) {
        // One that failed at once may come back. One that was waited for may be a stall, and a second one is an outage.
        if (android.os.SystemClock.elapsedRealtime()-start > UNREACHABLE_MS) synchronized(calls) { waits++ }
        // With httpStatus a model refused. Without it nothing answered: no network, or no answer in time.
        stats.put("failure",error.message)
        throw error
      }
      finally {
        stats.put("elapsedMs",android.os.SystemClock.elapsedRealtime()-start)
        synchronized(calls) { calls.put(stats) }
      }
    }

    private fun mutation(doc: JSONObject) = JSONObject().put("id",id).put("placement",place).put("base",base).put("asked",prompt).put("card",doc)

    /**
     * The card out of prepared parts, or null when they are not what was asked for or do not come to a card. The parts are
     * on screen as soon as they are chosen, before their words. Costs the HTML author nothing but the time until then.
     */
    private suspend fun assemble(): Candidate? {
      val card = old?.getJSONObject("card")
      // A card that somebody wrote as HTML is changed as HTML.
      val made = card?.let { PartsAuthor.record(it) ?: return null }
      val author = parts() ?: return null
      var stats = JSONObject()
      try {
        val said = Said(made?.getJSONArray("asked")?.let { all -> List(all.length()) { all.getString(it) } }.orEmpty()+prompt)
        if (!said.readable) return null
        lateinit var chosen: Choices
        timed("choice",stats,author.choiceMs) { chosen = author.choose(said,stats) }
        val plan = author.Plan(said,chosen,made)
        stats.put("chosen",plan.summary)
        draft?.assemble(written(plan.document(null)))
        result.put("partsMs",elapsed())
        stats = JSONObject()
        var words: JSONObject? = null
        if (plan.wordy) {
          timed("words",stats,author.wordsMs) { words = plan.words(stats) }
          plan.left(checkNotNull(words))?.let { left ->
            stats.put("rejectionReason",left)
            stats = JSONObject()
            timed("words",stats,author.wordsMs) { words = plan.words(stats,left) }
            plan.left(checkNotNull(words),last=true)?.let { throw Unfit(it) }
          }
        }
        val doc = plan.document(words)
        if (words != null) draft?.assemble(written(doc))
        val generated = elapsed()
        stats = calls.optJSONObject(calls.length()-1) ?: stats
        suspend fun review() = runInterruptible { web.call("feed/review",mutation(doc),create=old == null,author=receipt,origin=origin) }
        val review = try { review() } catch (error: FeedException) {
          if (error.code != "CARD_OVERFLOW") throw error
          doc.put("size",CardSize.LARGE.wire)
          draft?.assemble(written(doc))
          review()
        }
        return Candidate("parts",doc,review,generated,elapsed()-generated,plan.made(words))
      } catch (cancel: CancellationException) { throw cancel }
      catch (error: Exception) {
        currentCoroutineContext().ensureActive()
        stats.put("rejectionCode",(error as? FeedException)?.code ?: error.javaClass.simpleName).put("rejectionReason",error.message)
        android.util.Log.i("TakuLiveCards","parts "+receipt+" gave way: "+error.message)
        return null
      }
    }

    /** One call of the parts' author, with its own patience and an entry in the receipt. */
    private suspend fun timed(stage: String, stats: JSONObject, patience: Long, call: suspend () -> Unit) {
      val start = android.os.SystemClock.elapsedRealtime()
      try {
        // One that does not come in time is a stall, and asking again is quicker than waiting on.
        for (turn in 1..2) {
          if (withTimeoutOrNull(patience) { call(); true } == true) return
          stats.put("stalled",turn)
        }
        throw java.io.IOException("no answer in time")
      }
      finally {
        stats.put("stage",stage).put("elapsedMs",android.os.SystemClock.elapsedRealtime()-start)
        synchronized(calls) { calls.put(stats) }
      }
    }

    /** One answer is the whole card. It is sanitised and shown: nothing judges it and nothing repairs it. */
    suspend fun page() {
      val author = this@WebAuthor.page() ?: throw FeedException(UNREACHABLE,"没有可用的模型，请检查模型设置")
      val before = old?.getJSONObject("card")
      val document = web.warmPreview().use {
        var reply: String? = null
        for (turn in 1..3) {
          if (reply != null || waits >= WAITS) break
          if (turn > 1) delay(500)
          val stats = JSONObject()
          reply = try {
            generate("page",stats,author.model) {
              draft?.restart()
              author.model.stream(author.instructions(),author.prompt(prompt,before),stats) { draft?.append(it) }
            }
          } catch (lost: java.io.IOException) { currentCoroutineContext().ensureActive(); null }
        }
        val whole = reply ?: throw unreachable()
        val read = try { runInterruptible { web.page(whole) } } catch (unread: FeedException) { throw FeedException("NO_CARD","无法打开模型写的卡片，请重试") }
        PageAuthor.document(read,before,prompt) ?: throw FeedException("NO_CARD","模型没有写出卡片，请重试")
      }
      result.put("winner","page").put("layoutMs",elapsed())
      if (before != null && place == old.getString("placement") && PageAuthor.written(before) == PageAuthor.written(document))
        throw FeedException("NO_CHANGE","模型交回了同样的内容，卡片没有变化")
      currentCoroutineContext().ensureActive()
      val review = JSONObject().put("unmet",document.getJSONArray("unmet")).put("height",draft?.height ?: 0)
      val applied = web.call("feed/write",mutation(document),create=old==null,author=receipt,origin=origin,admitted=review)
      published = applied.getString("revision")
      result.put("publishedMs",elapsed()).put("changed",applied.getJSONArray("changed"))
      if (old != null && old.getString("placement") != place) web.reveal(id)
      submitted()
    }

    suspend fun layout() {
      val previous = old?.getJSONObject("card")?.let { JSONObject(it.toString()) }?.apply {
        remove("script")
        remove("behavior")
        remove("unmet")
        remove(PartsAuthor.MADE)
      }
      // Each author repairs only its own files, so the evidence it reads is about something it wrote.
      val histories = HashMap<CardModel,History>()
      suspend fun attempt(name: String, model: CardModel, round: Int): Candidate? {
        val history = histories.getOrPut(model) { History(model.streams) }
        val stats = JSONObject().put("model",name).put("round",round)
        var file: Reading? = null
        try {
          val input = if (previous == null) prompt else "$prompt\nEdit this author file. Preserve IDs and action names for existing behavior. Give a changed interaction a new action name.\n"+
            (if (model.streams) written(previous) else plain(previous.toString()))
          val raw = generate("layout",stats,model) {
            if (model.streams) {
              draft?.restart()
              model.stream(instructions(web,true,model.components),input+history.evidence(),stats) { draft?.append(it) }
            } else model.writeJson(instructions(web,false,model.components),input+history.evidence(),stats)
          }
          val generated = android.os.SystemClock.elapsedRealtime()
          val reading = try { runInterruptible { read(raw) } } catch (error: org.json.JSONException) {
            throw FeedException("INVALID_CARD","回复不是有效的 JSON 对象",if (model.streams) FORM
              else "Return exactly one complete JSON object and nothing else.",raw.takeLast(300),"form")
          }
          file = reading
          val layout = reading.doc
          if (!model.streams) draft?.show(layout)
          if (!layout.isNull("script")) throw FeedException("INVALID_CARD","布局不能包含行为脚本",
            "The layout has no script field. Behavior is written later: declare its actions with capability script.",layout.optString("script").take(600),"layout-script")
          suspend fun review() = runInterruptible {
            web.call("feed/review",mutation(layout),create=old==null,author=receipt,origin=origin)
          }
          // A tile too small for its content becomes the size that follows it.
          val review = try { review() } catch (error: FeedException) {
            if (error.code != "CARD_OVERFLOW") throw error
            layout.put("size",CardSize.LARGE.wire)
            review()
          }
          val lost = history.lost(reading,web)
          if (lost.isNotEmpty()) {
            stats.put("dropped",JSONArray(lost))
            if (round < REPAIRS) throw FeedException("INVALID_CARD","修正时去掉了："+lost.joinToString("、"),
              "A correction keeps every control, source and action of the file it corrects. Put it back, or add an unmet entry {request,reason} that says it is missing.",lost.joinToString())
            // Out of rounds: the card is usable, so it is shown with what it lost said on it.
            val said = JSONObject().put("request",lost.joinToString("、")).put("reason","修正卡片时去掉了："+lost.joinToString("、"))
            layout.getJSONArray("unmet").put(said)
            review.put("unmet",(review.optJSONArray("unmet") ?: JSONArray()).put(said))
          }
          return Candidate(name,layout,review,generated-started,android.os.SystemClock.elapsedRealtime()-generated)
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
          currentCoroutineContext().ensureActive()
          val failure = error as? FeedException ?: if (error is java.io.IOException) unreachable()
            else FeedException("INVALID_CARD","布局文件格式有误，请检查字段与控件",fault="form")
          if (failure.code !in setOf("INVALID_CARD","NO_CHANGE",UNREACHABLE)) throw failure
          // The author said what cannot be done and changed nothing. Asking again does not make it possible.
          val missing = file?.doc?.optJSONArray("unmet")
          if (failure.code == "NO_CHANGE" && missing != null && missing.length() > 0)
            throw FeedException("NO_CHANGE","卡片没有变化。未能满足：$missing")
          stats.put("rejectionCode",failure.code).put("rejectionReason",failure.message).put("rejectionFault",failure.fault)
          // A failed connection says nothing about the file.
          if (error !is java.io.IOException) history.reject(failure,file,stats.has("dropped"))
          last = failure
          return null
        }
      }
      val winner = web.warmPreview().use {
        assemble() ?: write(layouts(),CardRun.Step.REPAIRING,"rounds","layoutResort") { (name,model),round -> attempt(name,model,round) }
      }
      result.put("behaviorMs",winner.review.opt("behaviorMs"))
      result.put("winner",winner.name).put("layoutMs",winner.layoutMs).put("reviewMs",winner.reviewMs)
      android.util.Log.i("TakuLiveCards","web "+receipt+" winner="+winner.name+" layoutMs="+winner.layoutMs+" reviewMs="+winner.reviewMs)
      val doc = winner.file
      currentCoroutineContext().ensureActive()
      var applied: JSONObject? = null
      try {
        applied = web.call("feed/write",mutation(doc),create=old==null,author=receipt,origin=origin,admitted=winner.review,made=winner.made)
      } catch (e: FeedException) {
        if (e.code != "REQUIRES_SCRIPT") throw e
        attach(doc) {
          applied = web.call("feed/write",mutation(doc),create=old==null,author=receipt,origin=origin)
        }
      }
      val row = web.get(id) ?: throw FeedException("CONFLICT","请求已取消")
      published = row.getString("revision")
      result.put("publishedMs",elapsed()).put("changed",applied?.getJSONArray("changed") ?: JSONArray())
      if (old != null && old.getString("placement") != place) web.reveal(id)
      if (web.unattached(row)) {
        report("attaching","已显示布局，正在连接操作")
        connect(row)
      } else submitted()
    }

    /** Writes the behavior of the card that is there. */
    suspend fun connect(row: JSONObject = checkNotNull(old)) {
      val revision = row.getString("revision")
      published = revision
      val doc = JSONObject(row.getJSONObject("card").toString())
      attach(doc) {
        web.call("feed/write",JSONObject().put("id",id).put("base",revision)
          .put("script",doc.getString("script")).put("unmet",doc.getJSONArray("unmet")),author=receipt,origin=origin)
          .also { attached ->
            result.put("behaviorMs",attached.opt("behaviorMs"))
            val changed = (result.optJSONArray("changed") ?: JSONArray()).let { all -> List(all.length()) { all.getString(it) } } - "look"
            result.put("changed",JSONArray(changed + listOfNotNull("look".takeIf { attached.opt("look") == true })))
          }
      }
      submitted()
    }

    private fun submitted() {
      result.put("submittedMs",elapsed())
      val unmet = web.get(id)?.getJSONObject("card")?.getJSONArray("unmet") ?: JSONArray()
      report("submitted",if (unmet.length() > 0) "未能满足：$unmet" else "已提交显示，等待卡片确认")
    }

    private suspend fun attach(doc: JSONObject, write: () -> Unit) {
      web.enter(run,CardRun.Step.ATTACHING)
      val unmet = doc.getJSONArray("unmet").toString()
      val problems = mutableListOf<String>()
      write(behaviors(),CardRun.Step.ATTACHING,"behaviorRounds","behaviorResort") { model,round ->
        val stats = JSONObject().put("round",round)
        try {
          val evidence = if (problems.isEmpty()) "" else "\n\nThe admission check rejected the earlier behavior modules for this file.\n"+
            problems.joinToString("\n")+"\n\nCorrect the behavior module in this file. Do not reintroduce an earlier error."
          val raw = generate("behavior",stats,model) { model.writeJson(LOGIC,"$prompt\n"+plain(doc.toString())+evidence,stats) }
          val module = try { JSONObject(raw).apply { require(getString("script").let { it.isNotBlank() && it.length <= 48000 }) } }
            catch (error: Exception) {
              throw FeedException("INVALID_CARD","回复不是有效的操作模块","Return exactly one complete JSON object {\"script\":\"...\",\"unmet\":[]} and nothing else.",raw.takeLast(300))
            }
          doc.put("script",module.getString("script"))
          doc.put("unmet",JSONArray(unmet).also { all -> module.optJSONArray("unmet")?.let { more -> repeat(more.length()) { all.put(more.get(it)) } } })
          currentCoroutineContext().ensureActive()
          delivering = true
          runInterruptible { write() }
          doc
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
          currentCoroutineContext().ensureActive()
          val failure = error as? FeedException ?: unreachable()
          if (failure.code !in REFUSED+UNREACHABLE) throw failure
          stats.put("rejectionCode",failure.code).put("rejectionReason",failure.message).put("rejectionFault",failure.fault)
          if (error is FeedException) problems += "Rejection ${problems.size+1}: "+said(failure)
          last = failure
          null
        }
      }
    }

    private fun unreachable() = FeedException(UNREACHABLE,"连不上模型，请检查网络或模型设置")
  }

  private fun CardDraft.show(doc: JSONObject) { restart(); append(written(doc)) }

  private class Candidate(val name: String, val file: JSONObject, val review: JSONObject, val layoutMs: Long, val reviewMs: Long,
    /** Of a card made of parts, see [PartsAuthor.MADE]. */
    val made: JSONObject? = null)

  /** An author's file, and what a person could use in it, as the renderer read both. */
  internal class Reading(val doc: JSONObject, page: JSONObject) {
    val controls = page.getJSONArray("controls").let { all -> List(all.length()) { all.getString(it) } }
    val names = page.getJSONArray("names").let { all -> List(all.length()) { all.getString(it) } }
  }

  /** Reads a reply in either form. Tolerates an envelope around the document and omitted empty fields, which carry no meaning. */
  private fun read(text: String): Reading {
    val given = if (text.trimStart().startsWith("{")) open(JSONObject(text)) else null
    val page = web.read(if (given == null) text else written(given))
    val doc = given ?: run {
      if (!page.getBoolean("whole")) throw org.json.JSONException("main or the data after it is missing or not closed")
      open(JSONObject(page.getString("rest"))).put("html",page.getString("html")).put("size",page.getString("size").ifEmpty { CardSize.LARGE.wire })
        .apply { page.getString("css").let { if (it.isNotEmpty()) put("css",it) } }
    }
    for (name in listOf("initial","actions","needs")) if (doc.isNull(name)) doc.put(name,JSONObject())
    if (doc.isNull("unmet")) doc.put("unmet",JSONArray())
    return Reading(doc,page)
  }

  private fun open(reply: JSONObject) =
    if (reply.has("format")) reply else reply.keys().asSequence().mapNotNull(reply::optJSONObject).singleOrNull { it.has("format") } ?: reply

  /**
   * One author's rejected files for one request: the latest, and every problem found so far. A correction keeps what the
   * file it corrects had. When a correction is refused for the very part it was to correct, there is no file to correct any
   * more: the next one is written from the request, like a first one, and may do without that part.
   */
  internal class History(private val streams: Boolean = false) {
    private val problems = mutableListOf<String>()
    private var file: Reading? = null
    /** The latest file that still had everything its predecessors had. */
    private var whole: Reading? = null
    /** What the latest file was refused for. */
    private var fault: String? = null
    private var stuck = false

    fun reject(failure: FeedException, rejected: Reading?, dropped: Boolean) {
      problems += "Rejection ${problems.size+1}: "+said(failure)
      // Leaving something out is refused for what is missing, which is not a part to do without.
      val before = fault
      fault = failure.fault?.takeIf { rejected != null && !dropped }
      stuck = fault != null && fault == before
      if (stuck) { file = null; whole = null }
      else if (rejected != null) {
        file = rejected
        if (!dropped) whole = file
      }
    }

    fun evidence(): String = if (problems.isEmpty()) "" else "\n\nThe admission check rejected the earlier files for this request.\n" +
      problems.joinToString("\n") + "\n\n" + (file?.let {
        "Correct the latest rejected file and return the complete "+(if (streams) "file in the same form" else "JSON object")+". Do not reintroduce an earlier error, and keep every control, source and action. Latest rejected file: "+(if (streams) written(it.doc) else plain(it.doc.toString()))
      } ?: ((if (stuck) "The last two files were refused over the same thing. Leave the approach that led to it. Write the card anew from the request, in another way the rules allow. " else "")+
        if (streams) "Return the complete file." else "Return the complete JSON object."))

    /** What [next] no longer has although the file it corrects did, unless it says so in unmet. */
    fun lost(next: Reading, web: WebCards): List<String> {
      val before = whole ?: return emptyList()
      fun unmet(doc: JSONObject) = doc.optJSONArray("unmet")?.length() ?: 0
      if (unmet(next.doc) > unmet(before.doc)) return emptyList()
      val left = features(next,web).toMutableList()
      return features(before,web).filterNot(left::remove)
    }

    /** Controls by kind, real sources, and what its buttons can do. Names may change in a correction, so they do not count. */
    private fun features(file: Reading, web: WebCards): List<String> {
      val actions = file.doc.optJSONObject("actions") ?: JSONObject()
      val pressed = actions.keys().asSequence().filter { it in file.names }.map { "action "+actions.optJSONObject(it)?.optString("capability") }.toList()
      val needs = file.doc.optJSONObject("needs") ?: JSONObject()
      val sources = needs.keys().asSequence().mapNotNull { needs.optJSONObject(it)?.optString("source") }.filter(web::knows).toList()
      return file.controls + pressed + sources
    }
  }

  companion object {
    /** Rounds of repair after a first layout, and after a first behavior, is refused. */
    const val REPAIRS = 3
    const val UNREACHABLE_MS = 5_000L
    const val UNREACHABLE = "MODEL_UNAVAILABLE"
    /** The gate looked at a file and did not take it. */
    val REFUSED = setOf("INVALID_CARD","CARD_OVERFLOW")
    /** Waits longer than [UNREACHABLE_MS] in one step before it is given up. */
    const val WAITS = 2
    /** For a whole job: layout, behavior and every repair. See "The fast model writes everything" in WEB-CARDS-PLAN.md. */
    const val JOB_MS = 20_000L
    /** What the last resort needs to be worth asking: its median answer took 4.9 s (2026-12-22). */
    const val RESORT_MS = 5_000L

    /** A document in the form a streaming author writes it: what can be seen first, in the browser's own format, then the rest. */
    fun written(doc: JSONObject): String {
      val rest = JSONObject(doc.toString())
      val css = rest.remove("css") as? String
      rest.remove("html")
      rest.remove(PartsAuthor.MADE)
      return (if (css.isNullOrBlank()) "" else "<style>$css</style>\n") +
        "<main data-size=\"${CardSize.of(doc).wire}\">${doc.optString("html")}</main>\n<script type=\"application/json\">"+plain(rest.apply { remove("size") }.toString())+"</script>"
    }

    /**
     * For an Agent and for a model held to a JSON schema the file is one JSON object. An author that [streams] writes the HTML first.
     * [components] offers the design library as well. The gate takes it from anybody.
     */
    fun instructions(web: WebCards, streams: Boolean = false, components: Boolean = true) = "Source directory. Examples describe types and are synthetic. Never display examples or guess identifiers.\n"+plain(web.sources())+"\n"+(if (streams) STREAMED else WHOLE)+AUTHOR+(if (components) components(web.components) else "")

    /** A refusal as a model reads it: what is wrong, where, and what is accepted there. */
    private fun said(failure: FeedException) = failure.message +
      failure.fragment?.ifBlank { null }?.let { "\nOffending part: $it" }.orEmpty() +
      failure.expected?.ifBlank { null }?.let { "\nExpected: $it" }.orEmpty()

    /** Android writes every / as \/. That is valid JSON, but a model copies it into names and HTML. */
    fun plain(json: String) = json.replace("\\/","/")

    /** The library's catalog as the renderer ships it, after the one rule for using any of it. */
    fun components(catalog: JSONArray): String {
      if (catalog.length() == 0) return ""
      val lines = (0 until catalog.length()).joinToString("\n") { i ->
        val entry = catalog.getJSONObject(i)
        JSONObject().put("type",entry.getString("id")).put("design",entry.getString("name")).put("width",entry.getInt("width"))
          .put("height",entry.getInt("height")).put("fields",entry.getJSONObject("fields")).toString()
      }
      return "\n"+COMPONENTS+"\n"+plain(lines)
    }

    private const val WHOLE = """Write the layout and data display of a mobile card as one concise JSON object:
{"format":"taku-web-1","title":"...","size":"large","html":"...","css":"","initial":{},"actions":{},"needs":{},"regions":{},"presentation":"","unmet":[]}
"""
    private const val FORM = "Return the HTML in <main data-size=\"large\">...</main>, then exactly one <script type=\"application/json\">{...}</script> that holds one valid JSON object, and nothing else."
    private const val STREAMED = """Write the layout and data display of a mobile card. The HTML comes first because it is shown while you write, then one JSON object with everything else, and no other text:
<style>only if CSS is needed</style>
<main data-size="large">...</main>
<script type="application/json">{"format":"taku-web-1","title":"...","initial":{},"actions":{},"needs":{},"regions":{},"presentation":"","unmet":[]}</script>
"""
    private const val AUTHOR = """Pick the smallest size that keeps content readable. large is 380px wide and as tall as its content, for a complete task, list, chart or several controls. medium is a 182px square for one summary or compact task. small is a 116px square for one glanceable value or one direct action.
The HTML is a script-free fragment inside main. Standard elements have Taku styling, use minimal CSS. Named inputs bind to initial state.
Actions are the interactions requested by the user, empty for a display. Map each <button type="button" name="ID"> to actions[ID] and put a card's main buttons in <footer>. For local behavior including calculations use {"capability":"script","label":"...","args":{}} and display targets with IDs. Another model implements behavior.
Native effects use the same action shape with capability and args paired as follows. {"capability":"open-app","label":"Open","args":{"label":"exact app name from request"}}, open-url {"url":"HTTPS destination"}, assistant {"prompt":"explicit task delegated to assistant"}, send {"package":"${Intent.ShareText.PACKAGE}","text":"..."} with OS confirmation. Report unsupported requests as {request,reason} in unmet.
Declare a live external source once in needs as alias:{source,args:{}}. Bind scalar fields with <output name="alias" data-field="/PROPERTY"></output>, a JSON Pointer into that observation's value.
For source lists, formatting or graphics, presentation is an ES module exporting a default function (observations,root). Each observations[alias] is {status,value,observedAt,source}. When an observation's value is null, set each of its readings to 暂无数据 and return, never show an empty or zero result. Render visible values using DOM methods and textContent without effects or listeners.
For supplied native IDs use regions[slot]={kind:"widget",provider:"package/class"} or {kind:"workspace",workspaceId:"allocation ID"} with a matching block taku-widget or taku-workspace element, id=slot and min-height 160px. Use Chinese unless asked otherwise. Never invent facts. Only local DOM, no network, forms submission, images, imports, inline handlers or external assets."""
    private const val COMPONENTS = """Component library. <taku-component type="TYPE"></taku-component> draws a finished design at its fixed size, including its own surface, title and button. Use one when the request is what the design is for and every field can be filled truthfully from the request or an observation, otherwise write HTML. Never fill a field just to use a component. Data is one object with all listed fields. Without a source write its starting value in the HTML as data='{...}' in JSON, and behavior sets the element's data property again when local state changes. With a source, presentation sets root.querySelector('taku-component').data = {...} from the observation and to null when there is no reading. form shows how a text is written, 9 for any digit. An image field names the symbol already drawn. Omit the field to keep it, and avoid the design if that symbol would mislead, or give {"light":"data:image/svg+xml,..."}. A design with an action field has one button: put name="ACTION" on the element for a script action, and avoid the design when there is no such action."""
    const val LOGIC = """Return only JSON {script,unmet:[]}. script is JS module 'export default async function attach(taku){...}' to add behavior to the provided existing DOM. Never replace, move or relabel elements on attach. Only actions with capability script accept a handler. Register every script action with taku.actions.on('ID',async ({values,at})=>{...}). For automatic recalculation on named input changes use taku.state.watch(({values})=>{...}) and calculate once from state.get() on attach. Use textContent on existing outputs. A taku-component is drawn by setting its data property to the same complete object shape as in the file. No imports, framework, DOM listeners, or handlers for undeclared buttons. const {values,version}=await taku.state.get(); await taku.state.set({key:value},version) merges and returns {values,version}. Re-read before updates. Named inputs are saved automatically. await taku.data.read(alias) returns the latest declared envelope. await taku.data.watch(alias,fn) subscribes to that need's updates and returns unsubscribe. await taku.actions.invoke(name,values) queues a declared local action only. await taku.time.schedule(key,epochMs) persists a deadline, await taku.time.cancel(key) removes it. taku.time.onDue(({key,at})=>{...}) runs only while visible, including overdue delivery. Action at is original press time. No unsupported side effects."""
  }
}
