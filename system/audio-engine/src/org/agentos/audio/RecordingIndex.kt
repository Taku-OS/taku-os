// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * One atomic metadata sidecar per closed segment. Only fully sealed audio is published.
 * All files are in an engine-owned private directory. The index never creates an absolute
 * pathname from a caller-supplied identifier.
 */
internal class RecordingIndex(private val root: File) {
    data class Segment(val id: String, val startedAt: Long, val endedAt: Long,
                       val durationMs: Long, val sizeBytes: Long, val state: String = "saved",
                       val transcript: String? = null, val source: String = "ambient", val route: String = "mic",
                       val speech: Boolean = false, val media: Boolean = false,
                       val revisions: List<String> = emptyList(), val side:String?=null) {
        fun json() = JSONObject().put("segmentId", id).put("startedAt", startedAt)
            .put("endedAt", endedAt).put("durationMs", durationMs).put("sizeBytes", sizeBytes)
            .put("source", source).put("route", route).put("state", state)
            .put("speech",speech).put("media",media).apply {
                side?.let { put("callSide",it) }
                transcript?.let { put("transcript", it) }
                if (revisions.isNotEmpty()) put("rawVersions",org.json.JSONArray(revisions.map { JSONObject(it) }))
            }
    }
    data class Pending(val id: String, val startedAt: Long, val file: File, val source: String, val route: String, val speech: Boolean, val media: Boolean, val side:String?=null)

    // Avoid scanning and reparsing an entire day of short speech files on each cut.
    private val catalog = mutableMapOf<String,Segment>()
    private val order = java.util.TreeSet(compareBy<Segment> { it.startedAt }.thenBy { it.id })
    private val sizes = mutableMapOf<String,Long>()
    private var bytes = 0L
    private fun register(s: Segment) {
        val size=s.sizeBytes + metadata(s.id).length() + file(s.id,".recall").length()
        bytes += size - (sizes.put(s.id,size) ?: 0L)
        catalog.put(s.id,s)?.let { order.remove(it) }
        order.add(s)
    }
    @Synchronized fun audioState(id: String): String {
        val file=audioFile(id)
        return when {
            recall.active(id) -> "pending"
            file.isFile && metadata(id).isFile -> "available"
            else -> "deleted"
        }
    }
    private val recall = RecordingRecall(root)
    @Synchronized fun progress(id: String, ms: Long) = recall.progress(id,ms)
    @Synchronized fun settle(id: String, start: Long, end: Long, text: String) = recall.settle(id,start,end,text)
    @Synchronized fun recognized(id: String, start: Long, end: Long, text: String, budget: Long, model: String) {
        if (recall.settle(id,start,end,text,model) && audioFile(id).exists()) {
            catalog[id]?.let { register(it) }
            check(rotate(budget))
        }
    }
    @Synchronized fun transcript(args: JSONObject, now: Long = System.currentTimeMillis()) = recall.query(args,now).apply {
        val rows=getJSONArray("utterances")
        for (i in 0 until rows.length()) {
            val row=rows.getJSONObject(i)
            val entry=catalog[row.getString("segmentId")] ?: continue
            row.put("speech",entry.speech).put("media",entry.media)
        }
    }
    @Synchronized fun abandon(pending: Pending) {
        if (!audioFile(pending.id).exists()) recall.remove(pending.id)
    }

    init { check(root.isDirectory || root.mkdirs()) }

    @Synchronized
    fun begin(startedAt: Long, source: String = "ambient", route: String = "mic", disposable: Boolean=false, speech: Boolean=false, media: Boolean=false, side:String?=null): Pending {
        val id = UUID.randomUUID().toString()
        if (disposable) check(file(id,".discard").createNewFile())
        return Pending(id, startedAt, file(id, ".partial"), source, route, speech, media, side).also { recall.begin(it) }
    }

    @Synchronized
    fun seal(pending: Pending, endedAt: Long, durationMs: Long): Segment {
        require(durationMs > 0)
        require(endedAt >= pending.startedAt)
        require(pending.file == file(pending.id, ".partial"))
        require(pending.file.isFile && pending.file.length() > 0)
        val segment = Segment(pending.id, pending.startedAt, endedAt, durationMs, pending.file.length(), source = pending.source, route = pending.route, speech=pending.speech, media=pending.media,side=pending.side)
        // Commit metadata first: if interrupted before the media rename, recovery removes
        // the unpublished entry rather than returning an incomplete audio file.
        FileOutputStream(pending.file, true).use { it.fd.sync() }
        write(segment)
        try {
            Files.move(pending.file.toPath(), audioFile(pending.id).toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (error: Exception) {
            metadata(pending.id).delete()
            throw error
        }
        // A failed auxiliary write must never discard an already sealed recording.
        runCatching { recall.closed(segment) }
        register(segment)
        return segment
    }

    @Synchronized
    fun recover() {
        // Never restart capture. Complete only deletions explicitly authorized at Start.
        discardMarked()
        // A process restart has no active encoder or transcription jobs.
        root.listFiles().orEmpty().forEach { f ->
            if (f.name.endsWith(".partial") || f.name.endsWith(".json.tmp") || f.name.endsWith(".recall.tmp")) f.delete()
            else if (f.name.endsWith(".recall")) {
                val id = f.name.removeSuffix(".recall")
                if (runCatching { read(id) }.getOrNull() == null) f.delete()
            } else if (f.name.endsWith(".json")) {
                val id = f.name.removeSuffix(".json")
                val entry = runCatching { read(id) }.getOrNull()
                if (entry == null) {
                    f.delete()
                    runCatching { audioFile(id).delete() }
                } else {
                    recall.closed(entry)
                    register(entry)
                    if (entry.state == "transcribing") updateTranscript(id,"failed")
                }
            } else if (f.name.endsWith(".m4a")) {
                val id = f.name.removeSuffix(".m4a")
                if (runCatching { !metadata(id).isFile }.getOrDefault(true)) f.delete()
            }
        }
    }

    @Synchronized
    fun read(id: String): Segment? {
        val meta = metadata(id)
        val audio = audioFile(id)
        if (!meta.isFile || !audio.isFile) return null
        val value = JSONObject(meta.readText())
        if (value.getString("segmentId") != id || value.getLong("sizeBytes") != audio.length()) return null
        return Segment(id, value.getLong("startedAt"), value.getLong("endedAt"),
            value.getLong("durationMs"), value.getLong("sizeBytes"), value.getString("state"),
            if (value.has("transcript")) value.getString("transcript") else null,
            value.optString("source", "ambient"), value.optString("route", "mic"),value.optBoolean("speech"),value.optBoolean("media"),
            value.optJSONArray("rawVersions")?.let { a -> List(a.length()) { a.getJSONObject(it).toString() } }.orEmpty(),value.opt("callSide") as? String)
    }

    @Synchronized
    fun list(from: Long = 0L, until: Long = Long.MAX_VALUE, offset: Int = 0, limit: Int = 50): List<Segment> {
        require(from <= until && offset >= 0 && limit in 1..100)
        return all().filter { it.startedAt < until && it.endedAt >= from }
            .sortedWith(compareByDescending<Segment> { it.startedAt }.thenBy { it.id })
            .drop(offset).take(limit)
    }

    @Synchronized
    fun updateTranscript(id: String, state: String, transcript: String? = null, model: String? = null): Segment? {
        require(state in listOf("transcribing", "transcribed", "failed"))
        require((state == "transcribed") == (transcript != null))
        val current = read(id) ?: return null
        if (state == "transcribing" && current.state == "transcribing") return null
        if (state != "transcribing" && current.state != "transcribing") return null
        val history = current.revisions.toMutableList()
        fun append(text: String, recognizer: String?) {
            val row = JSONObject().put("text",text).put("version",history.size+1)
                .put("segmentId",id).put("offsetMs",0).put("durationMs",current.durationMs)
                .put("source",current.source).put("model",recognizer ?: JSONObject.NULL)
            if (recognizer!=null) row.put("modelVersion",RecordingConfig.revision(recognizer))
                .put("createdAt",System.currentTimeMillis())
            history.add(row.toString())
        }
        if (history.isEmpty()) current.transcript?.let { append(it,null) }
        if (transcript != null) append(transcript,model)
        require(history.sumOf { it.toByteArray().size } <= 192*1024)
        val next = current.copy(state = state, transcript = transcript ?: current.transcript, revisions=history)
        write(next)
        register(next)
        return next
    }

    @Synchronized fun discardMarked(): Boolean {
        var ok=true
        val files=root.listFiles() ?: return false
        for (marker in files.filter { it.name.endsWith(".discard") }) {
            if (!runCatching { delete(marker.name.removeSuffix(".discard")) }.getOrDefault(false)) ok=false
        }
        return ok
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val audio = audioFile(id)
        if (!recall.remove(id)) return false
        if (audio.exists() && !audio.delete()) return false
        if (metadata(id).exists() && !metadata(id).delete()) return false
        bytes -= sizes.remove(id) ?: 0L
        catalog.remove(id)?.let { order.remove(it) }
        val marker=file(id,".discard")
        return !marker.exists() || marker.delete()
    }

    @Synchronized
    fun rotate(maxBytes: Long): Boolean {
        require(maxBytes>=0)
        while (bytes>maxBytes) if (!delete(order.first().id)) return false
        return true
    }

    @Synchronized
    fun sealedAudio(id: String): File? = read(id)?.let { audioFile(id) }

    private fun all() = catalog.values

    private fun write(segment: Segment) {
        val temp = file(segment.id, ".json.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(segment.json().toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(temp.toPath(), metadata(segment.id).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    private fun file(id: String, suffix: String): File {
        require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false))
        return File(root, id + suffix)
    }
    private fun metadata(id: String) = file(id, ".json")
    private fun audioFile(id: String) = file(id, ".m4a")
}
