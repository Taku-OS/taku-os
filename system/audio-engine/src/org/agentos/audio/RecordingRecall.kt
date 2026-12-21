// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** All operations are serialized by RecordingIndex, including publishing a late ASR result. */
internal class RecordingRecall(private val root: File) {
    private data class Track(val at: Long, val source: String, var duration: Long, var sealed: Boolean)
    private data class Span(val start: Long, val end: Long, val text: String, val model: String? = null, val revision: String? = null)
    private val tracks = mutableMapOf<String, Track>()
    private val cache = object : LinkedHashMap<String, MutableList<Span>>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableList<Span>>) =
            size > 64 && tracks[eldest.key]?.sealed == true
    }
    fun active(id: String) = tracks[id]?.sealed == false
    private fun file(id: String) = File(root, "$id.recall")
    fun begin(p: RecordingIndex.Pending) {
        tracks[p.id] = Track(p.startedAt,p.source,0,false)
        cache[p.id] = mutableListOf()
    }
    fun progress(id: String, ms: Long) {
        tracks[id]?.let { if (!it.sealed) it.duration = maxOf(ms,it.duration) }
    }
    fun closed(s: RecordingIndex.Segment) {
        tracks[s.id] = Track(s.startedAt,s.source,s.durationMs,true)
        cache[s.id]?.let { save(s.id,it) }
    }
    fun remove(id: String): Boolean {
        tracks.remove(id)
        cache.remove(id)
        return !file(id).exists() || file(id).delete()
    }
    private fun rows(id: String): MutableList<Span> = cache.getOrPut(id) {
        val f = file(id)
        if (!f.isFile || f.length() > LIMIT) return@getOrPut mutableListOf()
        runCatching {
            val a = JSONArray(f.readText())
            MutableList(a.length()) { i ->
                val row = a.getJSONArray(i)
                Span(row.getLong(0),row.getLong(1),row.getString(2),row.opt(3) as? String,row.opt(4) as? String)
            }
        }.getOrElse { mutableListOf() }
    }
    private fun save(id: String, spans: List<Span>) {
        if (spans.isEmpty()) return
        val bytes = JSONArray().apply {
            for (s in spans) put(JSONArray().put(s.start).put(s.end).put(s.text).put(s.model ?: JSONObject.NULL).put(s.revision ?: JSONObject.NULL))
        }.toString().toByteArray()
        require(bytes.size <= LIMIT)
        val tmp = File(root, "$id.recall.tmp")
        try {
            tmp.writeBytes(bytes)
            Files.move(tmp.toPath(),file(id).toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
    }

    // Offsets use the sample clock. Empty text denotes VAD silence only. Unresolved time stays pending.
    fun settle(id: String, start: Long, end: Long, text: String, model: String? = null): Boolean {
        val track = tracks[id] ?: return false
        require(start >= 0 && end > start && end <= track.duration && text.length <= 512)
        val spans = rows(id)
        val i = spans.binarySearchBy(start) { it.start }
        if (i >= 0) return false
        val pos = -i-1
        val prev = spans.getOrNull(pos-1)
        if ((prev != null && prev.end > start) || (pos < spans.size && spans[pos].start < end)) return false
        if (text.isEmpty() && prev?.end == start && prev.text.isEmpty()) {
            spans[pos-1] = prev.copy(end=end)
        } else {
            if (spans.size >= 4096) return false
            spans.add(pos,Span(start,end,text,model,model?.let { RecordingConfig.revision(it) }))
        }
        if (track.sealed) save(id,spans)
        return true
    }

    fun query(args: JSONObject, now: Long): JSONObject {
        val from: Long
        val to: Long
        if (args.has("sinceMinutes")) {
            val minutes = args.getLong("sinceMinutes")
            require(minutes in 1L..60 && !args.has("from") && !args.has("to"))
            to = now
            from = now - minutes*60000
        } else {
            require(args.has("from") && args.has("to"))
            from = args.getLong("from")
            to = args.getLong("to")
            require(from >= 0 && to > from && to-from <= 3600000L)
        }
        val limit = args.optLong("maxChars",8000)
        require(limit in 1L..12000)
        var captured = 0L
        var decoded = 0L
        var silence = 0L
        var through = from
        val utterances = ArrayDeque<JSONObject>()
        var truncated = false
        // Prefer earlier samples at overlapping segment edges. Never count the same millisecond twice.
        for ((id,t) in tracks.entries.filter { it.value.at < to && it.value.at+it.value.duration > from }
                .sortedBy { it.value.at }) {
            val left = maxOf(through,t.at)
            val right = minOf(to,t.at+t.duration)
            if (left >= right) continue
            captured += right-left
            through = right
            for (span in rows(id)) {
                val start = t.at+span.start
                val end = t.at+span.end
                val ms = minOf(end,right)-maxOf(start,left)
                if (ms <= 0) continue
                if (span.text.isEmpty()) { silence += ms; continue }
                decoded += ms
                if (utterances.size == 256) { truncated=true; utterances.removeFirst() }
                utterances.addLast(JSONObject().put("start",start).put("end",end)
                    .put("source",t.source).put("text",span.text)
                    .put("segmentId",id).put("offsetMs",span.start)
                    .put("model",span.model ?: JSONObject.NULL).put("modelVersion",span.revision ?: JSONObject.NULL)
                    .put("audioState",if (t.sealed) "available" else "pending"))
            }
        }
        var remaining = limit.toInt()
        val selected = ArrayDeque<JSONObject>()
        for (u in utterances.asReversed()) {
            if (remaining == 0) { truncated=true; break }
            val text = u.getString("text")
            if (text.length > remaining) {
                truncated=true
                var cut = text.length-remaining
                if (text[cut].isLowSurrogate()) cut++
                if (cut < text.length) selected.addFirst(u.put("text",text.substring(cut)))
                break
            }
            selected.addFirst(u)
            remaining -= text.length
        }
        val coverage = JSONObject().put("windowMs",to-from).put("transcribedMs",decoded)
            .put("silenceMs",silence).put("pendingMs",captured-decoded-silence).put("missingMs",to-from-captured)
        return JSONObject().put("from",from).put("to",to).put("utterances",JSONArray(selected))
            .put("coverage",coverage).put("truncated",truncated)
    }
    companion object { const val LIMIT = 256 * 1024 }
}
