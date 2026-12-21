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

  @Synchronized fun request(prompt: String, target: String?, destination: CardPlacement?): JSONObject {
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
        val input = if (previous == null) prompt else "$prompt\nEdit this author file. Keep unrelated controls and keys.\n$previous"
        val instructions = AUTHOR+"\nSupported sources (value fields only). Sensors stream, others read or watch. Weather requires resourceId coordinate explicitly provided, memory requires record ID. Never guess coordinates or IDs.\n"+web.sources()
        suspend fun layout(request: String): JSONObject {
          val text = fast().write(instructions,request)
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
              val code = parse(model.write(LOGIC,"$prompt\n$doc"))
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
          if (old != null && WebCards.needsLogic(doc)) attach()
          ensureActive()
          val mutation = JSONObject().put("id",id).put("placement",place).put("base",base).put("skeleton",doc)
          return web.call("feed/skeleton",mutation,create = old == null,author = receipt)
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
            .put("script",doc.getString("script")).put("unmet",doc.getJSONArray("unmet")),author = receipt)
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

  private fun parse(text: String) = JSONObject(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```"))
  companion object {
    private const val DESIGN = """One clear focal point, confident size hierarchy, one chromatic accent, contrast, spacious 44px targets, no duplicate title. Adapt to narrow 340px screens. 100vh already excludes host chrome; do not subtract a footer. Use Chinese unless asked otherwise. Never invent facts. Only local DOM, no network, forms submission, images, imports, inline handlers or external assets."""
    private const val AUTHOR = """Write a concise mobile card as one JSON object only:
{"format":"taku-web-1","title":"...","height":370,"behavior":true,"presentation":"","html":"...","css":"...","initial":{},"actions":{},"needs":{},"regions":{},"unmet":[]}
Set behavior false for static checklists, native navigation and data display. Use true for every calculation including a checked count. A digital clock uses behavior false and a named output bound to device.time mode watch field /time (HH:mm:ss, font-size up to 18vw) or /hourMinute (HH:mm, up to 30vw), show a waiting label before data. No clock script needed. Keep responses short, ideally under 650 tokens. HTML fragment inside main. For automatic totals, checkbox counts, clocks, countdowns or other live behavior without buttons set "behavior":true so logic can attach. Only use presentation for external source formatting. All inputs including checkboxes MUST have a name. Give each dynamic output its own id. Do not include sample facts or user data. Headings, div, span, output, lists, progress, canvas, label, input, select, textarea, button. Use CSS. No script tags. Body margin 0. Allow 52px height for host footer. Bind inputs by name matching initial keys. Every button type=button name=ID declares actions[ID]={label,capability,args}. Fixed local reset may use set-state args {values:{key:fixedValue}} immediately. Always choose capability "script" and args {} for counters, timers, random draws, queues and ALL local behavior (second model attaches), open-app args {package} for a real app launch (Meituan com.sankuai.meituan), open-url args {url} for fixed https only, assistant args {prompt} ONLY for an explicit request to delegate work to the assistant. For explicitly requested WhatsApp text sharing use send args {package:"com.whatsapp",text} with system confirmation. Other send and pay are unsupported. Example: "actions":{"go":{"label":"打开美团","capability":"open-app","args":{"package":"com.sankuai.meituan"}}} paired with <button type="button" name="go">打开美团</button>. External launches have behavior false and needs {}. Never substitute local state for effects.
For explicit native component IDs only, regions[slot]={kind:"widget",provider:"package/class"} or {kind:"workspace",workspaceId:"allocation ID"} with matching <taku-widget id="slot"></taku-widget> or <taku-workspace id="slot"></taku-workspace>, display:block, min-height 160px. Never guess an ID.
Declare needs by alias, each {source,mode,args:{}}. sensor.heading stream value={degrees,accuracy} magnetic north, usage.apps ALWAYS uses mode watch, args {} (today is implicit), value={apps:[{label,foregroundMs}]} lower bound. MUST supply presentation for usage lists. Example single sensor need: "needs":{"north":{"source":"sensor.heading","mode":"stream","field":"/degrees","args":{}}} with <output name="north">等待读取</output>°. For a compass use a large dial with a contrasting magnetic north pointer and prominent degrees. Give elements simple CSS classes, e.g. .reading{font:700 14vw system-ui}. Make the dial circular with equal width and height min(55vw,55vh), flex:none. North points UP at zero. A needle must use position:absolute;bottom:50%;left:50%;height:42%;transform-origin:bottom center;visibility:hidden. Give it a visible triangular tip or N at the north end. In present(({north},root)=>{...}) read const degrees=north?.value?.degrees; if(degrees==null){pointer.style.visibility='hidden';reading.textContent='等待读取';return} then show pointer, rotate it by minus degrees and display Math.round(degrees)%360. Define pointer and reading with querySelector first. Never substitute zero for missing data. No behavior needed. Use responsive font sizes fitting the full HH:MM:SS for clocks. For a single scalar need use field:"/percent" (choose actual field) on the need and <output name="alias">等待读取</output>. For lists or custom formatting only add presentation string module calling present((data,root)=>{...}) once. data[alias] is {status,value,observedAt,source}. Handle null, sort usage descending and show seconds for <1min. Use textContent only for untrusted values. No handlers in presentation. Show waiting text before data. Otherwise use empty string. No script field. For usage.apps use alias usage exactly, ALWAYS set behavior false and fill the top-level presentation string with JS code, e.g. present(({usage},root)=>{const list=root.querySelector("ul");list.replaceChildren();for(const app of [...(usage?.value?.apps||[])].sort((a,b)=>b.foregroundMs-a.foregroundMs)){const li=document.createElement("li");const s=Math.ceil(app.foregroundMs/1000);li.textContent=app.label+" "+(s<60?s+" 秒":Math.floor(s/60)+" 分 "+s%60+" 秒");list.append(li)}}). All script buttons must have a handler. When no button, actions {}. For every unsupported request add {request,reason} to unmet. """ + DESIGN
    private const val LOGIC = """Return only JSON {script,unmet:[]}. script is JS module 'export default async function attach(taku){...}' to add behavior to the provided existing DOM. Never replace, move or relabel elements on attach. Register every script action with taku.actions.on('ID',async ({values,at})=>{...}). For automatic recalculation on named input changes use taku.state.watch(({values})=>{...}) and calculate once from state.get() on attach. Use textContent on existing outputs. Do not write state on attach. No DOM listeners. const {values,version}=await taku.state.get(); await taku.state.set({key:value},version) merges and returns {values,version}. Re-read before updates. Named inputs are saved automatically. Persist timer deadline as epoch ms and derive remaining via Date.now(), setInterval and textContent. Update running button label and disabled state. at is original press time. No unsupported side effects. """ + DESIGN
  }
}
