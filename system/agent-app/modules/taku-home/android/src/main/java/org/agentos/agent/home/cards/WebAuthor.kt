package org.agentos.agent.home.cards

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runInterruptible
import org.agentos.agent.home.feed.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Model inputs are author instructions and source schemas. Never include observations, runtime state or screenshots. */
internal class WebAuthor(
  private val web: WebCards,
  fast: () -> CardModel,
  private val heavy: () -> List<CardModel>,
  private val scope: CoroutineScope,
  private val layouts: () -> List<Pair<String,CardModel>> = { listOf("system" to fast()) },
  private val notify: (String,String) -> Unit,
) {
  init { web.onReceipt = notify }
  private val jobs = ConcurrentHashMap<String, Job>()

  @Synchronized fun request(prompt: String, target: String?, destination: CardPlacement?, origin: FeedOrigin = FeedOrigin.AGENT): JSONObject {
    val id = target ?: "live."+UUID.randomUUID().toString().take(12)
    val old = web.get(id)
    if (target != null && old == null) throw FeedException("NOT_FOUND","没有这个卡片")
    val base = old?.getString("revision")
    val place = destination?.wire ?: old?.getString("placement") ?: "feed"
    val started = android.os.SystemClock.elapsedRealtime()
    val receipt = UUID.randomUUID().toString()
    val result = JSONObject().put("id",id).put("requestId",receipt).put("status","accepted")
      .put("created",old == null).put("placement",place)
    if (old == null) web.begin(id,prompt,place)
    web.progress(id,result)
    val accepted = JSONObject(result.toString())
    jobs.remove(id)?.cancel()
    val job = scope.launch(start = CoroutineStart.LAZY) {
      var published: String? = null
      fun report(status: String, reason: String) {
        val update = JSONObject(result.toString()).put("status",status).put("reason",reason)
          .put("revision",published ?: base).put("unmet",web.get(id)?.optJSONObject("card")?.optJSONArray("unmet") ?: JSONArray())
        web.progress(id,update)
        if (update.getString("status") == status) notify(id,reason)
      }
      try {
        val previous = old?.getJSONObject("card")?.let { JSONObject(it.toString()) }?.apply {
          remove("script")
          remove("behavior")
          remove("unmet")
        }
        val input = if (previous == null) prompt else "$prompt\nEdit this author file. Preserve IDs and action names for existing behavior. Give a changed interaction a new action name.\n$previous"
        val instructions = instructions(web)
        var last = FeedException("INVALID_CARD","没有可用的布局模型")
        val calls = JSONArray()
        result.put("modelCalls",calls)
        suspend fun generate(model: CardModel,system: String,request: String,stage: String,stats: JSONObject = JSONObject()): String {
          stats.put("stage",stage)
          val start = android.os.SystemClock.elapsedRealtime()
          try { return model.writeJson(system,request,stats) }
          catch (cancel: CancellationException) { stats.put("cancelled",true); throw cancel }
          finally {
            stats.put("elapsedMs",android.os.SystemClock.elapsedRealtime()-start)
            synchronized(calls) { calls.put(stats) }
          }
        }
        val routes = layouts()
        fun mutation(doc: JSONObject) = JSONObject().put("id",id).put("placement",place).put("base",base).put("card",doc)
        // Each author repairs only its own files, so the evidence it reads is about something it wrote.
        val histories = routes.associate { it.first to History() }
        suspend fun attempt(name: String, model: CardModel, round: Int): Candidate? {
          val history = histories.getValue(name)
          val stats = JSONObject().put("model",name).put("round",round)
          var file: JSONObject? = null
          try {
            val raw = generate(model,instructions,input+history.evidence(),"layout",stats)
            val generated = android.os.SystemClock.elapsedRealtime()
            val layout = try { document(raw) } catch (error: org.json.JSONException) {
              throw FeedException("INVALID_CARD","回复不是有效的 JSON 对象","Return exactly one complete JSON object and nothing else.",raw.takeLast(300))
            }
            file = layout
            if (!layout.isNull("script")) throw FeedException("INVALID_CARD","布局不能包含行为脚本",
              "The layout has no script field. Behavior is written later: declare its actions with capability script.",layout.optString("script").take(600))
            suspend fun review() = runInterruptible {
              web.call("feed/review",mutation(layout),create=old==null,author=receipt,origin=origin)
            }
            // A tile too small for its content becomes the size that follows it.
            val review = try { review() } catch (error: FeedException) {
              if (error.code != "CARD_OVERFLOW") throw error
              layout.put("size",CardSize.LARGE.wire)
              review()
            }
            val lost = history.lost(layout,web)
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
            val failure = error as? FeedException ?: FeedException("INVALID_CARD",
              if (error is java.io.IOException) "布局模型请求失败，请检查网络或模型设置" else "布局文件格式有误，请检查字段与控件")
            if (failure.code !in setOf("INVALID_CARD","NO_CHANGE")) throw failure
            stats.put("rejectionCode",failure.code).put("rejectionReason",failure.message)
            // A failed connection says nothing about the file.
            if (error !is java.io.IOException) history.reject(failure,file,stats.has("dropped"))
            synchronized(histories) { last = failure }
            return null
          }
        }
        suspend fun race(): Candidate? = coroutineScope {
          val replies = Channel<Candidate?>(routes.size)
          val runners = routes.map { (name,model) -> launch { replies.trySend(attempt(name,model,0)) } }
          // A layout that leaves part of the request unmet waits for the others and is used only if none does better.
          var partial: Candidate? = null
          repeat(runners.size) {
            val reply = replies.receive() ?: return@repeat
            if ((reply.review.optJSONArray("unmet")?.length() ?: 0) == 0) {
              runners.forEach { it.cancel() }
              return@coroutineScope reply
            }
            if (partial == null) partial = reply
          }
          partial
        }
        val winner = web.warmPreview().use {
          var candidate = race()
          var round = 0
          while (candidate == null && round < REPAIRS) candidate = attempt(routes[0].first,routes[0].second,++round)
          result.put("rounds",round)
          candidate ?: throw last
        }
        result.put("behaviorMs",winner.review.opt("behaviorMs"))
        result.put("winner",winner.name).put("layoutMs",winner.layoutMs).put("reviewMs",winner.reviewMs)
        android.util.Log.i("TakuLiveCards","web "+receipt+" winner="+winner.name+" layoutMs="+winner.layoutMs+" reviewMs="+winner.reviewMs)
        val doc = winner.file
        suspend fun attach(write: () -> JSONObject): JSONObject {
          val originalUnmet = doc.getJSONArray("unmet").toString()
          var diagnosis = ""
          repeat(2) { attempt ->
            val modelInput = "$prompt\n$doc$diagnosis"
            var code: JSONObject? = null
            for (model in heavy()) {
              try {
                val candidate = parse(generate(model,LOGIC,modelInput,"behavior"))
                val script = candidate.getString("script")
                require(script.isNotBlank() && script.length <= 48000)
                code = candidate
                break
              } catch (cancel: CancellationException) { throw cancel }
              catch (_: Exception) { ensureActive() }
            }
            val module = code ?: throw FeedException("ATTACH_FAILED","未能连接操作，请重试")
            doc.put("script",module.getString("script"))
            val unmet = JSONArray(originalUnmet)
            module.optJSONArray("unmet")?.let { extra -> repeat(extra.length()) { unmet.put(extra.get(it)) } }
            doc.put("unmet",unmet)
            ensureActive()
            try {
              return write()
            } catch (error: FeedException) {
              if (attempt != 0 || error.code !in setOf("INVALID_CARD","CARD_OVERFLOW")) throw error
              result.put("behaviorRetry",true)
              diagnosis = "\nReview: "+error.message+"\nCorrect the behavior module in this file."
              ensureActive()
            }
          }
          throw FeedException("ATTACH_FAILED","操作未通过验证")
        }
        ensureActive()
        val applied = try {
          web.call("feed/write",mutation(doc),create=old==null,author=receipt,origin=origin,admitted=winner.review)
        } catch (e: FeedException) {
          if (e.code != "REQUIRES_SCRIPT") throw e
          attach { web.call("feed/write",mutation(doc),create=old==null,author=receipt,origin=origin) }
        }
        result.put("publishedMs",android.os.SystemClock.elapsedRealtime()-started).put("changed",applied.getJSONArray("changed"))
        published = applied.getString("revision")
        if (old == null || old.getString("placement") != place) web.reveal(id)
        if (doc.isNull("script") && WebCards.needsLogic(doc)) {
          report("attaching","已显示布局，正在连接操作")
          val attached = attach {
            web.call("feed/write",JSONObject().put("id",id).put("base",published)
              .put("script",doc.getString("script")).put("unmet",doc.getJSONArray("unmet")),author=receipt,origin=origin)
          }
          result.put("behaviorMs",attached.opt("behaviorMs"))
        }
        result.put("submittedMs",android.os.SystemClock.elapsedRealtime()-started)
        val unmet = web.get(id)!!.getJSONObject("card").getJSONArray("unmet")
        report("submitted",if (unmet.length() > 0) "未能满足：$unmet" else "已提交显示，等待卡片确认")
      } catch (cancel: CancellationException) { throw cancel }
      catch (failure: Exception) {
        val reason = (failure as? FeedException)?.message ?: "生成内容无法验证，请重试"
        published?.let { web.signal(id,it,JSONObject().put("event","failure").put("reason",reason)) }
        report(if ((failure as? FeedException)?.code == "NO_CHANGE") "unchanged" else "failed",reason)
        if (old == null && published == null) web.ended(id,reason)
      }
    }
    jobs[id] = job
    job.invokeOnCompletion { if (jobs.remove(id,job) && old == null && it is CancellationException) web.ended(id,null) }
    job.start()
    return accepted
  }

  private fun parse(text: String) = JSONObject(text)

  private class Candidate(val name: String, val file: JSONObject, val review: JSONObject, val layoutMs: Long, val reviewMs: Long)

  /** One author's rejected files for one request: the latest, and every problem found so far. */
  internal class History {
    private val problems = mutableListOf<String>()
    private var file: JSONObject? = null
    /** The latest file that still had everything its predecessors had. */
    private var whole: JSONObject? = null

    fun reject(failure: FeedException, rejected: JSONObject?, dropped: Boolean) {
      problems += "Rejection ${problems.size+1}: ${failure.message}" +
        failure.fragment?.ifBlank { null }?.let { "\nOffending part: $it" }.orEmpty() +
        failure.expected?.ifBlank { null }?.let { "\nExpected: $it" }.orEmpty()
      if (rejected == null) return
      file = JSONObject(rejected.toString())
      if (!dropped) whole = file
    }

    fun evidence(): String = if (problems.isEmpty()) "" else "\n\nThe admission check rejected the earlier files for this request.\n" +
      problems.joinToString("\n") + "\n\n" + (file?.let {
        "Correct the latest rejected file and return the complete JSON object. Do not reintroduce an earlier error, and keep every control, source and action. Latest rejected file: $it"
      } ?: "Return the complete JSON object.")

    /** What [next] no longer has although the file it corrects did, unless it says so in unmet. */
    fun lost(next: JSONObject, web: WebCards): List<String> {
      val before = whole ?: return emptyList()
      fun unmet(doc: JSONObject) = doc.optJSONArray("unmet")?.length() ?: 0
      if (unmet(next) > unmet(before)) return emptyList()
      val left = features(next,web).toMutableList()
      return features(before,web).filterNot(left::remove)
    }

    /** Controls by kind, real sources, and what its buttons can do. Names may change in a correction, so they do not count. */
    private fun features(doc: JSONObject, web: WebCards): List<String> {
      val html = doc.optString("html")
      val controls = CONTROL.findAll(html).filterNot { HIDDEN.containsMatchIn(it.value) }.map { it.groupValues[1].lowercase() }
        .map { if (it == "taku-component") "button" else it }.toList()
      val actions = doc.optJSONObject("actions") ?: JSONObject()
      val pressed = actions.keys().asSequence().filter { Regex("name\\s*=\\s*[\"']?"+Regex.escape(it)+"[\"'\\s>/]").containsMatchIn(html) }
        .map { "action "+actions.optJSONObject(it)?.optString("capability") }.toList()
      val needs = doc.optJSONObject("needs") ?: JSONObject()
      val sources = needs.keys().asSequence().mapNotNull { needs.optJSONObject(it)?.optString("source") }.filter(web::knows).toList()
      return controls + pressed + sources
    }

    private companion object {
      val CONTROL = Regex("<(button|input|select|textarea|taku-component(?=[^>]*\\sname\\s*=))\\b[^>]*>",RegexOption.IGNORE_CASE)
      val HIDDEN = Regex("type\\s*=\\s*[\"']?hidden|\\shidden",RegexOption.IGNORE_CASE)
    }
  }

  companion object {
    /** Rounds of repair after a first layout is refused. */
    const val REPAIRS = 3
    /** Reads a layout reply. Tolerates an envelope around the document and omitted empty fields, which carry no meaning. */
    fun document(text: String): JSONObject {
      val reply = JSONObject(text)
      val doc = if (reply.has("format")) reply else reply.keys().asSequence().mapNotNull(reply::optJSONObject).singleOrNull { it.has("format") } ?: reply
      for (name in listOf("initial","actions","needs")) if (doc.isNull(name)) doc.put(name,JSONObject())
      if (doc.isNull("unmet")) doc.put("unmet",JSONArray())
      return doc
    }

    fun instructions(web: WebCards) = "Source directory. Examples describe types and are synthetic. Never display examples or guess identifiers.\n"+web.sources()+"\n"+AUTHOR+components(web.components)

    /** The library's catalog as the renderer ships it, after the one rule for using any of it. */
    fun components(catalog: JSONArray): String {
      if (catalog.length() == 0) return ""
      val lines = (0 until catalog.length()).joinToString("\n") { i ->
        val entry = catalog.getJSONObject(i)
        JSONObject().put("type",entry.getString("id")).put("name",entry.getString("name")).put("width",entry.getInt("width"))
          .put("height",entry.getInt("height")).put("fields",entry.getJSONObject("fields")).toString()
      }
      return "\n"+COMPONENTS+"\n"+lines
    }

    private const val DESIGN = """One clear focal point, confident size hierarchy, one chromatic accent, contrast, 40px action height, 8px between actions with the primary on the right, no duplicate title. Keep each number and its unit together on one line. Use Chinese unless asked otherwise. Never invent facts. Only local DOM, no network, forms submission, images, imports, inline handlers or external assets."""
    private const val AUTHOR = """Write the layout and data display of a mobile card as one concise JSON object:
{"format":"taku-web-1","title":"...","size":"large","html":"...","css":"","initial":{},"actions":{},"needs":{},"regions":{},"presentation":"","unmet":[]}
Pick the smallest size that keeps content readable. large is 380px wide and as tall as its content, for a complete task, list, chart or several controls. medium is a 182px square for one summary or compact task. small is a 116px square for one glanceable value or one direct action. Default to large. The card surface already has 12px padding and rounded corners, do not add another card shell. Avoid viewport height units.
Write a script-free HTML fragment inside main. Standard elements have Taku styling, use minimal CSS. Named inputs bind to initial state. Stable IDs identify dynamic elements.
Actions are the interactions requested by the user, empty for a display. Map each <button type="button" name="ID"> to actions[ID] and put a card's main buttons in <footer>. For local behavior including calculations use {"capability":"script","label":"...","args":{}} and display targets with IDs. Another model implements behavior.
Native effects use the same action shape with capability and args paired as follows. {"capability":"open-app","label":"Open","args":{"label":"exact app name from request"}}, open-url {"url":"HTTPS destination"}, assistant {"prompt":"explicit task delegated to assistant"}, send {"package":"${Intent.ShareText.PACKAGE}","text":"..."} with OS confirmation. Report unsupported requests as {request,reason} in unmet.
Declare a live external source once in needs as alias:{source,args:{}}. Bind scalar fields with <output name="alias" data-field="/PROPERTY">等待读取</output>, a JSON Pointer into that observation's value.
For source lists, formatting or graphics, presentation is an ES module exporting a default function (observations,root). Each observations[alias] is {status,value,observedAt,source}. When an observation's value is null, set each of its readings to 暂无数据 and return, never show an empty or zero result. Render visible values using DOM methods and textContent without effects or listeners.
For supplied native IDs use regions[slot]={kind:"widget",provider:"package/class"} or {kind:"workspace",workspaceId:"allocation ID"} with a matching block taku-widget or taku-workspace element, id=slot and min-height 160px. """ + DESIGN
    private const val COMPONENTS = """Component library. <taku-component type="TYPE"></taku-component> draws a finished design at its fixed size, including its own surface, title and button. Use one when the request is what the design is for and every field can be filled truthfully from the request or an observation, otherwise write HTML. Never fill a field just to use a component. Data is one object with all listed fields. Without a source write its starting value in the HTML as data='{...}' in JSON, and behavior sets the element's data property again when local state changes. With a source, presentation sets root.querySelector('taku-component').data = {...} from the observation and to null when there is no reading. form shows how a text is written, 9 for any digit. An image field names the symbol already drawn. Omit the field to keep it, and avoid the design if that symbol would mislead, or give {"light":"data:image/svg+xml,..."}. A design with an action field has one button: put name="ACTION" on the element for a script action, and avoid the design when there is no such action."""
    const val LOGIC = """Return only JSON {script,unmet:[]}. script is JS module 'export default async function attach(taku){...}' to add behavior to the provided existing DOM. Never replace, move or relabel elements on attach. Only actions with capability script accept a handler. Register every script action with taku.actions.on('ID',async ({values,at})=>{...}). For automatic recalculation on named input changes use taku.state.watch(({values})=>{...}) and calculate once from state.get() on attach. Use textContent on existing outputs. A taku-component is drawn by setting its data property to the same complete object shape as in the file. Do not write state on attach. No imports, framework, DOM listeners, state writes during startup, or handlers for undeclared buttons. If actions is empty, register no actions. Keep the initial nodes and output text until needed. const {values,version}=await taku.state.get(); await taku.state.set({key:value},version) merges and returns {values,version}. Re-read before updates. Named inputs are saved automatically. await taku.data.read(alias) returns the latest declared envelope. await taku.data.watch(alias,fn) subscribes to that need's updates and returns unsubscribe. await taku.actions.invoke(name,values) queues a declared local action only. await taku.time.schedule(key,epochMs) persists a deadline, await taku.time.cancel(key) removes it. taku.time.onDue(({key,at})=>{...}) runs only while visible, including overdue delivery. Action at is original press time. No unsupported side effects."""
  }
}
