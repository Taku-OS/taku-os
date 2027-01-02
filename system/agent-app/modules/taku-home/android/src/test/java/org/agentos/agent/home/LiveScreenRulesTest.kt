package org.agentos.agent.home

import android.accessibilityservice.AccessibilityService
import android.os.SystemClock
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.agentos.agent.home.assistant.LiveAppName
import org.agentos.agent.home.assistant.LiveInkBoard
import org.agentos.agent.home.assistant.LiveInkMark
import org.agentos.agent.home.assistant.LiveScreenActions
import org.agentos.agent.home.assistant.LiveScreenAim
import org.agentos.agent.home.assistant.LiveScreenGuard
import org.agentos.agent.home.assistant.LiveScreenMove
import org.agentos.agent.home.assistant.LiveScreenPort
import org.agentos.agent.home.assistant.LiveScreenRequest
import org.agentos.agent.home.assistant.ScreenArea
import org.agentos.agent.home.assistant.ScreenKeyboard
import org.agentos.agent.home.assistant.ScreenStroke
import org.agentos.agent.home.assistant.TakuLiveScreenService
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a Live model may do on the screen, and when what it saw no longer holds. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class LiveScreenRulesTest {
  private var launcher = false
  private val guard = LiveScreenGuard("org.agentos.agent") { launcher }
  private val place = listOf(100 to 100)

  private fun inFront(window: Int, pkg: String?, at: Long = 1_000) { guard.opened(window, pkg); guard.focus(window, at) }

  @Test fun onlyAnAppThatIsKnownAndNotTheUsersOwnMayBeOperated() {
    assertEquals(LiveScreenGuard.UNKNOWN_WINDOW, guard.front())
    guard.focus(1, 1_000)
    assertEquals("nobody said whose window this is", LiveScreenGuard.UNKNOWN_WINDOW, guard.front())
    inFront(2, "com.example.shop")
    assertNull(guard.front())
    for ((index, pkg) in listOf("com.android.systemui", "android", "com.google.android.permissioncontroller", "com.android.packageinstaller",
      "com.android.credentialmanager", "com.google.android.gms", "com.android.settings.permissioncontroller").withIndex()) {
      inFront(10 + index, pkg)
      assertEquals(pkg, LiveScreenGuard.PROTECTED_WINDOW, guard.front())
    }
    inFront(20, null)
    assertEquals(LiveScreenGuard.UNKNOWN_WINDOW, guard.front())
    inFront(21, "org.agentos.agent")
    assertEquals("the model could approve its own requests", LiveScreenGuard.PROTECTED_WINDOW, guard.front())
    launcher = true
    assertNull(guard.front())
  }

  /** Why a step aimed at a place, or with null at the phone, may not land; it arrived just now unless [aim] says when. */
  private fun stale(seenAt: Long, at: List<Pair<Int, Int>>?, aim: LiveScreenAim = guard.aim) = guard.stale(aim, seenAt, at)

  /** Why [aim]'s text may not be typed now. */
  private fun typing(seenAt: Long, aim: LiveScreenAim) = guard.stale(aim, seenAt, typed = true) ?: guard.typing(aim, seenAt)

  /** The model taps; [area] is where the field that has the input lies. */
  private fun tap(at: Long, area: ScreenArea? = null) { guard.leads(100 to 100, at, area); guard.led(at + 50) }

  @Test fun aStepNeedsThePictureItWasDecidedOn() {
    inFront(1, "com.example.shop", 1_000)
    assertNull(stale(2_000, place))
    for (at in listOf(place, null)) assertEquals("nobody can say when the picture was taken", LiveScreenActions.SCREEN_CHANGED, stale(0, at))
    val before = guard.aim
    inFront(2, "com.example.shop", 3_000)
    for (at in listOf(place, null)) assertEquals("not even Back is meant for another window", LiveScreenActions.SCREEN_CHANGED, stale(2_000, at))
    assertNull(stale(4_000, place))
    assertEquals("it arrived for the old window", LiveScreenActions.SCREEN_CHANGED, stale(4_000, place, before))
    guard.redrawn(5_000)
    assertEquals(LiveScreenActions.SCREEN_CHANGED, stale(4_000, place))
    assertFalse("the first size is no change", guard.resized(1080, 2400, 5_500))
    assertTrue(guard.resized(2400, 1080, 6_000))
    assertEquals(LiveScreenActions.SCREEN_CHANGED, stale(5_500, null))
    guard.touched(7_000)
    assertEquals(LiveScreenActions.TAKEN_OVER, stale(6_500, place))
    assertEquals(LiveScreenActions.TAKEN_OVER, stale(6_500, null))
    assertNull(stale(8_000, place))
  }

  @Test fun aScrollSpoilsOnlyThePlacesItMoved() {
    inFront(1, "com.example.shop", 1_000)
    val area = guard.scrolled(3_000)
    assertEquals("not yet known where", LiveScreenActions.SCREEN_CHANGED, stale(2_000, place))
    area(ScreenArea(0, 500, 1080, 2000))
    assertNull(stale(2_000, place))
    assertEquals(LiveScreenActions.SCREEN_CHANGED, stale(2_000, listOf(100 to 100, 100 to 600)))
    assertNull(stale(4_000, listOf(100 to 600)))
  }

  @Test fun whatIsTypedMayFollowIntoThePageItsOwnTapOpened() {
    inFront(1, "com.example.shop", 1_000)
    val aim = guard.aim
    tap(3_000)
    assertTrue("the field is still on its way", guard.fieldComing(2_000, 3_100))
    guard.focus(2, 3_050)
    assertTrue("nobody has said yet whose window it is", guard.mayFollow(aim, 2_000))
    assertEquals(LiveScreenActions.SCREEN_CHANGED, typing(2_000, aim))
    guard.opened(2, "com.example.shop")
    // Opening a window is announced twice, once for the focus and once for the page.
    guard.redrawn(3_120)
    assertEquals("its field has no input yet", LiveScreenGuard.NO_FIELD, typing(2_000, aim))
    guard.fieldStarted("com.example.shop", 3_200)
    assertFalse(guard.fieldComing(2_000, 3_210))
    assertNull("tap a search box, type, then press Enter", typing(2_000, aim))
    for (at in listOf(place, null)) assertEquals("everything else belongs to the old page", LiveScreenActions.SCREEN_CHANGED, stale(2_000, at, aim))
    guard.fieldStarted("com.example.shop", 3_400)
    assertEquals("the app went on to another field", LiveScreenActions.SCREEN_CHANGED, typing(2_000, aim))
  }

  @Test fun aWindowSoonAfterAStepIsNotForThatReasonTheSteps() {
    fun afterTap(happens: () -> Unit): String? {
      inFront(1, "com.example.chat", 1_000)
      guard.fieldStarted("com.example.chat", 1_100)
      val aim = guard.aim
      tap(3_000)
      happens()
      guard.fieldStarted(guard.owner, 3_300)
      assertFalse(guard.mayFollow(aim, 2_000) && typing(2_000, aim) == null)
      return typing(2_000, aim)
    }
    assertEquals("another app came in front", LiveScreenActions.SCREEN_CHANGED, afterTap { inFront(2, "com.example.bank", 3_100) })
    assertEquals("a second window of the app", LiveScreenActions.SCREEN_CHANGED, afterTap { inFront(3, "com.example.chat", 3_100); inFront(4, "com.example.chat", 3_200) })
    assertEquals("much later", LiveScreenActions.SCREEN_CHANGED, afterTap { inFront(5, "com.example.chat", 9_000) })
    assertEquals("Back or an app opened since", LiveScreenActions.SCREEN_CHANGED, afterTap { guard.leadsNowhere(); inFront(7, "com.example.chat", 3_100) })
    assertEquals("the user's own touch", LiveScreenActions.TAKEN_OVER, afterTap { guard.touched(3_060); inFront(6, "com.example.chat", 3_100) })
    assertEquals("the input of another app", LiveScreenActions.SCREEN_CHANGED, run {
      inFront(8, "com.example.chat", 10_000); val aim = guard.aim
      tap(12_000); inFront(9, "com.example.chat", 12_100); guard.fieldStarted("com.example.bank", 12_200)
      typing(11_000, aim)
    })
  }

  @Test fun textGoesOnlyIntoTheFieldTheModelMeant() {
    inFront(1, "com.example.chat", 1_000)
    assertEquals(LiveScreenGuard.NO_FIELD, typing(2_000, guard.aim))
    guard.fieldStarted("com.example.chat", 1_500)
    val aim = guard.aim
    assertNull("the field in the picture", typing(2_000, aim))
    guard.fieldStarted("com.example.chat", 2_500)
    assertEquals("the app moved the input while the text waited", LiveScreenActions.SCREEN_CHANGED, typing(2_000, aim))
    assertEquals("nor has the model seen it there", LiveScreenActions.SCREEN_CHANGED, typing(2_000, guard.aim))
    assertNull(typing(3_000, guard.aim))

    // A tap without a new field: into the one that has the input, or beside it.
    tap(4_000, ScreenArea(0, 0, 500, 200))
    assertTrue(guard.fieldComing(3_000, 4_200))
    assertFalse(guard.fieldComing(3_000, 4_500))
    assertNull(typing(3_000, guard.aim))
    for (area in listOf(ScreenArea(0, 300, 500, 500), null)) {
      tap(4_000, area)
      assertEquals(LiveScreenActions.SCREEN_CHANGED, typing(3_000, guard.aim))
    }
    guard.fieldStarted("com.example.chat", 4_600)
    assertNull(typing(3_000, guard.aim))
    // Tab goes on to the next field, and only then.
    guard.leads(null, 5_000); guard.led(5_000)
    assertEquals(LiveScreenActions.SCREEN_CHANGED, typing(3_000, guard.aim))
    guard.fieldStarted("com.example.chat", 5_050)
    assertNull(typing(3_000, guard.aim))
    guard.redrawn(5_100)
    assertEquals("a key opens no page for what follows", LiveScreenActions.SCREEN_CHANGED, typing(3_000, guard.aim))
  }

  @Test fun theFirstFieldAfterATapIsTheOnlyOneItIsFor() {
    val own = "com.example.chat"
    inFront(1, own, 1_000)
    // The app moves the input from A to B after the tap, before anything was typed.
    tap(3_000)
    guard.fieldStarted(own, 3_100)
    val aim = guard.aim
    assertNull("A", typing(2_000, aim))
    guard.fieldStarted(own, 3_200)
    for (meant in listOf(aim, guard.aim)) assertEquals("B, though it is newer than the tap", LiveScreenActions.SCREEN_CHANGED, typing(2_000, meant))
    guard.fieldEnded()
    assertEquals(LiveScreenGuard.NO_FIELD, typing(2_000, aim))
    guard.fieldStarted(own, 3_300)
    assertEquals("what was withdrawn does not come back", LiveScreenActions.SCREEN_CHANGED, typing(2_000, aim))
    assertNull("until the model has seen where the input is", typing(4_000, guard.aim))

    // The tap was into A, which had the input already.
    tap(5_000, ScreenArea(0, 0, 500, 200))
    assertNull(typing(4_500, guard.aim))
    guard.fieldStarted(own, 5_100)
    assertEquals(LiveScreenActions.SCREEN_CHANGED, typing(4_500, guard.aim))

    // Another app's field is not what the tap led to, and does not take its place.
    tap(7_000)
    guard.fieldStarted("com.example.bank", 7_100)
    assertEquals(LiveScreenActions.SCREEN_CHANGED, typing(6_000, guard.aim))
    guard.fieldStarted(own, 7_200)
    assertNull(typing(6_000, guard.aim))
  }

  /** The steps of a call whose screen types [text] one character at a time; [during] happens after each of them. */
  private fun typed(text: String, deadline: Long, permitted: () -> Boolean = { true }, during: (String, LiveScreenActions) -> Unit): Pair<String, String?> = runBlocking {
    val field = StringBuilder()
    var outcome: String? = null
    lateinit var steps: LiveScreenActions
    val screen = object : LiveScreenPort {
      override val available = true
      override fun blocked(): String? = null
      override fun watch(watcher: LiveScreenPort.Watcher?) = Unit
      override fun aim() = LiveScreenAim(1, "com.example.shell", 1)
      override fun follows(request: LiveScreenRequest, aim: LiveScreenAim) = false
      override suspend fun perform(request: LiveScreenRequest, aim: LiveScreenAim, barred: () -> String?) =
        ScreenKeyboard.typeEach(request.args.getString("text"), barred) { field.append(it); during(field.toString(), steps) }
      override fun clearMarks() = Unit
    }
    coroutineScope {
      steps = LiveScreenActions(this, screen, permitted) { _, problem -> outcome = problem }
      steps.offer(LiveScreenRequest("t", "text", JSONObject().put("text", text), 1, deadline))
    }
    field.toString() to outcome
  }

  @Test fun aTextOfManyStepsEndsWhereItIsOverdueOrWithdrawn() {
    val now = SystemClock.elapsedRealtime()
    assertEquals("ab\uD83D\uDE00" to null, typed("ab\uD83D\uDE00", now + 1_000) { _, _ -> })
    assertEquals("abc" to LiveScreenActions.EXPIRED, typed("abcdef", now + 1_000) { done, _ -> if (done == "abc") SystemClock.setCurrentTimeMillis(now + 1_000) })
    val later = SystemClock.elapsedRealtime() + 1_000
    var allowed = true
    assertEquals("ab" to LiveScreenActions.NOT_SHARED, typed("abcdef", later, { allowed }) { done, _ -> if (done == "ab") allowed = false })
    assertEquals("the permission is another one by the next character", "ab" to LiveScreenActions.TAKEN_OVER,
      typed("abcdef", later) { done, steps -> if (done == "ab") steps.revoke(LiveScreenActions.TAKEN_OVER) })
  }

  @Test fun aWindowIsAskedAboutAgainOnlyWhileTheStepStillStands() = runBlocking {
    val tooSoon = AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
    suspend fun secured(vararg answers: Int?, refusal: () -> String? = { null }): Pair<String?, Int> {
      var asked = 0
      return TakuLiveScreenService.secured(refusal) { answers[asked++] } to asked
    }
    assertEquals(null to 1, secured(0))
    assertEquals(LiveScreenGuard.SECURE_WINDOW to 2, secured(tooSoon, AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW))
    assertEquals(null to 2, secured(tooSoon, 0))
    assertTrue(secured(tooSoon, tooSoon).first != null && secured(null).first != null)
    for (reason in listOf(LiveScreenActions.EXPIRED, LiveScreenActions.NOT_SHARED)) assertEquals(reason to 1, secured(tooSoon, 0) { reason })
  }

  private fun args(vararg fields: Pair<String, Any>) = JSONObject(mapOf("width" to 540, "height" to 1200, *fields))
  private fun parse(action: String, vararg fields: Pair<String, Any>) = LiveScreenMove.parse(action, args(*fields), 1080, 2400)
  private fun refused(action: String, vararg fields: Pair<String, Any>) =
    assertTrue("$action ${fields.toList()}", runCatching { parse(action, *fields) }.exceptionOrNull() is IllegalArgumentException)

  @Test fun placesOfThePictureLandOnTheDisplay() {
    val tap = parse("tap", "x" to 10, "y" to 20, "count" to 2) as LiveScreenMove.Touch
    assertEquals(listOf(21 to 41), tap.at)
    assertEquals(21 to 41, tap.tapped)
    assertEquals(2, tap.strokes.size)
    assertEquals(ScreenStroke(1, 1, 1079, 2399, 0, 300), (parse("swipe", "x" to 0, "y" to 0, "toX" to 539, "toY" to 1199) as LiveScreenMove.Touch).strokes.single())
    assertNull("a swipe gives no field the input", (parse("swipe", "x" to 0, "y" to 0, "toX" to 539, "toY" to 1199) as LiveScreenMove.Touch).tapped)
    val zoom = (parse("zoom", "x" to 270, "y" to 600, "in" to true) as LiveScreenMove.Touch).strokes
    assertTrue(zoom.size == 2 && zoom.all { (x, y, toX, toY) -> x in 0..1079 && toX in 0..1079 && y in 0..2399 && toY in 0..2399 })
    refused("tap", "x" to 540, "y" to 20)
    refused("tap", "x" to 10)
    refused("tap", "x" to 10, "y" to 20, "count" to 9)
    refused("zoom", "x" to 0, "y" to 0, "in" to true)
    refused("text", "text" to "")
    refused("key", "key" to "power")
    refused("edit", "edit" to "format")
    refused("install", "app" to "x")
    assertEquals(LiveScreenMove.Key("c", ctrl = true, shift = false), parse("key", "key" to "c", "ctrl" to true))
    assertEquals(LiveScreenMove.OpenApp("Maps"), parse("open_app", "app" to "Maps"))
  }

  @Test fun inkIsDrawnErasedWholeAndBounded() {
    val board = LiveInkBoard()
    fun draw(x: Int, erase: Boolean = false) = board.apply(parse("draw", "points" to JSONArray().put(JSONArray(listOf(x, 100))), "size" to 4, "erase" to erase) as LiveScreenMove.Draw)
    draw(10); draw(200)
    assertEquals(listOf(20f, 400f), board.marks.map { it.points.single().first })
    draw(11, erase = true)
    assertEquals(400f, board.marks.single().points.single().first)
    repeat(200) { draw(it) }
    assertEquals(64, board.marks.size)
    board.clear()
    assertEquals(emptyList<LiveInkMark>(), board.marks)
    refused("draw", "points" to JSONArray())
  }

  @Test fun anAppIsOpenedOnlyWhenItIsTheOneMeant() {
    val apps = listOf(LiveAppName("a", "com.maps", "Maps"), LiveAppName("b", "com.maps.go", "Maps Go"), LiveAppName("c", "com.cafe", "Café Finder"),
      LiveAppName("d", "com.notes.one", "Notes"), LiveAppName("e", "com.notes.two", "Notes"))
    fun find(name: String) = LiveAppName.find(name, apps).map { it.key }
    assertEquals(listOf("a"), find("maps"))
    assertEquals(listOf("b"), find("com.maps.go"))
    assertEquals(listOf("c"), find("cafe"))
    assertEquals(listOf("d", "e"), find("Notes"))
    assertEquals(emptyList<String>(), find("bank"))
    assertEquals(emptyList<String>(), find("!!"))
    assertTrue(LiveAppName.unclear("Notes", LiveAppName.find("Notes", apps)).contains("com.notes.two"))
  }

  @Test fun passwordFieldsAreKnownByTheirInputType() {
    val text = android.text.InputType.TYPE_CLASS_TEXT
    for (type in listOf(text or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD, text or android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
      text or android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD, android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD))
      assertTrue(ScreenKeyboard.isPassword(type))
    assertFalse(ScreenKeyboard.isPassword(text or android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS))
    assertEquals(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH, ScreenKeyboard.enterAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH))
    assertNull(ScreenKeyboard.enterAction(android.view.inputmethod.EditorInfo.IME_ACTION_SEND or android.view.inputmethod.EditorInfo.IME_FLAG_NO_ENTER_ACTION))
  }
}
