package org.agentos.agent.home.rig

import android.content.Context
import android.content.Intent
import android.view.Choreographer
import android.view.View
import android.widget.LinearLayout
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.agentos.agent.home.ui.CardContent
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

/** A pressed card holds the focus. Whatever takes it off the Feed, the Feed goes on. */
class FocusedCardLeavesTest {
  private data class Card(val id: Int, val web: Boolean, val height: Int, val revision: Int = 0)
  private data class Feed(val cards: List<Card>)

  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private fun <T> main(block: () -> T): T { var r: Result<T>? = null; instrumentation.runOnMainSync { r = runCatching(block) }; return r!!.getOrThrow() }
  private fun frames(n: Int) = repeat(n) {
    val latch = java.util.concurrent.CountDownLatch(1)
    main { Choreographer.getInstance().postFrameCallback { latch.countDown() } }
    latch.await(1, java.util.concurrent.TimeUnit.SECONDS)
  }

  /** What ended a frame outside the recomposer, such as a layout pass. It would end the process, and with it the count. */
  @Volatile private var escaped: Throwable? = null
  private fun guardMain() = android.os.Handler(android.os.Looper.getMainLooper()).post {
    while (true) try { android.os.Looper.loop(); return@post } catch (e: Throwable) { escaped = e }
  }

  private class Surface(context: Context) : LinearLayout(context) {
    val inner = View(context).apply { isFocusableInTouchMode = true }.also { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }
  }

  /** The Feed's list with cards that hold the focus and cards that cannot, on a recomposer whose failure is caught. */
  private inner class Stage(val activity: PictureActivity, val safe: Boolean) {
    var feed by mutableStateOf(Feed(emptyList()))
    val list = LazyListState()
    val surfaces = HashMap<Int, Surface>()
    @Volatile var failure: Throwable? = null
    private val job = Job()
    private val scope = CoroutineScope(AndroidUiDispatcher.CurrentThread + job + CoroutineExceptionHandler { _, e -> failure = e })
    private val recomposer = Recomposer(scope.coroutineContext)
    private val view = ComposeView(activity)

    init {
      scope.launch(start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
      view.setParentCompositionContext(recomposer)
      view.setContent { Show(feed) }
      activity.setContentView(view)
    }

    @Composable private fun Show(state: Feed) = LazyColumn(Modifier.fillMaxSize(), list, verticalArrangement = Arrangement.spacedBy(16.dp)) {
      item(key = "header", contentType = "header") { Spacer(Modifier.height(40.dp)) }
      items(state.cards, key = { it.id }, contentType = { "card" }) { card ->
        Row(Modifier.fillMaxWidth().animateItem(fadeInSpec = spring(), placementSpec = spring())) {
          Box(Modifier.fillMaxWidth().height(card.height.dp)) {
            if (card.web) key(card.revision) {
              val surface = remember { Surface(activity).also { surfaces[card.id] = it } }
              if (safe) CardContent({ surface }, {}, Modifier.fillMaxSize()) else AndroidView({ surface }, Modifier.fillMaxSize(), onRelease = {})
            }
          }
        }
      }
      item(key = "more", contentType = "more") { Spacer(Modifier.height(1.dp)) }
    }

    fun close() { runCatching { activity.setContentView(View(activity)) }; recomposer.cancel(); job.cancel() }
  }

  /** The same [ROUNDS] situations each time: how the card left and where it was, with how often that went well or not. */
  private fun leave(safe: Boolean, touch: Boolean = true): Map<String, Int> {
    instrumentation.setInTouchMode(touch)
    val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, PictureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as PictureActivity
    guardMain()
    val out = sortedMapOf<String, Int>(); 
    try {
      for (seed in 1..ROUNDS) {
        escaped = null; val random = Random(seed); val stage = main { Stage(activity, safe) }
        val n = random.nextInt(8, 14)
        // Mostly one card that can hold the focus, above cards that cannot: then the search goes on to the rows below.
        val pressed = random.nextInt(3); val others = random.nextInt(6)
        val cards = List(n) { Card(it, it == pressed || others == 0 && random.nextInt(3) == 0, random.nextInt(80, 420)) }
        main { stage.feed = Feed(cards) }; frames(2)
        main { stage.list.requestScrollToItem(pressed + 1) }; frames(2)
        val held = main { stage.surfaces[pressed]?.inner?.requestFocus() == true && stage.surfaces[pressed]!!.inner.isFocused }
        val scroll = random.nextInt(4)
        val by = when (scroll) { 0 -> 0f; 1 -> random.nextInt(-300, 300).toFloat(); 2 -> -random.nextInt(600, 3000).toFloat(); else -> random.nextInt(600, 3000).toFloat() }
        repeat(6) { main { stage.list.dispatchRawDelta(by / 6) }; frames(1) }
        val kept = main { stage.surfaces[pressed]?.inner?.isFocused == true }
        val way = random.nextInt(4)
        main {
          val now = stage.feed.cards
          stage.feed = Feed(when (way) {
            0 -> now.filter { it.id != pressed }
            1 -> now.filter { it.id != pressed && random.nextBoolean() }
            2 -> emptyList()
            else -> now.map { if (it.id == pressed) it.copy(revision = 1) else it }
          })
        }
        frames(3)
        val name = "${listOf("one", "many", "all", "replaced")[way]} ${listOf("still", "near", "above", "below")[scroll]}${if (held) "" else " (never held)"}${if (kept) "" else " (lost on the way)"}"
        val bad = stage.failure ?: escaped
        val key = if (bad == null) "$name ok" else "$name FAILED ${bad.message.orEmpty().take(110)}"
        if (bad != null && key !in out) android.util.Log.i("FocusedCard", "seed $seed n $n pressed $pressed by $by $key")
        out[key] = (out[key] ?: 0) + 1
        main { stage.close() }
      }
    } finally { main { activity.finish() } }
    return out
  }

  private fun report(name: String, seen: Map<String, Int>) = seen.also { it.forEach { (k, v) -> android.util.Log.i("FocusedCard", "$name | $v | $k") } }
  private fun failed(seen: Map<String, Int>, how: String = "") = seen.filterKeys { "FAILED" in it && it.startsWith(how) }.values.sum()

  /** Without the rule the same rounds end the Feed, so the test below means something. */
  @Test fun withoutTheRuleTheFeedEnds() {
    val seen = report("without", leave(safe = false))
    assertTrue(seen.toString(), failed(seen, "replaced") > 0 && failed(seen) > failed(seen, "replaced"))
  }
  @Test fun aCardThatLeavesGivesUpTheFocus() { val seen = report("with", leave(safe = true)); assertEquals(seen.toString(), 0, failed(seen)) }
  @Test fun alsoWithAKeyboard() { val seen = report("with, keyboard", leave(safe = true, touch = false)); assertEquals(seen.toString(), 0, failed(seen)) }

  private companion object { const val ROUNDS = 70 }
}
