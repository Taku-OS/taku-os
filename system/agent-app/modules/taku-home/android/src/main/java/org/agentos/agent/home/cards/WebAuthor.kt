package org.agentos.agent.home.cards

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.agentos.agent.home.feed.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Model inputs are author instructions and source schemas. Never include observations, runtime state or screenshots. */
internal class WebAuthor(
  private val web: WebCards,
  private val fast: () -> CardModel,
  private val heavy: () -> List<CardModel>,
  private val scope: CoroutineScope,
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
        val previous = old?.getJSONObject("card")
        val input = if (previous == null) prompt else "$prompt\nEdit this author file. Keep unrelated controls and keys. Omit script. Preserve behavior, actions and needs on visual edits. Set changeBehavior true only for requested logic changes.\n$previous"
        val instructions = instructions(web)
        suspend fun generate(model: CardModel,system: String,request: String,stage: String): String {
          val stats = JSONObject().put("stage",stage)
          val start = android.os.SystemClock.elapsedRealtime()
          try { return model.writeJson(system,request,stats) }
          finally {
            stats.put("elapsedMs",android.os.SystemClock.elapsedRealtime()-start)
            val calls = result.optJSONArray("modelCalls") ?: JSONArray()
            result.put("modelCalls",calls.put(stats))
          }
        }
        suspend fun layout(request: String): JSONObject {
          val text = generate(fast(),instructions,request,"layout")
          ensureActive()
          try {
            return parse(text).also {
              WebCards.validate(it)
              require(it.isNull("script"))
            }
          } catch (_: Exception) { throw FeedException("INVALID_CARD","请检查卡片格式、控件名称与操作类型") }
        }
        var doc = JSONObject()
        suspend fun attach() {
          for (model in heavy()) {
            try {
              val code = parse(generate(model,LOGIC,"$prompt\n$doc","behavior"))
              ensureActive()
              val script = code.getString("script")
              require(script.isNotBlank() && script.length <= 48000)
              doc.put("script",script)
              code.optJSONArray("unmet")?.let { missing ->
                repeat(missing.length()) { doc.getJSONArray("unmet").put(missing.get(it)) }
              }
              return
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { ensureActive() }
          }
          throw FeedException("ATTACH_FAILED","未能连接操作，请重试")
        }
        suspend fun publish(request: String): JSONObject {
          doc = layout(request)
          result.put("layoutMs",android.os.SystemClock.elapsedRealtime()-started)
          val changeBehavior = doc.remove("changeBehavior") == true
          if (old != null && WebCards.needsLogic(doc)) {
            if (!changeBehavior && web.canReuseBehavior(old,doc)) doc.put("script",old.getJSONObject("card").getString("script"))
            else attach()
          }
          ensureActive()
          val mutation = JSONObject().put("id",id).put("placement",place).put("base",base).put("skeleton",doc)
          return web.call("feed/skeleton",mutation,create = old == null,author = receipt,origin = origin)
        }
        val applied = try { publish(input) } catch (invalid: FeedException) {
          if (invalid.code !in setOf("INVALID_CARD","NO_CHANGE")) throw invalid
          ensureActive()
          result.put("retry",true)
          publish("$input\nReview: ${invalid.message}. Correct this file: $doc")
        }
        result.put("publishedMs",android.os.SystemClock.elapsedRealtime()-started).put("changed",applied.getJSONArray("changed"))
        published = applied.getString("revision")
        if (old == null || old.getString("placement") != place) web.reveal(id)
        if (doc.isNull("script") && WebCards.needsLogic(doc)) {
          report("attaching","已显示布局，正在连接操作")
          attach()
          ensureActive()
          web.call("feed/hydrate",JSONObject().put("id",id).put("base",published)
            .put("script",doc.getString("script")).put("unmet",doc.getJSONArray("unmet")),author = receipt,origin = origin)
        }
        result.put("submittedMs",android.os.SystemClock.elapsedRealtime()-started)
        val unmet = doc.getJSONArray("unmet")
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
    return result
  }

  private fun parse(text: String) = JSONObject(text)
  companion object {
    fun instructions(web: WebCards) = AUTHOR+"\nSupported sources. Examples are synthetic schema data only. Never use them in a card or guess coordinates or IDs.\n"+web.sources()

    private const val DESIGN = """One clear focal point, confident size hierarchy, one chromatic accent, contrast, spacious 44px targets, no duplicate title. Adapt to narrow 340px screens. 100vh already excludes host chrome; do not subtract a footer. Use Chinese unless asked otherwise. Never invent facts. Only local DOM, no network, forms submission, images, imports, inline handlers or external assets."""
    private const val AUTHOR = """Write a concise mobile card as one JSON object only:
{"format":"taku-web-1","title":"...","height":370,"behavior":true,"presentation":"","html":"...","css":"...","initial":{},"actions":{},"needs":{},"regions":{},"unmet":[]}
Keep responses concise, ideally under 650 tokens. HTML fragment inside main. Standard elements already have Taku typography, color, touch feedback and spacing. Use semantic headings, article, lists and controls. Leave css empty unless bespoke layout or styling is essential. Write minimal overrides. No script tags. Body margin 0. Give dynamic elements an id. Every input has a name bound to its initial key. Set behavior true for local calculations and changing state, false for display and native effects. Each button type=button name=ID declares actions[ID]={label,capability,args}. For ALL local behavior every button MUST use {"label":"...","capability":"script","args":{}}. No expressions or inline JS. For real external actions use open-app {package} or open-url {url} for explicit navigation to known installed packages or fixed HTTPS destinations, assistant {prompt} for explicit delegation, send {package,text} only for supported WhatsApp sharing with OS confirmation. Never substitute state for an effect.
For explicit native component IDs only, regions[slot]={kind:"widget",provider:"package/class"} or {kind:"workspace",workspaceId:"allocation ID"} with matching <taku-widget id="slot"></taku-widget> or <taku-workspace id="slot"></taku-workspace>, display:block, min-height 160px. Never guess an ID.
Data display is independent of behavior. Never set behavior true just to show external data. For changing data use stream when supported, otherwise watch. Use read only for an explicit snapshot. Omit optional arguments unless explicitly requested. For EACH need choose one binding:
1. Scalar fields. Declare "needs":{"x":{"source":"SOURCE_ID","mode":"MODE","args":{}}} once. Bind one or more <output name="x" data-field="/PROPERTY">等待读取</output> using JSON Pointers into the value schema.
2. Arrays, formatting or graphics. For these the top-level presentation string MUST be executable JS of the form "present((data,root)=>{const v=data.x.value;const el=root.querySelector('#result');el.textContent=v==null?'等待读取':String(v.PROPERTY)})". Each data[alias] is an observation envelope {status,value,observedAt,source}. Always access data[alias].value first, including arrays! Use const v=data[alias].value; if(v==null){el.textContent="等待读取";return}; then read the fields of v. Adapt alias, DOM and fields. No export, no imports. For arrays iterate with DOM methods, replaceChildren and textContent. Always show visible text that changes with the value and clear on null. Never use innerHTML, listeners, effects, sample data or fake zeros. Do not include a script field. For unsupported requirements add {request,reason} to unmet. """ + DESIGN
    const val LOGIC = """Return only JSON {script,unmet:[]}. script is JS module 'export default async function attach(taku){...}' to add behavior to the provided existing DOM. Never replace, move or relabel elements on attach. Register every script action with taku.actions.on('ID',async ({values,at})=>{...}). For automatic recalculation on named input changes use taku.state.watch(({values})=>{...}) and calculate once from state.get() on attach. Use textContent on existing outputs. Do not write state on attach. No imports, framework, DOM listeners, state writes during startup, or handlers for undeclared buttons. If actions is empty, register no actions. Keep the initial nodes and output text until needed. const {values,version}=await taku.state.get(); await taku.state.set({key:value},version) merges and returns {values,version}. Re-read before updates. Named inputs are saved automatically. Persist timer deadline as epoch ms and derive remaining via Date.now(), setInterval and textContent. Update running button label and disabled state. at is original press time. No unsupported side effects. """ + DESIGN
  }
}
