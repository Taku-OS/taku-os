package org.agentos.live.panel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class DraftPanelTest {
    private val scope = TestScope(StandardTestDispatcher())

    /** Each call waits until the test answers it. */
    private class Writer : DraftPanel.Writer {
        class Call(val ask: DraftPanel.Ask, val heard: (String) -> Unit, val answer: CompletableDeferred<String> = CompletableDeferred()) {
            var cancelled = false
        }

        val calls = ArrayList<Call>()

        override suspend fun build(revision: DraftPanel.Revision): String = error("drafting should not build")

        override suspend fun write(
            ask: DraftPanel.Ask,
            heard: (String) -> Unit,
        ): String {
            val call = Call(ask, heard).also { calls += it }
            try {
                return call.answer.await()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                call.cancelled = true
                throw cancelled
            }
        }
    }

    private class Surface : DraftPanel.Surface {
        val shown = ArrayList<Pair<String, Boolean>>()
        var closed = 0

        override fun show(
            html: String,
            writing: Boolean,
        ) {
            shown += html to writing
        }

        override fun close() {
            closed++
        }
    }

    private val writer = Writer()
    private val surface = Surface()
    private val failures = ArrayList<String>()
    private val panel = DraftPanel(scope, writer, surface, failed = { failures += it })

    private fun card(text: String) = """<div class="card" id="panel">$text</div>"""

    private fun answer(html: String) {
        writer.calls.last().answer.complete(html)
        scope.runCurrent()
    }

    @Test
    fun `a new panel appears as it is written and settles as the first revision`() = scope.runTest {
        panel.request("番茄钟，25 分钟")
        runCurrent()
        assertTrue(panel.isOpen)
        assertEquals(DraftPanel.Ask(listOf("番茄钟，25 分钟"), null, null), writer.calls.single().ask)
        assertEquals("" to true, surface.shown.first())

        writer.calls.single().heard("```html\n<div class=\"card\" id=\"panel\">25")
        assertEquals("<div class=\"card\" id=\"panel\">25" to true, surface.shown.last())
        assertNull("nothing to save while it is being written", panel.settled())

        answer("```html\n${card("25:00")}\n```")
        assertEquals(card("25:00") to false, surface.shown.last())
        assertEquals(card("25:00"), panel.settled()?.html)
        assertEquals(listOf("番茄钟，25 分钟"), panel.settled()?.requests)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun `a change is written from the last revision and the element the user pointed at`() = scope.runTest {
        panel.request("番茄钟")
        runCurrent()
        answer(card("<button id=\"go\">开始</button>"))
        panel.select("<button id=\"go\">开始</button>")
        panel.request("改成绿色")
        runCurrent()
        assertEquals(DraftPanel.Ask(listOf("改成绿色"), card("<button id=\"go\">开始</button>"), "<button id=\"go\">开始</button>"), writer.calls.last().ask)
        answer(card("<button id=\"go\" style=\"background:var(--green)\">开始</button>"))
        assertEquals(listOf("番茄钟", "改成绿色"), panel.settled()?.requests)

        panel.request("标题改成今晚")
        runCurrent()
        assertNull("pointing lasts for one change", writer.calls.last().ask.selected)
        panel.close()
    }

    @Test
    fun `a request that arrives during a rewrite replaces it and both are written together`() = scope.runTest {
        panel.request("番茄钟")
        runCurrent()
        answer(card("a"))
        panel.request("加一个暂停按钮")
        runCurrent()
        val first = writer.calls.last()
        panel.request("再加一个重置按钮")
        runCurrent()
        assertTrue(first.cancelled)
        assertEquals(DraftPanel.Ask(listOf("加一个暂停按钮", "再加一个重置按钮"), card("a"), null), writer.calls.last().ask)
        answer(card("b"))
        assertEquals(card("b"), panel.settled()?.html)
        assertEquals(listOf("番茄钟", "加一个暂停按钮", "再加一个重置按钮"), panel.settled()?.requests)
    }

    @Test
    fun `undo drops what is being written, then goes back one revision, then has nothing left`() = scope.runTest {
        panel.request("一")
        runCurrent()
        answer(card("1"))
        panel.request("二")
        runCurrent()
        answer(card("2"))
        panel.request("三")
        runCurrent()

        assertTrue(panel.undo())
        runCurrent()
        assertTrue(writer.calls.last().cancelled)
        assertEquals(card("2") to false, surface.shown.last())
        assertFalse(panel.isWriting)

        assertTrue(panel.undo())
        assertEquals(card("1") to false, surface.shown.last())
        assertEquals(listOf("一"), panel.settled()?.requests)
        assertFalse(panel.undo())

        panel.request("四")
        runCurrent()
        assertEquals("what was dropped is not asked for again", listOf("四"), writer.calls.last().ask.requests)
        panel.close()
    }

    @Test
    fun `a failed change says why and leaves the draft as it was`() = scope.runTest {
        panel.request("一")
        runCurrent()
        answer(card("1"))
        panel.request("二")
        runCurrent()
        writer.calls.last().answer.completeExceptionally(IOException("the draft model is rate limited"))
        runCurrent()
        assertEquals(listOf("the draft model is rate limited"), failures)
        assertEquals(card("1") to false, surface.shown.last())
        assertEquals(0, surface.closed)

        panel.request("三")
        runCurrent()
        answer("Sorry, I cannot do that.")
        assertEquals("the draft model wrote nothing that can be shown", failures.last())
        assertEquals(card("1"), panel.settled()?.html)
    }

    @Test
    fun `a first draft that fails leaves nothing open`() = scope.runTest {
        panel.request("一")
        runCurrent()
        writer.calls.last().answer.completeExceptionally(IOException("the draft model could not be reached"))
        runCurrent()
        assertFalse(panel.isOpen)
        assertEquals(1, surface.closed)
        assertNull(panel.settled())
    }

    @Test
    fun `closing discards everything and stops the writer`() = scope.runTest {
        panel.request("一")
        runCurrent()
        answer(card("1"))
        panel.request("二")
        runCurrent()
        panel.close()
        runCurrent()
        assertTrue(writer.calls.last().cancelled)
        assertFalse(panel.isOpen)
        assertNull(panel.settled())
        assertFalse(panel.undo())
    }

    @Test
    fun `an initial revision is the starting point for changes and the limit of undo`() = scope.runTest {
        val initial = DraftPanel.Revision(card("25:00"), listOf("番茄钟"))
        val resumed = DraftPanel(scope, writer, surface, failed = { error(it) }, initial = initial)
        assertFalse(resumed.undo())
        assertEquals(initial, resumed.settled())

        resumed.request("改成十分钟")
        runCurrent()
        assertEquals(DraftPanel.Ask(listOf("改成十分钟"), initial.html, null), writer.calls.single().ask)
        answer(card("10:00"))
        assertEquals(listOf("番茄钟", "改成十分钟"), resumed.settled()?.requests)
        assertTrue(resumed.undo())
        assertEquals(initial, resumed.settled())
        assertEquals(initial.html to false, surface.shown.last())
        assertFalse(resumed.undo())
    }
}
