package org.agentos.agent.home.ui

import org.agentos.agent.home.feed.CardRendererMessages.*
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import org.agentos.agent.home.ui.cards.CardAbsence
import org.agentos.agent.home.ui.cards.CardAction
import org.agentos.agent.home.ui.cards.CardStatus
import org.agentos.agent.home.ui.cards.rememberCardWords
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.agentos.agent.home.design.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.agentos.agent.home.feed.CardDraft
import org.agentos.agent.home.feed.CardSize
import org.agentos.agent.home.feed.WebPreview
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.LiveStatus
import org.agentos.agent.home.feed.WebCards
import org.agentos.agent.home.feed.WebCards.Companion.CONNECTING
import org.agentos.agent.home.feed.WebCards.Companion.WAITING
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import org.json.JSONObject

@Composable
private fun CommittedCard(card: FeedCard, controller: HomeController, modifier: Modifier) {
  val colors = TakuTheme.colors
  val doc = card.json.getJSONObject("document")
  val size = CardSize.of(doc)
  // A large card follows its content, starting from the height admission measured. Cards without a size keep their own.
  var height by rememberSaveable(card.id, card.json.getString("revision"), size) {
    mutableIntStateOf(if (!doc.has("size")) doc.optInt("height",360).coerceIn(160,720) else fitting(card.json.optInt("contentHeight",240)))
  }
  key(card.id, card.json.getString("revision"), size, colors.canvas) {
    val context = LocalContext.current
    val view = remember(context) { WebCardView(context,card,controller,colors.canvas.toArgb(),colors.textPrimary.toArgb()) { if (doc.has("size") && !size.square) height = fitting(it) } }
    Column(if (size.square) modifier.fillMaxSize() else modifier.fillMaxWidth()) {
      if (card.json.optBoolean("nativeOnly")) {
        Box {
          CardContent({ view }, { view.stop() }, Modifier.matchParentSize())
          Column { view.Chrome() }
        }
      } else {
        CardContent({ view }, { view.stop() }, if (size.square) Modifier.fillMaxWidth().weight(1f) else Modifier.fillMaxWidth().height(height.dp))
        if (view.ownsPadding) Column(Modifier.padding(start=CardSize.PADDING.dp,end=CardSize.PADDING.dp,bottom=if (view.chrome) CardSize.PADDING.dp else 0.dp)) { view.Chrome() }
        else view.Chrome()
      }
    }
  }
}

/**
 * A web card's place. The committed card, or [CardAbsence] while there is none, and in front of it what an author is
 * writing, for as long as [LiveStatus.preview] says there is something. [inset] is the frame's padding, which the
 * draft covers because it brings its own.
 */
@Composable
internal fun WebCardItem(card: FeedCard, controller: HomeController, live: LiveStatus?, inset: Dp) {
  val preview = live?.preview == true
  // The draft's own height, once it has painted.
  var height by remember(card.id, preview) { mutableStateOf<Int?>(null) }
  var drawn by remember(card.id, preview) { mutableStateOf(false) }
  val tile = card.span != org.agentos.agent.home.feed.CardSpan.FULL
  Box(Modifier.fillMaxWidth().then(if (tile) Modifier.fillMaxSize() else Modifier.heightIn(min=(height ?: 0).dp - inset*2))) {
    if (card.json.has("document")) CommittedCard(card,controller,Modifier)
    else Absent(card.id,CardStatus.absence(live,rememberCardWords()),controller)
    val draft = if (preview) controller.repo.web.draft(card.id) else null
    if (draft != null) key(draft) {
      val context = LocalContext.current
      val view = remember(context) { WebDraftView(context,draft,{ controller.repo.web.sized(card.id,it) },{ drawn = true }) { draft.height = it; height = fitting(it) } }
      CardContent({ view }, { view.stop() }, Modifier.matchParentSize().layout { measurable, room ->
        val more = inset.roundToPx()*2
        val placed = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(room.maxWidth+more,room.maxHeight+more))
        // Beside the card, where the frame clips it, until there is a picture: the committed card stays visible and
        // takes presses until then. Even a transparent surface in front would hide the one behind it.
        layout(room.maxWidth,room.maxHeight) { placed.place(if (drawn) -more/2 else ASIDE,-more/2) }
      })
    }
  }
}

@Composable
private fun Absent(id: String, absence: CardAbsence, controller: HomeController) {
  val words = rememberCardWords()
  val type = TakuTheme.type
  val muted = TakuTheme.colors.textSecondary
  if (absence.actions.isEmpty()) return BasicText(absence.title,style=type.bodySm.copy(color=muted),modifier=Modifier.heightIn(min=72.dp))
  Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(TakuSpacing.xs)) {
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(TakuSpacing.xs)) {
      TakuIcon(TakuIcons.Close,TakuSize.iconSm,tint=muted)
      BasicText(absence.title,style=type.bodyLg)
    }
    absence.reason?.let { BasicText(it,style=type.bodySm.copy(color=muted)) }
    Row(Modifier.fillMaxWidth().padding(top=TakuSpacing.xs),horizontalArrangement=Arrangement.spacedBy(TakuSpacing.sm,Alignment.End)) {
      for (action in absence.actions) TakuButton(words.action(action),{ if (action == CardAction.Retry) controller.shaping.retry(id) else controller.remove(id) },
        style=if (action == CardAction.Retry) ButtonStyle.Primary else ButtonStyle.Secondary)
    }
  }
}

private fun fitting(content: Int) = content.coerceIn(40,720)

private const val ASIDE = 10_000

/** How long after a finger was lifted a page may still open something for it, once. */
private const val PRESS_MS = 2_000L
/** A page's stored values are written at most this often, and at once when it goes. */
private const val SAVE_MS = 1_000L
/** The consent sheet for everything a card waits for. No source has this name. */
private const val ALL = "*"
/** Not a limit a card should meet, the directory holds fewer: it stops a page that asks without end.
 * A single reading that is done gives way first, then the oldest. */
private const val SOURCES = 64
/** Every open source holds a thread that waits for its next line, so they are not taken from those that all of Home works with. */
private val streams = Dispatchers.IO.limitedParallelism(128)

/** How long a page may take to connect the behavior a card already has. Measured mounts take under a second. */
private const val CONNECT_MS = 5_000L

/**
 * What an author is writing, painted as it arrives in a page of its own. It is only a picture: no touch is sent to it,
 * it has no way to ask Home for anything but its height, and nothing it shows is stored.
 */
private class WebDraftView(context: Context, private val draft: CardDraft, private val onSize: (String) -> Unit,
    private val onDrawn: () -> Unit, private val onHeight: (Int) -> Unit) :
    android.widget.FrameLayout(context), SurfaceHolder.Callback, ServiceConnection {
  private val surface = SurfaceView(context).apply {
    setZOrderMediaOverlay(true)
  }
  private var remote: Messenger? = null
  private var incoming: Messenger? = null
  private var bound = false
  private var made = false
  private var feed: Job? = null

  init {
    surface.holder.addCallback(this)
    addView(surface,LayoutParams(-1,-1))
    // What is behind it must not be pressed through it.
    isClickable = true
  }

  override fun surfaceCreated(holder: SurfaceHolder) {
    made = true
    if (!WebPreview.trusted(context)) return
    bound = runCatching { context.bindService(Intent().setClassName(WebPreview.PACKAGE,"${WebPreview.PACKAGE}.CardService"),this,Context.BIND_AUTO_CREATE) }.getOrDefault(false)
  }
  override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { send(RESIZE) }
  override fun surfaceDestroyed(holder: SurfaceHolder) = stop()

  fun stop() {
    feed?.cancel()
    feed = null
    send(CLOSE)
    remote = null
    incoming = null
    made = false
    if (bound) context.unbindService(this)
    bound = false
  }

  override fun onServiceDisconnected(name: ComponentName) = stop()
  override fun onServiceConnected(name: ComponentName, service: IBinder) {
    if (!bound || !made) return
    val uid = context.packageManager.getApplicationInfo(WebPreview.PACKAGE,0).uid
    val endpoint = Messenger(service)
    remote = endpoint
    incoming = Messenger(Handler(Looper.getMainLooper()) { m ->
      if (remote === endpoint && m.sendingUid == uid) runCatching {
        when (m.what) {
          MOUNT -> surface.setChildSurfacePackage(m.data.getParcelable("surface",SurfaceControlViewHost.SurfacePackage::class.java)!!)
          MESSAGE -> receive(JSONObject(m.data.getString("json")!!))
          else -> stop()
        }
      }.onFailure { stop() }
      true
    })
    send(MOUNT,JSONObject().put("draft",true).put("size",CardSize.LARGE.wire))
  }

  private fun receive(message: JSONObject) {
    when (message.getString("event")) {
      "ready" -> feed = CoroutineScope(Dispatchers.Main).launch {
        var seen: CardDraft.Text? = null
        draft.text.collect { now ->
          now.after(seen)?.let { send(MESSAGE,it) }
          seen = now
        }
      }
      "size" -> onHeight(message.getInt("height"))
      "chosen" -> onSize(message.getString("size"))
      "drawn" -> {
        onDrawn()
        android.util.Log.i("TakuLiveCards","draft painted")
      }
    }
  }

  private fun send(kind: Int, json: JSONObject? = null) {
    val to = remote ?: return
    val message = Message.obtain().apply {
      what = kind
      arg1 = surface.width
      arg2 = surface.height
      replyTo = incoming
      if (kind == MOUNT) {
        data.putBinder("token",surface.hostToken)
        data.putInt("display",surface.display.displayId)
      }
      if (json != null) data.putString("json",json.toString())
    }
    runCatching { to.send(message) }
  }
}

/** Native chrome and permissions remain outside the permissionless surface. */
internal class WebCardView(context: Context, val card: FeedCard, private val controller: HomeController, canvas: Int, ink: Int,
    private val onContentHeight: (Int) -> Unit) :
    LinearLayout(context), SurfaceHolder.Callback, ServiceConnection {
  private val store = controller.repo.web
  private val tile = CardSize.of(card.json.getJSONObject("document")).square
  private val nativeOnly = card.json.optBoolean("nativeOnly")
  private val pkg = "org.taku.cardrenderer"
  private val revision = card.json.getString("revision")
  private val document = card.json.getJSONObject("document")
  private val gateway = AgentGateway(context.contentResolver)
  private val surface = SurfaceView(context).apply {
    isFocusableInTouchMode = true
    // An empty surface is black. The card's own colour shows until its page does.
    alpha = 0f
    filterTouchesWhenObscured = true
    // Home owns hit testing, including cancellation when the pager takes a drag.
    setOnTouchListener { view, event ->
      if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
        // A second tap restores focus to Home even if SurfaceView still reports focused.
        if (view.isFocused) view.clearFocus()
        view.requestFocus()
      }
      if (event.actionMasked == android.view.MotionEvent.ACTION_UP) pressedAt = SystemClock.uptimeMillis()
      send(TOUCH, touch = event)
      true
    }
    if (Build.VERSION.SDK_INT >= 34) setSurfaceLifecycle(SurfaceView.SURFACE_LIFECYCLE_FOLLOWS_ATTACHMENT)
  }
  /** When a person last lifted a finger from this card. The page cannot say so by itself. */
  private var pressedAt = 0L
  private val plain = WebCards.plain(document)
  private val frame = android.widget.FrameLayout(context)
  private val regions = WebCardRegions(frame,controller,card,canvas,ink)
  private var provenance by mutableStateOf("")
  private var sheet by mutableStateOf<String?>(null)
  /** Which consent sheet is open: [ALL] for everything the card waits for, "" for the list, else one source. One card has one at a time. */
  private var consent: String?
    get() = sheet
    set(value) {
      val shaping = controller.shaping
      if (value != null && shaping.consenting.let { it != null && it != card.id }) return
      if (value != null) shaping.consenting = card.id else if (shaping.consenting == card.id) shaping.consenting = null
      sheet = value
    }
  /** What the card has asked for and may not read, by name: its request, with the provider. */
  private var waiting by mutableStateOf<Map<String,JSONObject>>(emptyMap())
  /** What of [waiting] "allow all" could not allow, with why. */
  private var refused by mutableStateOf<Map<String,JSONObject>>(emptyMap())
  private var granting by mutableStateOf(false)
  private var endpoint: Messenger? = null
  private var incoming: Messenger? = null
  private var bound = false
  private var session: Job? = null
  private var started = 0L
  private var mountMs: Long? = null
  private val ledger = JSONObject()
  private val labels = linkedMapOf<String,String>()
  private val grants = object : android.database.ContentObserver(Handler(Looper.getMainLooper())) {
    override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
      val source = uri?.lastPathSegment
      if (isAttachedToWindow && sources.keys().asSequence().any { sources.getJSONObject(it).optString("source") == source }) {
        // Sources are often allowed one after another. The card starts again once, after the last.
        removeCallbacks(restart)
        postDelayed(restart,300)
        // What it waits for is out of date until then. The page asks again, and that brings the sheet.
        removeCallbacks(offer)
      }
    }
  }
  private val restart = Runnable {
    val open = sheet
    val left = refused
    // Tear down the JS context, including values from one-shot reads and any buffered samples.
    stop()
    // The sheet stays while it is still allowing and to say what it could not allow.
    if (granting || left.isNotEmpty()) { refused = left; consent = open }
    provenance = "正在核对授权…"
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
        bounds.width() > target.width / 2 && bounds.height() > 20 &&
        // Home resumes a moment before the phone counts as unlocked. Until then no source may be read.
        (visible || !context.getSystemService(android.app.KeyguardManager::class.java).isDeviceLocked)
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
  private val navigation = card.json.optJSONObject("navigation") ?: JSONObject()
  private val blocked = navigation.keys().asSequence().mapNotNull { key ->
    navigation.getJSONObject(key).optString("reason").takeIf { it.isNotEmpty() }?.let { key to it }
  }.toMap()
  private val localActions = actions.keys().asSequence().filter {
    actions.getJSONObject(it).getString("capability") == "script"
  }.toSet()
  /** Whether Home adds anything under the document: a system action or the source line. */
  val chrome get() = localActions.size < actions.length() || sources.length() > 0
  val ownsPadding = org.agentos.agent.home.feed.WebCards.ownsPadding(document)
  private val expected = actions.keys().asSequence().filter { actions.getJSONObject(it).getString("capability") == "script" }.toSet()
  private val clock = Handler(Looper.getMainLooper())

  private fun drain() {
    if (!attached || inFlight != null) return
    val next = store.next(card.id,revision) ?: return
    inFlight = next.getString("eventId")
    send(MESSAGE,next)
  }

  /** What only a plain page says. True when it was one of these. */
  internal fun page(message: JSONObject): Boolean {
    when (message.getString("event")) {
      "store" -> {
        val values = message.getJSONObject("values")
        values.keys().forEach { unsaved.put(it,values.get(it)) }
        removeCallbacks(save)
        val wait = savedAt + SAVE_MS - SystemClock.elapsedRealtime()
        if (savedAt == 0L || wait <= 0) save.run() else postDelayed(save,wait)
      }
      "watch" -> {
        // host.js asks for no other, but what it runs on is the page's to change.
        if (!store.knows(message.getString("source"))) return true
        val name = message.getString("name")
        if (sources.length() >= SOURCES && !sources.has(name)) {
          val names = sources.keys().asSequence().toList()
          val oldest = names.firstOrNull { sources.getJSONObject(it).optBoolean("snapshot") && following[it]?.isActive != true } ?: names.first()
          send(MESSAGE,JSONObject().put("event","observation").put("name",oldest).put("value",unavailable(sources.getJSONObject(oldest).getString("source"))))
          forget(oldest)
        }
        val request = JSONObject().put("source",message.getString("source")).put("args",message.getJSONObject("args"))
        if (message.optBoolean("once")) request.put("snapshot",true)
        sources.put(name,request)
        following.remove(name)?.cancel()
        following[name] = CoroutineScope(Dispatchers.IO).launch { follow(name,JSONObject(request.toString())) }
        // All that it asks for as it starts is one change.
        removeCallbacks(keepSources)
        postDelayed(keepSources,300)
      }
      "unwatch" -> forget(message.getString("name"))
      "effect" -> {
        val pressed = SystemClock.uptimeMillis()-pressedAt <= PRESS_MS
        pressedAt = 0L
        if (!pressed) status("failed","没有点按卡片，操作未执行")
        else CoroutineScope(Dispatchers.IO).launch {
          runCatching { store.effect(card.id,revision,message.getString("kind"),message.getString("what")) }.onFailure { refused -> post {
            if ((refused as? org.agentos.agent.home.feed.FeedException)?.code == "NEEDS_CONSENT") consent = WebCards.APPS
            // The status capsule says what became of a question.
            else if (message.getString("kind") != "ask") status("failed",refused.message ?: "操作未执行")
          } }
        }
      }
      "full" -> writes.launch { runCatching { store.amend(card.id,revision,"size",CardSize.LARGE.wire) } }
      else -> return false
    }
    return true
  }

  /** What the page has stored and Home has not. A page may store on every tick, and each write is a row in the event log. */
  private var unsaved = JSONObject()
  private var savedAt = 0L
  private val save = Runnable {
    val values = unsaved
    unsaved = JSONObject()
    savedAt = SystemClock.elapsedRealtime()
    writes.launch {
      runCatching { store.state(card.id,revision,values) }.onFailure { post { if (visible) fail("内容未保存") } }
    }
  }

  internal val following = HashMap<String,Job>()
  private val keepSources = Runnable {
    val asked = JSONObject(sources.toString())
    val known = store.get(card.id)?.getJSONObject("card")?.optJSONObject("needs") ?: JSONObject()
    // One that it reads only in a press is still known when it starts again.
    if (!asked.keys().asSequence().all(known::has)) writes.launch { runCatching { store.amend(card.id,revision,"needs",asked) } }
  }
  private fun forget(name: String) {
    following.remove(name)?.cancel()
    sources.remove(name)
    waiting = waiting - name
    labels.remove(name)
    ledger.remove(name)
    if (connection != null) sourceStatus()
  }

  private fun ready() {
    if (connection != null) return
    surface.alpha = 1f
    connection = store.mount(card.id,revision) { event ->
      post {
        if (visible && connection != null) when (event.optString("event")) {
          "consent" -> consent = if (waiting.isNotEmpty()) ALL else if (sources.length()==1) sources.keys().next() else ""
          "drain" -> drain()
          "reschedule" -> if (attached) schedule()
          "refreshRegions" -> { regions.clear(); send(MESSAGE,event) }
          "attach" -> {
            behaves = true
            status(CONNECTING,"可以先按，连接后执行")
            send(MESSAGE,event)
            expectAttached()
          }
          else -> send(MESSAGE,event)
        }
      }
    }
    subscribe()
    if (needsLogic) {
      val script = store.get(card.id)?.getJSONObject("card")?.takeIf { !it.isNull("script") }?.getString("script")
      behaves = script != null
      status(if (behaves) CONNECTING else WAITING,"可以先按，连接后执行")
      if (script != null) {
        if (document.isNull("script")) send(MESSAGE,JSONObject().put("event","attach").put("script",script))
        expectAttached()
      }
    }
  }

  /** The card has behavior. False while its operations still have nothing that performs them. */
  private var behaves = false
  private fun expectAttached() {
    clock.postDelayed({ if (!attached) fail("操作没有响应，请重新打开卡片") },CONNECT_MS)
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
          post { if (endpoint === remote) send(MESSAGE,JSONObject(it.toString()).put("event","state").put("input",true)) }
        }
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
    post { if (endpoint === remote) send(MESSAGE,out) }
  }

  private fun schedule() {
    clock.removeCallbacksAndMessages(null)
    val timers = store.deadlines(card.id,revision) ?: return
    val key = timers.keys().asSequence().minByOrNull { timers.getLong(it) } ?: return
    val at = timers.getLong(key)
    clock.postDelayed({
      if (store.takeDue(card.id,revision,key,at)) {
        send(MESSAGE,JSONObject().put("event","due").put("key",key).put("at",at))
      }
      schedule()
    },(at-System.currentTimeMillis()).coerceAtLeast(0))
  }

  init {
    orientation = VERTICAL
    frame.addView(surface,android.widget.FrameLayout.LayoutParams(-1,-1))
    if (!card.json.optBoolean("nativeOnly")) addView(frame, LayoutParams(-1,0,1f))
    surface.holder.addCallback(this)
  }

  @Composable
  fun Chrome() {
    val scope = rememberCoroutineScope()
    for (key in actions.keys()) {
      if (key in localActions) continue
      val action = actions.getJSONObject(key)
      val args = navigation.optJSONObject(key) ?: action.optJSONObject("args") ?: JSONObject()
      val target = when (action.getString("capability")) {
        "open-app" -> args.optString("package")
        "open-url" -> android.net.Uri.parse(args.optString("url")).host
        "assistant" -> "交给助理起草"
        else -> "需要系统确认"
      }
      TakuButton(action.getString("label")+" · "+(blocked[key] ?: target), {
        scope.launch {
          runCatching { withContext(Dispatchers.IO) { store.action(card.id,JSONObject().put("actionId",key),revision) } }
            .onFailure { if (action.getString("capability") != "assistant") fail("操作未执行，请检查目标应用或权限") }
        }
      },Modifier.fillMaxWidth().padding(vertical=TakuSpacing.xs),ButtonStyle.Primary,enabled=key !in blocked)
    }
    if (waiting.isNotEmpty()) Waiting()
    else if (provenance.isNotEmpty() && sources.length() > 0) {
      BasicText(provenance,style=TakuTheme.type.bodySm.copy(color=TakuTheme.colors.textTertiary),
        maxLines=if (tile) 1 else Int.MAX_VALUE,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        modifier=Modifier.fillMaxWidth().then(if (tile) Modifier.height(CardSize.SOURCE_LINE.dp) else Modifier)
          .clickable { controller.shaping.manageSources(card.id) }.padding(vertical=if (tile) TakuSpacing.xs else TakuSpacing.md))
    }
    val key = consent ?: return
    val close = { consent = null; refused = emptyMap() }
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)) {
      LocalView.current.filterTouchesWhenObscured = true
      TakuDialog(onDismiss=close,appear=1f) {
        if (key == ALL) Everything(close)
        else if (key.isEmpty()) {
          BasicText("卡片数据来源",style=TakuTheme.type.headingLg)
          for (alias in sources.keys()) {
            val id = sources.getJSONObject(alias).getString("source")
            TakuButton(title(id)+if (granted(alias)) " · 已允许" else " · 未允许",{ consent = alias },Modifier.fillMaxWidth())
          }
        } else {
          val need = sources.optJSONObject(key) ?: JSONObject().put("source",key)
          val id = need.getString("source")
          val args = need.optJSONObject("args")
          // The page may let go of a source while its sheet is open.
          val spec = runCatching { store.source(id) }.getOrNull() ?: return@TakuDialog
          val title = spec.getString("title")
          val granted = granted(key)
          val notice = spec.getString("disclosure") +
            if (spec.optBoolean("scoped")) "\n" + (args ?: JSONObject()) else ""
          BasicText(if (granted) "管理授权 · $title" else "允许所有卡片读取$title？",style=TakuTheme.type.headingLg)
          BasicText("来源：${spec.getString("provider")}\n$notice\n所有卡片共用此项授权，可随时撤销。",style=TakuTheme.type.bodyMd)
          TakuButton(if (granted) "撤销授权" else "允许",{
            close()
            decide(id,args,if (granted) "revoke" else "grant")
          },Modifier.fillMaxWidth(),ButtonStyle.Primary)
          TakuButton(if (granted) "取消" else "拒绝",{
            close()
            if (!granted) decide(id,args,"deny")
          },Modifier.fillMaxWidth())
        }
      }
    }
  }

  private fun granted(name: String) = ledger.optJSONObject(name)?.optString("status") !in listOf("denied","needsConsent",null)
  private fun title(source: String) = runCatching { store.source(source).getString("title") }.getOrDefault(source)

  /** In place of the source line, in the language of the status capsule: what the card waits for, one tap from the sheet. */
  @Composable
  private fun Waiting() {
    val colors = TakuTheme.colors
    Box(Modifier.fillMaxWidth().then(if (tile) Modifier.height(CardSize.SOURCE_LINE.dp) else Modifier.padding(vertical=TakuSpacing.sm))
      .clickable { controller.shaping.manageSources(card.id) },contentAlignment=Alignment.CenterStart) {
      BasicText("允许读取 ${waiting.size} 项数据",style=TakuTheme.type.bodySmMedium.copy(color=colors.islandTextStrong),maxLines=1,
        overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        modifier=Modifier.background(colors.islandSolid,androidx.compose.foundation.shape.CircleShape)
          .padding(horizontal=TakuSpacing.md,vertical=if (tile) 2.dp else TakuSpacing.sm))
    }
  }

  /** Everything the card waits for, allowed with one press. Closing it decides nothing. */
  @Composable
  private fun ColumnScope.Everything(close: () -> Unit) {
    val asked = refused.ifEmpty { waiting }
    BasicText(if (refused.isEmpty()) "这张卡片需要读取 ${asked.size} 项数据" else "有 ${asked.size} 项没有允许成功",style=TakuTheme.type.headingLg)
    Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(TakuSpacing.md)) {
      for (need in asked.values) Column {
        val id = need.getString("source")
        val spec = runCatching { store.source(id) }.getOrNull()
        BasicText(title(id)+" · "+need.optString("provider"),style=TakuTheme.type.bodyLg)
        val scope = if (spec?.optBoolean("scoped") == true) "\n"+(need.optJSONObject("args") ?: JSONObject()) else ""
        BasicText(need.optString("reason").ifEmpty { spec?.optString("disclosure").orEmpty()+scope },
          style=TakuTheme.type.bodySm.copy(color=TakuTheme.colors.textSecondary))
      }
    }
    BasicText("所有卡片共用这些授权，可随时撤销。",style=TakuTheme.type.bodySm.copy(color=TakuTheme.colors.textTertiary))
    TakuButton(if (granting) "正在允许…" else if (refused.isEmpty()) "全部允许" else "重试",{ allow(asked) },Modifier.fillMaxWidth(),ButtonStyle.Primary,enabled=!granting && asked.isNotEmpty())
    TakuButton("逐项选择",{ refused = emptyMap(); consent = "" },Modifier.fillMaxWidth(),enabled=!granting)
    TakuButton("关闭",close,Modifier.fillMaxWidth())
  }

  private fun allow(asked: Map<String,JSONObject>) {
    if (granting) return
    granting = true
    CoroutineScope(Dispatchers.IO).launch {
      // Nothing may escape from here: it would end Home. What is not known to be allowed is said not to be.
      val failed = runCatching { store.allow(asked) { gateway.call("sources/consent",it) } }.getOrElse { error ->
        asked.mapValues { (_,need) -> JSONObject().put("source",need.opt("source")).put("provider",need.opt("provider"))
          .put("args",need.opt("args")).put("reason","没有允许成功：${error.message ?: error.javaClass.simpleName}") }
      }
      post {
        granting = false
        if (!isAttachedToWindow) return@post
        refused = failed
        consent = if (failed.isEmpty()) null else ALL
      }
    }
  }

  /** Opens the sheet by itself, for a card that was just asked for, once. */
  private val offer: Runnable = object : Runnable { override fun run() {
    // Another card's sheet is open. This one comes after it.
    if (controller.shaping.consenting.let { it != null && it != card.id }) { postDelayed(this,400); return }
    if (visible && consent == null && waiting.keys.any { ledger.optJSONObject(it)?.optString("status") == "needsConsent" } &&
      store.offersConsent(card.id,revision)) consent = ALL
  } }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    redraws = 0
    granting = false
    if (plain || sources.length() > 0) context.contentResolver.registerContentObserver(
      android.net.Uri.parse("content://org.agentos.assistant.agent-gateway/sources/grants"),true,grants)
    post(watchVisibility)
  }
  override fun onDetachedFromWindow() {
    if (plain || sources.length() > 0) context.contentResolver.unregisterContentObserver(grants)
    removeCallbacks(watchVisibility)
    stop()
    super.onDetachedFromWindow()
  }
  override fun surfaceCreated(holder: SurfaceHolder) {
    made = true
    removeCallbacks(watchVisibility)
    post(watchVisibility)
  }
  override fun surfaceDestroyed(holder: SurfaceHolder) { made = false; stop() }
  override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { send(RESIZE) }

  private fun start() {
    started = SystemClock.elapsedRealtime()
    mountMs = null
    // A page asks anew each time it starts.
    if (plain) sources.keys().asSequence().toList().forEach { sources.remove(it) }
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
    surface.alpha = 0f
    // Surface destruction also runs during child traversal. Never remove siblings in that stack.
    regions.release()
    connection?.close()
    connection = null
    inFlight = null
    attached = false
    clock.removeCallbacksAndMessages(null)
    consent = null
    waiting = emptyMap()
    refused = emptyMap()
    removeCallbacks(offer)
    removeCallbacks(restart)
    if (unsaved.length() > 0) {
      removeCallbacks(save)
      save.run()
    }
    labels.clear()
    ledger.keys().asSequence().toList().forEach { ledger.remove(it) }
    session?.cancel()
    session = null
    removeCallbacks(keepSources)
    following.values.forEach { it.cancel() }
    following.clear()
    send(CLOSE)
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
      if (kind == MOUNT) {
        data.putBinder("token",surface.hostToken)
        data.putInt("display",surface.display.displayId)
      }
      if (touch != null) data.putParcelable("touch",touch)
      if (json != null) data.putString("json",json.toString())
    }
    try { remote.send(msg) } catch (_: RemoteException) {
      if (kind != CLOSE) post { if (endpoint === remote) rendererLost() }
    }
  }

  override fun onServiceDisconnected(name: ComponentName) = rendererLost()
  override fun onBindingDied(name: ComponentName) = rendererLost()

  private fun rendererLost(why: String = "无法加载网页") {
    if (!bound) return
    stop()
    // One fresh WebView per visible episode. Never leave a sensor lease on a dead page.
    if (retryAt == 0L) {
      retryAt = SystemClock.elapsedRealtime() + 1000
      status("reconnecting","渲染中断，正在重新连接…")
    } else {
      retryAt = Long.MAX_VALUE
      fail("$why，请重新打开卡片")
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
          MOUNT -> surface.setChildSurfacePackage(m.data.getParcelable("surface",SurfaceControlViewHost.SurfacePackage::class.java)!!)
          MESSAGE -> receive(JSONObject(m.data.getString("json")!!))
          else -> rendererLost()
        }
      }.onFailure { fail("网页响应无效") }
      true
    })
    if (!plain) return mount(null)
    // The first card to need the list has it read from the assistant, which may be slow or not there.
    CoroutineScope(Dispatchers.IO).launch {
      val known = runCatching { org.json.JSONArray(store.described.map { it.getString("id") }) }.getOrNull()
      post { if (endpoint === remote) if (known == null) rendererLost("暂时连不上助理") else mount(known) }
    }
  }

  private fun mount(known: org.json.JSONArray?) =
    send(MOUNT,JSONObject(document.toString()).put("state",store.get(card.id)?.getJSONObject("state")).put("sources",known))

  private fun status(phase: String, label: String) {
    provenance = if (phase == "needsConsent" || phase == "unavailable") label else labels.values.joinToString("  ")
    if (mountMs == null) mountMs = SystemClock.elapsedRealtime() - started
    val reason = blocked.values.firstOrNull()?.takeIf { phase == "ready" }
    val data = JSONObject().put("phase",if (reason == null) phase else "blocked").put("message",reason ?: label).put("mountMs",mountMs)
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
    if (plain && page(message)) return
    when (message.getString("event")) {
      "region" -> regions.layout(message)
      "refreshRegions" -> send(MESSAGE,message)
      "size" -> onContentHeight(message.getInt("height"))
      "ready" -> { broken = message.optBoolean("failed"); ready() }
      "press" -> {
        if (message.getString("name") in localActions) {
          writes.launch {
            runCatching { store.action(card.id,JSONObject().put("actionId",message.getString("name")),revision) }
              .onFailure { post { if (endpoint === remote) fail("操作执行失败") } }
          }
          if (!attached && message.getString("name") in expected) status(if (behaves) CONNECTING else WAITING,"已记住操作，连接后执行")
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
            .onSuccess { state -> post { if (endpoint === remote) send(MESSAGE,state.put("event","state").put("input",true)) } }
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
    if (plain) return sourceStatus()
    val needs = document.getJSONObject("needs")
    if (needs.length() == 0 && !needsLogic) status("ready","可用 · 本地卡片")
    session = CoroutineScope(Dispatchers.Main).launch {
      needs.keys().forEach { name ->
        launch(Dispatchers.IO) { follow(name,JSONObject(needs.getJSONObject(name).toString())) }
      }
    }
  }

  private suspend fun follow(name: String, request: JSONObject) = coroutineScope {
    while (isActive) {
      var closing: Job? = null
      try {
        val method = "sources/"+store.sourceMode(request)
        val spec = store.source(request.getString("source"))
        if (method == "sources/stream" && !request.has("hz")) request.put("hz",spec.getInt("defaultHz"))
        val result = if (method == "sources/read") gateway.read(request) else gateway.call(method,request)
        if (!result.has("streamUri")) {
          withContext(Dispatchers.Main) { deliver(name,result) }
          break
        }
        val lease = result.getString("lease")
        // Closing the lease is also what ends a read that waits for the next line, so it cannot wait for that read.
        closing = launch(start = CoroutineStart.UNDISPATCHED) {
          try { awaitCancellation() }
          finally { runCatching { gateway.call("sources/close",JSONObject().put("lease",lease)) } }
        }
        val uri = android.net.Uri.parse(result.getString("streamUri"))
        require(uri.scheme == "content" && uri.authority == "org.agentos.assistant.agent-gateway" && uri.path == "/source-events/$lease")
        val pipe = context.contentResolver.openInputStream(uri)!!
        runInterruptible(streams) {
          pipe.bufferedReader().use { reader ->
            while (isActive) {
              val line = reader.readLine() ?: break
              val o = JSONObject(line).getJSONObject("observation")
              post { if (isActive) deliver(name,o) }
            }
          }
        }
      } catch (e: CancellationException) { throw e }
      catch (error: Exception) {
        // A card from before arguments were checked asks for something the source does not have. The rest of it works.
        val nothing = runCatching { unavailable(request.getString("source")) }.getOrNull()
        if (nothing != null && (plain || (error as? GatewayException)?.code == "INVALID_ARGUMENT")) withContext(Dispatchers.Main) { deliver(name,nothing) }
        else withContext(Dispatchers.Main) { fail("数据源暂不可用") }
        break
      } finally {
        closing?.cancel()
      }
      delay(250)
    }
  }

  private fun unavailable(id: String) = JSONObject().put("status","unavailable").put("value",JSONObject.NULL).put("observedAt",JSONObject.NULL)
    .put("source",JSONObject().put("id",id).put("provider",store.source(id).getString("provider")))

  /** By name. Of a page those it has asked for since it started. */
  private val sources = document.getJSONObject("needs").let { if (plain) JSONObject() else it }
  /** The page's script stopped with an error as it started. */
  private var broken = false
  private fun decide(id: String,args: JSONObject?,op: String) {
      CoroutineScope(Dispatchers.IO).launch {
        val ok = runCatching {
          gateway.call("sources/consent",JSONObject().put("source",id).put("operation",op).put("args",args))
        }.isSuccess
        post {
          if (!isAttachedToWindow) return@post
          // The notice of it restarts every card that reads this source, this one too.
          if (!ok) fail("无法更新授权")
        }
      }
    }

  private fun deliver(name: String, o: JSONObject) {
    val source = o.getJSONObject("source")
    val id = source.getString("id")
    val provider = source.getString("provider")
    if (o.optString("status") in setOf("needsConsent","denied")) {
      labels.remove(name)
      waiting = waiting + (name to JSONObject((sources.optJSONObject(name) ?: JSONObject().put("source",id)).toString()).put("provider",provider))
      ledger.put(name,JSONObject(o.toString()).apply { remove("value") })
      store.record(card.id,revision,"ledger",ledger)
      status("needsConsent","点击管理授权 · "+waiting.values.map { it.getString("provider") }.distinct().joinToString("、"))
      send(MESSAGE,JSONObject().put("event","observation").put("name",name).put("value",o))
      // The page asks for one after another as it starts: wait for the last of them.
      removeCallbacks(offer)
      postDelayed(offer,400)
      return
    }
    waiting = waiting - name
    val good = o.optString("status") in setOf("ok","stale")
    val at = o.optLong("observedAt")
    if (ledger.optJSONObject(name)?.optString("status") != o.optString("status") || at - ledger.getJSONObject(name).optLong("observedAt") >= 5000 || !good) {
      val entry = JSONObject(o.toString()).apply { remove("value") }
      ledger.optJSONObject(name)?.opt("firstFrameMs")?.let { entry.put("firstFrameMs",it) }
      ledger.put(name,entry)
      store.record(card.id,revision,"ledger",ledger)
      val time = if (good) (if (o.optString("status") == "stale") "上次记录 " else "") + android.text.format.DateFormat.format("HH:mm",at) else "未获数据"
      val label = store.source(id).getString("label")
      labels[name] = if (provider != store.source(id).getString("provider")) "$label · $provider · $time" else "$label · $time"
      sourceStatus()
    }
    send(MESSAGE,JSONObject().put("event","observation").put("name",name).put("value",o))
  }

  private fun sourceStatus() {
    if (waiting.isNotEmpty()) return
    val phase = when {
      labels.size < sources.length() -> "reading"
      labels.keys.any { ledger.getJSONObject(it).optString("status") !in setOf("ok","stale") } -> "unavailable"
      needsLogic && !attached -> if (behaves) CONNECTING else WAITING
      else -> "ready"
    }
    val prefix = when (phase) {
      "reading" -> "正在读取"
      "unavailable" -> "部分数据不可用"
      CONNECTING, WAITING -> "可以先按，连接后执行"
      else -> if (!plain) "可用" else if (broken) "已显示，脚本出错" else "已显示"
    }
    status(phase, prefix + " · " + labels.values.joinToString("  ").ifBlank { "本地卡片" })
  }
}
