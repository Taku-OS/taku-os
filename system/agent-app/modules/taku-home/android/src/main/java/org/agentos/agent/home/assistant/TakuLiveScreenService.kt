package org.agentos.agent.home.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.InputMethod
import android.content.Intent
import android.database.ContentObserver
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.ScreenState
import org.agentos.agent.home.apps.AppCatalog
import org.agentos.agent.home.ui.assistant.WorkingGlowOverlay
import org.agentos.audio.LiveScreenPolicy
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Carries out what a Live model does on the default display, for the call of [AssistantSession] and nobody else. It
 * starts nothing: the user turns it on in Android's accessibility settings, and shares the screen in a call.
 *
 * Between calls it only follows whose window is in front. While a call shares the screen it also hears of scrolls and
 * of the user's own touch, and looks for password fields before each step. It keeps no picture and no text.
 */
@RequiresApi(34)
internal class TakuLiveScreenService : AccessibilityService() {
  private val main = Handler(Looper.getMainLooper())
  private val guard by lazy { LiveScreenGuard(packageName) { AssistantSession.get(this).launcherInFront } }
  private val policy = LiveScreenPolicy({ guard.owner }, ::readPolicy, SystemClock::elapsedRealtime, foregroundMs = 0,
    // Until it is known nothing may be done, so the call hears when it is.
    refresh = { Thread({ it.run(); main.post { watcher?.changed() } }, "taku-live-policy").start() })
  private val board = LiveInkBoard()
  private val glow by lazy { WorkingGlowOverlay.get(this) }
  private val hand by lazy { HandWatch(this, ::touched) }
  private val displays by lazy { getSystemService(DisplayManager::class.java) }
  /** Apps are asked here, one at a time: one that hangs answers only after seconds. */
  private val readers = Executors.newSingleThreadExecutor { Thread(it, "taku-live-screen").apply { isDaemon = true } }
  private val reader = CoroutineScope(SupervisorJob() + readers.asCoroutineDispatcher())
  /** The window whose owner is being asked for. */
  private var asking: Int? = null
  /** The window last found to allow being seen, and when it was drawn. */
  private var visible: Pair<Int, Long>? = null
  private var lastRows = emptyList<Any?>()

  private val turned = object : DisplayManager.DisplayListener {
    override fun onDisplayAdded(display: Int) = Unit
    override fun onDisplayRemoved(display: Int) = Unit
    override fun onDisplayChanged(display: Int) { if (display == Display.DEFAULT_DISPLAY) measure() }
  }

  /** Off and on again within a moment is a withdrawal too, though reading the setting would not show it. */
  private val screenshots = object : ContentObserver(main) {
    override fun onChange(selfChange: Boolean) { watcher?.screenshotsSwitched() }
  }

  override fun onCreateInputMethod(): InputMethod =
    ScreenKeyboard(this, { pkg -> guard.fieldStarted(pkg, SystemClock.elapsedRealtime()) }, { guard.fieldEnded() })

  override fun onServiceConnected() {
    super.onServiceConnected()
    instance = this
    followFocus(SystemClock.elapsedRealtime())
    attend(watcher != null)
    watcher?.changed()
  }

  override fun onInterrupt() = Unit
  override fun onUnbind(intent: Intent?): Boolean { release(); return super.onUnbind(intent) }
  override fun onDestroy() { release(); super.onDestroy() }

  private fun release() {
    if (instance !== this) return
    instance = null
    attend(false)
    reader.cancel()
    readers.shutdown()
    watcher?.changed()
  }

  private fun attend(on: Boolean) {
    displays.unregisterDisplayListener(turned)
    contentResolver.unregisterContentObserver(screenshots)
    if (on) {
      measure(); displays.registerDisplayListener(turned, main); hand.start(); policy.prefetch()
      contentResolver.registerContentObserver(Settings.Secure.getUriFor(ASSIST_SCREENSHOTS), false, screenshots)
    } else { hand.stop(); clear() }
    // Otherwise no app has to tell this service anything but which window opened.
    serviceInfo = (serviceInfo ?: return).apply {
      eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED or
        if (on) AccessibilityEvent.TYPE_VIEW_SCROLLED else 0
    }
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    if (event == null) return
    // An event comes about a tenth of a second late; what counts is when it happened.
    val at = SystemClock.elapsedRealtime() - (SystemClock.uptimeMillis() - event.eventTime).coerceAtLeast(0)
    if (event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED) return scrolled(event, at)
    val opened = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    if (opened) guard.opened(event.windowId, event.packageName?.toString())
    val moved = followFocus(at)
    if (!moved && opened && event.windowId == guard.focused) { guard.redrawn(at); watcher?.switched() }
    watcher?.changed()
  }

  /** The focus can move before its event arrives, so every check asks for it as well. */
  private fun followFocus(at: Long): Boolean {
    // Only windows of the default display that can take input: not the microphone dot, the glow or our own marks.
    val front = windows.firstOrNull { it.isFocused }
    val moved = guard.focus(front?.id, at)
    if (moved) watcher?.switched()
    if (front != null && guard.owner == null && asking != front.id) learnOwner(front)
    return moved
  }

  /** A window from before this service came up has announced itself to nobody. Its own content says whose it is. */
  private fun learnOwner(window: AccessibilityWindowInfo) {
    asking = window.id
    reader.launch {
      val pkg = runCatching { window.root?.packageName?.toString() }.getOrNull()
      withContext(Dispatchers.Main) {
        if (asking == window.id) asking = null
        if (pkg != null) { guard.opened(window.id, pkg); watcher?.changed() }
      }
    }
  }

  private fun scrolled(event: AccessibilityEvent, at: Long) {
    // A list never says how far it went, only which rows it shows. One that was merely laid out again repeats them.
    val rows = listOf(event.windowId, event.className, event.fromIndex, event.toIndex)
    if (event.scrollDeltaX == 0 && event.scrollDeltaY == 0 && rows == lastRows || event.windowId != guard.focused) return
    lastRows = rows
    val locate = guard.scrolled(at)
    // A field scrolls along with what is typed into it; what follows for that field still fits.
    if (event.className == "android.widget.EditText") clear() else watcher?.moved()
    val kept = AccessibilityEvent(event)
    reader.launch {
      val box = runCatching { kept.source?.let { node -> Rect().also(node::getBoundsInScreen) } }.getOrNull()
      withContext(Dispatchers.Main) { locate(box?.let { ScreenArea(it.left, it.top, it.right, it.bottom) }) }
    }
  }

  private fun touched() {
    guard.touched(SystemClock.elapsedRealtime())
    watcher?.takenOver()
  }

  private fun measure(): Point {
    val size = Point()
    @Suppress("DEPRECATION") displays.getDisplay(Display.DEFAULT_DISPLAY)?.getRealSize(size)
    if (guard.resized(size.x, size.y, SystemClock.elapsedRealtime())) watcher?.moved()
    return size
  }

  private fun withheld(): String? = when {
    !ScreenState.usable(this) -> LiveScreenGuard.LOCKED
    Settings.Secure.getInt(contentResolver, ASSIST_SCREENSHOTS, 1) == 0 -> LiveScreenGuard.SCREENSHOTS_OFF
    else -> guard.front() ?: LiveScreenGuard.SENSITIVE_APP.takeIf { policy.reason() != null }
  }

  private fun readPolicy(): Set<String>? {
    val reply = contentResolver.call(Uri.parse("content://${LiveScreenPolicy.POLICY_AUTHORITY}"), LiveScreenPolicy.POLICY_METHOD, "{}", null)
    val envelope = JSONObject(reply?.getString("result") ?: return null)
    if (!envelope.optBoolean("ok")) return null
    val list = envelope.getJSONObject("result").getJSONArray("blockedPackages")
    return (0 until list.length()).mapTo(HashSet()) { list.getString(it) }
  }

  private fun aim(): LiveScreenAim { followFocus(SystemClock.elapsedRealtime()); return guard.aim }

  private suspend fun carryOut(request: LiveScreenRequest, aim: LiveScreenAim, barred: () -> String?): String? = withContext(Dispatchers.Main.immediate) {
    val size = measure()
    val move = try { LiveScreenMove.parse(request.action, request.args, size.x, size.y) }
      catch (invalid: IllegalArgumentException) { return@withContext invalid.message }
    val places = (move as? LiveScreenMove.Aimed)?.at
    fun refusal(): String? {
      if (instance !== this@TakuLiveScreenService) return LiveScreenActions.NOT_SHARED
      barred()?.let { return it }
      followFocus(SystemClock.elapsedRealtime())
      measure()
      return withheld() ?: guard.stale(aim, request.seenAt, places, typed = move is LiveScreenMove.Keyboard) ?: (move as? LiveScreenMove.Touch)?.let(::covered)
    }
    // Taking marks away touches nothing the model would have to have seen.
    if (move == LiveScreenMove.ClearMarks) return@withContext barred() ?: run { clear(); null }
    refusal()?.let { return@withContext it }
    if (move is LiveScreenMove.Keyboard) return@withContext type(move, aim, request.seenAt, ::refusal)
    (unseen(::refusal) ?: refusal())?.let { return@withContext it }
    when (move) {
      is LiveScreenMove.Touch -> {
        val field = guard.aim.field
        val area = if (move.tapped != null && field != null) inputArea() else null
        refusal() ?: gesture(move, area.takeIf { guard.aim.field == field })
      }
      is LiveScreenMove.Draw -> draw(move)
      else -> { guard.leadsNowhere(); go(move) }
    }
  }

  /** The field is looked for first, so that everything asked about the page is asked about the one that gets the text. */
  private suspend fun type(move: LiveScreenMove.Keyboard, aim: LiveScreenAim, seenAt: Long, refusal: () -> String?): String? {
    val keyboard = inputMethod as? ScreenKeyboard ?: return "this phone cannot type"
    keyboard.awaitField { guard.fieldComing(seenAt, SystemClock.elapsedRealtime()) }
    refusal()?.let { return it }
    (unseen(refusal) ?: keyboard.perform(move) { refusal() ?: guard.typing(aim, seenAt) })?.let { return it }
    if (move is LiveScreenMove.Key && move.name == "tab") {
      val now = SystemClock.elapsedRealtime()
      guard.leads(null, now); guard.led(now)
    }
    return null
  }

  private fun go(move: LiveScreenMove): String? = when (move) {
    LiveScreenMove.Back -> global(GLOBAL_ACTION_BACK)
    LiveScreenMove.Home -> global(GLOBAL_ACTION_HOME)
    is LiveScreenMove.OpenApp -> open(move.name)
    else -> null
  }

  /**
   * Why the window in front may not be read or operated for what is in it. Asks the window itself, so this waits, and
   * after each wait goes on only if there is no [refusal].
   */
  private suspend fun unseen(refusal: () -> String?): String? {
    val window = guard.focused ?: return LiveScreenGuard.UNKNOWN_WINDOW
    val drawn = window to guard.windowAt
    if (visible != drawn) {
      (secured(refusal) { picture(window) } ?: refusal())?.let { return it }
      visible = drawn
    }
    // Asked each time: a page can show its password field without opening a window. An app that hangs answers the
    // question later than anybody waits for it.
    return when (read { hasPassword(SystemClock.elapsedRealtime() + READ_MS) }) {
      true -> LiveScreenGuard.CREDENTIALS
      false -> null
      null -> UNREADABLE
    }
  }

  /** Asks an app; null when it does not answer in time. */
  private suspend fun <T : Any> read(question: () -> T?): T? {
    val reading = reader.async { runCatching(question).getOrNull() }
    return withTimeoutOrNull(READ_MS) { reading.await() }
  }

  /** Where the field with the input is. */
  private suspend fun inputArea(): ScreenArea? = read {
    findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { node -> Rect().also(node::getBoundsInScreen) }?.let { ScreenArea(it.left, it.top, it.right, it.bottom) }
  }

  /** Takes a picture of [window] for [secured] and does not look at it: 0, Android's error, or null without an answer. */
  private suspend fun picture(window: Int): Int? = withTimeoutOrNull(READ_MS) {
    suspendCancellableCoroutine { reply ->
      takeScreenshotOfWindow(window, mainExecutor, object : TakeScreenshotCallback {
        override fun onSuccess(result: ScreenshotResult) { result.hardwareBuffer.close(); if (reply.isActive) reply.resume(0) }
        override fun onFailure(errorCode: Int) { if (reply.isActive) reply.resume(errorCode) }
      })
    }
  }

  /** Null when the page is too large to go through in time. */
  private fun hasPassword(until: Long): Boolean? {
    val waiting = ArrayDeque<AccessibilityNodeInfo>()
    waiting.add(windows.firstOrNull { it.isFocused }?.root ?: return null)
    var seen = 0
    while (true) {
      val node = waiting.removeFirstOrNull() ?: return false
      if (node.isPassword && node.isVisibleToUser) return true
      if (++seen > MAX_NODES || SystemClock.elapsedRealtime() > until) return null
      for (index in 0 until node.childCount) node.getChild(index, AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_BREADTH_FIRST)?.let(waiting::add)
    }
  }

  /**
   * Whether anything but the app in front would get [touch]: the status bar, the island with its buttons, another
   * app's window on top. Those the model does not see as what they are, and some of them ask the user.
   */
  private fun covered(touch: LiveScreenMove.Touch): String? {
    val stack = windows.sortedByDescending { it.layer }
    val region = Region()
    val clear = touch.at.all { (x, y) ->
      val top = stack.firstOrNull { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && region.apply(it::getRegionInScreen).contains(x, y) }
      top != null && (top.id == guard.focused || top.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD)
    }
    return if (clear) null else COVERED
  }

  private fun draw(move: LiveScreenMove.Draw): String? {
    board.apply(move)
    glow.requestInk(this, board.marks)
    return if (glow.available) null else "this phone cannot draw on the screen"
  }

  private fun clear() {
    board.clear()
    glow.requestInk(this, emptyList())
  }

  private fun global(action: Int): String? = if (performGlobalAction(action)) null else "the system refused this action"

  /** [field] is where the field with the input lies, when there is one. */
  private suspend fun gesture(touch: LiveScreenMove.Touch, field: ScreenArea?): String? {
    val builder = GestureDescription.Builder().setDisplayId(Display.DEFAULT_DISPLAY)
    for (stroke in touch.strokes) {
      val path = Path().apply {
        moveTo(stroke.x.toFloat(), stroke.y.toFloat())
        if (stroke.x != stroke.toX || stroke.y != stroke.toY) lineTo(stroke.toX.toFloat(), stroke.toY.toFloat())
      }
      builder.addStroke(GestureDescription.StrokeDescription(path, stroke.startMs, stroke.durationMs))
    }
    touch.tapped?.let { guard.leads(it, SystemClock.elapsedRealtime(), field) } ?: guard.leadsNowhere()
    val landed = try { suspendCancellableCoroutine { reply ->
      val callback = object : GestureResultCallback() {
        override fun onCompleted(description: GestureDescription) { if (reply.isActive) reply.resume(true) }
        override fun onCancelled(description: GestureDescription) { if (reply.isActive) reply.resume(false) }
      }
      if (!dispatchGesture(builder.build(), callback, main) && reply.isActive) reply.resume(false)
    } } finally { guard.led(SystemClock.elapsedRealtime()) }
    return if (landed) null else "the gesture was interrupted"
  }

  private fun open(name: String): String? {
    val catalog = AppCatalog.get(this)
    val found = LiveAppName.find(name, catalog.apps.value.map { LiveAppName(it.key, it.packageName, it.label) })
    val app = found.singleOrNull() ?: return LiveAppName.unclear(name, found)
    if (LiveScreenGuard.protectedOwner(app.pkg) || policy.blocks(app.pkg)) return "${app.label} is protected. Ask the user to open it."
    return if (catalog.launch(app.key)) null else "Android could not open ${app.label}"
  }

  /** The one screen of the phone, for the one call. Main thread. */
  companion object : LiveScreenPort {
    private const val UNREADABLE = "the phone could not check this window"
    private const val COVERED = "something else covers this place"
    private const val READ_MS = 1_000L
    private const val MAX_NODES = 4_000
    /** Android takes no two pictures of a window closer together than this. */
    private const val SCREENSHOT_INTERVAL_MS = 350L
    private const val ASSIST_SCREENSHOTS = "assist_screenshot_enabled"

    /**
     * Why a window whose [picture] can be asked for may not be seen, or null. Asks once more when Android was asked too
     * soon, unless there is a [refusal] by then.
     */
    suspend fun secured(refusal: () -> String?, picture: suspend () -> Int?): String? {
      repeat(2) { attempt ->
        if (attempt > 0) { delay(SCREENSHOT_INTERVAL_MS); refusal()?.let { return it } }
        when (picture()) {
          0 -> return null
          ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> return LiveScreenGuard.SECURE_WINDOW
          ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> Unit
          else -> return UNREADABLE
        }
      }
      return UNREADABLE
    }

    private var instance: TakuLiveScreenService? = null
    private var watcher: LiveScreenPort.Watcher? = null

    override val available get() = instance != null
    override fun blocked(): String? = instance.let { if (it == null) LiveScreenGuard.SERVICE_OFF else it.withheld() }
    override fun watch(watcher: LiveScreenPort.Watcher?) {
      if (this.watcher === watcher) return
      this.watcher = watcher
      instance?.attend(watcher != null)
    }
    override fun aim() = instance?.aim() ?: LiveScreenAim(null, null, null)
    override fun follows(request: LiveScreenRequest, aim: LiveScreenAim) =
      LiveScreenMove.types(request.action) && instance?.guard?.mayFollow(aim, request.seenAt) == true
    override suspend fun perform(request: LiveScreenRequest, aim: LiveScreenAim, barred: () -> String?): String? =
      instance.let { if (it == null) LiveScreenGuard.SERVICE_OFF else it.carryOut(request, aim, barred) }
    override fun clearMarks() { instance?.clear() }
  }
}
