package org.agentos.agent.home.rig

import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Run only against the paired release in an isolated AVD with web mode on.
 * The shell talks to the installed provider, including its signed renderer. */
class WebAdmissionTest {
  private fun call(method: String, p: JSONObject): JSONObject {
    assumeTrue(Build.HARDWARE in setOf("ranchu","goldfish") || Build.MODEL.contains("sdk"))
    val io = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommandRw("sh")
    val arg = p.toString().replace("'","'\\''")
    ParcelFileDescriptor.AutoCloseOutputStream(io[1]).bufferedWriter().use {
      it.write("content call --uri content://org.agentos.agent.home-feed --method feed/$method --arg '$arg'\n")
    }
    val raw = ParcelFileDescriptor.AutoCloseInputStream(io[0]).bufferedReader().use { it.readText() }
    return JSONObject(raw.substringAfter("result=").trim().dropLast(1))
  }

  private fun doc(html: String) = JSONObject().put("format","taku-web-1").put("title","Test")
    .put("html",html).put("initial",JSONObject()).put("actions",JSONObject()).put("needs",JSONObject()).put("unmet",JSONArray())
  private fun args(card: JSONObject) = JSONObject().put("card",card)
  private fun review(card: JSONObject) = call("review",args(card))
  private fun reject(card: JSONObject, reason: String) {
    val result = review(card)
    assertFalse(result.toString(),result.getBoolean("ok"))
    assertTrue(result.toString(),result.getString("message").contains(reason))
  }
  private val button = "<button name=go>Go</button>"
  private val output = "<output id=total>0</output>"
  private fun counter(html: String = button+output, label: String = "Go") = doc(html).apply {
    getJSONObject("actions").put("go",JSONObject().put("capability","script").put("label",label))
  }
  private fun data(code: String, html: String = "<p>Read</p>") = doc(html).apply {
    getJSONObject("needs").put("x",JSONObject().put("source","device.battery"))
    put("presentation","export default function render({x},root){$code}")
  }

  @Test fun gate() {
    assertTrue(review(doc("<h2>OK</h2>")).getBoolean("ok"))
    reject(doc("<script>bad()</script>"),"布局")
    reject(doc("<article></article>"),"卡片内容为空")
    reject(doc("<p>X</p>").put("regions",JSONObject("""{"a":{"kind":"workspace","workspaceId":"1"}}""")),"缺少原生区域")
    reject(doc("<input>"),"控件缺少")
    reject(doc("<input type=checkbox name=a><input type=checkbox name=a>"),"名称重复")
    assertTrue(review(doc("<label><input type=radio name=a value=1>1</label><label><input type=radio name=a value=2>2</label>")).getBoolean("ok"))
    reject(counter(output),"操作与按钮")
    reject(counter().apply { getJSONObject("actions").getJSONObject("go").put("capability","assistant") },"明确任务")
    reject(doc("<div style='width:900px'>Wide</div>"),"超出")
    reject(doc("<div style='height:170px'>Tall</div>").put("size","medium"),"超出")
    assertTrue(review(doc("<div style='height:150px'>Fits</div>").put("size","medium")).getBoolean("ok"))
    reject(doc("<div style='width:100px'>Wide</div>").put("size","small"),"超出")
    assertEquals(600,review(doc("<div style='height:600px'>Long</div>").put("size","large")).getJSONObject("result").getInt("height"))
    assertEquals(600,review(doc("<div style='height:576px;margin:12px 0'>Long</div>").put("size","large")).getJSONObject("result").getInt("height"))
    reject(data("root.innerHTML=x.value?'<b>'+x.value.percent+'</b>':'<b style=\"white-space:nowrap\">nothing to read here</b>'").put("size","small"),"没有读数时")
    reject(data("","<output name=x data-field=/percent>…</output><output name=y data-field=/percent>…</output>"),"来源名称")
    assertTrue(review(data("","<output data-field=/percent>…</output><output data-field=/charging>…</output>")).getBoolean("ok"))
    reject(data("","<output data-field=/bad>…</output>"),"标量读数")
    reject(data("","<output data-field=/percent>…</output>").apply {
      getJSONObject("needs").put("other",JSONObject().put("source","device.display"))
    },"来源名称")
    reject(data("","<output name=x data-field=/bad>…</output>"),"标量读数")
    reject(data("root.textContent='static'"),"没有可见变化")
    reject(data("root.textContent=String(x.value?.percent??19)"),"仍显示读数")
    reject(data("if(x.value)root.textContent=String(x.value.percent)"),"没有清除旧值")
    reject(data("if(!x.value)root.firstChild.textContent='78'","<output name=x data-field=/percent>…</output>"),"没有清除读数")
    reject(data("throw Error()"),"展示模块")
    reject(counter().put("script","export default function attach(){}"),"操作未连接")
    val attach = "export default function attach(t){t.actions.on('go',()=>{});"
    reject(counter().put("script",attach+"document.querySelector('button').textContent='x'}"),"按钮文字")
    reject(counter().put("script",attach+"document.body.querySelector('main').append(document.createElement('p'))}"),"原有结构")
    reject(counter().put("script","throw Error()"),"行为模块")
    reject(counter().put("script","export default function attach(t){t.actions.on('go',()=>{throw Error()})}"),"连接后检查失败")
    // The object is the frozen one of the card, and a button is pressed again with the state it left.
    reject(counter().put("script",attach+"t.data={}}"),"行为模块")
    val state = { body: String -> counter().put("initial",JSONObject().put("n",0)).put("script",
      "export default async function attach(t){let s=await t.state.get();const b=document.querySelector('button');t.actions.on('go',async()=>{$body})}") }
    reject(state("await t.state.set({n:1},s.version)"),"连接后检查失败")
    assertTrue(review(state("s=await t.state.get();await t.state.set({n:s.values.n+1},s.version)")).getBoolean("ok"))
    assertTrue(review(state("if(b.disabled)throw Error();b.disabled=true")).getBoolean("ok"))
    reject(data("","<output name=x data-field=/percent>…</output>").put("script",
      "export default async function(t){await t.data.watch('x',()=>document.querySelector('output').textContent='stale')}"),"连接后检查失败")
    assertTrue(review(data("","<output name=x data-field=/percent>…</output><output name=x data-field=/charging>…</output>")).getBoolean("ok"))
  }

  @Test fun componentsShowOnlyWhatTheyAreGiven() {
    val catalog = call("describe",JSONObject()).let { it.optJSONObject("result") ?: it }.getJSONArray("webComponents")
    assumeTrue("The renderer ships no components",catalog.length() > 0)
    val ids = (0 until catalog.length()).map { catalog.getJSONObject(it).getString("id") }
    assumeTrue("segmented-bar/storage-card" in ids)
    fun card(used: String, id: String = "segmented-bar/storage-card") = data(
      "root.querySelector('taku-component').data=x.value&&{title:'电量',when:'现在',$used total:'100 GB',segments:[{label:'剩余 '+x.value.percent+' GB'}]}",
      "<taku-component type='$id'></taku-component>").put("size","large")
    val passed = review(card("used:x.value.percent,"))
    assertTrue(passed.toString(),passed.getBoolean("ok"))
    reject(card(""),"used 缺失")
    reject(card("used:x.value.percent,","no/such"),"没有这个组件")
    reject(doc("<taku-component type='segmented-bar/storage-card'></taku-component>").put("size","large"),"没有设置 data")
  }

  @Test fun reuseChecksTargetsAndActuallyPresses() {
    fun probe(selector: String, expect: Boolean) {
      val code = "export default function attach(t){t.actions.on('go',()=>{document.querySelector('$selector').textContent='1'})}"
      val saved = call("write",args(counter().put("script",code))).getJSONObject("result")
      val id = saved.getString("id")
      try {
        fun reused(html: String): Boolean {
          val p = args(counter(html,"Now")).put("id",id).put("base",saved.getString("revision"))
          return call("review",p).getJSONObject("result").getBoolean("reused")
        }
        assertEquals(expect,reused(output+"<button name=go>Now</button>"))
        assertFalse(reused(button+output.replace("total","other")))
        assertFalse(reused(button))
      } finally { call("remove",JSONObject().put("id",id)) }
    }
    probe("#total",true)
    probe("button + output",false)
  }
}
