// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.TenVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlin.math.abs
import kotlin.math.sqrt

internal class RecordingTimeline(private val service: RecordingService, private val index: RecordingIndex,
                                private val log: RecordingEvents, private val changed: (RecordingState) -> Unit) {
    private var current = RecordingState("off")
    private var pending: RecordingIndex.Pending? = null
    private var codec: RecordingCodec? = null
    private var settings = RecordingCapture.settings()
    private val bytes = ByteArray(1024)
    private var sum = 0.0
    private var samples = 0
    private var peak = 0
    private var local = 0
    private var remote = 0
    val metrics = if (settings.diagnostics) RecordingMetrics() else null
    private val disposable = settings.discardOnStop
    val asr = RecordingAsr(service,index)
    private var slices: SpeechSlices? = null
    private var vad: Vad? = null
    private var speech: Boolean? = null
    private var vadFailed = false
    private var lastFrame = 0L

    private fun summary() {
        if (samples == 0) return
        log.append("level","source" to current.source,"route" to current.route,
            "rms" to sqrt(sum/samples).toInt(),"peak" to peak,"localPeak" to local,"callPeak" to remote,
            "durationMs" to samples/16)
        samples=0; sum=0.0; peak=0; local=0; remote=0
    }

    fun change(next: RecordingState) {
        if (current == next) return
        summary()
        seal()
        publish(next)
    }

    private fun publish(next: RecordingState) {
        val from = current
        val why = from.transition(next)
        log.append("sourceChanged","from" to from.source,"to" to next.source,"reason" to why,
            "route" to next.route,"context" to next.context)
        if (next.source == "gap") metrics?.gap()
        if (next.source == "gap") log.append("gap","reason" to next.reason,"lastFrameAt" to lastFrame)
        if (from.source == "gap" && next.route != "none") log.append("recovered","reason" to from.reason)
        if (next.route=="none") { runCatching { vad?.reset() }; speech=null }
        current = next
        changed(next)
    }

    private fun speech(pcm: ShortArray) {
        if (!settings.vad && !settings.autoTranscribe) {
            vad?.release(); vad=null; speech=null; vadFailed=false
            return
        }
        if (vadFailed) return
        val before=System.nanoTime()
        try {
            val detector = vad ?: run {
                val model = ModelResources.vadModel(ModelResources.root(service))
                Vad(null,VadModelConfig(SileroVadModelConfig(model.path,0.5f,0.25f,0.25f,512,10f),
                    TenVadModelConfig(),16000,1,"cpu",false)).also { vad=it }
            }
            val active = detector.compute(FloatArray(512) { pcm[it]/32768f }) >= 0.5f
            slices?.accept(pcm,active)
            if (settings.vad && speech != active) {
                speech=active
                log.append("speech","enabled" to active)
            }
        } catch (_: Exception) {
            slices=null
            vadFailed=true
            log.append("error","reason" to "VAD_UNAVAILABLE")
        } finally { asr.vadCost(System.nanoTime()-before) }
    }

    fun write(frame: RecordingInputs.Frame) {
        val pcm = frame.pcm ?: return change(frame.state)
        val capturedAt = System.currentTimeMillis()
        // A recovery becomes observable only after the first frame is accepted.
        val switching = current != frame.state
        if (switching) { summary(); seal() }
        val opening = codec == null
        if (codec == null) {
            settings=RecordingCapture.settings()
            check(index.rotate((settings.mediaBudget-settings.segmentSeconds*5000L-RecordingRecall.LIMIT).coerceAtLeast(0)))
            val file=index.begin(capturedAt-32,frame.state.source,frame.state.route,disposable)
            pending=file
            codec=RecordingCodec(file.file)
            vadFailed=false
            if (settings.autoTranscribe) slices=SpeechSlices(
                { start,end -> index.settle(file.id,start,end,"") },
                { start,end,clip -> asr.submit(file.id,start,end,clip) })
        }
        var squares=0.0
        var high=0
        for (i in pcm.indices) {
            val x=pcm[i].toInt()
            bytes[2*i]=x.toByte()
            bytes[2*i+1]=(x shr 8).toByte()
            high=maxOf(high,abs(x))
            squares+=x.toDouble()*x
        }
        val encoder=checkNotNull(codec)
        encoder.append(bytes)
        metrics?.add(pcm)
        index.progress(checkNotNull(pending).id,encoder.samples/16)
        if (switching) publish(frame.state)
        if (opening) {
            val file=checkNotNull(pending)
            log.append("segmentOpened","segmentId" to file.id,"source" to file.source,"route" to file.route,
                "startedAt" to file.startedAt,"durationMs" to 0,"sizeBytes" to 0)
        }
        lastFrame=capturedAt
        RecordingCapture.level(sqrt(squares/pcm.size).toInt(),high)
        samples+=pcm.size
        sum+=squares
        peak=maxOf(peak,high)
        remote=maxOf(remote,frame.remotePeak)
        local=maxOf(local,frame.localPeak)
        speech(pcm)
        if (samples>=5*16000) summary()
        if (RecordingPolicy.segmentComplete(encoder.samples,settings)) seal()
    }

    fun seal() {
        val file=pending ?: return
        val encoder=codec
        pending=null; codec=null
        runCatching { slices?.flush() }.onFailure { log.append("error","reason" to "ASR_UNAVAILABLE") }
        slices=null
        try {
            if (encoder != null && encoder.samples>0) {
                val duration=encoder.finish()
                val entry=index.seal(file,maxOf(file.startedAt,lastFrame),duration)
                metrics?.closed(entry)
                log.append("segmentClosed","segmentId" to entry.id,"source" to entry.source,"route" to entry.route,
                    "startedAt" to entry.startedAt,"durationMs" to duration,"sizeBytes" to entry.sizeBytes)
                check(index.rotate(RecordingCapture.settings().mediaBudget))
            }
        } catch (e: Exception) {
            metrics?.error()
            log.append("error","reason" to "SEGMENT_FAILED","segmentId" to file.id,"startedAt" to file.startedAt)
            throw e
        } finally { index.abandon(file); encoder?.close(); file.file.delete() }
    }

    fun finish(reason: String) {
        try { summary(); seal() }
        finally {
            asr.finish()
            if (disposable && !index.discardMarked()) {
                metrics?.error()
                log.append("error","reason" to "DISCARD_FAILED")
            }
            runCatching { asr.report(log,true) }
            runCatching { vad?.release() }
            log.append("stopped","reason" to reason)
        }
    }
}
