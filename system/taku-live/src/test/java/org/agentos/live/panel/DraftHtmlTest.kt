package org.agentos.live.panel

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

class DraftHtmlTest {
    private val draft = """<div data-title="番茄钟">25:00</div>"""
    private val script = "<script>start()</script>"

    private val start = """<button id="start">Start</button>"""
    private val pause = """<button id="pause">Pause</button>"""
    private val countdown = """<div data-title="Countdown"><span id="time" class="large" style="color:red">25:00</span>$start$pause<button id="reset">Reset</button></div>"""
    private val checklist = """<div data-title="Checklist"><h2 class="heading">Packing</h2><button id="hat">Hat</button><button id="bag">Bag</button></div>"""

    @Test
    fun `markup and script split and rejoin a working panel`() {
        val built = "$countdown\n$script"
        assertEquals(countdown, DraftHtml.markup(built))
        assertEquals(script, DraftHtml.script(built))
        assertEquals(built, DraftHtml.markup(built) + "\n" + DraftHtml.script(built))
        assertEquals(checklist, DraftHtml.markup(checklist))
        assertEquals("", DraftHtml.script(checklist))
    }

    @Test
    fun `an element with an id can change style class or words`() {
        assertTrue(DraftHtml.sameShape(countdown, countdown.replace("red", "blue")))
        assertTrue(DraftHtml.sameShape(countdown, countdown.replace("large", "small")))
        assertTrue(DraftHtml.sameShape(countdown, countdown.replace("Start", "Go")))
        assertTrue(DraftHtml.sameShape(checklist, checklist.replace("Hat", "Cap")))
    }

    @Test
    fun `the same elements must stay in order with their tags and ids`() {
        assertFalse(DraftHtml.sameShape(countdown, countdown.replace(pause, "$pause<button id=\"lap\">Lap</button>")))
        assertFalse(DraftHtml.sameShape(countdown, countdown.replace(pause, "")))
        assertFalse(DraftHtml.sameShape(countdown, countdown.replace(start + pause, pause + start)))
        assertFalse(DraftHtml.sameShape(countdown, countdown.replace("span", "strong")))
        assertFalse(DraftHtml.sameShape(countdown, countdown.replace("start", "begin")))
    }

    @Test
    fun `an element without an id must keep its attributes and words`() {
        assertFalse(DraftHtml.sameShape(checklist, checklist.replace("heading", "small")))
        assertFalse(DraftHtml.sameShape(checklist, checklist.replace("Packing", "Shopping")))
    }

    @Test
    fun `duplicate ids and empty fragments never match`() {
        val duplicate = checklist.replace("bag", "hat")
        assertFalse(DraftHtml.sameShape(checklist, duplicate))
        assertFalse(DraftHtml.sameShape(duplicate, duplicate))
        assertFalse(DraftHtml.sameShape("", ""))
        assertFalse(DraftHtml.sameShape("", checklist))
        assertFalse(DraftHtml.sameShape(checklist, ""))
    }

    @Test
    fun `only the fragment is kept of what a model wrote`() {
        assertEquals("<div id=\"panel\">a</div>", DraftHtml.fragment("<div id=\"panel\">a</div>"))
        assertEquals("<div id=\"panel\">a</div>", DraftHtml.fragment("Here it is:\n```html\n<div id=\"panel\">a</div>\n```\n"))
        assertEquals("<div id=\"panel\">half", DraftHtml.fragment("```html\n<div id=\"panel\">half"))
        assertEquals("", DraftHtml.fragment("I cannot do that."))
        assertEquals(DraftHtml.MAX, DraftHtml.fragment("<div>" + "x".repeat(10_000)).length)
    }

    @Test
    fun `a draft has to be a whole element`() {
        assertTrue(DraftHtml.usable("<div class=\"card\" id=\"panel\">a</div>"))
        assertFalse(DraftHtml.usable("<div class=\"card\" id=\"panel\">half"))
        assertFalse(DraftHtml.usable(""))
        assertFalse(DraftHtml.usable("<b></b>"))
    }

    @Test
    fun `a built panel keeps the fragment and one script without leading prose or a code fence`() {
        val built = "$draft\n$script"
        assertEquals(built, DraftHtml.built(built))
        assertEquals(built, DraftHtml.built("Here it is:\n```html\n$built\n```"))
    }

    @Test
    fun `a build needs exactly one script at the end and must fit the limit`() {
        assertNull(DraftHtml.built(draft))
        assertNull(DraftHtml.built(draft + script + script))
        assertNull(DraftHtml.built("$draft$script extra"))
        val padding = " ".repeat(DraftHtml.MAX_BUILT - draft.length - script.length)
        val full = draft + padding + script
        assertEquals(full, DraftHtml.built(full))
        assertNull(DraftHtml.built("$draft $padding$script"))
    }

    @Test
    fun `a second script is rejected even when the first tag uses uppercase HTML`() {
        assertNull(DraftHtml.built("$draft<SCRIPT>first()</SCRIPT>$script"))
    }

    @Test
    fun `only the first element can name the panel`() {
        assertEquals("番茄钟", DraftHtml.title(draft))
        assertNull(DraftHtml.title("<section>$draft</section>"))
        assertEquals("Today", DraftHtml.title("""<section data-title=" Today ">$draft</section>"""))
    }

    @Test
    fun `the built page allows inline scripts but has no network or phone bridge`() {
        val page = DraftShell.built(draft + script)
        val policy = "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'"
        assertTrue(page.contains("content=\"$policy\""))
        assertTrue(page.contains(draft + script))
        assertFalse(page.contains(DraftShell.HOST))
    }

    @Test
    fun `the page admits no script but its own and loads nothing`() {
        val page = DraftShell.PAGE
        assertTrue(page.contains("default-src 'none'; style-src 'unsafe-inline'; script-src 'nonce-taku'"))
        assertTrue(page.contains("<script nonce=\"taku\">"))
        assertEquals("one script, the page's own", 1, Regex("<script").findAll(page).count())
        assertTrue(page.contains("window.${DraftShell.HOST}.post"))
        assertFalse(page.contains("\$HOST"))
        assertFalse(Regex("https?://").containsMatchIn(page))
    }

    @Test
    fun `the model is asked for a new panel or for a change to the one that is there`() {
        assertEquals("番茄钟", DraftWriter.words(DraftPanel.Ask(listOf("番茄钟"), null, null)))
        assertEquals("Make one panel from these requests, in order:\n- 番茄钟\n- 加暂停", DraftWriter.words(DraftPanel.Ask(listOf("番茄钟", "加暂停"), null, null)))

        val change = DraftWriter.words(DraftPanel.Ask(listOf("改成绿色"), "<div id=\"panel\"><b id=\"t\">a</b></div>", "<b id=\"t\">a</b>"))
        assertTrue(change.startsWith("Current panel:\n<div id=\"panel\"><b id=\"t\">a</b></div>\n\n"))
        assertTrue(change.contains("The user pointed at this element, so the change is about it unless they say otherwise:\n<b id=\"t\">a</b>\n\n"))
        assertTrue(change.contains("Change requested:\n- 改成绿色\n\n"))
        assertFalse(DraftWriter.words(DraftPanel.Ask(listOf("改成绿色"), "<div id=\"panel\"></div>", null)).contains("pointed"))
    }

    @Test
    fun `the builder gets requests in order then the approved draft even without history`() {
        val revision = DraftPanel.Revision(draft, listOf("番茄钟", "加暂停"))
        assertEquals("What the user asked for, oldest first:\n- 番茄钟\n- 加暂停\n\nThe approved draft:\n$draft", DraftWriter.built(revision))
        assertEquals("The approved draft:\n$draft", DraftWriter.built(DraftPanel.Revision(draft, emptyList())))
    }

    @Test
    fun `a streamed question sends the rules before the user prompt and respects the token budget`() {
        val question = JSONObject(DraftWriter.question(DraftWriter.BUILD, draft, 6_000).toString())
        assertEquals(DraftWriter.MODEL, question.getString("model"))
        assertTrue(question.getBoolean("stream"))
        assertEquals(6_000, question.getInt("max_tokens"))
        assertEquals(0.2, question.getDouble("temperature"), 0.0)
        assertEquals("low", question.getJSONObject("reasoning").getString("effort"))
        assertEquals("""["Cerebras","Groq"]""", question.getJSONObject("provider").getJSONArray("order").toString())
        val messages = question.getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals(DraftWriter.BUILD, messages.getJSONObject(0).getString("content"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals(draft, messages.getJSONObject(1).getString("content"))
    }

    @Test
    fun `a refusal is told in words the model can pass on`() {
        assertEquals("the draft model's key was refused", DraftWriter.refusal(401, "{}"))
        assertEquals("the draft model's account has no credit left", DraftWriter.refusal(402, """{"error":{"message":"x"}}"""))
        assertEquals("the draft model is rate limited", DraftWriter.refusal(429, ""))
        assertEquals("the draft model answered HTTP 500 boom", DraftWriter.refusal(500, """{"error":{"message":"boom"}}"""))
    }
}
