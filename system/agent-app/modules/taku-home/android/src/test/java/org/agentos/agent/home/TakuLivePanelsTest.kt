package org.agentos.agent.home

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.agentos.agent.home.assistant.TakuLivePanels
import org.agentos.agent.home.panels.LivePanels
import org.agentos.live.panel.DraftPanel
import org.agentos.live.skydive.HomeAsk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TakuLivePanelsTest {
  private val scope = TestScope()
  private val opened = mutableListOf<String>()
  private val told = mutableListOf<String>()
  private var shown: String? = null
  private val timer = """<div data-title="Timer" id="timer" style="color:red"><button>Start</button></div>"""
  private val blue = timer.replace("red", "blue")
  private val tea = """<div data-title="Tea">Steep for three minutes</div>"""
  private val script = "<script>start()</script>"
  private val writer = object : DraftPanel.Writer {
    val asks = mutableListOf<DraftPanel.Ask>()
    var next = timer
    var pause = false
    val builds = mutableListOf<String>()
    var make: suspend (String) -> String = { it + script }

    override suspend fun write(ask: DraftPanel.Ask, heard: (String) -> Unit): String {
      asks += ask
      if (pause) {
        heard("<div>half")
        awaitCancellation()
      }
      return next
    }

    override suspend fun build(revision: DraftPanel.Revision): String {
      builds += revision.html
      return make(revision.html)
    }
  }
  private lateinit var panels: TakuLivePanels

  @Before
  fun startSession() {
    clearPanels()
    panels = TakuLivePanels(scope, { writer }, { told += it }, { opened += it }, { shown })
  }

  @After
  fun clearPanels() {
    LivePanels.listener = null
    LivePanels.state.value.forEach { LivePanels.remove(it.id) }
  }

  private fun showTimer(): String {
    panels.write("count down", fresh = false)
    scope.runCurrent()
    return opened.single().also { shown = it }
  }

  @Test
  fun `with nothing shown a request opens a new page and the draft names it`() = scope.runTest {
    panels.write("count down", fresh = false)
    val id = opened.single()
    assertTrue(LivePanels.get(id)!!.writing)
    runCurrent()
    val panel = LivePanels.state.value.single()
    assertEquals(id, panel.id)
    assertEquals("Timer", panel.title)
    assertEquals(timer, panel.draft)
    assertFalse(panel.writing)
    assertFalse(panel.building)
    assertEquals(listOf(timer), writer.builds)
    assertEquals(timer + script, panel.built)
    assertEquals(DraftPanel.Ask(listOf("count down"), null, null), writer.asks.single())
  }

  @Test
  fun `a change uses the shown draft and the selected element without opening a page`() = scope.runTest {
    val id = showTimer()
    val button = "<button>Start</button>"
    LivePanels.listener!!.selected(id, button)
    writer.next = timer.replace("Start", "Go")
    panels.write("rename to Go", fresh = false)
    runCurrent()
    assertEquals(DraftPanel.Ask(listOf("rename to Go"), timer, button), writer.asks.last())
    assertEquals(writer.next, LivePanels.get(id)!!.draft)
    assertEquals(listOf(id), opened)
  }

  @Test
  fun `fresh opens another panel even while a live panel is shown`() = scope.runTest {
    val first = showTimer()
    writer.next = tea
    panels.write("brew tea", fresh = true)
    runCurrent()
    assertNull(writer.asks.last().current)
    assertEquals(listOf(timer, tea), LivePanels.state.value.map { it.draft })
    assertEquals(first, opened.first())
    assertEquals(LivePanels.state.value.map { it.id }, opened)
  }

  @Test
  fun `done says the panel works already without changing it`() = scope.runTest {
    val id = showTimer()
    val before = LivePanels.get(id)
    assertTrue(panels.done().contains("works already"))
    runCurrent()
    assertEquals(before, LivePanels.get(id))
    assertEquals(listOf(timer), writer.builds)
    assertEquals(1, writer.asks.size)
    assertTrue(told.isEmpty())
  }

  @Test
  fun `a colour change keeps the running script without another build`() = scope.runTest {
    val id = showTimer()
    writer.next = blue
    panels.write("make it blue", fresh = false)
    runCurrent()
    assertEquals(listOf(timer), writer.builds)
    assertEquals("$blue\n$script", LivePanels.get(id)!!.built)
    assertFalse(LivePanels.get(id)!!.building)
  }

  @Test
  fun `a saved panel supplies its script for a colour change and its original build for undo`() = scope.runTest {
    val id = LivePanels.create("Timer").id
    val saved = "<script>resume()</script>"
    LivePanels.update(id) { it.copy(draft = timer, built = timer + saved) }
    shown = id
    writer.next = blue
    panels.write("make it blue", fresh = false)
    runCurrent()
    assertEquals("$blue\n$saved", LivePanels.get(id)!!.built)
    panels.undo()
    runCurrent()
    assertEquals(timer + saved, LivePanels.get(id)!!.built)
    assertTrue(writer.builds.isEmpty())
  }

  @Test
  fun `a structural change builds once and replaces the running panel`() = scope.runTest {
    val id = showTimer()
    val result = CompletableDeferred<String>()
    writer.make = { result.await() }
    writer.next = tea
    panels.write("for tea", fresh = false)
    runCurrent()
    assertEquals(timer, writer.asks.last().current)
    assertTrue(LivePanels.get(id)!!.building)
    assertEquals(listOf(timer, tea), writer.builds)
    val built = tea + "<script>steep()</script>"
    result.complete(built)
    runCurrent()
    val panel = LivePanels.get(id)!!
    assertEquals(tea, panel.draft)
    assertEquals(built, panel.built)
    assertFalse(panel.building)
    assertEquals(listOf(timer, tea), writer.builds)
  }

  @Test
  fun `a failed build shows the new draft and tells the model once`() = scope.runTest {
    val id = showTimer()
    writer.make = { error("offline") }
    writer.next = tea
    panels.write("for tea", fresh = false)
    runCurrent()
    val panel = LivePanels.get(id)!!
    assertEquals(tea, panel.draft)
    assertNull(panel.built)
    assertFalse(panel.building)
    assertTrue(told.single().contains("offline"))
  }

  @Test
  fun `a reply without a script leaves the draft and tells the model once`() = scope.runTest {
    writer.make = { it }
    val panel = LivePanels.get(showTimer())!!
    assertEquals(timer, panel.draft)
    assertNull(panel.built)
    assertFalse(panel.building)
    assertEquals(1, told.size)
  }

  @Test
  fun `a second request cancels the build and publishes only the new result`() = scope.runTest {
    var cancelled = false
    writer.make = {
      try {
        awaitCancellation()
      } finally {
        cancelled = true
      }
    }
    val id = showTimer()
    assertTrue(LivePanels.get(id)!!.building)
    writer.make = { it + script }
    writer.next = tea
    panels.write("for tea", fresh = false)
    runCurrent()
    assertTrue(cancelled)
    assertEquals(listOf(timer, tea), writer.builds)
    assertEquals(tea + script, LivePanels.get(id)!!.built)
    assertFalse(LivePanels.get(id)!!.building)
    assertTrue(told.isEmpty())
  }

  @Test
  fun `a cancelled builder returning a late result cannot overwrite the replacement`() = scope.runTest {
    val late = CompletableDeferred<Unit>()
    writer.make = { html ->
      try {
        awaitCancellation()
      } catch (_: CancellationException) {
        withContext(NonCancellable) { late.await() }
        html + script
      }
    }
    val id = showTimer()
    writer.make = { it + script }
    writer.next = tea
    panels.write("for tea", fresh = false)
    runCurrent()
    assertEquals(tea + script, LivePanels.get(id)!!.built)
    late.complete(Unit)
    runCurrent()
    assertEquals(tea + script, LivePanels.get(id)!!.built)
  }

  @Test
  fun `close removes the shown panel`() = scope.runTest {
    val id = showTimer()
    panels.close()
    assertNull(LivePanels.get(id))
  }

  @Test
  fun `reorder leaves other titles to home and moves live panels by title`() = scope.runTest {
    val first = showTimer()
    val second = LivePanels.create("Tea").id
    assertNull(panels.reorder(HomeAsk.Panel("Weather", null)))
    assertEquals(listOf(first, second), LivePanels.state.value.map { it.id })
    assertNotNull(panels.reorder(HomeAsk.Panel("Tea", "Timer")))
    assertEquals(listOf(second, first), LivePanels.state.value.map { it.id })
  }

  @Test
  fun `the page buttons undo a finished change and remove their own panel`() = scope.runTest {
    val id = showTimer()
    writer.next = tea
    panels.write("for tea", fresh = false)
    runCurrent()
    assertEquals(tea, LivePanels.get(id)!!.draft)
    shown = null
    val listener = LivePanels.listener!!
    listener.pressed(id, "undo")
    assertEquals(timer, LivePanels.get(id)!!.draft)
    runCurrent()
    assertEquals(listOf(timer, tea), writer.builds)
    assertEquals(timer + script, LivePanels.get(id)!!.built)
    listener.pressed(id, "close")
    assertNull(LivePanels.get(id))
    assertTrue(told.last().contains("removed"))
  }

  @Test
  fun `shut discards a half written new panel and keeps settled drafts`() = scope.runTest {
    val id = LivePanels.create("Timer").id
    LivePanels.update(id) { it.copy(draft = timer) }
    val settled = LivePanels.get(id)!!
    writer.pause = true
    panels.write("another", fresh = true)
    runCurrent()
    assertTrue(LivePanels.state.value.last().writing)
    panels.shut()
    runCurrent()
    assertNull(LivePanels.listener)
    assertEquals(listOf(settled), LivePanels.state.value)
  }

  @Test
  fun `shut restores the last complete draft during a rewrite`() = scope.runTest {
    val id = showTimer()
    val settled = LivePanels.get(id)
    writer.pause = true
    panels.write("change it", fresh = false)
    runCurrent()
    assertEquals("<div>half", LivePanels.get(id)!!.draft)
    assertTrue(LivePanels.get(id)!!.writing)
    assertEquals(timer + script, LivePanels.get(id)!!.built)
    panels.shut()
    runCurrent()
    assertEquals(settled, LivePanels.get(id))
  }

  @Test
  fun `shut drops every unfinished panel even with several drafts in this session`() = scope.runTest {
    val id = showTimer()
    val settled = LivePanels.get(id)!!
    writer.pause = true
    panels.write("another", fresh = true)
    panels.write("one more", fresh = true)
    runCurrent()
    assertEquals(2, LivePanels.state.value.count { it.writing })
    panels.shut()
    runCurrent()
    assertEquals(listOf(settled), LivePanels.state.value)
  }

  @Test
  fun `shut during a rewrite does not restart the previous unfinished build`() = scope.runTest {
    writer.make = { awaitCancellation() }
    val id = showTimer()
    assertTrue(LivePanels.get(id)!!.building)
    writer.pause = true
    panels.write("change it", fresh = false)
    runCurrent()
    assertTrue(LivePanels.get(id)!!.writing)
    writer.make = { it + script }
    panels.shut()
    runCurrent()
    assertEquals(listOf(timer), writer.builds)
    assertNull(LivePanels.get(id)!!.built)
  }

  @Test
  fun `shut clears writing and building across panels`() = scope.runTest {
    writer.make = { awaitCancellation() }
    val id = showTimer()
    writer.pause = true
    panels.write("another", fresh = true)
    runCurrent()
    assertTrue(LivePanels.get(id)!!.building)
    assertTrue(LivePanels.state.value.last().writing)
    panels.shut()
    runCurrent()
    assertEquals(id, LivePanels.state.value.single().id)
    assertFalse(LivePanels.state.value.any { it.writing || it.building })
  }

  @Test
  fun `undo during a build cannot publish a script for a different draft`() = scope.runTest {
    val id = showTimer()
    writer.make = { awaitCancellation() }
    writer.next = tea
    panels.write("for tea", fresh = false)
    runCurrent()
    assertTrue(LivePanels.get(id)!!.building)
    LivePanels.listener!!.pressed(id, "undo")
    runCurrent()
    val panel = LivePanels.get(id)!!
    assertFalse(panel.building)
    assertEquals(timer + script, panel.built)
    assertEquals(listOf(timer, tea), writer.builds)
  }
}
