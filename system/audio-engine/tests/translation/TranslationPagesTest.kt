// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** SharedPreferences stand-in; [onRead] lets a test hold a caller between its read and its commit. */
private class MemoryStore : TranslationPages.Store {
    val pages = HashMap<Boolean, String>()
    var onRead: () -> Unit = {}
    override fun read(call: Boolean): JSONObject { val raw = synchronized(pages) { pages[call] }; onRead(); return raw?.let(::JSONObject) ?: JSONObject() }
    override fun write(call: Boolean, page: JSONObject): Boolean { synchronized(pages) { pages[call] = page.toString() }; return true }
    fun saved(call: Boolean) = JSONObject(synchronized(pages) { pages.getValue(call) })
}

private fun edit(vararg fields: Pair<String, Any>) = JSONObject().apply { for ((k, v) in fields) put(k, v) }
private fun fails(code: String, block: () -> Unit) {
    val error = runCatching(block).exceptionOrNull()
    check(error is AudioSettingsFailure && error.code == code) { "expected $code, got $error" }
}
private val APPS = setOf("com.example.video", "com.example.call")

fun main() {
    // An unsaved page follows the selected fal model on read, on the first partial edit and on start alike.
    run {
        val store = MemoryStore()
        val pages = TranslationPages(store)
        check(pages.load(false, "grok").profileId == "fal-grok") { "read shows the selected fal model" }
        pages.configure(false, edit("target" to "com.example.video"), "grok", APPS) { false }
        check(store.saved(false).getString("profileId") == "fal-grok" && store.saved(false).getString("target") == "com.example.video") {
            "changing only the target keeps the shown model: ${store.saved(false)}"
        }
        val started = pages.start(false, "kotoba", { false }) { it }
        check(started?.profileId == "fal-grok" && started.target == "com.example.video") { "start uses the saved page: $started" }
        val call = TranslationPages(MemoryStore())
        call.configure(true, edit("targetLanguage" to "ja-JP"), "whisper", APPS) { false }
        check(call.load(true, null).profileId == "fal-kotoba") { "calls fall back to Kotoba for a Whisper selection" }
        // A target is checked when it is changed; an edit of another field keeps the saved one.
        fails("APP_NOT_FOUND") { pages.configure(false, edit("target" to "com.example.gone"), "grok", APPS) { false } }
        pages.configure(false, edit("language" to "ja-JP"), "grok", emptySet()) { false }
        check(store.saved(false).getString("target") == "com.example.video") { "target kept: ${store.saved(false)}" }
        fails("SESSION_ACTIVE") { pages.configure(false, edit("language" to "en-US"), "grok", APPS) { true } }
        check(pages.start(false, "grok", { true }) { error("launched over a running session") } == null) { "no second session" }
    }
    // Two overlapping edits of different fields both survive: the second applies to the first one's commit.
    run {
        val store = MemoryStore()
        val pages = TranslationPages(store)
        val firstRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holding = AtomicBoolean(true)
        store.onRead = { if (holding.compareAndSet(true, false)) { firstRead.countDown(); release.await(5, TimeUnit.SECONDS) } }
        val pool = Executors.newFixedThreadPool(2)
        val target = pool.submit { pages.configure(false, edit("target" to "com.example.video"), null, APPS) { false } }
        check(firstRead.await(5, TimeUnit.SECONDS)) { "first edit read" }
        val language = pool.submit { pages.configure(false, edit("targetLanguage" to "ko-KR"), null, APPS) { false } }
        Thread.sleep(100)
        release.countDown()
        target.get(5, TimeUnit.SECONDS); language.get(5, TimeUnit.SECONDS)
        val saved = store.saved(false)
        check(saved.getString("target") == "com.example.video" && saved.getString("targetLanguage") == "ko-KR") { "both edits kept: $saved" }
        // A start racing an edit: once the start has taken its page, the edit is refused until the session runs,
        // so the running session and the saved page never disagree.
        val launching = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val active = AtomicBoolean(false)
        val start = pool.submit<TranslationPages.Page?> {
            pages.start(false, null, { active.get() }) { page -> launching.countDown(); finish.await(5, TimeUnit.SECONDS); active.set(true); page }
        }
        check(launching.await(5, TimeUnit.SECONDS)) { "start launching" }
        fails("SESSION_ACTIVE") { pages.configure(false, edit("targetLanguage" to "ja-JP"), null, APPS) { active.get() } }
        check(pages.start(false, null, { active.get() }) { error("second start launched") } == null) { "a second start waits for the first" }
        finish.countDown()
        check(start.get(5, TimeUnit.SECONDS)?.targetLanguage == "ko-KR" && store.saved(false).getString("targetLanguage") == "ko-KR") { "the session started from the saved page" }
        // After a start that did not open a session, edits are accepted again.
        runCatching { pages.start(false, null, { false }) { throw AudioSettingsFailure("APP_NOT_SET", "") } }
        pages.configure(false, edit("targetLanguage" to "ja-JP"), null, APPS) { false }
        pool.shutdown()
    }
    // A main thread that is busy past the deadline: queued work expires and never runs after the failure.
    run {
        val queue = LinkedBlockingQueue<Runnable>()
        val ran = AtomicBoolean(false)
        fails("CONFIG_UNAVAILABLE") { runQueued({ queue.add(it) }, 50) { ran.set(true) } }
        queue.take().run()
        check(!ran.get()) { "expired work never runs" }
        // Work the main thread has begun is waited for and reports its real outcome.
        val begun = CountDownLatch(1)
        val main = Executors.newSingleThreadExecutor()
        val outcome = runQueued({ main.execute(it) }, 50) { begun.countDown(); Thread.sleep(200); "started" }
        check(begun.count == 0L && outcome == "started") { "begun work reports its result: $outcome" }
        val failure = runCatching { runQueued({ main.execute(it) }, 1000) { throw AudioSettingsFailure("TRANSLATION_NOT_STARTED", "") } }.exceptionOrNull()
        check((failure as? AudioSettingsFailure)?.code == "TRANSLATION_NOT_STARTED") { "a failure inside is rethrown: $failure" }
        main.shutdown()
    }
    println("PASS TranslationPagesTest: fal model default on first edit and start, serialized edits and start, expired main-thread work")
}
