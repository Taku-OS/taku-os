package org.agentos.agent.confirmtouch

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Drives the `?confirm=bill|batch` shot of a debug TakuAgent (src/gallery/ConfirmTouchShot) with
 * injected touches and checks, from what JS itself received, Confirm's 500 ms hold on a broker card.
 *
 * Every timed touch re-establishes the rows' last move, waits until they hold still, reads movedAt
 * at full precision from the shot and lands at T - 1 (refused) or T (taken), T = ceil(movedAt + 500):
 * the production rule `touchAt - movedAt >= 500` is never changed. Injected event times only rise,
 * each injection's result is checked, and the shot's numbered log must show the touch arriving at
 * its own time, judged against the movedAt read, in the order onTouchStart, onPress, onTouchEnd.
 * The accessibility case uses the accessibility click path (ACTION_CLICK); it is not a TalkBack
 * gesture acceptance. Answers go to the shot's counter; nothing reaches a service.
 *
 * Each run is named by the `runId` argument: the report carries it, in the result bundle too, and
 * its files are named by it, so a reader never takes an earlier run's report for this one.
 */
class ConfirmTouchProbe : Instrumentation() {
  private var variant = "bill"
  private var metro = "http://127.0.0.1:8081"
  private var runId = ""
  private var metroHostSaved = false
  private val report = JSONObject()
  private val scenarios = JSONArray()
  private lateinit var folder: File
  private var lastEventTime = 0L

  override fun onCreate(arguments: Bundle?) {
    super.onCreate(arguments)
    variant = arguments?.getString("variant") ?: variant
    metro = arguments?.getString("metro") ?: metro
    runId = arguments?.getString("runId") ?: "manual-${System.currentTimeMillis()}"
    // React Native's DevSupport loads the bundle from the host in the app's default preferences.
    // Instrumentation.onCreate runs before the app's Application.onCreate, so it is set before
    // anything in the app reads it.
    metroHostSaved = targetContext.getSharedPreferences("${targetContext.packageName}_preferences", Context.MODE_PRIVATE)
      .edit().putString(DEBUG_HOST_KEY, Uri.parse(metro).authority).commit()
    start()
  }

  override fun onStart() {
    folder = File(targetContext.filesDir, "confirm-touch").apply { mkdirs() }
    report.put("runId", runId).put("variant", variant).put("passed", false).put("scenarios", scenarios)
      .put("accessibility", "accessibility click path (ACTION_CLICK), not a TalkBack gesture acceptance")
    var code = Activity.RESULT_CANCELED
    try {
      environment()
      launch()
      if (variant == "batch") batch() else bill()
      val passed = scenarios.length() > 0 && (0 until scenarios.length()).all { scenarios.getJSONObject(it).getBoolean("passed") }
      report.put("passed", passed)
      if (passed) code = Activity.RESULT_OK
    } catch (error: Throwable) {
      report.put("error", error.toString())
      screenshot("error")
    } finally {
      File(folder, "$variant-$runId.json").writeText(report.toString(2))
      finish(code, Bundle().apply { putString("runId", runId); putString("report", report.toString()) })
    }
  }

  // ---- The two cards ------------------------------------------------------------------------

  private fun bill() {
    scenario("hold-edge") { s ->
      edge(s, "T-1", CONFIRM, taken = false) { tapNow(NUDGE) }
      edge(s, "T", CONFIRM, taken = true) { tapNow(NUDGE) }
    }
    scenario("two-fingers") { s -> twoFingers(s) }
    scenario("cancel-right-after-a-move") { s -> unguarded(s, CANCEL, "cancel") }
    scenario("drag-takes-the-touch") { s -> dragOff(s, CONFIRM) }
    scenario("accessibility-click") { s -> accessibilityClick(s, CONFIRM) }
    scenario("details-fade") { s -> detailsFade(s) }
    scenario("sidebar-return") { s -> sidebarReturn(s) }
    scenario("keyboard") { s -> keyboard(s) }
  }

  private fun batch() {
    scenario("column-layout") { s ->
      settle()
      val confirm = bounds(BATCH_CONFIRM)
      val edit = bounds(EDIT_DETAILS)
      val later = bounds(NOT_NOW)
      // Confirm keeps the column's full width, as the batch's other buttons; no side-by-side slot.
      s.check("Confirm as wide as the other buttons", confirm.left == edit.left && confirm.right == edit.right
        && later.left == edit.left && later.right == edit.right, "$confirm $edit $later")
      s.check("buttons stacked Confirm, Edit details, Not now", confirm.bottom <= edit.top && edit.bottom <= later.top, "$confirm $edit $later")
    }
    scenario("hold-edge") { s ->
      edge(s, "T-1", BATCH_CONFIRM, taken = false) { tapNow(NUDGE) }
      edge(s, "T", BATCH_CONFIRM, taken = true) { tapNow(NUDGE) }
    }
    scenario("edit-right-after-a-move") { s -> unguarded(s, EDIT_DETAILS, "modify") }
    scenario("not-now-right-after-a-move") { s -> unguarded(s, NOT_NOW, "cancel") }
    scenario("drag-takes-the-touch") { s -> dragOff(s, BATCH_CONFIRM) }
    scenario("accessibility-click") { s -> accessibilityClick(s, BATCH_CONFIRM) }
  }

  // ---- Scenarios ----------------------------------------------------------------------------

  /**
   * [move] moves the rows; once they hold still, one finger lands on [label] at T - 1 or T.
   * Returns the movedAt the touch was judged against.
   */
  private fun edge(s: Scenario, name: String, label: String, taken: Boolean, move: () -> Unit): Double {
    val (still, after, events, touch) = onStillRows(s, name, move, { list -> list.any { it.type == "touchEnd" } }) { t ->
      val (x, y) = center(label)
      val downAt = if (taken) t else t - 1
      tapAt(x, y, downAt)
      JSONObject().put("downAt", downAt)
    }
    val downAt = touch.getLong("downAt")
    confirmTap(s, name, events, downAt, still.movedAt, taken)
    s.check("$name: confirm counted ${if (taken) "once" else "never"}",
      after.count("confirm") - still.count("confirm") == if (taken) 1 else 0, after.json.getJSONObject("counts"))
    return still.movedAt
  }

  /**
   * [move] moves the rows; once they hold still, [touch] lands relative to T = ceil(movedAt + 500)
   * and returns what it injected. Waits for the events [done] asks for and records the attempt that
   * counts: if the rows moved between the read and the touch, it measures again from a new move.
   */
  private fun onStillRows(s: Scenario, name: String, move: () -> Unit, done: (List<Event>) -> Boolean,
    touch: (t: Long) -> JSONObject): Timed {
    for (attempt in 1..3) {
      move()
      val still = settle()
      val t = Math.ceil(still.movedAt + STILL_MS).toLong()
      val injected = touch(t)
      val (after, events) = awaitEvents(still.seq, done)
      val start = events.firstOrNull { it.type == "touchStart" }
      if (start != null && start.getDouble("movedAt") != still.movedAt && attempt < 3) {
        s.note("$name attempt $attempt: rows moved after the read (${still.movedAt} -> ${start.getDouble("movedAt")})")
        continue
      }
      s.record(name, JSONObject().put("movedAt", still.movedAt).put("T", t).put("touch", injected)
        .put("events", JSONArray(events.map { it.json })))
      return Timed(still, after, events, injected)
    }
    error("$name: rows kept moving")
  }

  /**
   * Two fingers on Confirm: the first lands inside the hold (T - 1), the second once it is over (T),
   * then the first lifts and the second. The verdict is the first finger's for both and holds until
   * the last one is up, so the release presses refused and nothing confirms. A one-finger tap past
   * the hold right after is taken: the two fingers left no verdict behind.
   */
  private fun twoFingers(s: Scenario) {
    val (still, after, events, touch) = onStillRows(s, "two fingers", { tapNow(NUDGE) },
      { list -> list.any { it.type == "touchEnd" && it.json.getInt("fingersLeft") == 0 } }) { t ->
      val area = bounds(CONFIRM)
      val first = Finger(0, area.left + area.width() * 0.3f, area.exactCenterY())
      val second = Finger(1, area.left + area.width() * 0.7f, area.exactCenterY())
      val firstDown = t - 1
      val secondDown = t
      val firstUp = t + HOLD_MS
      val secondUp = firstUp + HOLD_MS
      while (SystemClock.uptimeMillis() < secondUp) SystemClock.sleep(1)
      inject(MotionEvent.ACTION_DOWN, firstDown, firstDown, first)
      inject(pointerAction(MotionEvent.ACTION_POINTER_DOWN, 1), firstDown, secondDown, first, second)
      inject(pointerAction(MotionEvent.ACTION_POINTER_UP, 0), firstDown, firstUp, first, second)
      inject(MotionEvent.ACTION_UP, firstDown, secondUp, second)
      JSONObject().put("firstDown", firstDown).put("secondDown", secondDown).put("firstUp", firstUp).put("secondUp", secondUp)
    }
    val firstDown = touch.getLong("firstDown")
    val secondDown = touch.getLong("secondDown")
    s.check("first finger inside the hold, second past it",
      firstDown - still.movedAt < STILL_MS && secondDown - still.movedAt >= STILL_MS, "${firstDown - still.movedAt} / ${secondDown - still.movedAt} ms after the move")
    val guard = events.filter { it.type in GUARD_EVENTS || it.type == "answer" }
    s.check("JS received touchStart, touchStart, touchEnd, press, touchEnd",
      guard.map { it.type } == listOf("touchStart", "touchStart", "touchEnd", "press", "touchEnd"), guard.map { it.type })
    if (guard.size != 5) return
    val (start1, start2, end1, press, end2) = guard
    s.check("first finger judged at its own time and refused",
      start1.getDouble("at") == firstDown.toDouble() && start1.getDouble("movedAt") == still.movedAt
        && !start1.json.isNull("verdict") && !start1.json.getBoolean("verdict"), start1.json)
    s.check("second finger at its own time keeps the first one's refusal",
      start2.getDouble("at") == secondDown.toDouble() && !start2.json.isNull("verdict") && !start2.json.getBoolean("verdict"), start2.json)
    s.check("first finger up: one finger left, the refusal kept",
      end1.getDouble("at") == touch.getLong("firstUp").toDouble() && end1.json.getInt("fingersLeft") == 1
        && !end1.json.isNull("verdict") && !end1.json.getBoolean("verdict"), end1.json)
    s.check("the release presses refused", !press.json.getBoolean("goesThrough"), press.json)
    s.check("last finger up: no finger left, the verdict cleared",
      end2.getDouble("at") == touch.getLong("secondUp").toDouble() && end2.json.getInt("fingersLeft") == 0 && end2.json.isNull("verdict"), end2.json)
    s.check("confirm never counted", after.count("confirm") == still.count("confirm"), after.json.getJSONObject("counts"))
    edge(s, "one finger after two T", CONFIRM, taken = true) { tapNow(NUDGE) }
  }

  /** What JS received for one tap on Confirm: its own time, the move it was judged against, the order. */
  private fun confirmTap(s: Scenario, name: String, events: List<Event>, downAt: Long, movedAt: Double, taken: Boolean) {
    val start = events.firstOrNull { it.type == "touchStart" }
    val press = events.firstOrNull { it.type == "press" }
    val end = events.firstOrNull { it.type == "touchEnd" }
    s.check("$name: onTouchStart, onPress, onTouchEnd all reached JS", start != null && press != null && end != null, events.map { it.type })
    if (start == null || press == null || end == null) return
    s.check("$name: touch judged at its own event time", start.getDouble("at") == downAt.toDouble(), "${start.getDouble("at")} vs $downAt")
    s.check("$name: judged against the movedAt read", start.getDouble("movedAt") == movedAt, "${start.getDouble("movedAt")} vs $movedAt")
    val lag = start.getDouble("js") - start.getDouble("at")
    s.check("$name: touch time and performance.now() on one clock", lag >= 0 && lag < 5000, "JS received it ${lag} ms after it began")
    s.check("$name: verdict ${if (taken) "taken" else "refused"}", start.json.optBoolean("verdict", !taken) == taken && !start.json.isNull("verdict"), start.json)
    s.check("$name: onTouchStart < onPress < onTouchEnd", start.n < press.n && press.n < end.n, "${start.n} ${press.n} ${end.n}")
    s.check("$name: press ${if (taken) "goes through" else "refused"}", press.json.getBoolean("goesThrough") == taken, press.json)
    s.check("$name: last finger up clears the verdict", end.json.getInt("fingersLeft") == 0 && end.json.isNull("verdict"), end.json)
    val answer = events.firstOrNull { it.type == "answer" }
    s.check("$name: ${if (taken) "answered inside the press" else "no answer"}",
      if (taken) answer != null && answer.n in (press.n + 1) until end.n && answer.json.getString("decision") == "confirm" else answer == null,
      answer?.json)
  }

  /** [label] spends nothing: a tap right after a move answers [decision] at once. */
  private fun unguarded(s: Scenario, label: String, decision: String) {
    val before = settle()
    tapNow(NUDGE)
    val moved = awaitShot("the rows to move") { it.movedAt != before.movedAt }
    val (x, y) = center(label)
    val downAt = SystemClock.uptimeMillis()
    tapAt(x, y, downAt)
    val (after, events) = awaitEvents(moved.seq) { list -> list.any { it.type == "answer" } }
    s.record("tap", JSONObject().put("movedAt", moved.movedAt).put("downAt", downAt).put("events", JSONArray(events.map { it.json })))
    s.check("tapped within the 500 ms hold", downAt - moved.movedAt < STILL_MS, downAt - moved.movedAt)
    s.check("$decision counted once", after.count(decision) - before.count(decision) == 1, after.json.getJSONObject("counts"))
    s.check("no Confirm event", events.none { it.type in GUARD_EVENTS }, events.map { it.type })
  }

  /** A finger lands on a still Confirm and drags: the list takes the gesture and nothing confirms. */
  private fun dragOff(s: Scenario, label: String) {
    val still = settle()
    val (x, y) = center(label)
    drag(x, y, y + DRAG_PX)
    val (after, events) = awaitEvents(still.seq) { list -> list.any { it.type == "touchCancel" || it.type == "touchEnd" } }
    s.record("drag", JSONObject().put("movedAt", still.movedAt).put("events", JSONArray(events.map { it.json })))
    val start = events.firstOrNull { it.type == "touchStart" }
    val cancel = events.firstOrNull { it.type == "touchCancel" }
    s.check("the touch began on Confirm and would have been taken", start != null && start.json.optBoolean("verdict"), start?.json)
    s.check("the list's drag began", events.any { it.type == "dragBegin" }, events.map { it.type })
    s.check("taking the gesture cancels the touch", start != null && cancel != null && start.n < cancel.n, events.map { it.type })
    s.check("no press, no touchEnd", events.none { it.type == "press" || it.type == "touchEnd" }, events.map { it.type })
    s.check("confirm never counted", after.count("confirm") == still.count("confirm"), after.json.getJSONObject("counts"))
    toEnd()
  }

  /** The accessibility click path on Confirm right after a move: no finger, so it goes through. */
  private fun accessibilityClick(s: Scenario, label: String) {
    val before = settle()
    tapNow(NUDGE)
    val moved = awaitShot("the rows to move") { it.movedAt != before.movedAt }
    val node = node(label) ?: error("$label not on screen")
    val clickAt = SystemClock.uptimeMillis()
    s.check("ACTION_CLICK delivered", node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    val (after, events) = awaitEvents(moved.seq) { list -> list.any { it.type == "answer" } }
    s.record("click", JSONObject().put("movedAt", moved.movedAt).put("clickAt", clickAt).put("events", JSONArray(events.map { it.json })))
    s.check("clicked within the 500 ms hold", clickAt - moved.movedAt < STILL_MS, clickAt - moved.movedAt)
    s.check("no touch reached Confirm", events.none { it.type == "touchStart" || it.type == "touchEnd" }, events.map { it.type })
    s.check("press goes through", events.any { it.type == "press" && it.json.getBoolean("goesThrough") }, events.map { it.json })
    s.check("confirm counted once", after.count("confirm") - before.count("confirm") == 1, after.json.getJSONObject("counts"))
  }

  /**
   * Details open, then folded: a touch on Confirm during the 100 ms fade-out is refused, judged
   * against the fold's tap; the fold's own layout once the fade ends starts the hold again.
   */
  private fun detailsFade(s: Scenario) {
    val folded = settle()
    tapNow(SHOW_DETAILS)
    awaitShot("Details open") { it.details == "open" }
    toEnd()
    // Open Details hold Edit details: it spends nothing and takes a touch right after a move.
    unguarded(s, EDIT_DETAILS, "modify")
    val open = settle()
    val (cx, cy) = center(CONFIRM)
    val (dx, dy) = center(HIDE_DETAILS)
    tapAt(dx, dy, SystemClock.uptimeMillis())
    SystemClock.sleep(FADE_TOUCH_DELAY_MS)
    val downAt = SystemClock.uptimeMillis()
    tapAt(cx, cy, downAt)
    val (after, events) = awaitEvents(open.seq) { list -> list.any { it.json.optBoolean("foldLaidOut") } && list.any { it.type == "touchEnd" } }
    s.record("fade", JSONObject().put("settledMovedAt", open.movedAt).put("downAt", downAt).put("events", JSONArray(events.map { it.json })))
    val fold = events.firstOrNull { it.type == "details" && it.json.getString("state") == "fading" }
    val tapMark = events.lastOrNull { it.type == "card" && fold != null && it.n < fold.n }
    val start = events.firstOrNull { it.type == "touchStart" }
    val laidOut = events.firstOrNull { it.json.optBoolean("foldLaidOut") }
    s.check("fold tapped, then Confirm touched, then the folded card laid out",
      fold != null && start != null && laidOut != null && fold.n < start.n && start.n < laidOut.n, events.map { it.type })
    s.check("the touch landed while the details faded", start?.json?.optString("details") == "fading", start?.json)
    s.check("Details' tap marked a move", tapMark != null && tapMark.getDouble("movedAt") > open.movedAt, tapMark?.json)
    if (start != null && tapMark != null) {
      confirmTap(s, "fade", events, downAt, tapMark.getDouble("movedAt"), taken = false)
      // Against the rows' last move before Details, the same touch would have been taken.
      s.check("the settled rows alone would have taken it", downAt - open.movedAt >= STILL_MS, downAt - open.movedAt)
    }
    s.check("the touch went down after the fold's tap and before the fade ended",
      tapMark != null && laidOut != null && downAt >= tapMark.getDouble("movedAt") && downAt < laidOut.getDouble("movedAt"),
      "tap ${tapMark?.getDouble("movedAt")}, down $downAt, folded ${laidOut?.getDouble("movedAt")}")
    if (tapMark != null && laidOut != null) {
      val fade = laidOut.getDouble("movedAt") - tapMark.getDouble("movedAt")
      s.check("the folded layout came after the 100 ms fade and marked a move", fade >= FADE_OUT_MS, "$fade ms after the tap")
    }
    s.check("confirm never counted", after.count("confirm") == folded.count("confirm"), after.json.getJSONObject("counts"))
    // The hold runs from the folded layout (or a later move), never from Details' tap.
    val judged = edge(s, "after fold T-1", CONFIRM, taken = false) {}
    if (laidOut != null) s.check("hold restarts from the folded layout", judged >= laidOut.getDouble("movedAt"), "$judged vs ${laidOut.getDouble("movedAt")}")
    edge(s, "after fold T", CONFIRM, taken = true) { tapNow(NUDGE) }
  }

  /**
   * The sidebar slides out on the native driver: a touch during the slide reaches nothing, and
   * the hold starts when the conversation takes touches again.
   */
  private fun sidebarReturn(s: Scenario) {
    val before = settle()
    val (cx, cy) = center(CONFIRM)
    tapNow(OPEN_SIDEBAR)
    awaitShot("the sidebar open") { it.sidebar == "open" }
    SystemClock.sleep(SIDEBAR_SETTLE_MS)
    val open = shot()
    tapNow(CLOSE_SIDEBAR)
    SystemClock.sleep(SLIDE_TOUCH_DELAY_MS)
    val downAt = SystemClock.uptimeMillis()
    tapAt(cx, cy, downAt)
    val (after, events) = awaitEvents(open.seq) { list -> list.any { it.type == "sidebar" && it.json.getString("state") == "closed" } }
    s.record("slide", JSONObject().put("downAt", downAt).put("events", JSONArray(events.map { it.json })))
    val closing = events.firstOrNull { it.type == "sidebar" && it.json.getString("state") == "closing" }
    val closed = events.firstOrNull { it.type == "sidebar" && it.json.getString("state") == "closed" }
    s.check("touched during the slide out: down after it began, up before it ended",
      closing != null && closed != null && closing.getDouble("js") <= downAt && downAt + HOLD_MS < closed.getDouble("movedAt"),
      "closing ${closing?.getDouble("js")}, down $downAt, up ${downAt + HOLD_MS}, closed ${closed?.getDouble("movedAt")}")
    s.check("the touch reached nothing", events.none { it.type in GUARD_EVENTS || it.type == "answer" }, events.map { it.type })
    s.check("confirm never counted", after.count("confirm") == before.count("confirm"), after.json.getJSONObject("counts"))
    val judged = edge(s, "after slide T-1", CONFIRM, taken = false) {}
    if (closed != null) s.check("hold starts when the sidebar is gone", judged == closed.getDouble("movedAt"), "$judged vs ${closed.getDouble("movedAt")}")
    edge(s, "after slide T", CONFIRM, taken = true) {
      tapNow(OPEN_SIDEBAR)
      awaitShot("the sidebar open") { it.sidebar == "open" }
      SystemClock.sleep(SIDEBAR_SETTLE_MS)
      tapNow(CLOSE_SIDEBAR)
      awaitShot("the sidebar gone") { it.sidebar == "closed" }
    }
  }

  /** The keyboard resizes the list: that is a move, and the hold holds with the keyboard up. */
  private fun keyboard(s: Scenario) {
    val before = settle()
    tapNow(MESSAGE)
    awaitShot("the keyboard") { it.keyboard }
    val (_, events) = awaitEvents(before.seq) { list -> list.any { it.type == "listResized" } }
    s.check("the keyboard resized the list and marked a move", events.any { it.type == "listResized" && it.getDouble("movedAt") > before.movedAt }, events.map { it.json })
    edge(s, "keyboard T-1", CONFIRM, taken = false) {}
    edge(s, "keyboard T", CONFIRM, taken = true) { tapNow(NUDGE) }
    uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    awaitShot("the keyboard gone") { !it.keyboard }
    settle()
  }

  // ---- The shot -----------------------------------------------------------------------------

  private class Event(val json: JSONObject) {
    val n = json.getInt("n")
    val type: String = json.getString("type")
    fun getDouble(key: String) = json.getDouble(key)
  }

  /** A touch on still rows: the shot it was timed from, the shot after, the events since, the injected times. */
  private data class Timed(val still: Shot, val after: Shot, val events: List<Event>, val touch: JSONObject)

  private class Shot(val json: JSONObject) {
    val movedAt = json.getDouble("movedAt")
    val seq = json.getInt("seq")
    val details: String = json.getString("details")
    val sidebar: String = json.getString("sidebar")
    val keyboard = json.getBoolean("keyboard")
    fun count(decision: String) = json.getJSONObject("counts").getInt(decision)
    /** The events numbered after [after], oldest first; none may have scrolled out of the log. */
    fun since(after: Int): List<Event> {
      val log = json.getJSONArray("log")
      val events = (0 until log.length()).map { Event(log.getJSONObject(it)) }.filter { it.n > after }
      check(events.isEmpty() || events.first().n == after + 1) { "the shot's log dropped events after #$after" }
      return events
    }
  }

  private fun environment() {
    val resolver = targetContext.contentResolver
    val scales = JSONObject()
    for (key in listOf(Settings.Global.ANIMATOR_DURATION_SCALE, Settings.Global.TRANSITION_ANIMATION_SCALE)) {
      scales.put(key, Settings.Global.getFloat(resolver, key, 1f).toDouble())
    }
    val app = targetContext.packageManager.getPackageInfo(targetContext.packageName, 0)
    report.put("device", JSONObject().put("model", Build.MODEL).put("sdk", Build.VERSION.SDK_INT)
      .put("animationScales", scales).put("metro", metro)
      .put("app", "${app.versionName} (${app.longVersionCode})"))
    check(targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
      "The target is not a debug build: install the assembleDebug TakuAgent from build.sh"
    }
    check(metroHostSaved) { "Could not set the app's $DEBUG_HOST_KEY to $metro" }
    // Remove animations would drop the Details fade, which the fade scenario needs.
    check((0 until scales.length()).all { scales.getDouble(scales.names()!!.getString(it)) > 0 }) {
      "Animations are off ($scales): set animator_duration_scale and transition_animation_scale to 1"
    }
    val info = uiAutomation.serviceInfo
    info.flags = info.flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
    uiAutomation.serviceInfo = info
  }

  /** Opens the shot, its JS loaded from the Metro set in onCreate. */
  private fun launch() {
    val url = Uri.parse("taku-agent://components").buildUpon().appendQueryParameter("confirm", variant).build()
    targetContext.startActivity(Intent(Intent.ACTION_VIEW, url).setClassName(targetContext, "${targetContext.packageName}.MainActivity")
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    val first = awaitShot("the shot from Metro", LAUNCH_TIMEOUT_MS) { true }
    check(first.json.getString("variant") == variant) { "the shot opened ${first.json.getString("variant")}" }
    screenshot("launched")
  }

  private fun nodes(): List<AccessibilityNodeInfo> {
    val root = uiAutomation.rootInActiveWindow ?: return emptyList()
    val all = ArrayList<AccessibilityNodeInfo>()
    val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
    while (queue.isNotEmpty()) {
      val node = queue.removeFirst()
      all.add(node)
      for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
    }
    return all
  }

  private fun node(label: String): AccessibilityNodeInfo? = nodes().firstOrNull { it.contentDescription?.toString() == label }

  private fun shotOrNull(): Shot? = nodes().firstNotNullOfOrNull { node ->
    node.contentDescription?.toString()?.takeIf { it.startsWith(PROBE_PREFIX) }?.let { Shot(JSONObject(it)) }
  }

  private fun shot(): Shot = shotOrNull() ?: error("the probe line is not on screen")

  private fun awaitShot(what: String, timeoutMs: Long = WAIT_MS, done: (Shot) -> Boolean): Shot {
    val deadline = SystemClock.uptimeMillis() + timeoutMs
    while (true) {
      shotOrNull()?.let { if (done(it)) return it }
      check(SystemClock.uptimeMillis() < deadline) { "timed out waiting for $what" }
      SystemClock.sleep(POLL_MS)
    }
  }

  private fun awaitEvents(after: Int, done: (List<Event>) -> Boolean): Pair<Shot, List<Event>> {
    var events = emptyList<Event>()
    val shot = awaitShot("events after #$after") { events = it.since(after); done(events) }
    return shot to events
  }

  /** Waits until movedAt has not changed for SETTLE_MS: the rows hold still. */
  private fun settle(): Shot {
    val deadline = SystemClock.uptimeMillis() + WAIT_MS
    var last = shot()
    var since = SystemClock.uptimeMillis()
    while (true) {
      SystemClock.sleep(POLL_MS)
      val now = shot()
      if (now.movedAt != last.movedAt || now.details == "fading" || now.sidebar == "closing") {
        last = now
        since = SystemClock.uptimeMillis()
      } else if (SystemClock.uptimeMillis() - since >= SETTLE_MS) {
        return now
      }
      check(SystemClock.uptimeMillis() < deadline) { "the rows never held still" }
    }
  }

  private fun bounds(label: String): Rect {
    val node = node(label) ?: error("$label not on screen")
    return Rect().also { node.getBoundsInScreen(it) }.also { check(node.isVisibleToUser && it.height() >= MIN_TARGET_PX) { "$label not fully on screen: $it" } }
  }

  private fun center(label: String): Pair<Float, Float> = bounds(label).let { it.exactCenterX() to it.exactCenterY() }

  /** The list's region: between the probe controls and the composer. */
  private fun listRegion(): Rect {
    val top = bounds(NUDGE).bottom
    val bottom = bounds(MESSAGE).top
    return Rect(0, top, bounds(MESSAGE).right, bottom)
  }

  // ---- Input --------------------------------------------------------------------------------

  /** A finger by its pointer id, at a point on screen. */
  private class Finger(val id: Int, val x: Float, val y: Float)

  private fun pointerAction(action: Int, index: Int) = action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

  /** One touchscreen event carrying the [fingers] down at [at]; the gesture began at [downAt]. */
  private fun inject(action: Int, downAt: Long, at: Long, vararg fingers: Finger) {
    check(at >= lastEventTime) { "event times must only rise: $at after $lastEventTime" }
    val properties = fingers.map { finger ->
      MotionEvent.PointerProperties().apply { id = finger.id; toolType = MotionEvent.TOOL_TYPE_FINGER }
    }.toTypedArray()
    val coords = fingers.map { finger ->
      MotionEvent.PointerCoords().apply { x = finger.x; y = finger.y; pressure = 1f; size = 1f }
    }.toTypedArray()
    val event = MotionEvent.obtain(downAt, at, action, fingers.size, properties, coords, 0, 0, 1f, 1f, 0, 0,
      InputDevice.SOURCE_TOUCHSCREEN, 0)
    try {
      check(uiAutomation.injectInputEvent(event, true)) { "injection refused: $event" }
    } finally {
      event.recycle()
    }
    lastEventTime = at
  }

  /** One finger down at [downAt] and up HOLD_MS later; both times are past before either is injected. */
  private fun tapAt(x: Float, y: Float, downAt: Long) {
    val upAt = downAt + HOLD_MS
    while (SystemClock.uptimeMillis() < upAt) SystemClock.sleep(1)
    val finger = Finger(0, x, y)
    inject(MotionEvent.ACTION_DOWN, downAt, downAt, finger)
    inject(MotionEvent.ACTION_UP, downAt, upAt, finger)
  }

  private fun tapNow(label: String) {
    val (x, y) = center(label)
    tapAt(x, y, maxOf(SystemClock.uptimeMillis(), lastEventTime + 1))
  }

  /** A finger drags from [fromY] to [toY], then holds still before lifting, so nothing flings. */
  private fun drag(x: Float, fromY: Float, toY: Float) {
    val downAt = maxOf(SystemClock.uptimeMillis(), lastEventTime + 1)
    inject(MotionEvent.ACTION_DOWN, downAt, downAt, Finger(0, x, fromY))
    for (step in 1..DRAG_STEPS) {
      SystemClock.sleep(FRAME_MS)
      inject(MotionEvent.ACTION_MOVE, downAt, SystemClock.uptimeMillis(), Finger(0, x, fromY + (toY - fromY) * step / DRAG_STEPS))
    }
    repeat(DRAG_HOLD_FRAMES) {
      SystemClock.sleep(FRAME_MS)
      inject(MotionEvent.ACTION_MOVE, downAt, SystemClock.uptimeMillis(), Finger(0, x, toY))
    }
    inject(MotionEvent.ACTION_UP, downAt, SystemClock.uptimeMillis(), Finger(0, x, toY))
  }

  /** Drags the list to its end, where it follows again, and waits until it holds still. */
  private fun toEnd() {
    repeat(TO_END_DRAGS) {
      val region = listRegion()
      drag(region.exactCenterX() / 2, region.top + region.height() * 0.45f, region.top + region.height() * 0.05f)
    }
    settle()
  }

  // ---- Report -------------------------------------------------------------------------------

  private class Scenario(name: String) {
    val json: JSONObject = JSONObject().put("name", name)
    private val checks = JSONArray()
    private val notes = JSONArray()
    var passed = true
      private set
    fun check(what: String, ok: Boolean, detail: Any? = null) {
      checks.put(JSONObject().put("check", what).put("ok", ok).put("detail", detail?.toString() ?: JSONObject.NULL))
      if (!ok) passed = false
    }
    fun record(key: String, value: JSONObject) { json.put(key, value) }
    fun note(text: String) { notes.put(text) }
    fun done(): JSONObject = json.put("passed", passed).put("checks", checks).put("notes", notes)
  }

  private fun scenario(name: String, body: (Scenario) -> Unit) {
    val s = Scenario(name)
    try {
      body(s)
    } catch (error: Throwable) {
      s.check("ran to the end", false, error.toString())
    }
    scenarios.put(s.done())
    screenshot(name)
  }

  private fun screenshot(name: String) {
    uiAutomation.takeScreenshot()?.let { bitmap ->
      File(folder, "$variant-$runId-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
      bitmap.recycle()
    }
  }

  private companion object {
    const val PROBE_PREFIX = "{\"probe\":\"confirm-touch\""
    const val NUDGE = "Probe: nudge"
    const val OPEN_SIDEBAR = "Probe: open sidebar"
    const val CLOSE_SIDEBAR = "Probe: close sidebar"
    const val MESSAGE = "Probe: message"
    const val CONFIRM = "Confirm"
    const val CANCEL = "Cancel"
    const val SHOW_DETAILS = "Show details"
    const val HIDE_DETAILS = "Hide details"
    const val EDIT_DETAILS = "Edit details"
    const val BATCH_CONFIRM = "Confirm up to 216 credits"
    const val NOT_NOW = "Not now"
    val GUARD_EVENTS = setOf("touchStart", "press", "touchEnd", "touchCancel")

    /** CONFIRM_STILL_MS and DETAILS_FADE.outMs in src/model/serviceConfirm.ts and src/chat/detailsFold.ts. */
    const val STILL_MS = 500.0
    const val FADE_OUT_MS = 100.0
    const val HOLD_MS = 40L
    const val SETTLE_MS = 700L
    const val POLL_MS = 60L
    const val WAIT_MS = 15_000L
    const val LAUNCH_TIMEOUT_MS = 240_000L
    const val DEBUG_HOST_KEY = "debug_http_host"
    const val FADE_TOUCH_DELAY_MS = 20L
    const val SLIDE_TOUCH_DELAY_MS = 60L
    const val SIDEBAR_SETTLE_MS = 500L
    const val FRAME_MS = 16L
    const val DRAG_STEPS = 16
    const val DRAG_HOLD_FRAMES = 8
    const val DRAG_PX = 240f
    const val TO_END_DRAGS = 3
    const val MIN_TARGET_PX = 40
  }
}
