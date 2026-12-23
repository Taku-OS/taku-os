package org.agentos.agent.home.rig

import android.os.Build
import android.content.Context
import android.graphics.Rect
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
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

  private fun shell(command: String) =
    ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }.trim()

  /** Where Home shows the card [title], once it is there. */
  private fun shown(title: String): Rect {
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    fun find(node: AccessibilityNodeInfo?): Rect? {
      if (node == null) return null
      if (node.contentDescription?.endsWith(title) == true) return Rect().also { node.getBoundsInScreen(it) }
      return (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it)) }
    }
    repeat(6) {
      Thread.sleep(1000)
      find(automation.rootInActiveWindow)?.let { return it }
      shell("input keyevent KEYCODE_HOME")
      Thread.sleep(1000)
      shell("input swipe 200 1300 950 1300 200")
    }
    throw AssertionError("Home does not show the card")
  }

  /** Two files are compared by the pixels the renderer draws of them. */
  @Test fun onlyAVisibleEditIsAChange() {
    val html = "<h2>星空</h2><p>今晚</p>"
    fun card(css: String, body: String = html) = doc(body).put("size","medium").put("css",css)
    val moving = "h2{animation:turn 1s infinite}@keyframes turn{from{color:red}to{color:blue}}"
    val made = call("write",args(card(moving))).getJSONObject("result")
    val id = made.getString("id")
    var base = made.getString("revision")
    fun edit(card: JSONObject) = call("write",args(card).put("id",id).put("base",base))
    try {
      for ((css,body) in listOf("$moving .none{color:red}" to html,"$moving main{background-image:url(https://example.invalid/stars.jpg)}" to html,moving to "<h2>星空</h2><p title=x>今晚</p>")) {
        val same = edit(card(css,body))
        assertFalse(same.toString(),same.getBoolean("ok"))
        assertEquals("NO_CHANGE",same.getString("code"))
      }
      for (css in listOf("$moving main{background-image:linear-gradient(#001,#336)}","$moving main{background-image:linear-gradient(#001,#337)}","$moving main{background-image:linear-gradient(#001,#337);border-radius:9px}")) {
        val next = edit(card(css))
        assertTrue(next.toString(),next.getBoolean("ok"))
        assertTrue(next.toString(),next.getJSONObject("result").getJSONArray("changed").toString().contains("look"))
        base = next.getJSONObject("result").getString("revision")
      }
    } finally { call("remove",JSONObject().put("id",id)) }
  }

  /** The page of a pressed card holds the focus. Home used to end when such a card was replaced, pressed and replaced again. */
  @Test fun homeOutlivesPressedCardsThatAreReplaced() {
    fun card(n: Int) = doc("<label style='display:block;height:${if (n % 2 == 0) 240 else 300}px'><input type=checkbox name=a>$n</label>").put("title","Pressed").put("size","large")
      .put("initial",JSONObject().put("a",false))
    val id = call("write",args(card(0)).put("placement","feed")).getJSONObject("result").getString("id")
    fun now() = call("get",JSONObject().put("id",id)).getJSONObject("result")
    try {
      val place = shown("Pressed")
      val home = shell("pidof org.agentos.agent")
      for (n in 1..4) {
        val before = now().getJSONObject("state").toString()
        shell("input tap ${place.centerX()} ${place.top+place.height()/3}")
        Thread.sleep(500)
        val pressed = now()
        assertNotEquals("press $n did not arrive",before,pressed.getJSONObject("state").toString())
        assertTrue(call("write",args(card(n)).put("id",id).put("base",pressed.getString("revision"))).getBoolean("ok"))
        Thread.sleep(1000)
        assertEquals("Home ended at change $n",home,shell("pidof org.agentos.agent"))
      }
    } finally { call("remove",JSONObject().put("id",id)) }
  }

  /** The sources of this phone, by the schema each one publishes. */
  @Test fun argumentsOfRealSources() {
    fun need(source: String, args: JSONObject) = doc("<output data-field=/temperature>等待读取</output>").apply { getJSONObject("needs").put("x",JSONObject().put("source",source).put("args",args)) }
    fun one(source: String, value: String) = need(source,JSONObject().put("resourceId",value))
    fun place(name: String, place: String) = need("weather.current",JSONObject().put("name",name).put("place",place))
    val weather = review(place("巴黎","Paris, Île-de-France, France"))
    assertTrue(weather.toString(),weather.getBoolean("ok"))
    for (value in listOf("current","default","device","48.86,2.35")) reject(place("巴黎",value),"weather.current 的参数不对：place")
    reject(one("weather.current","48.86,2.35"),"weather.current 的参数不对")
    reject(need("weather.current",JSONObject()),"参数不对")
    reject(one("memory.query","blood_pressure"),"memory.query 的参数不对：resourceId")
    reject(one("device.battery","x"),"device.battery 的参数不对")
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

  /**
   * The installed renderer's own page, policy, stylesheets and bootstrap in a WebView of this test, because a draft and
   * a reading of a reply are asked for by Home's jobs alone.
   */
  private inner class RendererPage(doc: JSONObject) : AutoCloseable {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val renderer = test.targetContext.createPackageContext("org.taku.cardrenderer",Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY)
    private val service = renderer.classLoader.loadClass("org.taku.cardrenderer.CardService")
    private fun own(name: String, vararg args: Any): String = service.getDeclaredMethod(name,*args.map { it.javaClass }.toTypedArray())
      .apply { isAccessible = true }.invoke(null,*args) as String
    private val said = java.util.concurrent.LinkedBlockingQueue<JSONObject>()
    private lateinit var view: WebView
    private lateinit var port: WebMessagePort
    /** Every address the page asked for that is not the renderer's. */
    val asked = java.util.concurrent.CopyOnWriteArrayList<String>()

    init {
      test.runOnMainSync {
        view = WebView(test.targetContext)
        view.settings.javaScriptEnabled = true
        view.webViewClient = object : WebViewClient() {
          override fun shouldInterceptRequest(v: WebView, request: WebResourceRequest): WebResourceResponse {
            val path = request.url.path!!.drop(1)
            val type = when (path.substringAfterLast('.')) { "css" -> "text/css"; "js" -> "text/javascript"; "ttf" -> "font/ttf"; else -> "text/html" }
            val bytes = when {
              request.url.host != "card.invalid" -> null
              path == "index.html" -> own("page",doc,"n").byteInputStream()
              path == "card.css" -> "".byteInputStream()
              path == "behavior.js" -> doc.optString("script").byteInputStream()
              else -> runCatching { renderer.assets.open(path) }.getOrNull()
            }
            if (bytes == null) asked += request.url.toString()
            return WebResourceResponse(type,"UTF-8",if (bytes == null) 403 else 200,"x",mapOf("Content-Security-Policy" to own("policy","n")),bytes ?: "".byteInputStream())
          }
          override fun onPageFinished(v: WebView, url: String) {
            if (::port.isInitialized) return
            val channel = v.createWebMessageChannel()
            port = channel[0]
            port.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
              override fun onMessage(p: WebMessagePort, message: WebMessage) { said += JSONObject(message.data) }
            })
            v.postWebMessage(WebMessage(doc.toString(),arrayOf(channel[1])),Uri.parse("https://card.invalid"))
          }
        }
        view.measure(View.MeasureSpec.makeMeasureSpec(1000,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(1000,View.MeasureSpec.EXACTLY))
        view.layout(0,0,1000,1000)
        view.loadUrl("https://card.invalid/index.html")
      }
    }

    fun hear(event: String): JSONObject {
      while (true) {
        val next = said.poll(10,java.util.concurrent.TimeUnit.SECONDS) ?: throw AssertionError("no $event")
        if (next.getString("event") == event) return next
      }
    }
    fun say(message: JSONObject) = test.runOnMainSync { port.postMessage(WebMessage(message.toString())) }
    /** [js] is one expression. */
    fun eval(js: String): String {
      val answer = java.util.concurrent.ArrayBlockingQueue<String>(1)
      test.runOnMainSync { view.evaluateJavascript("String($js)") { answer += it } }
      return org.json.JSONTokener(answer.poll(5,java.util.concurrent.TimeUnit.SECONDS)).nextValue().toString()
    }
    override fun close() = test.runOnMainSync { view.destroy() }
  }

  @Test fun aDraftIsOnlyAPictureAndShowsNoReading() {
    RendererPage(JSONObject().put("draft",true).put("size","large")).use { page ->
      page.hear("ready")
      page.say(JSONObject().put("event","draft").put("round",1).put("text",
        "<style>main{opacity:1 !important;transition:opacity 9s;animation:up 9s}html body main{opacity:1 !important}@keyframes up{to{opacity:1}}"+
        "@layer taku{[data-draft]>body>main#x.x{opacity:1 !important}}body::before{content:'73%'}output{color:red !important}</style>"+
        "<main id=x class=x style='opacity:1 !important' data-size=large><h2>电量</h2><output name=a data-field=/percent style='color:red !important'>73%</output>"+
        "<taku-component type='segmented-bar/storage-card' data='{\"title\":\"MADE UP\",\"when\":\"now\",\"used\":\"80\",\"total\":\"128 GB\",\"segments\":[]}'></taku-component>"+
        "<meta http-equiv=refresh content='0;url=https://card.invalid/gone.html'><script>window.pwned=1</script><img src=x onerror='window.pwned=2'>"+
        "<img src=https://example.com/a.png><svg onload='window.pwned=3'></svg><iframe src=https://example.com/></iframe><button name=go onclick='window.pwned=4'>开始</button></main>"))
      page.hear("drawn")
      page.eval("document.querySelector('button').click()")
      Thread.sleep(500)
      assertEquals("undefined",page.eval("window.pwned"))
      assertEquals("/index.html",page.eval("location.pathname"))
      assertEquals(emptyList<String>(),page.asked.toList())
      assertEquals("0",page.eval("document.querySelectorAll('meta[http-equiv],main script,main iframe,main [onclick],main [onerror],main [src]').length"))
      assertEquals("true",page.eval("document.querySelector('main').inert"))
      // Marked as unfinished whatever the author's css says.
      assertEquals("0.72",page.eval("getComputedStyle(document.querySelector('main')).opacity"))
      assertEquals("none",page.eval("getComputedStyle(document.body,'::before').content"))
      // What a source or a component is to say has no value yet, wherever the author wrote one.
      assertEquals("电量 开始",page.eval("document.querySelector('main').innerText.trim().replace(/\\s+/g,' ')"))
      assertEquals("null",page.eval("document.querySelector('taku-component').getAttribute('data')"))
      assertEquals("",page.eval("document.querySelector('taku-component').shadowRoot?.querySelector('div').textContent ?? ''"))
    }
  }

  @Test fun anOutputShowsItsValueBeforeAnythingChanges() {
    val card = doc("<output name=sum></output><output name=fuel>7.69 L</output><output name=score>0</output><output name=none>—</output><output name=list>…</output><output name=other></output><input name=n>")
      .put("size","large").put("initial",JSONObject("""{"sum":15.12,"fuel":7.69,"score":0,"none":null,"list":[1],"n":2}"""))
    fun shown(card: JSONObject) = RendererPage(card).use { page ->
      page.hear("ready")
      page.eval("[...document.querySelectorAll('main output,main input')].map(e=>e.value).join('|')")
    }
    // The author's own words for a start value stay, an empty place gets it.
    assertEquals("15.12|7.69 L|0|—|…||2",shown(card))
    // A card that is opened again shows what was saved, not what it started with.
    val state = JSONObject("""{"sum":15.12,"fuel":7.69,"score":5,"none":"x","list":[1],"n":3}""")
    assertEquals("15.12|7.69 L|5|x|…||3",shown(JSONObject(card.toString()).put("state",state)))
  }

  @Test fun anEffectOutsideTheCardIsRefusedWhereverItIsCalled() {
    fun acts(body: String, attach: String = "") = counter().put("script","export default async function attach(t){$attach;t.actions.on('go',async()=>{$body})}")
    for (call in listOf("alert('x')","open('https://example.com')","navigator.vibrate(200)","new Audio().play()","new AudioContext().createOscillator().start()"))
      reject(acts(call),"卡片做不到的效果")
    reject(acts("try{if(navigator.vibrate)navigator.vibrate(1)}catch{}"),"卡片做不到的效果")
    // What a press has scheduled comes due, also when another press would have cancelled it.
    val later = "await t.time.schedule('k',Date.now()+9e5)"
    reject(acts(later,"t.time.onDue(()=>alert('x'))"),"卡片做不到的效果")
    reject(acts("if(on)await t.time.cancel('k');else $later;on=!on","let on=false;t.time.onDue(()=>alert('x'))"),"卡片做不到的效果")
    reject(acts(later,"t.time.onDue(()=>{throw Error()})"),"连接后检查失败")
    assertTrue(review(acts(later,"t.time.onDue(({key})=>{document.querySelector('output').value=key})")).getBoolean("ok"))
    assertTrue(review(acts("await t.time.cancel('k')","t.time.onDue(()=>{throw Error()})")).getBoolean("ok"))
  }

  @Test fun whatAControlShowsIsInTheState() {
    val shown = listOf("<input name=n value=4>","<input type=range name=n>","<textarea name=n>4</textarea>","<select name=n><option>4</option></select>",
      "<input type=checkbox name=n checked>","<input type=radio name=n value=4 checked><input type=radio name=n value=5>")
    for (html in shown) {
      reject(doc(html),"不在状态里")
      assertTrue(html,review(doc(html).put("initial",JSONObject().put("n",if ("checkbox" in html) true else "4"))).getBoolean("ok"))
    }
    for (html in listOf("<input name=n>","<input name=n placeholder=4>","<input type=checkbox name=n>","<textarea name=n></textarea>","<select name=n><option value=''>…</option><option>4</option></select>"))
      assertTrue(html,review(doc(html)).getBoolean("ok"))
    // One value chooses the radio button that has it and leaves the values of the others alone.
    RendererPage(doc("<input type=radio name=n value=4><input type=radio name=n value=5>").put("size","large").put("initial",JSONObject().put("n","5"))).use { page ->
      page.hear("ready")
      assertEquals("4false|5true",page.eval("[...document.querySelectorAll('main input')].map(e=>e.value+e.checked).join('|')"))
    }
  }

  @Test fun aReplyIsReadByTheParserThatShowsIt() {
    fun read(reply: String) = RendererPage(JSONObject().put("read",reply)).use { it.hear("review") }
    val rest = """{"format":"taku-web-1","title":"</main>","initial":{"n":0}}"""
    val reply = "ok:\n<style>a{b:c}</style><main data-size=medium>\n<!-- <button name=no> --><button type=button name=add title='<input>'>Add</button><input type=hidden name=h>"+
      "<input name=n><p hidden><select name=s></select></p><textarea hidden name=t></textarea><taku-component type=x name=go></taku-component><taku-component type=y></taku-component></main>"
    val whole = read(reply+"<script type=\"application/json\">$rest</script>")
    assertTrue(whole.toString(),whole.getBoolean("whole"))
    assertEquals(rest,whole.getString("rest"))
    assertEquals("a{b:c}",whole.getString("css"))
    assertEquals("medium",whole.getString("size"))
    assertTrue(whole.getString("html").startsWith("<!--"))
    assertEquals("""["button","input","select","button"]""",whole.getJSONArray("controls").toString())
    assertEquals("""["add","h","n","s","t","go"]""",whole.getJSONArray("names").toString())
    assertFalse(read(reply).getBoolean("whole"))
    assertFalse(read(reply.replace("</main>","")+"<script type=\"application/json\">$rest</script>").getBoolean("whole"))
  }

  @Test fun aPlainPageIsSanitisedByTheParserThatShowsIt() {
    val reply = "```html\n<title>计数</title><main data-size=medium onclick=x()><img src=https://a.b/c><a href=https://a.b>x</a><iframe></iframe><p data-unmet>不能响铃</p>"+
      "<button>+</button></main><style>b{}</style><script src=https://a.b/x.js></script><script>const a = '<b>'</script><p>after</p>\n```"
    RendererPage(JSONObject().put("page",reply)).use { page ->
      val read = page.hear("review")
      assertEquals(listOf("计数","medium","b{}","const a = '<b>'"),listOf("title","size","css","script").map(read::getString))
      assertEquals("[\"不能响铃\"]",read.getJSONArray("unmet").toString())
      val html = read.getString("html")
      for (gone in listOf("onclick","a.b","iframe","script")) assertFalse(html,gone in html)
      assertTrue(html,"after" in html && html.startsWith("<main") && html.endsWith("</main>"))
      assertFalse(read.getBoolean("empty"))
    }
    RendererPage(JSONObject().put("page","<title>x</title><main></main>")).use { assertTrue(it.hear("review").getBoolean("empty")) }
  }

  @Test fun aPlainPageHasItsStorageAndItsSourcesAndOpensNothingByItself() {
    val script = "taku.watch('device.battery',o => { seen.textContent = o.status+' '+o.value?.percent }); taku.watch('no.such',o => { none.textContent = o.status }); taku.read('device.time').then(o => { once.textContent = o.value.hour });"+
      "localStorage.n = Number(localStorage.n)+1; localStorage.removeItem('old'); n.textContent = localStorage.getItem('n')+localStorage.length; try { taku.open('Clock') } catch (e) { open.textContent = e.message };"+
      "try { localStorage.big = 'x'.repeat(70000) } catch (e) { full.textContent = e.name }; addEventListener('message',e => { stolen.textContent = 'port' })"
    val ids = listOf("seen","none","once","n","open","full","stolen")
    val doc = JSONObject().put("format","taku-page-1").put("size","large").put("html","<main>"+ids.joinToString("") { "<p id=$it></p>" }+"</main>").put("script",script)
      .put("state",JSONObject().put("n","2").put("old","</script><b id=broken>")).put("sources",JSONArray(listOf("device.battery","device.time")))
    RendererPage(doc).use { page ->
      val watch = page.hear("watch")
      assertEquals("device.battery",watch.getString("name"))
      assertTrue(page.hear("watch").getBoolean("once"))
      assertEquals("3",page.hear("store").getJSONObject("values").getString("n"))
      assertFalse(page.hear("ready").getBoolean("failed"))
      assertEquals("pending undefined unavailable 31 taku.open needs a click QuotaExceededError ",page.eval("[seen,none,n,open,full,stolen].map(e => e.textContent).join(' ')"))
      assertEquals("null",page.eval("document.getElementById('broken')"))
      fun observe(name: String, value: String) = page.say(JSONObject().put("event","observation").put("name",name).put("value",JSONObject().put("status","ok").put("value",JSONObject(value)).put("observedAt",1)))
      observe("device.battery","{\"percent\":72}")
      observe("device.time once","{\"hour\":9}")
      assertEquals("device.battery",page.hear("frame").getString("name"))
      page.hear("frame")
      assertEquals("ok 72 9",page.eval("seen.textContent+' '+once.textContent"))
      assertEquals(emptyList<String>(),page.asked.toList())
    }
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
