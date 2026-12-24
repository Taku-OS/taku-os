// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.TenVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/**
 * "Hey Taku" on the device: `VOICE_RECOGNITION` capture, Silero VAD and the bilingual keyword spotter.
 * No network, no provider and no communication route. [WakeController] starts and stops it; it never
 * decides on its own when to listen.
 *
 * Capture and inference run on separate threads. The reader runs at audio priority with about two
 * seconds of `AudioRecord` buffer and only copies 32 ms windows into a [PcmFrameQueue]; VAD and
 * keyword decoding run on the inference thread, so a slow decode never overflows the record buffer.
 *
 * No app wake lock: while the recorder runs, AudioFlinger's record thread holds its own wake lock, which
 * keeps the CPU running for these threads; when the listener yields there is nothing to keep awake.
 *
 * On a keyword hit the same recorder keeps running: what follows the keyword goes into a [WakeCapture]
 * (at most 8 s) until the Live call that claimed it [WakeCapture.finish]es it, or it is dropped or expires,
 * after which keyword spotting resumes on the same recorder.
 */
internal class WakeListener(
    private val context: Context,
    private val models: File,
    /** A keyword was heard; [WakeCapture] is filling. Runs on the inference thread. */
    private val onHit: (WakeCapture) -> Unit,
    /** The listener ended by itself: `CAPTURE_SILENCED`, `CAPTURE_FAILED`, `VAD_UNAVAILABLE` or `KWS_UNAVAILABLE`. */
    private val onFailed: (String) -> Unit,
    /** A capture was dropped or expired and keyword spotting resumed; the controller re-checks its yields. */
    private val onSpotting: () -> Unit = {},
) {
    private val running = AtomicBoolean()
    @Volatile private var thread: Thread? = null
    @Volatile private var recorder: AudioRecord? = null
    /** The audio session of the open recorder (0 when none), so recording-change callbacks can tell it apart. */
    @Volatile var session = 0
        private set
    @Volatile private var capture: WakeCapture? = null

    /** The capture this listener is filling, if any. */
    val current: WakeCapture? get() = capture

    /** Still capturing (a claimed capture's [WakeCapture.finish] stops it from the driver's thread). */
    val alive: Boolean get() = running.get() || thread?.isAlive == true

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({ listen() }, "audio-wake-capture").also { it.start() }
    }

    /**
     * Stops the microphone without waiting, from any thread (a claimed capture's [WakeCapture.finish]
     * or [WakeCapture.cancel] on a Live driver's worker). The reader leaves its loop at once; inference
     * appends what was queued to the capture, marks it drained and ends by itself.
     */
    fun halt() {
        running.set(false)
        runCatching { recorder?.stop() }
    }

    /** Stops the microphone and waits for both threads. Returns whether they ended. */
    fun stop(): Boolean {
        running.set(false)
        runCatching { recorder?.stop() }
        val worker = thread
        if (worker != null && worker !== Thread.currentThread()) {
            worker.interrupt()
            runCatching { worker.join(STOP_JOIN_MS) }
        }
        val ended = worker?.isAlive != true
        if (ended) thread = null
        return ended
    }

    /** Reader thread: owns the recorder, never runs a model. */
    private fun listen() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        val queue = PcmFrameQueue(QUEUE_WINDOWS)
        val failure = AtomicReference<String?>()
        val ready = CountDownLatch(1)
        val readerDone = AtomicBoolean()
        val inference = Thread({ infer(queue, ready, readerDone, failure) }, "audio-wake-infer").also { it.start() }
        var capture: AudioRecord? = null
        val bytes = ByteArray(WakeSignal.WINDOW * 2)
        var checkedAt = 0L
        var droppedSeen = 0L
        try {
            // Models load before the microphone opens, so loading never counts as dropped audio.
            if (!ready.await(MODEL_LOAD_MS, TimeUnit.MILLISECONDS)) throw AudioFailure("KWS_UNAVAILABLE", "Wake model did not load")
            failure.get()?.let { throw AudioFailure(it, "Wake model unavailable") }
            if (!running.get()) return
            val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(RECORD_BUFFER_BYTES, AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)))
            capture = record
            if (record.state != AudioRecord.STATE_INITIALIZED) throw AudioFailure("CAPTURE_FAILED", "Wake microphone could not start")
            recorder = record
            // Known before the recording starts, so the controller's recording callback never mistakes it for another app.
            session = record.audioSessionId
            // The models load asynchronously after arming. Recheck before opening the mic.
            if (!WakeRuntime.setupReady(context)) throw AudioFailure("CAPTURE_FAILED", "Wake requires completed device setup")
            if (!running.get()) return
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw AudioFailure("CAPTURE_FAILED", "Wake microphone did not start")
            queue.reset()
            checkedAt = SystemClock.elapsedRealtime()
            Log.i("AudioWake", "listening")
            while (running.get()) {
                failure.get()?.let { throw AudioFailure(it, "Wake inference failed") }
                var read = 0
                while (read < bytes.size && running.get()) {
                    val count = record.read(bytes, read, bytes.size - read)
                    if (!running.get()) { if (count > 0) read += count; break }
                    if (count < 0) throw AudioFailure("CAPTURE_FAILED", "Wake microphone failed")
                    read += count
                }
                if (read > 0) queue.push(bytes, read - read % 2)
                val now = SystemClock.elapsedRealtime()
                if (now - checkedAt >= HEALTH_CHECK_MS) {
                    checkedAt = now
                    // Another client took the microphone (Android silences the earlier one); let the controller yield.
                    if (record.activeRecordingConfiguration?.isClientSilenced == true) throw AudioFailure("CAPTURE_SILENCED", "Wake microphone is silenced")
                    if (queue.dropped > droppedSeen) {
                        Log.w("AudioWake", "dropped=${queue.dropped - droppedSeen} queueHighWater=${queue.highWater}")
                        droppedSeen = queue.dropped
                    }
                }
            }
            failure.get()?.let { throw AudioFailure(it, "Wake inference failed") }
        } catch (_: InterruptedException) {
        } catch (error: Throwable) {
            val code = (error as? AudioFailure)?.code ?: "CAPTURE_FAILED"
            Log.w("AudioWake", "listener failure=$code")
            if (running.getAndSet(false)) onFailed(code)
        } finally {
            running.set(false)
            capture?.let { runCatching { it.stop() }; it.release() }
            recorder = null; session = 0
            // Inference appends every queued window to a capture being finished, then exits. [stop]
            // interrupts this thread to break a read; clear that so the join below really waits.
            Thread.interrupted()
            readerDone.set(true); queue.wake()
            val deadline = System.nanoTime() + INFER_JOIN_MS * 1_000_000L
            while (inference.isAlive) {
                val left = (deadline - System.nanoTime()) / 1_000_000L
                if (left <= 0L) break
                try { inference.join(left) } catch (_: InterruptedException) { }
            }
            if (inference.isAlive) inference.interrupt()
        }
    }

    /** Inference thread: VAD, keyword decoding, the hit and the capture after it. */
    private fun infer(queue: PcmFrameQueue, ready: CountDownLatch, readerDone: AtomicBoolean, failure: AtomicReference<String?>) {
        val vad = try {
            Vad(null, VadModelConfig(SileroVadModelConfig(ModelResources.vadModel(models).path, 0.5f, 0.25f, 0.25f, WakeSignal.WINDOW, 10f),
                TenVadModelConfig(), 16000, 1, "cpu", false))
        } catch (error: Throwable) {
            Log.w("AudioWake", "vad unavailable ${error.javaClass.simpleName}")
            failure.set("VAD_UNAVAILABLE"); ready.countDown(); return
        }
        var kws: WakeKeywordSpotter? = null
        try {
            kws = try { WakeKeywordSpotter(models, context.cacheDir) } catch (error: Throwable) {
                Log.w("AudioWake", "kws unavailable ${error.javaClass.simpleName}")
                failure.set("KWS_UNAVAILABLE"); return
            }
            ready.countDown()
            val ring = PcmRingBuffer()
            val gate = KeywordWindow()
            val samples = FloatArray(WakeSignal.WINDOW)
            fun resetSpotting() { ring.clear(); gate.reset(); vad.reset(); kws.reset() }
            while (true) {
                val frame = queue.take(TAKE_WAIT_MS)
                if (frame == null) { if (readerDone.get()) break; continue }
                if (frame.reset) { resetSpotting(); continue }
                if (frame.count < WakeSignal.WINDOW * 2) continue
                val speech = speech(vad, frame.data, samples)
                val pending = capture
                if (pending != null) {
                    // After a hit every window belongs to the capture until it is finished, dropped or overdue.
                    if (pending.overdue(SystemClock.elapsedRealtime())) pending.drop()
                    if (pending.live()) { pending.append(frame.data, frame.count, speech); continue }
                    capture = null
                    resetSpotting()
                    Log.i("AudioWake", "spotting resumed")
                    if (running.get()) onSpotting()
                    continue
                }
                if (!running.get()) continue
                if (frame.gapBefore) resetSpotting()
                ring.write(frame.data)
                val matched = when (gate.next(speech)) {
                    KeywordWindow.Feed.Skip -> false
                    KeywordWindow.Feed.Start -> kws.accept(ring.snapshot().let { it.copyOfRange(maxOf(0, it.size - KEYWORD_PREROLL_BYTES), it.size) }.toSamples())
                    KeywordWindow.Feed.Continue -> kws.accept(samples)
                    KeywordWindow.Feed.Reset -> kws.accept(samples).also { kws.reset() }
                }
                if (matched && running.get()) {
                    val hit = WakeCapture(UUID.randomUUID().toString(), SystemClock.elapsedRealtime())
                    // The spotter reports the keyword a few hundred ms after it ends: what was said meanwhile
                    // ("Hey Taku, what's…") is the end of the ring, so the capture starts with it. It may hold the
                    // keyword's tail too, which the model hears as its name. It does not count as speech after
                    // the keyword, so the keyword alone still greets.
                    val recent = ring.snapshot()
                    hit.append(recent.copyOfRange(maxOf(0, recent.size - HIT_TAIL_BYTES), recent.size), minOf(recent.size, HIT_TAIL_BYTES), speech = false)
                    gate.reset(); kws.reset(); ring.clear()
                    // The claiming driver stops this microphone right before it starts its own, without waiting for these threads.
                    hit.release = { halt() }
                    capture = hit
                    Log.i("AudioWake", "keyword hit")
                    onHit(hit)
                }
            }
        } catch (_: InterruptedException) {
        } catch (error: Throwable) {
            failure.compareAndSet(null, (error as? AudioFailure)?.code ?: "CAPTURE_FAILED")
            running.set(false)
        } finally {
            ready.countDown()
            // Every window the reader queued is in the capture now (or it was dropped): finish need not wait.
            capture?.drained()
            runCatching { kws?.close() }
            runCatching { vad.release() }
        }
    }

    /** Silero probability and near-field level on one full window; also fills [samples] for the keyword spotter. */
    private fun speech(vad: Vad, bytes: ByteArray, samples: FloatArray): Boolean {
        var sum = 0.0
        for (i in 0 until WakeSignal.WINDOW) {
            val sample = ((bytes[i * 2].toInt() and 255) or (bytes[i * 2 + 1].toInt() shl 8)).toShort().toInt()
            samples[i] = sample / 32768f; sum += sample.toDouble() * sample
        }
        return WakeSignal.speech(vad.compute(samples), sqrt(sum / WakeSignal.WINDOW))
    }

    private fun ByteArray.toSamples(): FloatArray = FloatArray(size / 2) { i ->
        ((this[i * 2].toInt() and 255) or (this[i * 2 + 1].toInt() shl 8)).toShort() / 32768f
    }

    private companion object {
        /** Two seconds of 16 kHz PCM16 in the record buffer: a screen-off scheduling gap does not overflow it. */
        const val RECORD_BUFFER_BYTES = 16000 * 2 * 2
        /** Two seconds of 32 ms windows between the reader and inference. */
        const val QUEUE_WINDOWS = 64
        /** Audio fed to the keyword spotter when speech starts (640 ms before the first speech window). */
        const val KEYWORD_PREROLL_BYTES = 20_480
        /** The end of the ring a hit's capture starts with: 640 ms, about the spotter's reporting delay. */
        const val HIT_TAIL_BYTES = 20_480
        const val TAKE_WAIT_MS = 100L
        const val MODEL_LOAD_MS = 15_000L
        /** The reader waits this long for inference to drain; [stop] waits a little longer for the reader. */
        const val INFER_JOIN_MS = 1_500L
        const val STOP_JOIN_MS = 2_500L
        const val HEALTH_CHECK_MS = 1_000L
    }
}
