// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Tasks run only when the test drains them, so a broker answer can be held back while other things happen. */
private class Queue {
    val pending = java.util.concurrent.ConcurrentLinkedDeque<() -> Unit>()
    fun post(task: () -> Unit) { pending.addLast(task) }
    fun drain() { while (true) (pending.pollFirst() ?: return).invoke() }
}

/** The page as [AudioHomeActivity] wires it: real [AudioHomeRequests] and [AudioSettings], broker fake below them. */
private class Page(val context: Context) {
    val io = Queue()
    val ui = Queue()
    var gone = false
    var snapshot: AudioSettingsSnapshot? = null
    var failure: AudioSettingsFailure? = null
    /** Runs on the io thread after the broker answered and before the answer is handed to the page. */
    @Volatile var afterAnswer: ((AudioSettingsCommand) -> Unit)? = null
    var fail = false
    val finished = ArrayList<AudioSettingsCommand>()
    val requests = AudioHomeRequests(
        execute = { command ->
            if (fail) throw AudioSettingsFailure("BROKER_UNAVAILABLE", "scripted failure")
            AudioSettings.execute(context, command).also { afterAnswer?.invoke(command) }
        },
        background = io::post, main = ui::post, gone = { gone },
        started = { failure = null },
        finished = { command, next, error -> snapshot = next; failure = error; finished.add(command) },
    )
    fun focus() { requests.refreshOnFocus(shows = failure == null && snapshot != null) }
    fun settle() { while (io.pending.isNotEmpty() || ui.pending.isNotEmpty()) { io.drain(); ui.drain() } }
    val provider get() = snapshot!!.live.provider
}

private fun count(action: String) = EngineConfig.requests.count { it.optString("action") == action }

/** Starts a read whose answer is produced and then held; returns the latch that lets it reach the page. */
private fun holdRead(page: Page): Pair<Thread, CountDownLatch> {
    val answered = CountDownLatch(1)
    val release = CountDownLatch(1)
    page.afterAnswer = { answered.countDown(); check(release.await(5, TimeUnit.SECONDS)) { "held read released" } }
    page.requests.request(AudioSettingsCommand.Read)
    val reader = Thread { page.io.drain() }
    reader.start()
    check(answered.await(5, TimeUnit.SECONDS)) { "broker answered the page's read" }
    page.afterAnswer = null
    check(page.requests.busy && page.ui.pending.isEmpty()) { "the old answer is not on the page yet" }
    return reader to release
}
private fun deliver(page: Page, held: Pair<Thread, CountDownLatch>) {
    held.second.countDown()
    held.first.join(5_000)
    check(!held.first.isAlive) { "held read finished" }
    page.ui.drain()
}

fun main() {
    val context = Context()
    val mine = AudioLiveProvider.MOSS
    val agents = AudioLiveProvider.GEMINI
    /** An Agent selects another Live provider through open access while the page is showing. */
    fun agentChange() = AudioSettings.execute(context, AudioSettingsCommand.SelectLiveProvider(agents))
    fun page(): Page {
        AudioSettings.execute(context, AudioSettingsCommand.SelectLiveProvider(mine))
        return Page(context).apply { requests.request(AudioSettingsCommand.Read); settle(); check(provider == mine) { "page starts with MOSS" } }
    }

    // The read's answer says MOSS; an Agent saves Gemini; the page regains focus while the read is still on its
    // way. The old answer lands, then the page reads once more and shows Gemini.
    var p = page()
    var held = holdRead(p)
    var reads = count("read")
    var writes = count("selectLiveProvider")
    agentChange()
    check(EngineConfig.provider == agents.profileId && count("selectLiveProvider") == writes + 1) { "the Agent saved with one write" }
    val agentReads = count("read") - reads
    repeat(3) { p.focus() }
    check(p.io.pending.isEmpty()) { "no second request starts while the first is in flight" }
    deliver(p, held)
    check(p.provider == mine && p.requests.busy && p.io.pending.size == 1) { "the old answer is followed by exactly one read" }
    p.settle()
    check(p.provider == agents && !p.requests.busy) { "page shows the saved provider after the follow-up read" }
    check(count("read") == reads + agentReads + 1) { "three focus events while busy cost one read: ${count("read") - reads - agentReads}" }
    check(count("selectLiveProvider") == writes + 1) { "the refresh wrote nothing; the Agent is the only writer" }
    check(p.finished.size == 3 && p.finished.all { it === AudioSettingsCommand.Read }) { "initial, held and follow-up reads: ${p.finished}" }
    p.focus(); p.settle()
    check(count("read") == reads + agentReads + 2 && p.provider == agents) { "an idle focus reads once, as before" }
    println("PASS AudioHomeRequestsTest: a focus refresh during a slow read is read once after it and shows the Agent's change")

    // The same during the first load, when the page shows nothing yet: the first answer says MOSS, the Agent
    // saves Gemini, focus returns three times, and the page ends on Gemini with one more read.
    AudioSettings.execute(context, AudioSettingsCommand.SelectLiveProvider(mine))
    p = Page(context)
    p.focus()
    check(!p.requests.busy && p.io.pending.isEmpty()) { "a page with nothing shown and nothing in flight does not read on focus" }
    held = holdRead(p)
    check(p.snapshot == null) { "first load is still in flight" }
    reads = count("read")
    writes = count("selectLiveProvider")
    agentChange()
    repeat(3) { p.focus() }
    check(p.requests.refreshDue && p.io.pending.isEmpty()) { "focus during the first load is kept" }
    deliver(p, held)
    check(p.provider == mine && p.requests.busy && p.io.pending.size == 1) { "the first answer is followed by exactly one read" }
    p.settle()
    check(p.provider == agents && EngineConfig.provider == agents.profileId) { "page shows the saved provider after the first load" }
    check(count("read") == reads + agentReads + 1 && count("selectLiveProvider") == writes + 1) { "one follow-up read, the Agent is the only writer" }
    // A retry after a failure also starts with nothing shown.
    p = Page(context)
    p.fail = true
    p.requests.request(AudioSettingsCommand.Read); p.settle()
    check(p.failure != null && p.snapshot == null) { "first load failed" }
    AudioSettings.execute(context, AudioSettingsCommand.SelectLiveProvider(mine))
    p.fail = false
    held = holdRead(p)
    reads = count("read")
    agentChange()
    repeat(3) { p.focus() }
    deliver(p, held); p.settle()
    check(p.provider == agents && count("read") == reads + agentReads + 1) { "a retry in flight is re-read once after focus" }
    println("PASS AudioHomeRequestsTest: a focus refresh during the first load or a retry is read once after it")

    // refreshDue is visible while the stale answer is delivered, so the page does not act on it.
    p = page()
    held = holdRead(p)
    agentChange()
    p.focus()
    check(p.requests.refreshDue) { "the page can tell that the answer it is about to get will be re-read" }
    deliver(p, held); p.settle()
    check(!p.requests.refreshDue && p.provider == agents) { "the mark is cleared once the follow-up read is sent" }

    // The request in flight fails: the page shows the failure and no read is sent behind it.
    p = page()
    p.requests.request(AudioSettingsCommand.Read)
    p.fail = true
    p.focus()
    reads = count("read")
    p.settle()
    check(p.failure != null && p.snapshot == null && !p.requests.busy && !p.requests.refreshDue) { "failure is shown, nothing pending" }
    p.focus(); p.settle()
    check(count("read") == reads) { "no automatic read after a failure, also on the next focus" }
    p.fail = false
    p.requests.request(AudioSettingsCommand.Read); p.settle()
    check(p.failure == null && p.provider == mine) { "the user's retry reads again" }
    println("PASS AudioHomeRequestsTest: a failed request drops the owed refresh and waits for retry")

    // The page is paused before the answer arrives: the answer is applied, no read is sent from the background.
    p = page()
    held = holdRead(p)
    agentChange()
    p.focus()
    p.requests.left()
    reads = count("read")
    deliver(p, held)
    check(!p.requests.busy && p.io.pending.isEmpty() && count("read") == reads) { "nothing is read after leaving the page" }
    p.requests.request(AudioSettingsCommand.Read); p.settle() // onResume
    check(p.provider == agents) { "returning to the page reads the saved provider" }

    // The page is destroyed before the answer arrives: the answer is dropped and nothing more is sent.
    p = page()
    held = holdRead(p)
    agentChange()
    p.focus()
    p.gone = true
    reads = count("read")
    val delivered = p.finished.size
    deliver(p, held)
    p.focus(); p.requests.request(AudioSettingsCommand.Read)
    check(p.io.pending.isEmpty() && p.ui.pending.isEmpty() && count("read") == reads && p.finished.size == delivered) {
        "a destroyed page neither applies the answer nor sends a request"
    }
    println("PASS AudioHomeRequestsTest: leaving or destroying the page sends no refresh")

    // A save in flight is covered the same way: its answer may also predate the Agent's change.
    p = page()
    val answered = CountDownLatch(1)
    val release = CountDownLatch(1)
    p.afterAnswer = { answered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
    p.requests.request(AudioSettingsCommand.SelectLiveProvider(AudioLiveProvider.GROK))
    val saver = Thread { p.io.drain() }
    saver.start()
    check(answered.await(5, TimeUnit.SECONDS)) { "page save answered" }
    p.afterAnswer = null
    writes = count("selectLiveProvider")
    agentChange()
    p.focus()
    deliver(p, saver to release)
    check(p.provider == AudioLiveProvider.GROK && p.requests.busy) { "the page's own answer is followed by a read" }
    p.settle()
    check(p.provider == agents) { "page shows the Agent's later change" }
    check(count("selectLiveProvider") == writes + 1) { "only the Agent wrote after the page's save" }
    println("PASS AudioHomeRequestsTest: a focus refresh during a save is read once after it")
}
