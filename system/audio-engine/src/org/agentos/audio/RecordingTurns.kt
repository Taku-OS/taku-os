// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import com.k2fsa.sherpa.onnx.*
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Explicit closed-talk pass. Absolute gaps are retained, with no extrapolation across gaps. */
internal class RecordingTurns {
    private val pcm=FloatArray(300*16000)
    private var origin=-1L
    private var end=0
    private val candidates=mutableListOf<Pair<JSONObject,Double>>()

    fun add(row:JSONObject,x:FloatArray) {
        val start=row.getLong("start")
        if (origin<0) origin=start
        val offset=start-origin
        if (offset !in 0L..300000L || offset*16<end || offset*16+x.size>pcm.size)
            throw AudioFailure("INVALID_ARGUMENT","Expected ordered nonoverlapping speech within five minutes")
        x.copyInto(pcm,offset.toInt()*16)
        end=offset.toInt()*16+x.size
    }

    fun candidate(row:JSONObject,agreement:Double) { candidates+=row to agreement }

    fun assign(ctx:Context,labels:JSONArray) {
        if (candidates.size<2 || end<160000) return
        val net=OfflineSpeakerDiarization(ctx.assets,OfflineSpeakerDiarizationConfig(
            OfflineSpeakerSegmentationModelConfig(OfflineSpeakerSegmentationPyannoteModelConfig(
                "speaker/seg.onnx",.5f),1,false,"cpu"),
            SpeakerEmbeddingExtractorConfig("speaker/cam.onnx",1,false,"cpu"),
            FastClusteringConfig(-1,.5f,false),.2f,.3f))
        val segments=try { net.process(pcm.copyOf(end)) } finally { net.release() }
        val groups=linkedMapOf<Int,MutableList<Pair<JSONObject,Double>>>()
        for ((row,agreement) in candidates) {
            val start=row.getLong("start")-origin
            val duration=row.getLong("duration")
            val times=mutableMapOf<Int,Double>()
            for (segment in segments) {
                val ms=minOf((start+duration).toDouble(),segment.end*1000.0)-maxOf(start.toDouble(),segment.start*1000.0)
                if (ms>0) times[segment.speaker]=(times[segment.speaker] ?: 0.0)+ms
            }
            val top=times.maxByOrNull { it.value } ?: continue
            if (top.value<duration*.5 || top.value<times.values.sum()*.975) continue
            groups.getOrPut(top.key){mutableListOf()}.add(row to agreement)
        }
        // Never extend an owner match to the rest of a cluster. Bind aliases
        // to exact membership so reclustering cannot silently transfer a name.
        var next='A'
        for (group in groups.values) {
            if (group.size<2 || group.any { it.first.has("label") } || next>'Z') continue
            val members=group.joinToString(",") { it.first.getString("id") }
            val key=MessageDigest.getInstance("SHA-256").digest(members.toByteArray())
                .take(12).joinToString("") { "%02x".format(it) }
            for ((row,score) in group) labels.put(row.put("label","group-$key")
                .put("letter",next.toString()).put("confidence",score)
                .put("model","pyannote3/220ad67c+CAM++/e6af4d4c/cluster1"))
            next++
        }
    }
}
