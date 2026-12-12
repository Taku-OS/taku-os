// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONArray
import org.json.JSONObject

/** Robot Live only. Process memory, never logcat. Never pass headers, raw provider bodies or media here. */
internal object RobotTrace {
    data class Row(val id: Long, val time: Long, val text: String)
    private val rows = ArrayDeque<Row>()
    private var size = 0
    private var seq = 0L
    private var dropped = 0L
    private val secret = Regex("""(?i)(?:sk-|AIza)[a-z0-9_-]{12,}|(?:bearer\s+|(?:api[_-]?key|access[_-]?token|token|password|authorization|secret|key)["']?\s*[:=]\s*["']?(?:bearer\s+)?)[^\s"',}]+""")
    fun log(source: String, detail: String) {
        val clean = secret.replace(detail, "[redacted]")
        synchronized(this) {
            var i = 0
            do {
                var end = minOf(i + 4096, clean.length)
                if(end < clean.length && clean[end-1].isHighSurrogate()) end--
                val line = source + (if(i == 0) "  " else " … ") + clean.substring(i,end)
                rows.addLast(Row(++seq, System.currentTimeMillis(), line))
                size += line.length
                i = end
            } while(i < clean.length)
            while(rows.size > 8192 || size > 2_000_000) {
                size -= rows.removeFirst().text.length
                dropped++
            }
        }
    }
    @Synchronized fun clear() { rows.clear(); size = 0; dropped = 0 }
    data class Page(val items: List<Row>, val dropped: Long, val last: Long)
    @Synchronized fun read(after: Long, count: Int = 16): Page {
        val start = (after - (rows.firstOrNull()?.id ?: 1) + 1).coerceIn(0L,rows.size.toLong()).toInt()
        return Page(rows.subList(start, minOf(start + count,rows.size)).toList(), dropped, seq)
    }
    fun json(after: Long): JSONObject {
        val page = read(after)
        val data = JSONArray()
        for(row in page.items) data.put(JSONObject().put("id",row.id).put("timeMs",row.time).put("text",row.text))
        return JSONObject().put("rows",data).put("dropped",page.dropped).put("last",page.last)
            .put("next",page.items.lastOrNull()?.id ?: page.last)
    }
}
