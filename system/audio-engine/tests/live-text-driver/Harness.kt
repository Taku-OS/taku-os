// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue

/** Runs a driver on its real worker thread; the clock, microphone, speaker, voice and screen are fakes. */
internal class Harness : AudioDriver.Sink {
    val events = CopyOnWriteArrayList<LiveAudioEvent>()
    val said = CopyOnWriteArrayList<String>()
    val failures = CopyOnWriteArrayList<String>()
    @Volatile var readies = 0
    @Volatile var released = false
    @Volatile var blocked: String? = null
    /** Runs on the worker each time it asks whether the screen may be shown. */
    @Volatile var onAsk: () -> Unit = {}
    /** Runs on the worker while a picture is being taken. */
    @Volatile var whileTaking: () -> Unit = {}
    @Volatile var lockedReads = true
    /** What the screen shows. The mirror takes it anew each time, as of [takenAt]. */
    @Volatile var picture: ScreenPicture? = ScreenPicture(16, 32, ByteArray(16 * 32 * 4) { 90 }, 0)
    @Volatile var takenAt: () -> Long = { SystemClock.now }
    @Volatile var screens = 0
    @Volatile var opens = 0
    @Volatile var cancels = 0
    val speech = object : LiveSpeech {
        private val blocks = LinkedBlockingQueue<LiveSpeech.Block>()
        override fun say(id: String, text: String, last: Boolean) { said += text; blocks += LiveSpeech.Block(id, ByteArray(320), last) }
        override fun poll(): LiveSpeech.Block? = blocks.poll()
        override fun cancel() { cancels++; blocks.clear() }
        override fun close() {}
    }
    val phone = LivePhone({ speech }, { screens++; opens++; object : LiveScreenSource {
        override fun latest() = picture?.let { ScreenPicture(it.width, it.height, it.rgba, takenAt()) }.also { whileTaking() }
        override fun close() { screens-- }
    } }, { onAsk(); blocked }, { lockedReads }, null)
    lateinit var driver: LiveConversationDriver
    val io: LiveAudioIo get() = LiveConversationDriver::class.java.getDeclaredField("io").apply { isAccessible = true }.get(driver) as LiveAudioIo
    val listener: LiveAudioIo.Listener get() = LiveAudioIo::class.java.getDeclaredField("listener").apply { isAccessible = true }.get(io) as LiveAudioIo.Listener

    override fun ready() { readies++ }
    override fun text(text: String, final: Boolean) {}
    override fun live(event: LiveAudioEvent) { events += event }
    override fun completed() {}
    override fun failed(code: String) { failures += code }
    override fun released(restored: Boolean) { released = true }

    /** Runs [action] on the driver's worker, where the recorder and its callbacks run in production. */
    fun onWorker(action: () -> Unit) {
        val done = java.util.concurrent.CountDownLatch(1)
        LiveConversationDriver::class.java.declaredMethods.single { it.name == "post" && it.parameterCount == 3 }.apply { isAccessible = true }
            .invoke(driver, -1L, 0, { action(); done.countDown() })
        check(done.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "the worker is stuck; $failures" }
    }
    fun speak() = onWorker { listener.localSpeechStarted() }
    /** The user is done speaking, which has taken a moment: not one in the middle of a picture, which would then share its time with the next. */
    fun quiet() { onWorker { SystemClock.now += 1_000 }; onWorker { io.setSpeech(false) }; settle() }
    fun until(what: String, condition: () -> Boolean) {
        // A condition on an event that has not arrived yet does not hold yet.
        repeat(500) { if(try { condition() } catch(_: NoSuchElementException) { false }) return; Thread.sleep(10) }
        throw AssertionError("$what never happened; failures=$failures events=${events.takeLast(8)} said=$said")
    }
    /** Long enough for the worker to have done whatever it was going to do. */
    fun settle() { repeat(3) { onWorker {} } }
    inline fun <reified T : LiveAudioEvent> all() = events.filterIsInstance<T>()

    companion object {
        fun reset() {
            SystemClock.now = 100_000L
            KeyguardManager.locked = false; PowerManager.interactive = true
            LiveAudioIo.emitSpeech = true; LiveAudioIo.captureUpload = false
        }
        fun request(profile: String, screenActions: Boolean = false, video: String? = null, muted: Boolean = false, wake: String? = null) =
            AudioRequest(purpose = "LIVE_TALK", profileId = profile, screenActions = screenActions, video = video, muted = muted, wake = wake)
        fun context() = Context()
    }
}

internal fun refused(code: String, action: () -> Unit) {
    val failure = runCatching(action).exceptionOrNull()
    check((failure as? AudioFailure)?.code == code) { "expected $code, got $failure" }
}

/** A failed check leaves a driver's worker running, which would keep the process alive forever. */
internal fun runTests(vararg tests: () -> Unit) = try { tests.forEach { it() } } catch(failure: Throwable) {
    failure.printStackTrace()
    kotlin.system.exitProcess(1)
}
