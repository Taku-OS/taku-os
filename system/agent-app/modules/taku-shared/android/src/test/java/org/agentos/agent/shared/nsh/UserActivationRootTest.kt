package org.agentos.agent.shared.nsh

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewParent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import org.agentos.genui.CardControl
import org.agentos.genui.UserActivation
import org.agentos.nshgenui.activation.UserActivationRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.math.abs

/**
 * How NSH 0.10.1 shares a touch between a list and the views around it: `ScrollBox.claim` and `aroundTakes`, which need
 * NSH's native core to run themselves. Left out is what these lists do not have: pans, a pull to refresh and sheets.
 */
private class NshClaim(private val scroller: View, private val horizontal: Boolean) {
  private var claimX = 0f
  private var claimY = 0f
  private var lastX = 0f
  private var lastY = 0f
  private var claiming = false
  private var owning = false
  private var yielded = false
  /** What is in the list has claimed the touch, which is then not the list's to give away. */
  var childClaimed = false

  /** Whether the list gave the touch away: it no longer sees it. */
  fun givesAway(e: MotionEvent): Boolean {
    val action = e.actionMasked
    if (yielded) {
      if (action != MotionEvent.ACTION_MOVE) yielded = false
      if (action != MotionEvent.ACTION_DOWN) return true
    }
    when (action) {
      MotionEvent.ACTION_DOWN -> {
        claimX = e.x
        claimY = e.y
        owning = false
        childClaimed = false
        claiming = listOf(1, -1).any { if (horizontal) scroller.canScrollHorizontally(it) else scroller.canScrollVertically(it) }
        if (claiming) scroller.parent.requestDisallowInterceptTouchEvent(true)
      }
      MotionEvent.ACTION_MOVE -> {
        if (owning) {
          val (mx, my) = e.x - lastX to e.y - lastY
          lastX = e.x
          lastY = e.y
          val along = if (horizontal) mx else my
          return along != 0f && !hasMore(along) && aroundTakes(mx, my) && letGo()
        }
        if (!claiming) return false
        val (dx, dy) = e.x - claimX to e.y - claimY
        val slop = ViewConfiguration.get(scroller.context).scaledTouchSlop
        if (abs(dx) <= slop && abs(dy) <= slop) return false
        claiming = false
        if (childClaimed) return false
        val scrolls = if (horizontal) abs(dx) > abs(dy) && hasMore(dx) else abs(dy) > abs(dx) && hasMore(dy)
        if (!scrolls && aroundTakes(dx, dy)) return letGo()
        owning = true
        lastX = e.x
        lastY = e.y
      }
      else -> {
        claiming = false
        owning = false
      }
    }
    return false
  }

  private fun letGo(): Boolean {
    owning = false
    yielded = true
    scroller.parent.requestDisallowInterceptTouchEvent(false)
    return true
  }

  private fun hasMore(along: Float) = (if (along < 0) 1 else -1).let { if (horizontal) scroller.canScrollHorizontally(it) else scroller.canScrollVertically(it) }

  private fun aroundTakes(dx: Float, dy: Float): Boolean = generateSequence(scroller.parent, ViewParent::getParent).filterIsInstance<View>()
    .any { if (abs(dx) > abs(dy)) it.canScrollHorizontally(if (dx < 0) 1 else -1) else it.canScrollVertically(if (dy < 0) 1 else -1) }
}

private inline fun MotionEvent.cancelled(give: (MotionEvent) -> Unit) = MotionEvent.obtain(this).let { it.action = MotionEvent.ACTION_CANCEL; give(it); it.recycle() }

private class NshList(activity: Activity) : ScrollView(activity) {
  private val claim = NshClaim(this, horizontal = false)
  override fun requestDisallowInterceptTouchEvent(disallow: Boolean) { claim.childClaimed = disallow; super.requestDisallowInterceptTouchEvent(disallow) }
  override fun dispatchTouchEvent(e: MotionEvent): Boolean {
    if (!claim.givesAway(e)) return super.dispatchTouchEvent(e)
    e.cancelled { super.dispatchTouchEvent(it) }
    return false
  }
}

private class NshRow(activity: Activity) : HorizontalScrollView(activity) {
  private val claim = NshClaim(this, horizontal = true)
  override fun requestDisallowInterceptTouchEvent(disallow: Boolean) { claim.childClaimed = disallow; super.requestDisallowInterceptTouchEvent(disallow) }
  override fun dispatchTouchEvent(e: MotionEvent): Boolean {
    if (!claim.givesAway(e)) return super.dispatchTouchEvent(e)
    e.cancelled { super.dispatchTouchEvent(it) }
    return false
  }
}

/** The card's own window (system/nsh-genui) with a view that takes presses the way NSH's do. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class UserActivationRootTest {
  private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
  private val root = UserActivationRoot(activity)
  private val button = View(activity)
  private val slop = ViewConfiguration.get(activity).scaledTouchSlop
  /** What the script found when the press reached it. */
  private val seenByScript = mutableListOf<UserActivation?>()

  /** NSH answers an accessibility click itself: no `performClick`, no click event. */
  private inner class NshDelegate : View.AccessibilityDelegate() {
    override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
      if (action != AccessibilityNodeInfo.ACTION_CLICK) return super.performAccessibilityAction(host, action, args)
      seenByScript += root.takeActivation()
      return true
    }
  }

  @Before fun show() {
    root.addView(button, FrameLayout.LayoutParams(400, 300))
    activity.setContentView(root, FrameLayout.LayoutParams(400, 300))
    settle()
  }

  private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))

  private fun touch(vararg steps: Pair<Int, Float>) {
    val at = SystemClock.uptimeMillis()
    for ((action, x) in steps) MotionEvent.obtain(at, at, action, x, 50f, 0).let { root.dispatchTouchEvent(it); it.recycle() }
    settle()
  }

  private fun key(action: Int, code: Int, flags: Int = 0) {
    val at = SystemClock.uptimeMillis()
    root.dispatchKeyEvent(KeyEvent(at, at, action, code, 0, 0, 0, 0, flags))
  }

  private fun enableAccessibility() {
    shadowOf(activity.getSystemService(AccessibilityManager::class.java)).setEnabled(true)
    nextFrame()
  }

  private fun nextFrame() {
    root.viewTreeObserver.dispatchOnPreDraw()
  }

  @Test fun aTapIsOneActivationAndTheScriptCanUseItWhileItIsHandled() {
    button.setOnClickListener { seenByScript += root.takeActivation() }
    touch(MotionEvent.ACTION_DOWN to 50f, MotionEvent.ACTION_UP to 50f)
    assertNotNull(seenByScript.single())
    assertNull(root.takeActivation())
  }

  @Test fun aTapIsStillOneActivationWhileAnAccessibilityServiceRuns() {
    enableAccessibility()
    button.setOnClickListener { seenByScript += root.takeActivation() }
    nextFrame()
    touch(MotionEvent.ACTION_DOWN to 50f, MotionEvent.ACTION_UP to 50f)
    assertNotNull(seenByScript.single())
    assertNull(root.takeActivation())
  }

  @Test fun aFingerDownASwipeASecondFingerAndACancelledGestureAreNot() {
    touch(MotionEvent.ACTION_DOWN to 50f)
    assertNull(root.takeActivation())
    touch(MotionEvent.ACTION_MOVE to 51f + slop, MotionEvent.ACTION_UP to 51f + slop)
    assertNull(root.takeActivation())
    touch(MotionEvent.ACTION_DOWN to 50f, MotionEvent.ACTION_POINTER_DOWN to 50f, MotionEvent.ACTION_UP to 50f)
    assertNull(root.takeActivation())
    touch(MotionEvent.ACTION_DOWN to 50f, MotionEvent.ACTION_CANCEL to 50f)
    assertNull(root.takeActivation())
  }

  /** [steps] from 50, [fromY]; the button claims the gesture after the ones in [claims], or lets go of it. */
  private fun drag(vararg steps: Pair<Float, Float>, claims: Map<Int, Boolean> = emptyMap(), givesBack: Boolean = true, fromY: Float = 50f): Int {
    var given = 0
    root.onPageScroll = if (givesBack) ({ given++ }) else null
    button.isClickable = true
    val at = SystemClock.uptimeMillis()
    fun send(action: Int, x: Float, y: Float) = MotionEvent.obtain(at, at, action, 50f + x, fromY + y, 0).let { root.dispatchTouchEvent(it); it.recycle() }
    send(MotionEvent.ACTION_DOWN, 0f, 0f)
    steps.forEachIndexed { step, (x, y) ->
      claims[step]?.let { claim -> button.setOnTouchListener { view, _ -> view.parent.requestDisallowInterceptTouchEvent(claim); false } }
      send(MotionEvent.ACTION_MOVE, x, y)
    }
    button.setOnTouchListener(null)
    send(MotionEvent.ACTION_UP, steps.last().first, steps.last().second)
    return given
  }

  @Test fun aFingerThatGoesUpOrDownScrollsThePageOnce() {
    val far = slop + 1f
    assertEquals(1, drag(0f to far, 0f to 3 * far))
    assertEquals(1, drag(far / 2 to -far))
    assertNull("and activates nothing", root.takeActivation())
    assertEquals("a tap is the card's", 0, drag(0f to slop / 2f))
  }

  @Test fun aFingerThatGoesSidewaysTurnsThePageOnce() {
    val far = slop + 1f
    button.setOnClickListener { presses++ }
    assertEquals("to the next one", 1, drag(-far to 0f, -5 * far to 0f))
    assertEquals("or the one before, also with an unsteady finger", 1, drag(far to far / 2, 5 * far to far))
    settle()
    assertFalse("the button it set off from is let go of", button.isPressed)
    assertEquals(0, presses)
    assertNull("and nothing is activated", root.takeActivation())
    assertEquals("a tap is the card's", 0, drag(slop / 2f to 0f))
    assertEquals("and a slider that follows the finger keeps it", 0, drag(far to 0f, 5 * far to 0f, claims = mapOf(0 to true)))
  }

  /** The button is let go of before the page has the touch, or both would have it. */
  @Test fun theCardsTouchEndsBeforeThePageHasIt() {
    tellOfHolds()
    root.onPageScroll = { told += "page" }
    for ((x, y) in listOf(5 * slop to 0, -5 * slop to 0, 0 to 5 * slop, 0 to -5 * slop)) {
      told.clear()
      send(MotionEvent.ACTION_DOWN)
      hold(200)
      send(MotionEvent.ACTION_MOVE, x = 50f + x, y = 50f + y)
      hold(1000)
      send(MotionEvent.ACTION_UP, x = 50f + x, y = 50f + y)
      settle()
      assertEquals("$x, $y", listOf("cancel", "page"), told)
    }
  }

  @Test fun whatTheCardFollowsItselfScrollsNoPage() {
    val far = slop + 1f
    assertEquals("a slider or a list with more to show", 0, drag(0f to far, 0f to 3 * far, claims = mapOf(0 to true)))
    assertEquals("the list is at its end", 1, drag(0f to far, 0f to 3 * far, claims = mapOf(0 to true, 1 to false)))
    assertEquals("the next gesture is claimed anew", 1, drag(0f to far))
  }

  private var presses = 0

  /** The card is [list] alone, with 1000 px to show in its 300 or 400, all of it [content]: a button if nothing else is said. */
  private fun <T : FrameLayout> showList(list: T, width: Int, height: Int, content: View = View(activity).apply { setOnClickListener { presses++ } }): T {
    // A scroll view asks its content how long it is, whatever its layout parameters say.
    content.minimumWidth = width
    content.minimumHeight = height
    list.addView(content)
    showInCard(list)
    return list
  }

  /** As in a card NSH has mounted, there are views between the root and [view]. Each passes a claim on only if it has none itself. */
  private fun showInCard(view: View) {
    root.removeAllViews()
    (view.parent as? FrameLayout)?.removeAllViews()
    val scrollBox = FrameLayout(activity).apply { addView(view, FrameLayout.LayoutParams(400, 300)) }
    val nshView = FrameLayout(activity).apply { addView(scrollBox, FrameLayout.LayoutParams(400, 300)) }
    root.addView(nshView, FrameLayout.LayoutParams(400, 300))
    settle()
  }

  @Test fun aListGivesThePageWhatItCannotFollowUpOrDown() {
    val list = showList(NshList(activity), 400, 1000)
    val far = slop + 1f
    assertEquals("it has more to show", 0, drag(0f to -far, 0f to -3 * far))
    assertTrue(list.scrollY > 0)
    list.scrollTo(0, 0)
    assertEquals("it is at its top", 1, drag(0f to far, 0f to 3 * far))
    list.scrollTo(0, 700 - slop)
    assertEquals("it comes to its end under the finger", 1, drag(0f to -far, 0f to -3 * far, 0f to -5 * far, 0f to -7 * far))
    assertEquals(700, list.scrollY)
    assertEquals("and is still there", 1, drag(0f to -far, 0f to -3 * far))
    list.scrollTo(0, 0)
    assertEquals("it is back at its top before the finger is where it came down", 1, drag(0f to -far, 0f to -5 * far, 0f to -far / 2, 0f to -far / 4))
    assertEquals(0, list.scrollY)
    list.scrollTo(0, 350)
    assertEquals("nor does it follow anything sideways", 1, drag(far to 0f, 3 * far to 1f))
    assertEquals(350, list.scrollY)
    assertEquals("nothing was pressed", 0, presses)
  }

  @Test fun aListThatIsScrolledKeepsAFingerThatGoesSidewaysAfterwards() {
    val list = showList(NshList(activity), 400, 1000)
    val far = slop + 1f
    assertEquals(0, drag(0f to -far, 0f to -2 * far, 9 * far to -2 * far - 1))
    list.scrollTo(0, 700 - slop)
    assertEquals("also at its end", 0, drag(0f to -far, 0f to -2 * far, 9 * far to -2 * far - 1))
  }

  @Test fun aRowThatScrollsSidewaysGivesThePageWhatGoesUpOrDown() {
    val row = showList(NshRow(activity), 1000, 300)
    val far = slop + 1f
    assertEquals(1, drag(0f to far, 0f to 3 * far))
    assertEquals(1, drag(far / 2 to -far))
    assertEquals(0, row.scrollX)
    assertEquals("what goes sideways is its own", 0, drag(-far to 0f, -3 * far to far))
    assertTrue(row.scrollX > 0)
  }

  @Test fun aRowGivesThePageBesideItWhatItCannotFollowSideways() {
    val row = showList(NshRow(activity), 1000, 300)
    val far = slop + 1f
    row.scrollTo(300, 0)
    assertEquals("it has more on both sides", 0, drag(-far to 0f, -3 * far to 0f))
    assertTrue(row.scrollX > 300)
    row.scrollTo(300, 0)
    assertEquals(0, drag(far to 0f, 3 * far to 0f))
    assertTrue(row.scrollX < 300)
    row.scrollTo(0, 0)
    assertEquals("it is at its left edge", 1, drag(far to 0f, 3 * far to 3f))
    assertEquals("from where it goes the other way", 0, drag(-far to 0f, -3 * far to 0f))
    row.scrollTo(600 - slop, 0)
    assertEquals("it comes to its right edge under the finger", 1, drag(-far to 0f, -3 * far to 0f, -5 * far to 0f, -7 * far to 0f))
    assertEquals(600, row.scrollX)
    assertEquals("and is still there", 1, drag(-far to 0f, -3 * far to 0f))
    assertEquals("nothing was pressed", 0, presses)
  }

  @Test fun aRowInAListGivesThePageOnlyWhatNeitherFollows() {
    val row = NshRow(activity).apply { addView(View(activity).apply { minimumWidth = 1000; minimumHeight = 1000 }) }
    val list = showList(NshList(activity), 400, 1000, row)
    val far = slop + 1f
    // With a menu to open, the list's claim is set aside while the finger is still; without one it stands from the start.
    for (menu in listOf(null, { })) {
      root.onLongPress = menu
      row.scrollTo(0, 0)
      assertEquals("the row has more", 0, drag(-far to 0f, -3 * far to 0f))
      assertTrue(row.scrollX > 0)
      row.scrollTo(0, 0)
      assertEquals("the row is at its edge, and the list goes the other way", 1, drag(far to 0f, 3 * far to 0f))
      list.scrollTo(0, 0)
      assertEquals("the list has more", 0, drag(0f to -far, 0f to -3 * far, 0f to -5 * far))
      assertTrue(list.scrollY > 0)
      list.scrollTo(0, 0)
      assertEquals("the list is at its top", 1, drag(0f to far, 0f to 3 * far))
    }
  }

  @Test fun aListInARowGivesThePageOnlyWhatNeitherFollows() {
    val list = NshList(activity).apply { addView(View(activity).apply { minimumWidth = 1000; minimumHeight = 1000 }) }
    val row = showList(NshRow(activity), 1000, 300, list)
    val far = slop + 1f
    for (menu in listOf(null, { })) {
      root.onLongPress = menu
      row.scrollTo(0, 0)
      assertEquals("the row has more", 0, drag(-far to 0f, -3 * far to 0f, -5 * far to 0f))
      assertTrue(row.scrollX > 0)
      row.scrollTo(600, 0)
      assertEquals("the row is at its edge", 1, drag(-far to 0f, -3 * far to 0f))
      assertEquals("the list has more", 0, drag(0f to -far, 0f to -3 * far))
      assertTrue(list.scrollY > 0)
      list.scrollTo(0, 0)
    }
  }

  /** Android's own scrolling has the outer one by then: it claims the touch and lets go of it at no end. */
  @Test fun theOuterOfTwoGivesThePageWhatIsLeftOfADragAtItsEnd() {
    val far = slop + 1f
    fun inner() = View(activity).apply { minimumWidth = 1000; minimumHeight = 1000 }
    for (menu in listOf(null, { })) {
      root.onLongPress = menu
      val row = showList(NshRow(activity), 1000, 300, NshList(activity).apply { addView(inner()) })
      for ((from, end, towards) in listOf(Triple(600 - 2 * slop, 600, -1), Triple(2 * slop, 0, 1))) {
        fun dragRow(vararg steps: Pair<Float, Float>): Int { row.scrollTo(from, 0); return drag(*steps) }
        val toTheEnd = arrayOf(towards * far to 0f, towards * 3 * far to 0f, towards * 7 * far to 0f)
        assertEquals("a row around a list only comes to its end", 0, dragRow(*toTheEnd))
        assertEquals(end, row.scrollX)
        assertEquals("the finger drifts there", 0, dragRow(*toTheEnd, towards * 7 * far + towards to 5 * far))
        assertEquals("it goes back", 0, dragRow(*toTheEnd, towards * 6 * far to 0f))
        assertEquals("it goes on", 1, dragRow(*toTheEnd, towards * 8 * far to 0f, towards * 9 * far to 0f))
        assertEquals(end, row.scrollX)
      }

      val list = showList(NshList(activity), 400, 1000, NshRow(activity).apply { addView(inner()) })
      for ((from, end, towards) in listOf(Triple(700 - 2 * slop, 700, -1), Triple(2 * slop, 0, 1))) {
        fun dragList(vararg steps: Pair<Float, Float>): Int { list.scrollTo(0, from); return drag(*steps) }
        val toTheEnd = arrayOf(0f to towards * far, 0f to towards * 3 * far, 0f to towards * 7 * far)
        assertEquals("a list around a row only comes to its end", 0, dragList(*toTheEnd))
        assertEquals(end, list.scrollY)
        assertEquals("the finger drifts there", 0, dragList(*toTheEnd, 5 * far to towards * 7 * far + towards))
        assertEquals("it goes back", 0, dragList(*toTheEnd, 0f to towards * 6 * far))
        assertEquals("it goes on", 1, dragList(*toTheEnd, 0f to towards * 8 * far, 0f to towards * 9 * far))
        assertEquals(end, list.scrollY)
      }
    }
  }

  /** A list 300 px high with [first] in it and [second] below, each 200 px high. It comes to its end after 100 px. */
  private fun showListOfTwo(first: View, second: View): NshList = showList(NshList(activity), 400, 400, FrameLayout(activity).apply {
    addView(first, FrameLayout.LayoutParams(400, 200))
    addView(second, FrameLayout.LayoutParams(400, 200).apply { topMargin = 200 })
  })

  @Test fun aListThatIsScrolledUnderTheFingerHasNoPartInItsDrag() {
    val far = slop + 1f
    fun inner() = View(activity).apply { minimumWidth = 1000; minimumHeight = 1000 }
    for (menu in listOf(null, { })) {
      root.onLongPress = menu
      val below = NshList(activity).apply { addView(inner()) }
      val list = showListOfTwo(NshRow(activity).apply { addView(inner()) }, below)
      val toTheEnd = arrayOf(0f to -far, 0f to -3 * far, 0f to -3 * far - 110)
      assertEquals("the list around both only comes to its end", 0, drag(*toTheEnd, fromY = 180f))
      assertEquals(100, list.scrollY)
      assertTrue("the one below is now where the finger came down", below.top - list.scrollY < 180 && below.canScrollVertically(1))
      list.scrollTo(0, 0)
      assertEquals("it goes on", 1, drag(*toTheEnd, 0f to -4 * far - 110, 0f to -5 * far - 110, fromY = 180f))
      assertEquals(100, list.scrollY)
      assertEquals(0, below.scrollY)
    }
  }

  @Test fun aListThatLetGoOfADragHasNoPartInItWhenTheFingerGoesBack() {
    val far = slop + 1f
    for (menu in listOf(null, { })) {
      root.onLongPress = menu
      val inner = NshList(activity).apply { addView(View(activity).apply { minimumWidth = 400; minimumHeight = 1000 }) }
      val list = showListOfTwo(View(activity), inner)
      list.scrollTo(0, 60)
      inner.scrollTo(0, 800)
      val backToTheTop = arrayOf(0f to -far, 0f to -3 * far, 0f to 110f)
      assertEquals("the list around it only comes back to its top", 0, drag(*backToTheTop, fromY = 150f))
      assertEquals(0, list.scrollY)
      list.scrollTo(0, 60)
      assertEquals("it goes on", 1, drag(*backToTheTop, 0f to 110 + far, 0f to 110 + 2 * far, fromY = 150f))
      assertEquals(0, list.scrollY)
      assertEquals("the one that let go is where it was", 800, inner.scrollY)
    }
  }

  @Test fun aListKeepsItsTouchWhereNoWindowTakesItBack() {
    showList(NshList(activity), 400, 1000)
    root.onPageScroll = null
    val at = SystemClock.uptimeMillis()
    var released = false
    for ((action, y) in listOf(MotionEvent.ACTION_DOWN to 50f, MotionEvent.ACTION_MOVE to 60f + slop, MotionEvent.ACTION_MOVE to 90f + slop)) {
      MotionEvent.obtain(at, at, action, 50f, y, 0).let { root.dispatchTouchEvent(it); it.recycle() }
      released = released || root.canScrollVertically(-1)
    }
    assertFalse(released)

    val row = showList(NshRow(activity), 1000, 300)
    assertEquals("and a row past its edge", 0, drag(3f * slop to 0f, 3f * slop + 1 to 3f, -3f * slop to 3f, givesBack = false))
    assertTrue("follows the finger back", row.scrollX > 0)
  }

  @Test fun theRootOnlyStandsForThePageWhileAFingerScrolls() {
    root.onPageScroll = {}
    assertFalse(root.canScrollVertically(1))
    assertFalse(root.canScrollHorizontally(1))
    drag(0f to slop + 1f)
    drag(slop + 1f to 0f)
    for (direction in listOf(1, -1)) {
      assertFalse(root.canScrollVertically(direction))
      assertFalse(root.canScrollHorizontally(direction))
    }
  }

  @Test fun aFlickThatEndsBeforeThePageHasItClicksNothing() {
    button.setOnClickListener { presses++ }
    // The touch is never taken from this window: the rest of the gesture, with its UP, still comes here.
    assertEquals(1, drag(0f to slop + 1f))
    settle()
    assertFalse(button.isPressed)
    assertEquals(0, presses)
    touch(MotionEvent.ACTION_DOWN to 50f, MotionEvent.ACTION_UP to 50f)
    assertEquals("the next tap does", 1, presses)
  }

  @Test fun anActivationIsNumberedAndExpires() {
    touch(MotionEvent.ACTION_DOWN to 50f, MotionEvent.ACTION_UP to 50f)
    assertEquals(1L, root.takeActivation()!!.number)
    touch(MotionEvent.ACTION_DOWN to 50f, MotionEvent.ACTION_UP to 50f)
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(UserActivation.WINDOW_MS + 1))
    assertNull(root.takeActivation())
    touch(MotionEvent.ACTION_DOWN to 50f, MotionEvent.ACTION_UP to 50f)
    assertEquals(3L, root.takeActivation()!!.number)
  }

  @Test fun aConfirmKeyPressedAndReleasedIsAnActivation() {
    key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)
    assertNull(root.takeActivation())
    key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)
    assertNotNull(root.takeActivation())
  }

  @Test fun otherKeysAndIncompletePressesAreNot() {
    key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)
    key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A)
    key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)
    key(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE)
    key(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, KeyEvent.FLAG_CANCELED)
    assertNull(root.takeActivation())
  }

  @Test fun aSegmentWithAChildLabelKeepsItsOwnBoundsAndClickAcrossWindows() {
    val tab = FrameLayout(activity).apply {
      addView(TextView(activity).apply { text = "Second" }, 100, 50)
      isClickable = true
      accessibilityDelegate = NshDelegate()
    }
    root.addView(tab, FrameLayout.LayoutParams(180, 80).apply { leftMargin = 120 })
    settle()
    val updates = mutableListOf<List<CardControl>>()
    root.onControls = { updates.add(it) }
    enableAccessibility()
    nextFrame()
    val control = updates.single().single()
    assertEquals("Second", control.label)
    assertEquals(120, control.bounds.left)
    assertEquals(180, control.bounds.width())
    assertEquals(control, CardControl.decode(control.encode()))
    root.controls.click(control.id)
    assertNotNull(seenByScript.single())
    tab.visibility = View.INVISIBLE
    nextFrame()
    settle()
    assertTrue(updates.last().isEmpty())
    root.controls.click(control.id)
    assertEquals(1, seenByScript.size)
  }

  @Test fun anAccessibilityClickIsAnActivationAlsoAfterNshReplacesItsDelegate() {
    button.accessibilityDelegate = NshDelegate()
    enableAccessibility()
    assertTrue(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
    button.accessibilityDelegate = NshDelegate()
    nextFrame()
    assertTrue(button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
    assertEquals(listOf(1L, 2L), seenByScript.map { it?.number })
  }

  @Test fun anotherAccessibilityActionOrAClickOnlyTheScriptMadeIsNot() {
    enableAccessibility()
    button.setOnClickListener { seenByScript += root.takeActivation() }
    nextFrame()
    button.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
    button.performClick()
    assertEquals(listOf<UserActivation?>(null), seenByScript)
  }

  /** What the button and the root say of a finger held on the card, in the order they say it. */
  private val told = mutableListOf<String>()
  private fun tellOfHolds() {
    root.onLongPress = { told += "long press" }
    root.onTap = { told += "tap" }
    button.setOnClickListener { told += "click" }
    button.setOnTouchListener { _, event -> if (event.actionMasked == MotionEvent.ACTION_CANCEL) told += "cancel"; false }
  }

  private fun send(action: Int, x: Float = 50f, y: Float = 50f) {
    val at = SystemClock.uptimeMillis()
    MotionEvent.obtain(at, at, action, x, y, 0).let { root.dispatchTouchEvent(it); it.recycle() }
  }
  private fun hold(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

  @Test fun aFingerUpAfterThreeHundredMillisecondsIsATap() {
    tellOfHolds()
    send(MotionEvent.ACTION_DOWN)
    hold(300)
    send(MotionEvent.ACTION_UP)
    hold(1000)
    assertEquals(listOf("tap", "click"), told)
    assertNotNull(root.takeActivation())
  }

  @Test fun aCardHeldForHalfASecondLetsGoOfThePressAndOpensItsMenu() {
    tellOfHolds()
    send(MotionEvent.ACTION_DOWN)
    hold(490)
    assertEquals(emptyList<String>(), told)
    assertTrue(button.isPressed)
    hold(20)
    assertEquals("nothing in the card is pressed by the time the menu opens", listOf("cancel", "long press"), told)
    assertFalse(button.isPressed)
    // The finger may go anywhere from here, and the card hears no more of it.
    root.onPageScroll = { told += "scroll" }
    send(MotionEvent.ACTION_MOVE, y = 50f + 5 * slop)
    send(MotionEvent.ACTION_UP, y = 50f + 5 * slop)
    hold(1000)
    assertEquals(listOf("cancel", "long press"), told)
    assertNull("and nothing was activated", root.takeActivation())

    told.clear()
    send(MotionEvent.ACTION_DOWN)
    send(MotionEvent.ACTION_UP)
    settle()
    assertEquals("the next touch is the card's again", listOf("tap", "click"), told)
  }

  @Test fun aFingerThatMovesPastTheSlopHoldsNothing() {
    tellOfHolds()
    send(MotionEvent.ACTION_DOWN)
    hold(200)
    send(MotionEvent.ACTION_MOVE, x = 50f + slop / 2f)
    send(MotionEvent.ACTION_MOVE, x = 51f + slop)
    hold(1000)
    send(MotionEvent.ACTION_UP, x = 51f + slop)
    settle()
    assertFalse("long press" in told)

    told.clear()
    send(MotionEvent.ACTION_DOWN)
    send(MotionEvent.ACTION_MOVE, x = 50f + slop / 2f)
    hold(600)
    assertEquals("an unsteady finger still does", listOf("cancel", "long press"), told)
  }

  /** A list with a button all over it, as [showList] has it, that tells what [tellOfHolds] does. */
  private fun <T : FrameLayout> tellOfHoldsOn(list: T, width: Int, height: Int): T = showList(list, width, height).also {
    root.onLongPress = { told += "long press" }
    root.onTap = { told += "tap" }
    root.onPageScroll = { told += "scroll" }
    it.getChildAt(0).setOnClickListener { told += "click" }
  }

  @Test fun aButtonInAListIsHeldLikeAnyOther() {
    for (list in listOf(tellOfHoldsOn(NshList(activity), 400, 1000), tellOfHoldsOn(NshRow(activity), 1000, 300))) {
      told.clear()
      showInCard(list)
      val inList = list.getChildAt(0)
      send(MotionEvent.ACTION_DOWN)
      hold(490)
      assertTrue("the list has claimed the touch and the button is pressed", inList.isPressed)
      assertEquals(emptyList<String>(), told)
      hold(20)
      assertEquals(listOf("long press"), told)
      assertFalse(inList.isPressed)
      send(MotionEvent.ACTION_UP)
      hold(1000)
      assertEquals("the finger that goes up clicks nothing", listOf("long press"), told)
      assertNull(root.takeActivation())

      told.clear()
      send(MotionEvent.ACTION_DOWN)
      hold(300)
      send(MotionEvent.ACTION_UP)
      hold(1000)
      assertEquals("a short press does", listOf("tap", "click"), told)
      assertNotNull(root.takeActivation())
    }
  }

  @Test fun aListThatIsScrolledOpensNoMenu() {
    val list = tellOfHoldsOn(NshList(activity), 400, 1000)
    send(MotionEvent.ACTION_DOWN)
    send(MotionEvent.ACTION_MOVE, y = 49f - slop)
    send(MotionEvent.ACTION_MOVE, y = 49f - 4 * slop)
    hold(1000)
    assertTrue(list.scrollY > 0)
    send(MotionEvent.ACTION_UP, y = 49f - 4 * slop)
    settle()
    assertEquals(emptyList<String>(), told)
  }

  /** Its script answers a DOWN with a message to the UI thread, which claims the touch from the view's parent (NSH's `Mounter`, command 14). */
  private fun View.claimsLikeAControl() = setOnTouchListener { view, event ->
    if (event.actionMasked == MotionEvent.ACTION_DOWN) Handler(Looper.getMainLooper()).post { view.parent.requestDisallowInterceptTouchEvent(true) }
    if (event.actionMasked == MotionEvent.ACTION_CANCEL) told += "cancel"
    true
  }

  private fun sliderRow() = FrameLayout(activity).apply {
    val track = View(activity).apply { claimsLikeAControl() }
    addView(track, FrameLayout.LayoutParams(400, 100))
    // As the render service has it from NSH, for what a script moves with the finger.
    val others = root.followsFinger
    root.followsFinger = { it === track || others(it) }
  }

  /** A row 100 px high with a slider in it, and a button below, in a list. */
  private fun showSliderInAList(): NshList {
    val button = View(activity).apply { setOnClickListener { told += "click" } }
    val content = FrameLayout(activity).apply {
      addView(sliderRow(), FrameLayout.LayoutParams(400, 100))
      addView(button, FrameLayout.LayoutParams(400, 900).apply { topMargin = 100 })
    }
    tellOfHolds()
    return showList(NshList(activity), 400, 1000, content)
  }

  @Test fun aSliderInAListKeepsTheFinger() {
    val list = showSliderInAList()
    root.onPageScroll = { told += "scroll" }
    send(MotionEvent.ACTION_DOWN)
    hold(1000)
    assertEquals("a finger that rests on it", emptyList<String>(), told)
    send(MotionEvent.ACTION_MOVE, x = 50f + 5 * slop)
    send(MotionEvent.ACTION_MOVE, x = 50f + 5 * slop, y = 50f - 5 * slop)
    send(MotionEvent.ACTION_UP, x = 50f + 5 * slop, y = 50f - 5 * slop)

    send(MotionEvent.ACTION_DOWN)
    send(MotionEvent.ACTION_MOVE, x = 50f + slop / 2f)
    hold(1000)
    send(MotionEvent.ACTION_MOVE, x = 50f + 5 * slop)
    hold(1000)
    send(MotionEvent.ACTION_UP, x = 50f + 5 * slop)
    settle()
    assertEquals("and one that sets off slowly", emptyList<String>(), told)
    assertEquals(0, list.scrollY)
  }

  /** The slider's claim comes from its script, and the finger may have set off by then. */
  @Test fun aSliderKeepsAFingerThatIsFasterThanItsScript() {
    val alone = FrameLayout(activity).apply {
      addView(sliderRow(), FrameLayout.LayoutParams(400, 100))
      addView(View(activity).apply { isClickable = true }, FrameLayout.LayoutParams(400, 200).apply { topMargin = 100 })
    }
    for (inAList in listOf(false, true)) {
      if (inAList) showSliderInAList() else { showInCard(alone); tellOfHolds() }
      told.clear()
      root.onPageScroll = { told += "page" }
      for (towards in listOf(1, -1)) for (heldMs in listOf(0L, 600L)) {
        send(MotionEvent.ACTION_DOWN, x = 200f)
        if (heldMs > 0) hold(heldMs)
        send(MotionEvent.ACTION_MOVE, x = 200f + towards * 2 * slop)
        send(MotionEvent.ACTION_MOVE, x = 200f + towards * 6 * slop, y = 50f + slop)
        hold(1000)
        send(MotionEvent.ACTION_UP, x = 200f + towards * 6 * slop, y = 50f + slop)
        settle()
        assertEquals("in a list: $inAList, towards $towards after $heldMs ms", emptyList<String>(), told)
      }
      send(MotionEvent.ACTION_DOWN, x = 200f, y = 200f)
      send(MotionEvent.ACTION_MOVE, x = 200f - 2 * slop, y = 200f)
      send(MotionEvent.ACTION_UP, x = 200f - 2 * slop, y = 200f)
      settle()
      assertEquals("in a list: $inAList, beside it the page has the finger", listOf("page"), told)
    }
  }

  /** The script is so late that the finger has been held for long enough by then. */
  @Test fun aSliderWhoseScriptHasNotClaimedTheFingerYetOpensNoMenu() {
    root.followsFinger = { it === button }
    tellOfHolds()
    send(MotionEvent.ACTION_DOWN)
    hold(1000)
    assertEquals(emptyList<String>(), told)
    assertTrue("the slider still has the finger", button.isPressed)
    send(MotionEvent.ACTION_UP)
    settle()

    told.clear()
    root.followsFinger = { false }
    send(MotionEvent.ACTION_DOWN)
    hold(600)
    assertEquals("anything else does", listOf("cancel", "long press"), told)
  }

  @Test fun aSliderThatIsScrolledAwayKeepsNoFinger() {
    val list = showSliderInAList()
    root.onPageScroll = { told += "page" }
    list.scrollTo(0, 100)
    settle()
    told.clear()
    send(MotionEvent.ACTION_DOWN, x = 200f)
    send(MotionEvent.ACTION_MOVE, x = 200f - 2 * slop)
    send(MotionEvent.ACTION_UP, x = 200f - 2 * slop)
    settle()
    assertEquals(listOf("page"), told)
  }

  @Test fun aButtonBesideASliderInAListIsHeldLikeAnyOther() {
    showSliderInAList()
    // The slider's claim comes when the finger is up again.
    send(MotionEvent.ACTION_DOWN)
    send(MotionEvent.ACTION_UP)
    settle()
    told.clear()
    send(MotionEvent.ACTION_DOWN, y = 200f)
    hold(600)
    send(MotionEvent.ACTION_UP, y = 200f)
    settle()
    assertEquals(listOf("long press"), told)

    told.clear()
    send(MotionEvent.ACTION_DOWN)
    hold(1000)
    send(MotionEvent.ACTION_UP)
    settle()
    assertFalse("the slider still keeps its own", "long press" in told || "cancel" in told)
  }

  @Test fun aControlAroundAListKeepsTheFinger() {
    val list = tellOfHoldsOn(NshList(activity), 400, 1000)
    val control = list.parent as View
    send(MotionEvent.ACTION_DOWN)
    Handler(Looper.getMainLooper()).post { control.parent.requestDisallowInterceptTouchEvent(true) }
    hold(1000)
    assertEquals(emptyList<String>(), told)
  }

  @Test fun aRowInAListHasItsClaimBackWhenTheFingerSetsOff() {
    val row = NshRow(activity).apply { addView(View(activity).apply { minimumWidth = 1000; minimumHeight = 1000 }) }
    val list = showList(NshList(activity), 400, 1000, row)
    tellOfHolds()
    fun dragSideways() {
      row.scrollTo(0, 0)
      send(MotionEvent.ACTION_DOWN, x = 200f, y = 200f)
      hold(200)
      send(MotionEvent.ACTION_MOVE, x = 200f - slop / 2f, y = 200f)
      hold(200)
      // Far enough up for the list to take it, but further sideways.
      send(MotionEvent.ACTION_MOVE, x = 200f - 3 * slop, y = 200f - 2 * slop)
      send(MotionEvent.ACTION_MOVE, x = 200f - 6 * slop, y = 200f - 4 * slop)
      send(MotionEvent.ACTION_UP, x = 200f - 6 * slop, y = 200f - 4 * slop)
      assertTrue(row.scrollX > 0)
      assertEquals(0, list.scrollY)
    }
    dragSideways()

    val scrollBox = list.parent as FrameLayout
    (scrollBox.parent as FrameLayout).addView(sliderRow(), 0, FrameLayout.LayoutParams(400, 100))
    scrollBox.layoutParams = FrameLayout.LayoutParams(400, 200).apply { topMargin = 100 }
    settle()
    // The claim of a slider above the list comes when the finger is up again, and is not the row's.
    send(MotionEvent.ACTION_DOWN)
    send(MotionEvent.ACTION_UP)
    settle()
    dragSideways()
  }

  @Test fun whatTheCardClaimsOrNobodyAsksForIsNoLongPress() {
    tellOfHolds()
    send(MotionEvent.ACTION_DOWN)
    root.requestDisallowInterceptTouchEvent(true)
    hold(1000)
    send(MotionEvent.ACTION_UP)
    settle()
    assertFalse("a slider keeps the finger that rests on it", "long press" in told || "cancel" in told)

    told.clear()
    root.onLongPress = null
    send(MotionEvent.ACTION_DOWN)
    hold(1000)
    send(MotionEvent.ACTION_UP)
    settle()
    assertEquals(listOf("tap", "click"), told)
  }
}
