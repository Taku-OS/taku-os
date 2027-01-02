package org.agentos.agent.home.ui

import android.os.Looper
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntSize
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.shared.nsh.NshGenUiHostView
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import kotlin.math.abs
import androidx.compose.ui.geometry.Rect as ComposeRect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull

/** Where the rows of the Feed stand, frame by frame. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "w412dp-h1600dp")
class FeedPageTest {
  private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private val scope = MainScope()
  private val repo = FeedRepository(activity.get(), emptyList()) { JSONObject("""{"cards":[]}""") }
  private val controller = HomeController(activity.get(), repo, ReactCardPool(activity.get()), scope)
  private val density = activity.get().resources.displayMetrics.density
  private var onScreen by mutableStateOf(true)
  private val feedList = LazyListState()
  private var scrim = 0f
  private val rows = SharpRows()

  private fun publish(id: String, rank: Double, surface: String = "card") = repo.publishCard(JSONObject("""
    {"schema":"taku.feed-card/1","id":"$id","rank":$rank,"source":{"id":"agent","app":"Notes"},"summary":"$id",
     "layout":{"span":"full","surface":"$surface"},"pin":{"label":"$id","icon":{"kind":"pixel","glyph":"chat"}},
     "ui":{"catalog":"taku-nsh-1","project":{"projectId":"taku.$id","projectRevision":1,"artifactKey":"key"}}}
  """), FeedOrigin.GUI)

  private fun views(view: View): List<View> =
    listOf(view) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } } ?: emptyList())

  private fun frame() {
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
    // Compose lays out while drawing when its own size stays, and Robolectric does not draw.
    views(activity.get().window.decorView).filterIsInstance<RootForTest>().forEach { it.measureAndLayoutForTest() }
  }
  private fun nodes() = views(activity.get().window.decorView).filterIsInstance<RootForTest>()
    .flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }
  private fun hosts() = views(activity.get().window.decorView).filterIsInstance<NshGenUiHostView>().toSet()
  private fun top(id: String) = controller.bounds(id)!!.top / density
  private fun gap(above: String, below: String) = (controller.bounds(below)!!.top - controller.bounds(above)!!.bottom) / density

  @Before fun showTwoCards() {
    ShadowChoreographer.setPaused(true)
    ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    publish("a", 2.0)
    publish("b", 1.0)
    activity.get().setContent {
      TakuTheme {
        CompositionLocalProvider(LocalPageOnScreen provides onScreen, LocalSharpRows provides rows) {
          FeedPage(repo.state.collectAsState().value, controller, null, feedList, 0.dp, 0.dp)
          CardMenu(controller, null, menuScrim(controller).value.also { scrim = it }, STATUS_BAR * density)
        }
      }
    }
    repeat(40) { frame() }
  }

  @After fun close() {
    repeat(40) { frame() }
    activity.pause().stop().destroy()
    scope.cancel()
    frame()
    ShadowChoreographer.setPaused(false)
  }

  @Test fun theCardBelowKeepsItsDistanceWhileOneGrowsAndShrinks() {
    for (height in listOf(420f, 160f)) {
      val before = top("b")
      repo.setHeight("a", height)
      val tops = List(30) { frame(); assertEquals(16f, gap("a", "b"), 1f); top("b") }
      assertTrue("it takes a moment", tops.any { it != before && it != tops.last() })
      assertEquals(height - (tops.last() - top("a") - 16f - 24f), 0f, 1f)
    }
  }

  @Test fun aNewCardMakesRoomForItselfWithASmallStepTooFar() {
    val before = top("a")
    publish("new", 3.0)
    val tops = List(30) { frame(); assertEquals(16f, gap("a", "b"), 1f); top("a") }
    assertTrue("from where it was", tops.first() - before < 60f)
    assertEquals(16f, gap("new", "a"), 1f)
    assertEquals("past its place and back", 2f, tops.max() - tops.last(), 1f)
  }

  /**
   * Under the status bar and behind the entry at the bottom Home draws the page again from what its window has of it,
   * blurred. A card's own layer is not in the window: it ends at those rows, and its picture goes on from there.
   */
  @Test fun aCardEndsWhereHomeDrawsOverThePage() {
    val root = views(activity.get().window.decorView).first { it is RootForTest }
    val host = hosts().minBy { IntArray(2).also(it::getLocationInWindow)[1] }
    val top = IntArray(2).also(host::getLocationInWindow)[1] - IntArray(2).also(root::getLocationInWindow)[1]
    fun part(): Rect? { repeat(3) { frame() }; return host.visiblePart }
    assertNull("nothing is drawn over it", part())

    rows.top = top + 40f
    assertEquals(Rect(0, 40, host.width, host.height), part())
    rows.bottom = root.height - (top + 100f)
    assertEquals("between the two", Rect(0, 40, host.width, 100), part())
    rows.top = top + host.height + 10f
    assertTrue("all of it is under the blur", part()!!.isEmpty)
    rows.top = 0f
    rows.bottom = 0f
    assertNull(part())
  }

  /** Its surface would show through the holes of the cards below, which look empty then. */
  @Test fun aNewCardIsNeverSeenBeyondTheRoomItHasAndTheOthersStayAsTheyAre() {
    val there = hosts()
    val padding = 12 * density
    publish("new", 3.0)
    val seen = List(30) {
      frame()
      assertTrue("the cards below are the same views", hosts().containsAll(there))
      val host = (hosts() - there).singleOrNull() ?: return@List null
      val frame = nodes().first { it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("Notes: new") }.boundsInRoot
      assertTrue("$frame", frame.isEmpty || frame.bottom <= controller.bounds("a")!!.top)
      assertTrue("its surface waits for all of its room", host.concealed || gap("new", "a") == 16f && host.visiblePart == null)
      val part = host.visiblePart ?: Rect(0, 0, host.width, host.height)
      assertTrue("$part in $frame", part.isEmpty || part.bottom + padding <= frame.height + 1f)
      part.height()
    }.filterNotNull()
    assertTrue("$seen", seen.first() < 60 * density && seen.zipWithNext().all { (one, next) -> next >= one - 1 })
    assertEquals("and then all of it", 280 * density, seen.last().toFloat(), 1f)
    assertTrue(hosts().all { it.visiblePart == null && !it.concealed })
  }

  @Test fun aCardOnItsWayToAnotherHeightIsSeenAsFarAsItsFrameHasCome() {
    val shell = 24 * density
    for (height in listOf(420f, 160f)) {
      repo.setHeight("a", height)
      val seen = List(30) {
        frame()
        val host = hosts().single { it.height > 0 && abs(it.height - height * density) <= 1f }
        val part = host.visiblePart ?: Rect(0, 0, host.width, host.height)
        assertEquals(minOf(controller.bounds("a")!!.height - shell, height * density), part.height().toFloat(), 1f)
        part.height()
      }
      assertEquals(height * density, seen.last().toFloat(), 1f)
      if (height == 420f) assertTrue("cut off on the way: $seen", seen.any { it < seen.last() - 1 })
    }
  }

  /** A surface is not blurred with the page, and shows through the buttons of the menu. */
  @Test fun onlyTheCardOfTheMenuIsSeenWhileItIsOpen() {
    repo.setHeight("a", 420f)
    repo.setHeight("b", 160f)
    publish("c", 0.0)
    repo.pin("c", FeedOrigin.GUI, 0)
    repeat(30) { frame() }
    val there = hosts()
    fun host(dp: Int) = there.single { abs(it.height - dp * density) <= 1f }
    val (a, b) = host(420) to host(160)
    fun concealed() = a.concealed to b.concealed
    assertEquals(false to false, concealed())

    controller.openMenu("a")
    frame()
    assertEquals("the card above the scrim, and the one below it", false to true, concealed())
    controller.openMenu("b")
    frame()
    assertEquals(true to false, concealed())
    assertTrue("the page is without the card above it", controller.isLifted("b") && !controller.isLifted("a"))
    repeat(30) { frame() }
    backOnceNothingIsLeft(true to false, ::concealed)
    assertTrue("and has it again", !controller.isLifted("b"))

    controller.openMenu("c", fromPin = true)
    frame()
    assertEquals("a pinned card is opened over all of them", true to true, concealed())
    repeat(30) { frame() }
    backOnceNothingIsLeft(true to true, ::concealed)
    assertEquals("none of them was mounted again", there, hosts())
  }

  /** Closes the menu: what it had in the background stays out of sight as long as the page is blurred at all. */
  private fun backOnceNothingIsLeft(behind: Pair<Boolean, Boolean>, concealed: () -> Pair<Boolean, Boolean>) {
    assertEquals(1f, scrim)
    controller.closeMenu()
    var fading = 0
    for (turn in 1..60) {
      frame()
      if (controller.shownMenu == null) break
      assertEquals("$scrim", behind, concealed())
      if (scrim > 0f) fading++
    }
    assertTrue("it takes a moment: $fading", fading > 5)
    assertEquals(0f, scrim)
    frame()
    assertEquals(false to false, concealed())
  }

  /** The card and the buttons of the open menu, on the screen. */
  private fun assertAllOfTheMenuIsSeen(id: String) {
    val screen = activity.get().window.decorView.height
    val card = menuPlace(controller.bounds(id)!!, STATUS_BAR * density, screen - (120 + 40 + 8) * density)
    val buttons = nodes().filter { SemanticsProperties.Role in it.config }
      .filter { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text in setOf("Remove", "Pin to top", "Ask Taku") } }
      .map { it.boundsInRoot }
    assertEquals(3, buttons.size)
    assertTrue("$card below the status bar", card.top >= STATUS_BAR * density)
    assertEquals("all of the card", controller.bounds(id)!!.height, card.height, 1f)
    for (button in buttons) {
      assertEquals("right below the card", card.bottom + 8 * density, button.top, 2f)
      assertTrue("$button on a screen $screen high", button.height >= 39 * density && button.bottom <= screen - 119 * density)
    }
  }

  @Test fun aCardHalfOffTheTopOrTheBottomComesInWholeWithItsButtonsBelowIt() {
    repo.setHeight("a", 420f)
    repo.setHeight("b", 420f)
    for (n in 1..4) publish("more$n", -n.toDouble())
    repeat(40) { frame() }
    feedList.dispatchRawDelta(controller.bounds("a")!!.top + 200 * density)
    repeat(3) { frame() }
    assertEquals("all of it, also what is cut off", -200 * density, controller.bounds("a")!!.top, 1f)
    assertEquals(444 * density, controller.bounds("a")!!.height, 1f)
    controller.openMenu("a")
    repeat(60) { frame() }
    assertAllOfTheMenuIsSeen("a")
    controller.closeMenu()
    repeat(30) { frame() }

    val screen = activity.get().window.decorView.height
    val low = listOf("b", "more1", "more2", "more3", "more4").first { id -> controller.bounds(id)?.let { it.top < screen && it.bottom > screen } == true }
    controller.openMenu(low)
    repeat(60) { frame() }
    assertAllOfTheMenuIsSeen(low)
  }

  @Test fun aCardStaysWhereItIsUnlessItWouldBeCutOffAndIsSmallerWhereThereIsNoRoom() {
    fun place(top: Float, height: Float) = menuPlace(ComposeRect(10f, top, 110f, top + height), 50f, 650f)
    assertEquals("in place", ComposeRect(10f, 200f, 110f, 500f), place(200f, 300f))
    assertEquals("off the top", ComposeRect(10f, 50f, 110f, 350f), place(-180f, 300f))
    assertEquals("off the bottom", ComposeRect(10f, 350f, 110f, 650f), place(600f, 300f))
    assertEquals("higher than the room", ComposeRect(35f, 50f, 85f, 650f), place(-100f, 1200f))
  }

  /** Where the dust of [id] starts. Robolectric does not draw, so its layer is recorded here. */
  private fun dustOf(id: String, remove: () -> Unit): ComposeRect {
    controller.layer(id)!!.record(Density(density), LayoutDirection.Ltr, controller.bounds(id)!!.size.roundToIntSize()) { }
    remove()
    repeat(5) { frame() }
    return controller.dusts.last().dissolve.bounds.also { repeat(60) { frame() } }
  }

  @Test fun aCardTurnsToDustWhereItIsSeen() {
    controller.feedOnScreen = true
    val screen = activity.get().window.decorView.height
    controller.screenHeight = screen.toFloat()
    repo.setHeight("a", 420f)
    repo.setHeight("b", 1500f)
    for (n in 1..4) publish("more$n", -n.toDouble())
    repeat(40) { frame() }

    // Half off the top, and then one that is higher than the room it has in the menu.
    for (id in listOf("a", "b")) {
      feedList.dispatchRawDelta(controller.bounds(id)!!.top + 200 * density)
      repeat(3) { frame() }
      val inList = controller.bounds(id)!!
      val inMenu = menuPlace(inList, STATUS_BAR * density, screen - (120 + 40 + 8) * density)
      assertTrue("$inList is off the screen", inList.top < 0 && inMenu.top >= STATUS_BAR * density)
      controller.openMenu(id)
      repeat(60) { frame() }
      assertEquals(inMenu, dustOf(id) { press("Remove") })
      if (id == "b") assertTrue("smaller: $inMenu", inMenu.width < inList.width - 1)
    }

    val last = "more1"
    val inList = controller.bounds(last)!!
    assertEquals("without a menu", inList, dustOf(last) { repo.remove(last, FeedOrigin.AGENT) })
  }

  private fun press(button: String) {
    val node = nodes().first { node -> SemanticsActions.OnClick in node.config && node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == button } }
    node.config[SemanticsActions.OnClick].action!!()
  }

  @Test fun aControlClosesAroundWhatItSaysAndItsProjectKeepsTheWholeRow() {
    val there = hosts()
    publish("pill", 3.0, surface = "control")
    repeat(30) { frame() }
    val host = (hosts() - there).single()
    val row = controller.bounds("a")!!.width
    assertEquals("the row, until it is known", row, controller.bounds("pill")!!.width, 1f)
    for (words in listOf(190, 260)) {
      host.listener!!.onContentWidth("feed:pill", words)
      val widths = List(30) { frame(); controller.bounds("pill")!!.width }
      assertEquals((words + 8) * density, widths.last(), 1f)
      assertTrue("it takes a moment: $widths", widths.any { it != widths.last() })
      assertEquals(controller.bounds("a")!!.left, controller.bounds("pill")!!.left, 1f)
      assertEquals("words that grow find their room", row - 8 * density, host.width.toFloat(), 2f)
      assertEquals(words * density, host.visiblePart!!.width().toFloat(), 2f)
    }
  }

  @Test fun aControlForgetsItsWidthWithItsWords() {
    fun closed(why: String) = repo.setWidth("pill", 190f).also { assertEquals(why, 190f, repo.state.value.widths["pill"]) }
    publish("pill", 3.0, surface = "control")
    closed("told by its project")
    repo.setHeight("pill", 64f)
    publish("pill", 3.0, surface = "control")
    assertEquals("published again", null, repo.state.value.widths["pill"])
    assertEquals("it starts from the height it had", 64f, repo.state.value.heights["pill"])
    repeat(30) { frame() }
    assertEquals("the row, until its new words are measured", controller.bounds("a")!!.width, controller.bounds("pill")!!.width, 1f)

    closed("told again")
    repo.retract("pill", FeedOrigin.AGENT)
    assertTrue("retracted", "pill" !in repo.state.value.widths && "pill" !in repo.state.value.heights)

    publish("pill", 3.0, surface = "control")
    closed("a new one")
    repo.reset(FeedOrigin.GUI)
    assertTrue("reset", repo.state.value.widths.isEmpty() && repo.state.value.heights.isEmpty())
  }

  @Test fun aNewCardWaitsForTheUserToTurnToTheFeed() {
    onScreen = false
    frame()
    val before = top("a")
    publish("new", 3.0)
    repeat(30) { frame() }
    assertEquals(before, top("a"), 1f)
    onScreen = true
    repeat(30) { frame() }
    assertEquals(16f, gap("new", "a"), 1f)
  }

  private fun left(id: String) = controller.pinBounds(id)!!.left / density
  private fun pinnedRow() = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.ContentDescription) == listOf("Pinned") }

  private fun scrollRowToSecond(pins: List<String>) {
    val start = left(pins[0])
    pinnedRow()!!.config[SemanticsActions.ScrollBy].action!!((left(pins[1]) - start) * density, 0f)
    repeat(40) { frame() }
    assertEquals(start, left(pins[1]), 1f)
  }

  /** Scrolls the Feed so far that it gives up the pinned row, and back once [meanwhile] is done. */
  private fun awayAndBack(meanwhile: () -> Unit) {
    val step = 600 * density
    repeat(2) { feedList.dispatchRawDelta(step); repeat(5) { frame() } }
    assertNull("the row is given up", pinnedRow())
    meanwhile()
    repeat(5) { frame() }
    feedList.dispatchRawDelta(-2 * step)
    repeat(40) { frame() }
  }

  /** The list gives up the row some way after it has left the screen, and only what was saved of it comes back. */
  @Test fun aPinThatComesFirstWhileTheRowIsOffTheScreenIsSeenOnTheWayBack() {
    val pins = List(5) { "a-pin-of-some-width-$it" }
    for (id in pins + "new") publish(id, 0.0)
    pins.forEachIndexed { index, id -> repo.pin(id, FeedOrigin.GUI, index) }
    for (n in 1..8) publish("more$n", -n.toDouble())
    repeat(40) { frame() }
    val start = left(pins[0])
    scrollRowToSecond(pins)

    awayAndBack { }
    assertEquals("nothing has come", start, left(pins[1]), 1f)
    awayAndBack { controller.pinToTop("new") }
    assertEquals(start, left("new"), 0.5f)
  }

  /** That the row had no pins is saved too. Without it the new ones pass for known, and the row stays where the old ones were scrolled to. */
  @Test fun pinsThatComeAfterTheRowWasEmptiedAreSeenFromTheFirst() {
    val old = List(5) { "a-pin-of-some-width-$it" }
    val new = List(5) { "b-pin-of-some-width-$it" }
    for (id in old + new) publish(id, 0.0)
    old.forEachIndexed { index, id -> repo.pin(id, FeedOrigin.GUI, index) }
    for (n in 1..8) publish("more$n", -n.toDouble())
    repeat(40) { frame() }
    val start = left(old[0])
    scrollRowToSecond(old)

    for (id in old) controller.unpin(id)
    repeat(5) { frame() }
    awayAndBack { new.forEachIndexed { index, id -> repo.pin(id, FeedOrigin.GUI, index) } }
    assertEquals(start, left(new[0]), 0.5f)
  }

  @Test fun aCardHeldInItsOwnWindowOpensItsMenuOverTheLiveCard() {
    val before = hosts()
    val held = before.single { host -> IntArray(2).also(host::getLocationInWindow)[1] < controller.bounds("b")!!.top }
    held.touches!!.onTap()
    frame()
    assertNull("a tap opens none", controller.menu)
    held.touches!!.onLongPress()
    repeat(30) { frame() }
    assertEquals("a", controller.menu!!.cardId)
    assertEquals("the card is still mounted where it was", before, hosts())
  }

  private companion object { const val STATUS_BAR = 65f }

  @Test fun theDayIsWrittenAsItsLanguageDoes() {
    val day = GregorianCalendar(2026, Calendar.DECEMBER, 29).time
    assertEquals("星期二，12月29日", feedDate(day, Locale.SIMPLIFIED_CHINESE))
    assertEquals("星期二，12月29日", feedDate(day, Locale.forLanguageTag("zh-Hans-CN")))
    assertEquals("Tuesday, Dec 29", feedDate(day, Locale.US))
  }
}
