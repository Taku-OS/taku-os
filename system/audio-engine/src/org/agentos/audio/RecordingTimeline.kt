// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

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
    private var vad: RecordingVad? = null
    private var speech: Boolean? = null
    private var vadFailed = false
    private var lastFrame = 0L
    private var origin = 0L
    private var frames = 0
    private var lastLocal=-1L
    private var lastRemote=-1L
    private var lastMediaMs = -1L
    private val encoderWorker = java.util.concurrent.ThreadPoolExecutor(1,1,0L,
        java.util.concurrent.TimeUnit.MILLISECONDS,java.util.concurrent.ArrayBlockingQueue(24))
    @Volatile private var storageFailed = false

    /** A speech file has exactly one VAD span. Its sample offset is always zero.
     * Encode away from capture so flushing an eight-second slice cannot stall the microphone. */
    private fun keep(start: Long, clip: ShortArray, state: RecordingState, playing: Boolean, side:String?) {
        val transcribe = settings.autoTranscribe
        encoderWorker.execute {
            val outcome = runCatching {
                val file = index.begin(start,state.source,state.route,disposable,speech=true,media=playing,side=side)
                try {
                    val duration = RecordingCodec(file.file).let { encoder ->
                        try {
                            val pcm = java.nio.ByteBuffer.allocate(clip.size*2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                            pcm.asShortBuffer().put(clip)
                            encoder.append(pcm.array())
                            encoder.finish()
                        } finally { encoder.close() }
                    }
                    val entry=index.seal(file,start+duration,duration)
                    metrics?.closed(entry)
                    log.append("segmentClosed","segmentId" to file.id,"startedAt" to start,
                        "durationMs" to duration,"source" to file.source,"route" to file.route,"sizeBytes" to entry.sizeBytes)
                    check(index.rotate(RecordingCapture.settings().mediaBudget))
                    if (transcribe) asr.submit(file.id,0,duration,clip)
                } finally { index.abandon(file); file.file.delete() }
            }
            if (outcome.isFailure) {
                storageFailed=true
                metrics?.error()
                log.append("error","reason" to "SPEECH_STORAGE_FAILED")
            }
        }
    }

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
        if (!settings.speechOnly && !settings.vad && !settings.autoTranscribe) {
            vad?.release(); vad=null; speech=null; vadFailed=false
            return
        }
        if (vadFailed) return
        val before=System.nanoTime()
        try {
            val detector = vad ?: RecordingVad(ModelResources.root(service)).also { vad=it }
            val active = detector.active(pcm)
            slices?.accept(pcm,active)
            if (settings.vad && speech != active) {
                speech=active
                log.append("speech","enabled" to active)
            }
        } catch (_: Exception) {
            slices=null
            vadFailed=true
            log.append("error","reason" to "VAD_UNAVAILABLE")
            if (settings.speechOnly) error("Speech recording unavailable")
        } finally { asr.vadCost(System.nanoTime()-before) }
    }

    fun write(frame: RecordingInputs.Frame) {
        val pcm = frame.pcm ?: return change(frame.state)
        val capturedAt = System.currentTimeMillis()
        // A recovery becomes observable only after the first frame is accepted.
        val switching = current != frame.state
        if (switching) { summary(); seal() }
        if (storageFailed) { storageFailed=false; error("Speech storage failed") }
        val opening = frames == 0
        if (opening && settings.speechOnly) {
            origin=capturedAt-32
            vadFailed=false
            lastMediaMs=-1L
            lastLocal=-1L
            lastRemote=-1L
            slices=SpeechSlices({_,_->}) { start,_,clip ->
                // Only infer a split side if the other input was digital silence throughout.
                val side=when {
                    frame.state.route !in listOf("mic+downlink","mic+playback") -> null
                    lastLocal>=start && lastRemote<start -> "local"
                    lastRemote>=start && lastLocal<start -> "remote"
                    else -> null
                }
                keep(origin+start,clip,frame.state,lastMediaMs >= start,side)
            }
        }
        if (!settings.speechOnly && codec == null) {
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
        if (settings.speechOnly) {
            if (frame.localPeak>0) lastLocal=frames*32L
            if (frame.remotePeak>0) lastRemote=frames*32L
            if (frames % 8 == 0 && runCatching { service.mediaPlaying() }.getOrDefault(false))
                lastMediaMs = frames * 32L + 255
        } else {
            val encoder=checkNotNull(codec)
            encoder.append(bytes)
            index.progress(checkNotNull(pending).id,encoder.samples/16)
        }
        frames++
        metrics?.add(pcm)
        if (switching) publish(frame.state)
        if (opening && !settings.speechOnly) {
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
        if (RecordingPolicy.segmentComplete(frames*512L,settings)) seal()
    }

    fun seal() {
        frames=0
        if (settings.speechOnly) {
            val tail=slices
            slices=null
            tail?.flush()
            settings=RecordingCapture.settings()
            return
        }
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
            encoderWorker.shutdown()
            while (!encoderWorker.awaitTermination(1,java.util.concurrent.TimeUnit.SECONDS)) { /* drain before discard */ }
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
