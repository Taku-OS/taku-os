package org.agentos.agent.home.ui

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Where the pills of the pinned row stand as pins come and go, on a screen that is too narrow for three of them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, qualifiers = "w200dp-h900dp")
class PinnedRowTest {
  private val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
  private val scope = MainScope()
  private val repo = FeedRepository(activity.get(), emptyList()) { JSONObject("""{"cards":[]}""") }
  private val controller = HomeController(activity.get(), repo, ReactCardPool(activity.get()), scope)
  private val density = activity.get().resources.displayMetrics.density

  private fun publish(id: String) = repo.publishCard(JSONObject("""
    {"schema":"taku.feed-card/1","id":"$id","source":{"id":"agent","app":"Notes"},"summary":"$id",
     "pin":{"label":"A pill of some width $id","icon":{"kind":"pixel","glyph":"chat"}},
     "ui":{"catalog":"taku-nsh-1","project":{"projectId":"taku.$id","projectRevision":1,"artifactKey":"key"}}}
  """), FeedOrigin.GUI)

  private fun views(view: View): List<View> =
    listOf(view) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { views(group.getChildAt(it)) } } ?: emptyList())
  private fun roots() = views(activity.get().window.decorView).filterIsInstance<RootForTest>()

  private fun settle() = repeat(4) {
    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
    // Compose lays out while drawing when its own size stays, and Robolectric does not draw.
    roots().forEach { it.measureAndLayoutForTest() }
  }
  /** Where the pill of [id] was when it was last laid out. */
  private fun left(id: String) = controller.pinBounds(id)!!.left / density
  /** To the pill of "b", as a finger leaves the row. */
  private fun scrollToTheSecond() {
    val by = left("b") - left("a")
    val row = roots().flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }.first { it.config.getOrNull(SemanticsActions.ScrollBy) != null }
    row.config[SemanticsActions.ScrollBy].action!!.invoke(by * density, 0f)
    settle()
  }

  @Before fun showThreePins() {
    for (id in listOf("a", "b", "c", "new")) publish(id)
    listOf("a", "b", "c").forEachIndexed { index, id -> repo.pin(id, FeedOrigin.GUI, index) }
    activity.get().setContent { TakuTheme { PinnedRow(repo.state.collectAsState().value.pins, controller, null) } }
    settle()
  }

  @After fun close() {
    activity.pause().stop().destroy()
    scope.cancel()
    settle()
  }

  @Test fun aPinThatComesFirstIsSeenAtTheStartOfTheRow() {
    val start = left("a")
    controller.pinToTop("new")
    settle()
    assertEquals(start, left("new"), 0.5f)
    assertTrue(left("a") > start)
  }

  @Test fun itIsSeenAlsoWhereTheRowWasScrolledAway() {
    val start = left("a")
    scrollToTheSecond()
    assertEquals(start, left("b"), 1f)
    controller.pinToTop("new")
    settle()
    assertEquals(start, left("new"), 0.5f)
  }

  @Test fun anyOtherChangeLeavesTheRowWhereItIs() {
    scrollToTheSecond()
    val before = left("b")
    repo.pin("new", FeedOrigin.GUI, 3)
    settle()
    assertEquals(before, left("b"), 0.5f)
    repo.unpin("a", FeedOrigin.GUI)
    settle()
    assertEquals(before, left("b"), 0.5f)
  }
}
