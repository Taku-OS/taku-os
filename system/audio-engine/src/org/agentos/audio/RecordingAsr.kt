// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Only this background worker owns the decoder. Never wait for inference on the capture thread. */
internal class RecordingAsr(private val service: RecordingService, private val index: RecordingIndex) {
    private val modelId = RecordingCapture.settings().asrModel
    private class Job(val id: String, val start: Long, val end: Long, val pcm: ShortArray)
    private val queue = ArrayBlockingQueue<Job>(24)
    private val power = service.getSystemService(PowerManager::class.java)
    @Volatile private var finished = false
    @Volatile private var busy = false
    @Volatile private var deferred = false
    @Volatile private var decodedMs = 0L
    @Volatile private var workMs = 0L
    @Volatile private var cpuMs = 0L
    @Volatile private var vadNanos = 0L
    @Volatile private var dropped = 0
    @Volatile private var empty = 0
    @Volatile private var recognized = 0
    @Volatile private var failures = 0
    private var started = false
    private var lastReport = 0L
    private var previousFailures = 0
    private var previousDropped = 0
    private var previousDeferred = false
    @Volatile private var thermal = 0
    private var checked = -1000L

    fun vadCost(nanos: Long) { vadNanos+=nanos }
    fun submit(id: String, from: Long, to: Long, pcm: ShortArray) {
        val job = Job(id,from,to,pcm)
        if (!queue.offer(job)) {
            if (queue.poll() != null) dropped++
            check(queue.offer(job))
        }
        if (!started) {
            started=true
            Thread(::run,"recording-asr").apply { isDaemon=true; start() }
        }
    }

    fun status() = JSONObject().put("model",modelId).put("queue",queue.size)
        .put("busy",busy).put("thermalDeferred",deferred).put("thermal",thermal)
        .put("audioMs",decodedMs).put("workMs",workMs).put("cpuMs",cpuMs)
        .put("vadMs",vadNanos/1000000).put("dropped",dropped).put("failures",failures)
        .put("empty",empty).put("recognized",recognized)

    fun report(log: RecordingEvents, force: Boolean=false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now-checked<1000) return
        checked=now
        thermal=power.currentThermalStatus
        if (force || now-lastReport>=60000 || previousDeferred!=deferred ||
            previousFailures!=failures || previousDropped!=dropped) {
            previousFailures=failures
            previousDropped=dropped
            previousDeferred=deferred
            lastReport=now
            log.append("asrCost","asr" to status())
        }
    }

    private fun run() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
        var decoder: RecordingDecoder? = null
        try {
            while (!finished || queue.isNotEmpty()) {
                val severity = power.currentThermalStatus
                if (severity >= 3) {
                    deferred=true
                    decoder?.close()
                    decoder=null
                    if (finished) { dropped+=queue.size; queue.clear(); break }
                    Thread.sleep(1000)
                    continue
                }
                deferred=false
                val job = queue.poll(1,TimeUnit.SECONDS) ?: continue
                // Coalesce short utterances while plugged in, with no delay between queued jobs.
                if (service.battery.charging && queue.isEmpty() && !finished) Thread.sleep(250)
                busy=true
                val cpu = SystemClock.currentThreadTimeMillis()
                val before = SystemClock.elapsedRealtime()
                try {
                    val model = decoder ?: RecordingDecoder(service,modelId)
                        .also { decoder=it }
                    val text = model.utterance(job.pcm)
                    decodedMs+=job.end-job.start
                    if (text.isNotBlank()) {
                        index.recognized(job.id,job.start,job.end,text.take(512),RecordingCapture.settings().mediaBudget,modelId)
                        recognized++
                    } else {
                        // Keep the span unresolved. VAD activity alone cannot establish silence.
                        empty++
                    }
                } catch (_: Exception) {
                    failures++
                    runCatching { decoder?.close() }
                    decoder=null
                } finally {
                    busy=false
                    cpuMs+=SystemClock.currentThreadTimeMillis()-cpu
                }
                val work = SystemClock.elapsedRealtime()-before
                workMs+=work
                // Cap sustained duty cycle at ~50% on battery, ~20% at moderate thermal load.
                val rest = when { severity>=2 -> 4L; service.battery.charging -> 0L; else -> 1L }
                if (rest>0) Thread.sleep(work*rest)
            }
        } finally { decoder?.close() }
    }

    fun finish() { finished=true }
}
