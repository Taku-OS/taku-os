// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.File
import java.io.RandomAccessFile
import org.json.JSONArray
import org.json.JSONObject

/** Rotate whole append-only chunks. No record contains PCM, transcripts, labels or exception text. */
internal class RecordingEvents(private val root: File, private val chunkBytes: Int = 65536,
                               private val chunks: Int = 32) {
    private val files = root.listFiles().orEmpty().filter { it.name.matches(Regex("events-[0-9]+[.]ndjson")) }
        .sortedBy { it.name.substringAfter('-').substringBefore('.').toLong() }.toMutableList()
    private val events = ArrayDeque<JSONObject>()
    private var seq = 0L
    private val counts = mutableMapOf<File,Int>()

    init {
        check(root.isDirectory || root.mkdirs())
        for (file in files) {
            // A killed writer may leave an incomplete final line. Never join it to a new event.
            val bytes = file.readBytes()
            val length = bytes.indexOfLast { it == 10.toByte() } + 1
            if (length < bytes.size) RandomAccessFile(file, "rw").use { it.setLength(length.toLong()) }
            String(bytes,0,length,Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }.forEach { line ->
                val obj = runCatching { JSONObject(line) }.getOrNull() ?: return@forEach
                if (obj.optLong("seq") > seq) {
                    seq = obj.getLong("seq")
                    events.addLast(obj)
                    counts[file] = (counts[file] ?: 0) + 1
                }
            }
        }
        if (events.lastOrNull()?.optString("type") !in listOf(null, "stopped")) {
            append("stopped", "reason" to "PROCESS_LOST", "lastObservedAt" to events.last().getLong("at"))
        }
    }

    @Synchronized fun append(type: String, vararg fields: Pair<String,Any>) {
        val row = JSONObject().put("seq",seq+1).put("at",System.currentTimeMillis()).put("type",type)
        for ((key,value) in fields) row.put(key,value)
        val line = (row.toString()+"\n").toByteArray()
        require(line.size <= chunkBytes)
        val last = files.lastOrNull()
        val dest = if (last != null && last.length()+line.size <= chunkBytes) last else {
            while (files.size >= chunks) {
                val oldest = files.first()
                check(oldest.delete())
                files.removeAt(0)
                repeat(counts.remove(oldest) ?: 0) { events.removeFirst() }
            }
            File(root,"events-${seq+1}.ndjson").also { files.add(it) }
        }
        val offset = dest.length()
        try {
            dest.appendBytes(line)
        } catch (error: java.io.IOException) {
            // Reclaim a complete old chunk before retrying a short write on a full disk.
            if (files.size < 2 || !files.first().delete()) throw error
            repeat(counts.remove(files.removeAt(0)) ?: 0) { events.removeFirst() }
            RandomAccessFile(dest,"rw").use { file ->
                file.setLength(offset)
                file.seek(offset)
                file.write(line)
            }
        }
        seq++
        counts[dest] = (counts[dest] ?: 0) + 1
        events.addLast(row)
    }

    @Synchronized fun page(since: Long, limit: Int): JSONObject {
        require(since >= 0 && limit in 1..100)
        val first = events.firstOrNull()?.getLong("seq") ?: 1L
        val start = (since-first+1).coerceIn(0L,events.size.toLong()).toInt()
        val rows = events.subList(start,minOf(events.size,start+limit))
        val next = rows.lastOrNull()?.getLong("seq") ?: since
        return JSONObject().put("events",JSONArray(rows)).put("next",next).put("latest",seq)
            .put("more",next < seq).put("truncated",since < first-1)
    }

    @Synchronized fun latest() = seq
    @Synchronized fun snapshot() = events.toList()
}
