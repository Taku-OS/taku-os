package org.agentos.agent.home.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Rect
import android.os.*
import android.view.SurfaceControlViewHost
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import org.agentos.agent.home.design.TakuTheme
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.*
import org.agentos.agent.home.feed.WebPreview
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.feed.FeedCard
import org.json.JSONObject

@Composable
internal fun WebCardItem(card: FeedCard, controller: HomeController, modifier: Modifier) {
  val colors = TakuTheme.colors
  val doc = card.json.getJSONObject("document")
  val height = if (card.json.optBoolean("nativeOnly")) (64+72*doc.getJSONObject("actions").length())
    else doc.optInt("height",360).coerceIn(160,720)
  key(card.id, card.json.getString("revision"), colors.canvas) {
    AndroidView(
      factory = { WebCardView(it,card,controller,colors.canvas.toArgb(),colors.textPrimary.toArgb()) },
      onRelease = { it.stop() },
      modifier = modifier.fillMaxWidth().height(height.dp),
    )
  }
}

/** Native chrome and permissions remain outside the permissionless surface. */
private class WebCardView(context: Context, val card: FeedCard, controller: HomeController, canvas: Int, ink: Int) :
    LinearLayout(context), SurfaceHolder.Callback, ServiceConnection {
  private val store = controller.repo.web
  private val nativeOnly = card.json.optBoolean("nativeOnly")
  private val pkg = "org.taku.cardrenderer"
  private val revision = card.json.getString("revision")
  private val document = card.json.getJSONObject("document")
  private val gateway = AgentGateway(context.contentResolver)
  private val surface = SurfaceView(context).apply {
    isFocusableInTouchMode = true
    filterTouchesWhenObscured = true
    // Home owns hit testing, including cancellation when the pager takes a drag.
    setOnTouchListener { view, event ->
      if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
        // A second tap restores focus to Home even if SurfaceView still reports focused.
        if (view.isFocused) view.clearFocus()
        view.requestFocus()
      }
      send(7, touch = event)
      true
    }
    if (Build.VERSION.SDK_INT >= 34) setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)
  }
  private val frame = android.widget.FrameLayout(context)
  private val regions = WebCardRegions(frame,controller,card,canvas,ink)
  private val footer = TextView(context).apply {
    setBackgroundColor(canvas)
    setTextColor(ink)
    textSize = 13f
    setPadding(28,18,28,18)
    text = "正在连接…"
  }
  private var endpoint: Messenger? = null
  private var incoming: Messenger? = null
  private var bound = false
  private var session: Job? = null
  private val liveLeases = java.util.concurrent.CopyOnWriteArraySet<Job>()
  private var started = 0L
  private var mountMs: Long? = null
  private val ledger = JSONObject()
  private val labels = linkedMapOf<String,String>()
  private val grants = object : android.database.ContentObserver(Handler(Looper.getMainLooper())) {
    override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
      val source = uri?.lastPathSegment
      if (isAttachedToWindow && sources.keys().asSequence().any { sources.getJSONObject(it).optString("source") == source }) {
        // Tear down the JS context, including values from one-shot reads and any buffered samples.
        stop()
        footer.text = "正在核对授权…"
      }
    }
  }
  private val bounds = Rect()
  private var made = false
  private var redraws = 0
  private var visible = false
  private var retryAt = 0L
  private val watchVisibility = object : Runnable {
    override fun run() {
      if (!isAttachedToWindow) return
      // A keyed replacement can be laid out after the last pre-draw of an idle pager.
      if (!made && surface.isShown && surface.width > 0 && redraws < 3) {
        redraws++
        rootView.postInvalidateOnAnimation()
      }
      // An embedded input owns window focus while Home remains resumed.
      val resumed = findViewTreeLifecycleOwner()?.lifecycle?.currentState == Lifecycle.State.RESUMED
      val target = if (nativeOnly) this@WebCardView else surface
      val now = (nativeOnly || made) && resumed && windowVisibility == View.VISIBLE && target.getGlobalVisibleRect(bounds) &&
        bounds.width() > target.width / 2 && bounds.height() > 20
      if (!now) retryAt = 0L
      if (now != visible && (!now || SystemClock.elapsedRealtime() >= retryAt)) {
        visible = now
        if (now) start() else stop()
      }
      postDelayed(this,150)
    }
  }

  private var connection: AutoCloseable? = null
  private var inFlight: String? = null
  private var attached = false
  private val actions = document.getJSONObject("actions")
  private val needsLogic = org.agentos.agent.home.feed.WebCards.needsLogic(document)
  private val localActions = actions.keys().asSequence().filter {
    actions.getJSONObject(it).getString("capability") in setOf("script","set-state")
  }.toSet()
  private val expected = actions.keys().asSequence().filter { actions.getJSONObject(it).getString("capability") == "script" }.toSet()
  private val clock = Handler(Looper.getMainLooper())

  private fun drain() {
    if (!attached || inFlight != null) return
    val next = store.next(card.id,revision) ?: return
    inFlight = next.getString("eventId")
    send(2,next)
  }

  private fun ready() {
    if (connection != null) return
    connection = store.mount(card.id,revision) { event ->
      post {
        if (visible && connection != null) when (event.optString("event")) {
          "drain" -> drain()
          "reschedule" -> if (attached) schedule()
          "refreshRegions" -> { regions.clear(); send(2,event) }
          "failure" -> fail(event.getString("reason"))
          else -> send(2,event)
        }
      }
    }
    subscribe()
    if (needsLogic) {
      status("attaching","正在连接操作 · 可以先按")
      if (document.isNull("script")) {
        val file = store.get(card.id)?.getJSONObject("card")
        if (file != null && !file.isNull("script")) send(2,JSONObject().put("event","attach").put("script",file.getString("script")))
      }
    }
  }

  // Keep input, state RPCs and dependent presses in port order off the UI thread.
  private val writes = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

  private fun bridge(message: JSONObject, remote: Messenger) {
    val out = JSONObject().put("id",message.getString("id"))
    val args = message.getJSONObject("params")
    try {
      val result = when (message.getString("method")) {
        "state.get" -> store.state(card.id,revision)
        "state.set" -> store.state(card.id,revision,args.getJSONObject("values"),args.getLong("version")).also {
          post { if (endpoint === remote) send(2,JSONObject(it.toString()).put("event","state").put("input",true)) }
        }
        "time.now" -> JSONObject().put("unixMs",System.currentTimeMillis()).put("elapsedMs",SystemClock.elapsedRealtime())
          .put("zone",java.util.TimeZone.getDefault().id)
        "time.schedule" -> store.timer(card.id,revision,args.getString("key"),args.getLong("at"))
        "time.cancel" -> store.timer(card.id,revision,args.getString("key"),null)
        "actions.invoke" -> {
          require(args.getString("name") in localActions)
          store.action(card.id,args.put("actionId",args.getString("name")),revision)
        }
        else -> throw IllegalArgumentException()
      }
      out.put("ok",true).put("result",result)
    } catch (failure: Exception) {
      out.put("ok",false).put("code",(failure as? org.agentos.agent.home.feed.FeedException)?.code ?: "DENIED")
    }
    post { if (endpoint === remote) send(2,out) }
  }

  private fun schedule() {
    clock.removeCallbacksAndMessages(null)
    val timers = store.get(card.id)?.takeIf { it.optString("revision") == revision }?.optJSONObject("deadlines") ?: return
    val key = timers.keys().asSequence().minByOrNull { timers.getLong(it) } ?: return
    val at = timers.getLong(key)
    clock.postDelayed({
      if (store.takeDue(card.id,revision,key,at)) {
        send(2,JSONObject().put("event","due").put("key",key).put("at",at))
      }
      schedule()
    },(at-System.currentTimeMillis()).coerceAtLeast(0))
  }

  init {
    orientation = VERTICAL
    frame.addView(surface,android.widget.FrameLayout.LayoutParams(-1,-1))
    if (!card.json.optBoolean("nativeOnly")) addView(frame, LayoutParams(-1,0,1f))
    // Model code never receives the touch or a reusable token for external actions.
    actions.keys().forEach { key ->
      val action = actions.getJSONObject(key)
      val capability = action.getString("capability")
      if (key !in localActions) {
        val args = action.optJSONObject("args") ?: JSONObject()
        val target = when (capability) {
          "open-app" -> args.optString("package")
          "open-url" -> android.net.Uri.parse(args.optString("url")).host
          "assistant" -> "交给助理起草"
          else -> "需要系统确认"
        }
        addView(android.widget.Button(context).apply {
          isAllCaps = false
          text = action.getString("label")+" · "+target
          filterTouchesWhenObscured = true
          isSoundEffectsEnabled = false
          setOnClickListener {
            CoroutineScope(Dispatchers.IO).launch {
              runCatching { store.action(card.id,JSONObject().put("actionId",key),revision) }
                .onFailure { post { fail("操作未执行，请检查目标应用或权限") } }
            }
          }
        },if (card.json.optBoolean("nativeOnly")) LayoutParams(-1,0,1f) else LayoutParams(-1,-2))
      }
    }
    footer.filterTouchesWhenObscured = true
    footer.isSoundEffectsEnabled = false
    footer.setOnClickListener { manage() }
    if (card.placement.wire == "feed") footer.setOnLongClickListener {
      val selected = store.selectedFeed() != card.id
      runCatching {
        store.call("feed/select",JSONObject().put("id",card.id).put("base",revision).put("selected",selected))
        android.widget.Toast.makeText(context,if (selected) "已选中这张卡片" else "已取消选择",android.widget.Toast.LENGTH_SHORT).show()
      }
      true
    }
    addView(footer, LayoutParams(-1,-2))
    surface.holder.addCallback(this)
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    redraws = 0
    if (sources.length() > 0) context.contentResolver.registerContentObserver(
      android.net.Uri.parse("content://org.agentos.assistant.agent-gateway/sources/grants"),true,grants)
    post(watchVisibility)
  }
  override fun onDetachedFromWindow() {
    if (sources.length() > 0) context.contentResolver.unregisterContentObserver(grants)
    removeCallbacks(watchVisibility)
    stop()
    super.onDetachedFromWindow()
  }
  override fun surfaceCreated(holder: SurfaceHolder) { made = true }
  override fun surfaceDestroyed(holder: SurfaceHolder) { made = false; stop() }
  override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { send(4) }

  private fun start() {
    started = SystemClock.elapsedRealtime()
    mountMs = null
    if (nativeOnly) {
      connection = store.mount(card.id,revision) {}
      status("ready","可用 · 系统操作")
      return
    }
    if (!WebPreview.trusted(context)) {
      fail("渲染服务未安装或签名不匹配")
      return
    }
    val intent = Intent().setClassName(pkg,"$pkg.CardService")
    bound = runCatching { context.bindService(intent,this,Context.BIND_AUTO_CREATE) }.getOrDefault(false)
    if (!bound) fail("渲染服务不可用")
  }

  fun stop() {
    // Surface destruction also runs during child traversal. Never remove siblings in that stack.
    regions.release()
    connection?.close()
    connection = null
    inFlight = null
    attached = false
    clock.removeCallbacksAndMessages(null)
    consent?.dismiss()
    consent = null
    awaiting.clear()
    labels.clear()
    ledger.keys().asSequence().toList().forEach { ledger.remove(it) }
    session?.cancel()
    session = null
    liveLeases.forEach { it.cancel() }
    send(3)
    incoming = null
    endpoint = null
    if (bound) context.unbindService(this)
    bound = false
    visible = false
  }

  private fun send(kind: Int, json: JSONObject? = null, touch: android.view.MotionEvent? = null) {
    val remote = endpoint ?: return
    val msg = Message.obtain().apply {
      what = kind
      arg1 = surface.width
      arg2 = surface.height
      replyTo = incoming
      if (kind == 1) {
        data.putBinder("token",surface.hostToken)
        data.putInt("display",surface.display.displayId)
      }
      if (touch != null) data.putParcelable("touch",touch)
      if (json != null) data.putString("json",json.toString())
    }
    try { remote.send(msg) } catch (_: RemoteException) {
      if (kind != 3) post { if (endpoint === remote) rendererLost() }
    }
  }

  override fun onServiceDisconnected(name: ComponentName) = rendererLost()
  override fun onBindingDied(name: ComponentName) = rendererLost()

  private fun rendererLost() {
    if (!bound) return
    stop()
    // One fresh WebView per visible episode. Never leave a sensor lease on a dead page.
    if (retryAt == 0L) {
      retryAt = SystemClock.elapsedRealtime() + 1000
      status("reconnecting","渲染中断，正在重新连接…")
    } else {
      retryAt = Long.MAX_VALUE
      fail("无法加载网页，请重新打开卡片")
    }
  }

  override fun onServiceConnected(name: ComponentName, service: IBinder) {
    if (!bound || !made) return
    val remote = Messenger(service)
    endpoint = remote
    val uid = context.packageManager.getApplicationInfo(pkg,0).uid
    incoming = Messenger(Handler(Looper.getMainLooper()) { m ->
      if (endpoint === remote && m.sendingUid == uid) runCatching {
        when (m.what) {
          1 -> surface.setChildSurfacePackage(m.data.getParcelable("surface",SurfaceControlViewHost.SurfacePackage::class.java)!!)
          2 -> receive(JSONObject(m.data.getString("json")!!))
          else -> rendererLost()
        }
      }.onFailure { fail("网页响应无效") }
      true
    })
    send(1,JSONObject(document.toString()).put("initial",store.get(card.id)?.getJSONObject("state")))
  }

  private fun status(phase: String, label: String) {
    footer.text = label
    if (mountMs == null) mountMs = SystemClock.elapsedRealtime() - started
    val data = JSONObject().put("phase",phase).put("message",label).put("mountMs",mountMs)
    store.record(card.id,revision,"status",data)
  }

  private fun fail(reason: String) = status("failed","未连接：$reason")

  private fun receive(message: JSONObject) {
    val remote = endpoint ?: return
    if (message.has("method")) {
      writes.launch {
        runCatching { bridge(message,remote) }.onFailure { post { if (endpoint === remote) fail("网页请求无效") } }
      }
      return
    }
    when (message.getString("event")) {
      "region" -> regions.layout(message)
      "refreshRegions" -> send(2,message)
      "ready" -> ready()
      "press" -> {
        if (message.getString("name") in localActions) {
          writes.launch {
            runCatching { store.action(card.id,JSONObject().put("actionId",message.getString("name")),revision) }
              .onFailure { post { if (endpoint === remote) fail("操作执行失败") } }
          }
          if (!attached && message.getString("name") in expected) status("attaching","已记住操作 · 正在连接")
        }
      }
      "attached" -> {
        val names = message.getJSONArray("names")
        require((0 until names.length()).map { names.getString(it) }.toSet() == expected)
        attached = true
        schedule()
        sourceStatus()
        drain()
      }
      "complete" -> {
        require(inFlight == message.getString("eventId"))
        store.next(card.id,revision,inFlight)
        inFlight = null
        if (!message.getBoolean("ok")) fail("操作执行失败") else drain()
      }
      "error" -> fail("网页内容或脚本无效")
      "input" -> {
        val change = JSONObject().put(message.getString("name"),message.get("value"))
        writes.launch {
          runCatching { store.state(card.id,revision,change) }
            .onSuccess { state -> post { if (endpoint === remote) send(2,state.put("event","state").put("input",true)) } }
            .onFailure { post { if (endpoint === remote) fail("输入未保存") } }
        }
      }
      "frame" -> {
        val name = message.getString("name")
        if (name in labels && ledger.optJSONObject(name)?.has("firstFrameMs") == false) {
          ledger.getJSONObject(name).put("firstFrameMs",SystemClock.elapsedRealtime()-started)
          store.record(card.id,revision,"ledger",ledger)
        }
      }
    }
  }

  private fun subscribe() {
    session?.cancel()
    val needs = document.getJSONObject("needs")
    if (needs.length() == 0 && !needsLogic) status("ready","可用 · 本地卡片")
    session = CoroutineScope(Dispatchers.Main).launch {
      needs.keys().forEach { name ->
        launch(Dispatchers.IO) {
          val request = JSONObject(needs.getJSONObject(name).toString())

          val method = "sources/"+request.getString("mode")
          while (isActive) {
            var lease: String? = null
            try {
              val spec = store.source(request.getString("source"))
              if (method == "sources/stream" && !request.has("hz")) request.put("hz",spec.getInt("defaultHz"))
              val result = gateway.call(method,request)
              if (!result.has("streamUri")) {
                withContext(Dispatchers.Main) { deliver(name,result) }
                break
              }
              lease = result.getString("lease")
              val uri = android.net.Uri.parse(result.getString("streamUri"))
              require(uri.scheme == "content" && uri.authority == "org.agentos.assistant.agent-gateway" && uri.path == "/source-events/$lease")
              val pipe = context.contentResolver.openInputStream(uri)!!
              val closing = CoroutineScope(Dispatchers.IO).launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() }
                finally { runCatching { gateway.call("sources/close",JSONObject().put("lease",lease)) } }
              }
              liveLeases.add(closing)
              try { runInterruptible {
                pipe.bufferedReader().use { reader ->
                  while (isActive) {
                    val line = reader.readLine() ?: break
                    val o = JSONObject(line).getJSONObject("observation")
                    post { if (isActive) deliver(name,o) }
                  }
                }
              } } finally { closing.cancel(); liveLeases.remove(closing) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
              withContext(Dispatchers.Main) { fail("数据源暂不可用") }
              break
            } finally {
              lease?.let { runCatching { gateway.call("sources/close",JSONObject().put("lease",it)) } }
            }
            delay(250)
          }
        }
      }
    }
  }

  private val sources = document.getJSONObject("needs")
  private val awaiting = linkedMapOf<String,String>()
  private var consent: android.app.AlertDialog? = null

  private fun access(id: String, provider: String, granted: Boolean, args: JSONObject?) {
    if (consent?.isShowing == true) return
    val notice = when (id) {
      "weather.current" -> "查询时会把指定坐标发送给 Open-Meteo。"
      "shortcut.result" -> "仅查看 ${args?.optString("appId")} 已有的快捷指令结果。不会启动自动操作或发给模型。版本 ${args?.optInt("revision")}，字段 ${args?.optString("output")}。"
      else -> "仅在手机上使用，数据不会发送给模型。"
    }
    val title = store.source(id).getString("title")
    fun decide(op: String) {
      CoroutineScope(Dispatchers.IO).launch {
        val ok = runCatching {
          gateway.call("sources/consent",JSONObject().put("source",id).put("operation",op).put("args",args))
        }.isSuccess
        post {
          if (!isAttachedToWindow) return@post
          if (ok) stop() else fail("无法更新授权")
        }
      }
    }
    consent = android.app.AlertDialog.Builder(context)
      .setTitle(if (granted) "管理授权 · $title" else "允许所有卡片读取$title？")
      .setMessage("来源：$provider\n$notice\n所有卡片共用此项授权，可随时撤销。")
      .setPositiveButton(if (granted) "撤销授权" else "允许") { _,_ -> decide(if (granted) "revoke" else "grant") }
      .setNegativeButton(if (granted) "取消" else "拒绝") { _,_ -> if (!granted) decide("deny") }
      .show()
    consent?.window?.decorView?.filterTouchesWhenObscured = true
  }

  private fun manage() {
    val keys = sources.keys().asSequence().toList()
    val names = keys.map { sources.getJSONObject(it).getString("source") }.toTypedArray()
    if (names.isEmpty()) return
    fun select(i: Int) {
      val read = ledger.optJSONObject(keys[i])
      val granted = read?.optString("status") !in listOf("denied","needsConsent",null)
      access(names[i],read?.optJSONObject("source")?.optString("provider") ?: names[i],granted,sources.getJSONObject(keys[i]).optJSONObject("args"))
    }
    if (keys.size == 1) select(0)
    else android.app.AlertDialog.Builder(context).setTitle("卡片数据来源")
      .setItems(names) { _,index -> select(index) }.show()
  }

  private fun deliver(name: String, o: JSONObject) {
    val source = o.getJSONObject("source")
    val id = source.getString("id")
    val provider = source.getString("provider")
    if (o.optString("status") in setOf("needsConsent","denied")) {
      labels.remove(name)
      awaiting[name] = provider
      ledger.put(name,JSONObject(o.toString()).apply { remove("value") })
      store.record(card.id,revision,"ledger",ledger)
      status("needsConsent","点击管理授权 · "+awaiting.values.joinToString("、"))
      send(2,JSONObject().put("event","observation").put("name",name).put("value",o))
      return
    }
    awaiting.remove(name)
    val good = o.optString("status") in setOf("ok","stale")
    val at = o.optLong("observedAt")
    if (ledger.optJSONObject(name)?.optString("status") != o.optString("status") || at - ledger.getJSONObject(name).optLong("observedAt") >= 5000 || !good) {
      val entry = JSONObject(o.toString()).apply { remove("value") }
      ledger.optJSONObject(name)?.opt("firstFrameMs")?.let { entry.put("firstFrameMs",it) }
      ledger.put(name,entry)
      store.record(card.id,revision,"ledger",ledger)
      val time = if (good) (if (o.optString("status") == "stale") "上次记录 " else "") + android.text.format.DateFormat.format("HH:mm",at) else "未获数据"
      val label = store.source(id).getString("label")
      labels[name] = if (id == "shortcut.result") "$label · $provider · $time" else "$label · $time"
      sourceStatus()
    }
    send(2,JSONObject().put("event","observation").put("name",name).put("value",o))
  }

  private fun sourceStatus() {
    if (awaiting.isNotEmpty()) return
    val phase = when {
      labels.size < sources.length() -> "reading"
      labels.keys.any { ledger.getJSONObject(it).optString("status") !in setOf("ok","stale") } -> "unavailable"
      needsLogic && !attached -> "attaching"
      else -> "ready"
    }
    val prefix = when (phase) {
      "reading" -> "正在读取"
      "unavailable" -> "部分数据不可用"
      "attaching" -> "正在连接操作"
      else -> "可用"
    }
    status(phase, prefix + " · " + labels.values.joinToString("  ").ifBlank { "本地卡片" })
  }
}
