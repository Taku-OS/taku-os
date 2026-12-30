package org.agentos.agent.home.ui

import android.os.Looper
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.shared.nsh.NshGenUiHostView
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class FeedCardBodyTest {
  private val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private val root: View get() = controller.get().window.decorView
  private var card by mutableStateOf<FeedCard?>(null)
  private var height by mutableStateOf<Float?>(null)

  private fun card(ui: String, id: String = "note") = FeedCard.parse(JSONObject("""
    {"schema":"taku.feed-card/1","id":"$id","source":{"id":"agent","app":"Notes"},"summary":"A note.",
     "pin":{"label":"Note","icon":{"kind":"pixel","glyph":"chat"}},"ui":$ui}
  """), allowLegacyRead = true)

  private fun nsh(id: String = "note", revision: Int = 1) = card(
    """{"catalog":"taku-nsh-1","project":{"projectId":"taku.test","projectRevision":$revision,"artifactKey":"key"}}""", id)

  private fun show(next: FeedCard?) {
    card = next
    controller.get().setContent {
      TakuTheme { card?.let { Box(Modifier.width(300.dp).height((height ?: it.initialBodyHeight()).dp)) { CardBody(it, height, Color.White, { h -> height = h }) } } }
    }
    settle()
  }

  private fun settle() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))

  private fun views(view: View = root): List<View> =
    listOf(view) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } } ?: emptyList())
  private fun host() = views().filterIsInstance<NshGenUiHostView>().singleOrNull()
  private fun texts() = views().filterIsInstance<RootForTest>().flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }
    .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }

  @After fun close() { controller.pause().stop().destroy(); settle() }

  @Test fun aCardStoredInTheRetiredFormatShowsItsSummaryAndReportsItsHeight() {
    show(card("""{"catalog":"taku-feed-1","spec":{}}"""))
    assertNull(host())
    assertEquals(listOf("A note."), texts())
    assertTrue("$height", height!! > 0f)
  }

  private fun withActions(ui: String) = FeedCard.parse(JSONObject(card(ui).json.toString()).put("actions", JSONObject("""
    {"open":{"label":"Open the app","intent":{"type":"open-app","package":"org.example"}},"played":{"label":"Nothing","intent":{"type":"none"}},
     "go":{"label":"Draft a reply","intent":{"type":"ask-taku","prompt":"Reply"}}}""")))

  @Test fun aCardWithoutABodyYetHasItsSummaryAndActions() {
    show(withActions("""{"catalog":"taku-nsh-1","brief":"A message.","params":{"say":"Hello"}}"""))
    assertNull(host())
    assertEquals(listOf("A note.", "Open the app", "Draft a reply"), texts().distinct())
    assertTrue("$height", height!! > 40f)
  }

  private fun designed(revision: Int = 1) = withActions("""{"catalog":"taku-nsh-1","brief":"A message.","params":{"say":"Hello"},
    "project":{"projectId":"card-1","projectRevision":$revision,"artifactKey":"key","buildId":"bld-1"}}""")

  /** The body cannot be trusted to have the buttons, so they are Home's, whatever becomes of it. */
  @Test fun aDesignedBodyHasTheCardsButtonsBelowItInEveryState() {
    show(designed())
    val host = host()!!
    assertEquals("while it loads", listOf("A note.", "Open the app", "Draft a reply"), texts().distinct())
    assertNull("its script cannot act", host.actions)
    val buttons = height!! - 280f
    assertTrue("room for the buttons: $height", buttons > 20f)
    host.listener!!.onMounted("feed:note", "mount")
    host.listener!!.onContentHeight("feed:note", 200)
    settle()
    assertEquals("a body without any button", listOf("Open the app", "Draft a reply"), texts().distinct())
    assertEquals(200f + buttons, height!!, 1f)
    host.listener!!.onWaiting("feed:note")
    settle()
    assertEquals("while it rests", listOf("A note.", "Open the app", "Draft a reply"), texts().distinct())
    host.listener!!.onFailed("feed:note", "RUNTIME_ERROR", "boom")
    settle()
    assertNull(host())
    assertEquals("and without it", listOf("A note.", "Open the app", "Draft a reply"), texts().distinct())
  }

  @Test fun aCardThatWantsNoBodyIsItsSummaryAndActions() {
    show(withActions("""{"catalog":"taku-nsh-1","body":"summary","params":{"state":{}}}"""))
    assertNull(host())
    assertEquals(listOf("A note.", "Open the app", "Draft a reply"), texts().distinct())
  }

  /** What an earlier release drew with a template the render host no longer has. */
  @Test fun aCardOfARemovedTemplateSettlesOnItsSummaryAndActions() {
    show(withActions("""{"catalog":"taku-nsh-1","project":{"projectId":"taku.memory.message","projectRevision":1,"artifactKey":"taku-memory-message-v2","params":{}}}"""))
    assertEquals("only the summary while it may still be mounted", listOf("A note."), texts())
    host()!!.listener!!.onFailed("feed:note", "ARTIFACT_NOT_FOUND", null)
    settle()
    assertNull(host())
    assertEquals(listOf("A note.", "Open the app", "Draft a reply"), texts().distinct())
  }

  @Test fun anNshCardShowsItsSummaryUntilTheProjectIsMounted() {
    show(nsh())
    assertEquals(listOf("A note."), texts())
    assertNull("a stand-in does not size the card", height)
    host()!!.listener!!.onMounted("feed:note", "mount")
    settle()
    assertTrue(texts().isEmpty())
    assertNotNull(host())
  }

  @Test fun theFrameFollowsTheMeasuredHeight() {
    show(nsh())
    val listener = host()!!.listener!!
    listener.onContentHeight("feed:note", 212)
    settle()
    assertEquals(212f, height)
    listener.onContentHeight("feed:note", 213)
    assertEquals("a rounding step is not a new height", 212f, height)
    listener.onContentHeight("feed:note", 600)
    assertEquals("tabs, sliders and the button below them fit", 600f, height)
    listener.onContentHeight("feed:note", 2_000)
    assertEquals(640f, height)
    listener.onContentHeight("feed:note", 60)
    assertEquals("a card of one row is as low as it is", 60f, height)
    listener.onContentHeight("feed:note", 12)
    assertEquals("and always high enough to touch", 56f, height)
  }

  @Test fun aFailedProjectFallsBackToTheSummaryUntilTheNextRevision() {
    show(nsh())
    val host = host()!!
    host.listener!!.onFailed("feed:note", "RUNTIME_ERROR", "boom")
    settle()
    assertNull(host())
    assertNull("the dropped view keeps no callbacks", host.listener)
    assertEquals(listOf("A note."), texts())
    card = nsh(revision = 2)
    settle()
    assertNotNull(host())
  }

  private fun surfaceOf(host: NshGenUiHostView) = host.getChildAt(0) as SurfaceView

  /** The platform keeps cropping a surface view that is used again to the card before. */
  @Test fun scrollingGivesNoCardTheSurfaceOfAnotherAndKeepsOnlyTheVisibleCardsRunning() {
    val list = LazyListState()
    val cardOf = mutableMapOf<SurfaceView, String>()
    val made = mutableSetOf<NshGenUiHostView>()
    controller.get().setContent {
      TakuTheme {
        LazyColumn(state = list, modifier = Modifier.width(300.dp).height(300.dp)) {
          items(30, key = { it }, contentType = { "card" }) { index ->
            Box(Modifier.height(100.dp)) { CardBody(nsh("note-$index"), 100f, Color.White, {}) }
          }
        }
      }
    }
    settle()
    for (index in (0..27) + (26 downTo 0)) {
      list.requestScrollToItem(index)
      settle()
      val shown = views().filterIsInstance<NshGenUiHostView>().sortedBy { host -> IntArray(2).also(host::getLocationInWindow)[1] }
      made += shown
      shown.forEachIndexed { row, host ->
        val card = "note-${list.layoutInfo.visibleItemsInfo[row].index}"
        assertEquals("one surface, one card", card, cardOf.getOrPut(surfaceOf(host)) { card })
      }
    }
    val visible = views().filterIsInstance<NshGenUiHostView>()
    assertTrue("${visible.size} attached", visible.size in 3..5)
    assertTrue(visible.all { it.listener != null && it.actions != null })
    assertTrue("out of the window a view has no session", (made - visible.toSet()).none { it.isAttachedToWindow })
    controller.get().setContent {}
    settle()
    assertTrue("nothing outlives the list", made.all { it.listener == null && it.actions == null })
  }

  @Test fun anotherCardInTheSamePlaceGetsAViewOfItsOwn() {
    show(nsh())
    val first = host()!!
    card = nsh(revision = 2)
    settle()
    assertTrue("a new version stays in its view", host() === first)
    card = nsh("other")
    settle()
    assertFalse(host() === first)
    assertNull("the one before is let go", first.listener)
  }

  @Test fun aRemovedCardReleasesItsView() {
    show(nsh())
    val host = host()!!
    card = null
    settle()
    assertNull(host())
    assertNull(host.listener)
    assertNull(host.actions)
  }
}
