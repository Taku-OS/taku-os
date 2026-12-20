// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sqrt

/** Opt-in diagnostics for one run. No audio, text, client identity or archive handles. */
internal class RecordingMetrics {
    private val levels=ArrayDeque<JSONObject>()
    private val segments=ArrayDeque<JSONObject>()
    private var samples=0
    private var energy=0.0
    private var peak=0
    private var seconds=0L
    private var sealed=0
    private var duration=0L
    private var bytes=0L
    private var gaps=0
    private var errors=0
    private var maxHole=0L
    private var priorEnd=0L

    @Synchronized fun add(pcm: ShortArray) {
        for (value in pcm) {
            val x=value.toInt()
            energy+=x.toDouble()*x
            peak=maxOf(peak,abs(x))
            if (++samples==16000) {
                if (levels.size>=120) levels.removeFirst()
                levels.addLast(JSONObject().put("second",++seconds).put("peak",peak)
                    .put("rms",sqrt(energy/samples)))
                samples=0
                energy=0.0
                peak=0
            }
        }
    }
    @Synchronized fun closed(entry: RecordingIndex.Segment) {
        if (priorEnd>0) maxHole=maxOf(maxHole,entry.startedAt-priorEnd)
        priorEnd=entry.startedAt+entry.durationMs
        duration+=entry.durationMs
        bytes+=entry.sizeBytes
        if (segments.size>=20) segments.removeFirst()
        segments.addLast(JSONObject().put("number",++sealed).put("startedAt",entry.startedAt)
            .put("durationMs",entry.durationMs).put("sizeBytes",entry.sizeBytes).put("source",entry.source))
    }
    @Synchronized fun gap() { gaps++ }
    @Synchronized fun error() { errors++ }
    @Synchronized fun snapshot() = JSONObject().put("levels",JSONArray(levels)).put("seconds",seconds)
        .put("segments",JSONArray(segments)).put("closed",sealed).put("durationMs",duration)
        .put("bytes",bytes).put("gaps",gaps).put("errors",errors).put("maxHoleMs",maxHole)
        .put("tailSamples",samples)
}
