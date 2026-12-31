package org.agentos.agent.home

import org.agentos.agent.home.assistant.LiveAppName
import org.agentos.agent.home.assistant.LiveInkBoard
import org.agentos.agent.home.assistant.LiveInkMark
import org.agentos.agent.home.assistant.LiveScreenActions
import org.agentos.agent.home.assistant.LiveScreenGuard
import org.agentos.agent.home.assistant.LiveScreenMove
import org.agentos.agent.home.assistant.ScreenArea
import org.agentos.agent.home.assistant.ScreenKeyboard
import org.agentos.agent.home.assistant.ScreenStroke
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

  @Test fun aStepNeedsThePictureItWasDecidedOn() {
    inFront(1, "com.example.shop", 1_000)
    assertEquals("no picture yet", LiveScreenActions.SCREEN_CHANGED, guard.stale(0, place))
    assertNull(guard.stale(2_000, place))
    guard.focus(2, 3_000)
    assertEquals(LiveScreenActions.SCREEN_CHANGED, guard.stale(2_000, place))
    assertNull(guard.stale(4_000, place))
    guard.redrawn(5_000)
    assertEquals(LiveScreenActions.SCREEN_CHANGED, guard.stale(4_000, place))
    assertFalse("the first size is no change", guard.resized(1080, 2400, 5_500))
    assertTrue(guard.resized(2400, 1080, 6_000))
    assertEquals(LiveScreenActions.SCREEN_CHANGED, guard.stale(5_500, null))
    guard.touched(7_000)
    assertEquals(LiveScreenActions.TAKEN_OVER, guard.stale(6_500, place))
    assertEquals(LiveScreenActions.TAKEN_OVER, guard.stale(6_500, null))
    assertNull(guard.stale(8_000, place))
  }

  @Test fun aScrollSpoilsOnlyThePlacesItMoved() {
    inFront(1, "com.example.shop", 1_000)
    val area = guard.scrolled(3_000)
    assertEquals("not yet known where", LiveScreenActions.SCREEN_CHANGED, guard.stale(2_000, place))
    area(ScreenArea(0, 500, 1080, 2000))
    assertNull(guard.stale(2_000, place))
    assertEquals(LiveScreenActions.SCREEN_CHANGED, guard.stale(2_000, listOf(100 to 100, 100 to 600)))
    assertNull(guard.stale(4_000, listOf(100 to 600)))
  }

  @Test fun whatIsTypedMayFollowIntoTheWindowItsOwnTapOpened() {
    inFront(1, "com.example.shop", 1_000)
    guard.stepBegins(3_000)
    guard.focus(2, 3_050)
    guard.stepEnded(3_100)
    assertNull("tap a search box, then type", guard.stale(2_000, null))
    guard.stepBegins(3_200); guard.stepEnded(3_300)
    assertNull("then press Enter", guard.stale(2_000, null))
    assertEquals("places of the old window are gone", LiveScreenActions.SCREEN_CHANGED, guard.stale(2_000, place))
    guard.focus(3, 9_000)
    assertEquals("a window nobody asked for", LiveScreenActions.SCREEN_CHANGED, guard.stale(2_000, null))
  }

  private fun args(vararg fields: Pair<String, Any>) = JSONObject(mapOf("width" to 540, "height" to 1200, *fields))
  private fun parse(action: String, vararg fields: Pair<String, Any>) = LiveScreenMove.parse(action, args(*fields), 1080, 2400)
  private fun refused(action: String, vararg fields: Pair<String, Any>) =
    assertTrue("$action ${fields.toList()}", runCatching { parse(action, *fields) }.exceptionOrNull() is IllegalArgumentException)

  @Test fun placesOfThePictureLandOnTheDisplay() {
    val tap = parse("tap", "x" to 10, "y" to 20, "count" to 2) as LiveScreenMove.Touch
    assertEquals(listOf(21 to 41), tap.at)
    assertEquals(2, tap.strokes.size)
    assertEquals(ScreenStroke(1, 1, 1079, 2399, 0, 300), (parse("swipe", "x" to 0, "y" to 0, "toX" to 539, "toY" to 1199) as LiveScreenMove.Touch).strokes.single())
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
