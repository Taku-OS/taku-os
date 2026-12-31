package org.agentos.agent.home.panels

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.R
import org.agentos.agent.home.design.Backdrop
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.shared.nsh.NshGenUiHostView
import org.agentos.agent.shared.nsh.NshProject
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

private const val REF = "panel:p1"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en")
class PanelContentViewTest {
  private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private var content by mutableStateOf<PanelContent?>(null)
  private var retries = 0
  private var backdrop: Backdrop? = null

  private fun ready(body: PanelBody, canContinue: Boolean = true) = PanelContent.Ready(
    PanelDetail.parse(JSONObject("""{"panel":{"panelId":"p1","matterId":"m1","title":"Weather"},
      "sourceState":{"state":"current"},"capabilities":{"canContinue":$canContinue}}""")), body)

  private fun project(revision: Int = 1, words: String = "Words.") = PanelBody.Project(NshProject.parse(JSONObject(
    """{"presentationRef":"$REF","projectId":"taku.test","projectRevision":$revision,"artifactKey":"key"}"""))!!, words)

  private fun show(next: PanelContent) {
    content = next
    controller.get().setContent { TakuTheme { content?.let { PanelContentView(it, "Directory title", backdrop, 0.dp, 0.dp) { retries++ } } } }
    settle()
  }

  private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
  private fun views(view: View = controller.get().window.decorView): List<View> =
    listOf(view) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } } ?: emptyList())
  private fun host() = views().filterIsInstance<NshGenUiHostView>().singleOrNull()
  private fun nodes(merged: Boolean) = views().filterIsInstance<RootForTest>().flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = merged) }
  private fun SemanticsNode.says(text: String) = config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
  private fun shows(text: String) = nodes(merged = false).any { it.says(text) }
  private fun button(text: String) = nodes(merged = true).single { it.says(text) && it.config.getOrNull(SemanticsProperties.Role) != null }
  private fun click(text: String) {
    button(text).config[SemanticsActions.OnClick].action!!()
    settle()
  }

  @After fun close() { controller.pause().stop().destroy(); settle() }

  @Test fun aPageWithoutContentAlwaysSaysWhy() {
    show(PanelContent.Loading)
    assertTrue(shows("Directory title") && shows("Loading…"))
    content = PanelContent.Missing
    settle()
    assertTrue(shows("This panel is no longer available."))
    content = PanelContent.Failed("INTERNAL")
    settle()
    click("Try again")
    assertEquals(1, retries)
  }

  @Test fun aProjectIsMountedWithoutCardActionsAndSaysItsWordsUntilThen() {
    show(ready(project()))
    assertTrue(shows("Weather") && shows("Words."))
    assertNull(host()!!.actions)
    host()!!.listener!!.onMounted(REF, "mount")
    settle()
    assertTrue(!shows("Words."))
    assertNotNull(host())
  }

  /** One color of the wallpaper would stand around the cards as a frame of its own. */
  @Test fun theCardsOfAProjectStandOnTheWallpaperItself() {
    show(ready(project()))
    assertNull("no wallpaper yet", host()!!.scenery)
    val wallpaper = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888).asImageBitmap()
    backdrop = Backdrop(wallpaper, wallpaper, IntSize(320, 470))
    show(ready(project()))
    assertNotNull(host()!!.scenery)
    val page = 320 * controller.get().resources.displayMetrics.density
    assertEquals("as wide as the page leaves room", page - 32 * controller.get().resources.displayMetrics.density, host()!!.width.toFloat(), 1f)
  }

  private val density get() = controller.get().resources.displayMetrics.density

  /** By so many dp, from within the project. Its window has taken the touch and given it back: from there it is as any other here. */
  private fun drag(x: Float, y: Float) {
    val at = SystemClock.uptimeMillis()
    val from = IntArray(2).also(host()!!::getLocationInWindow).let { (left, top) -> left + 100 * density to top + 150 * density }
    fun send(action: Int, share: Float) = MotionEvent.obtain(at, SystemClock.uptimeMillis(), action, from.first + x * share * density, from.second + y * share * density, 0)
      .let { controller.get().window.decorView.dispatchTouchEvent(it); it.recycle() }
    send(MotionEvent.ACTION_DOWN, 0f)
    for (step in 1..10) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)); send(MotionEvent.ACTION_MOVE, step / 10f) }
    // The finger rests before it is lifted, so nothing goes on moving once the test is over.
    settle()
    send(MotionEvent.ACTION_MOVE, 1f)
    send(MotionEvent.ACTION_UP, 1f)
    settle()
    views().filterIsInstance<RootForTest>().forEach { it.measureAndLayoutForTest() }
  }

  @Test fun aDragToTheSideFromWithinTheProjectTurnsTheDesktopsPage() {
    val pager = PagerState(currentPage = 1) { 3 }
    controller.get().setContent {
      TakuTheme {
        HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
          if (page == 1) PanelContentView(ready(project()), "Directory title", backdrop, 0.dp, 0.dp) {} else Box(Modifier.fillMaxSize())
        }
      }
    }
    settle()
    fun offset() = pager.currentPage + pager.currentPageOffsetFraction
    drag(x = 0f, y = -80f)
    assertEquals("the page itself scrolls", 1f, offset(), 0f)
    // More than half of the page, which is 320 dp wide: that is where it stays.
    drag(x = -220f, y = 0f)
    assertEquals("the next page", 2f, offset(), 0f)
  }

  @Test fun aDragUpFromWithinTheProjectScrollsThePageAndOneToTheSideDoesNot() {
    show(ready(project()))
    fun top() = IntArray(2).also(host()!!::getLocationInWindow)[1]
    val before = top()
    drag(x = 80f, y = 0f)
    assertEquals(before, top())
    drag(x = 0f, y = -80f)
    assertTrue("${top() - before}", top() < before - 40 * density)
  }

  @Test fun aProjectWithoutWordsIsCalledUnavailableOnlyOnceItHasFailed() {
    val failure = controller.get().getString(R.string.panel_unavailable)
    show(ready(project(words = "")))
    assertTrue(!shows(failure) && !shows("Try again"))
    host()!!.listener!!.onWaiting(REF)
    settle()
    assertTrue(!shows(failure))
    host()!!.listener!!.onFailed(REF, "RUNTIME_ERROR", null)
    settle()
    assertTrue(shows(failure) && shows("Try again"))
  }

  @Test fun theThemeFollowsTheSystemWhileTheActivityStays() {
    var dark: Boolean? = null
    controller.get().setContent { TakuTheme { dark = TakuTheme.colors.isDark } }
    settle()
    assertEquals(false, dark)
    val night = Configuration(controller.get().resources.configuration).apply {
      uiMode = uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or Configuration.UI_MODE_NIGHT_YES
    }
    controller.get().window.decorView.dispatchConfigurationChanged(night)
    settle()
    assertEquals(true, dark)
  }

  @Test fun theProjectGetsTheHeightItMeasuresWithinThePageLimit() {
    show(ready(project()))
    val density = controller.get().resources.displayMetrics.density
    fun height() = host()!!.height / density
    assertEquals(460f, height(), 1f)
    host()!!.listener!!.onContentHeight(REF, 200)
    settle()
    assertEquals(200f, height(), 1f)
    host()!!.listener!!.onContentHeight(REF, 800)
    settle()
    assertEquals(800f, height(), 1f)
    host()!!.listener!!.onContentHeight(REF, 5_000)
    settle()
    assertEquals(840f, height(), 1f)
  }

  @Test fun aFailedProjectLeavesItsWordsAndCanBeTriedAgain() {
    show(ready(project()))
    val failed = host()!!
    failed.listener!!.onFailed(REF, "RUNTIME_ERROR", null)
    settle()
    assertNull(host())
    assertNull(failed.listener)
    assertTrue(shows("Words."))
    click("Try again")
    assertNotSame(failed, host()!!)
  }

  @Test fun leavingThePageReleasesTheView() {
    show(ready(project()))
    val host = host()!!
    content = null
    settle()
    assertNull(host())
    assertNull(host.listener)
  }

  @Test fun aReplyStillArrivingIsReadableAndIsNotReplacedByItsProject() {
    val reply = """{"kind":"primary","project":{"presentationRef":"$REF","projectId":"taku.test","projectRevision":1,"artifactKey":"key"},
      "reply":{"readableText":"So far.","lifecycle":{"phase":"%s"},"card":{"request":{"key":"k","title":"Rain"}}}}"""
    fun matter(phase: String) = ready(PanelBody.Matter(PanelMatter.parse(matterSnapshot(presentation = reply.format(phase)), "m1")!!))
    show(matter("streaming"))
    assertNull(host())
    assertTrue(shows("So far.") && shows("Reply is arriving…"))
    content = matter("final")
    settle()
    assertNotNull(host())
  }

  @Test fun continueEditingNeedsAConversationAndContent() {
    fun enabled() = SemanticsProperties.Disabled !in button("Continue editing").config
    show(ready(project()))
    assertTrue(enabled())
    content = ready(project(), canContinue = false)
    settle()
    assertTrue(!enabled())
    content = ready(PanelBody.Unavailable)
    settle()
    assertTrue(!enabled())
  }
}
