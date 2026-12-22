package org.agentos.agent.home.cards

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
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
        data class Candidate(val name: String, val file: JSONObject, val review: JSONObject, val layoutMs: Long, val reviewMs: Long)
        var evidence = ""
        var last = FeedException("INVALID_CARD","没有可用的布局模型")
        fun mutation(doc: JSONObject) = JSONObject().put("id",id).put("placement",place).put("base",base).put("card",doc)
        suspend fun race(authors: List<Pair<String,CardModel>>,request: String): Candidate? = coroutineScope {
          val replies = Channel<Candidate?>(authors.size)
          val runners = authors.map { (name,model) ->
            launch {
              var file: JSONObject? = null
              val stats = JSONObject().put("model",name)
              val candidate = try {
                val raw = generate(model,instructions,request,"layout",stats)
                val generated = android.os.SystemClock.elapsedRealtime()
                val layout = document(raw)
                file = layout
                if (!layout.isNull("script")) throw FeedException("INVALID_CARD","布局不能包含行为脚本")
                suspend fun review() = runInterruptible {
                  web.call("feed/review",mutation(layout),create=old==null,author=receipt,origin=origin)
                }
                // A tile too small for its content becomes the size that follows it.
                val review = try { review() } catch (error: FeedException) {
                  if (error.code != "CARD_OVERFLOW") throw error
                  layout.put("size",CardSize.LARGE.wire)
                  review()
                }
                Candidate(name,layout,review,generated-started,android.os.SystemClock.elapsedRealtime()-generated)
              } catch (cancel: CancellationException) { throw cancel }
              catch (error: Exception) {
                ensureActive()
                val failure = error as? FeedException ?: FeedException("INVALID_CARD",
                  if (error is java.io.IOException) "布局模型请求失败，请检查网络或模型设置" else "布局文件格式有误，请检查字段与控件")
                if (failure.code !in setOf("INVALID_CARD","NO_CHANGE")) throw failure
                stats.put("rejectionCode",failure.code).put("rejectionReason",failure.message)
                synchronized(replies) {
                  last = failure
                  file?.let { rejected ->
                    val fragment = rejected.optString("html").take(420)
                    evidence = "\nReview: "+failure.message+"\n"+fragment+"\nCorrect this file: "+rejected
                  }
                }
                null
              }
              replies.trySend(candidate)
            }
          }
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
          race(routes,input) ?: run {
            result.put("retry",true)
            race(routes.take(1),input+evidence) ?: throw last
          }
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
      }
    }
    jobs[id] = job
    job.invokeOnCompletion { jobs.remove(id,job) }
    job.start()
    return accepted
  }

  private fun parse(text: String) = JSONObject(text)
  companion object {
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
Native effects use the same action shape with capability and args paired as follows. {"capability":"open-app","label":"Open","args":{"label":"exact app name from request"}}, open-url {"url":"HTTPS destination"}, assistant {"prompt":"explicit task delegated to assistant"}, send {"package":"...","text":"..."} with OS confirmation. Report unsupported requests as {request,reason} in unmet.
Declare a live external source once in needs as alias:{source,args:{}}. Bind scalar fields with <output data-field="/PROPERTY">等待读取</output> using JSON Pointers into the sole observation value. With multiple needs, add name="alias" to select the observation.
For source lists, formatting or graphics, presentation is an ES module exporting a default function (observations,root). Each observations[alias] is {status,value,observedAt,source}. When an observation's value is null, set each of its readings to 暂无数据 and return, never show an empty or zero result. Render visible values using DOM methods and textContent without effects or listeners.
For supplied native IDs use regions[slot]={kind:"widget",provider:"package/class"} or {kind:"workspace",workspaceId:"allocation ID"} with a matching block taku-widget or taku-workspace element, id=slot and min-height 160px. """ + DESIGN
    private const val COMPONENTS = """Component library. <taku-component type="TYPE"></taku-component> draws a finished design at its fixed size, including its own surface, title and button. Use one when the request is what the design is for and every field can be filled truthfully from the request or an observation, otherwise write HTML. Never fill a field just to use a component. Data is one object with all listed fields. Without a source write its starting value in the HTML as data='{...}' in JSON, and behavior sets the element's data property again when local state changes. With a source, presentation sets root.querySelector('taku-component').data = {...} from the observation and to null when there is no reading. form shows how a text is written, 9 for any digit. An image field names the symbol already drawn. Omit the field to keep it, and avoid the design if that symbol would mislead, or give {"light":"data:image/svg+xml,..."}. A design with an action field has one button: put name="ACTION" on the element for a script action, and avoid the design when there is no such action."""
    const val LOGIC = """Return only JSON {script,unmet:[]}. script is JS module 'export default async function attach(taku){...}' to add behavior to the provided existing DOM. Never replace, move or relabel elements on attach. Only actions with capability script accept a handler. Register every script action with taku.actions.on('ID',async ({values,at})=>{...}). For automatic recalculation on named input changes use taku.state.watch(({values})=>{...}) and calculate once from state.get() on attach. Use textContent on existing outputs. A taku-component is drawn by setting its data property to the same complete object shape as in the file. Do not write state on attach. No imports, framework, DOM listeners, state writes during startup, or handlers for undeclared buttons. If actions is empty, register no actions. Keep the initial nodes and output text until needed. const {values,version}=await taku.state.get(); await taku.state.set({key:value},version) merges and returns {values,version}. Re-read before updates. Named inputs are saved automatically. await taku.data.read(alias) returns the latest declared envelope. await taku.data.watch(alias,fn) subscribes to that need's updates and returns unsubscribe. await taku.actions.invoke(name,values) queues a declared local action only. await taku.time.schedule(key,epochMs) persists a deadline, await taku.time.cancel(key) removes it. taku.time.onDue(({key,at})=>{...}) runs only while visible, including overdue delivery. Action at is original press time. No unsupported side effects. """ + DESIGN
  }
}
