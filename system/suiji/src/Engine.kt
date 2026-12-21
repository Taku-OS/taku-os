package org.agentos.suiji

import android.app.KeyguardManager
import android.app.job.*
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import org.json.JSONObject
import java.time.LocalDate
import java.util.concurrent.Executors

const val AUDIO = "content://org.agentos.audio.open-access"
fun Context.unlocked() = !getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
    getSystemService(PowerManager::class.java).isInteractive
fun Context.store() = Store(filesDir.resolve(if (Demo.enabled) "preview" else "journal"), Cloud(applicationContext).summaries, Cloud(applicationContext).layers)
val worker = Executors.newSingleThreadExecutor()
class Failure(val code: String) : Exception()

data class State(val enabled: Boolean, val paused: Boolean, val recording: Boolean, val call: Boolean, val rms: Int) {
    val label get() = when {
        !enabled -> "已停止"
        paused -> "已暫停"
        !recording -> "收音中斷"
        else -> "正在聽"
    }
}

class Engine(private val context: Context) {
    private val prefs = context.getSharedPreferences("sync",0)
    internal fun request(method: String, args: JSONObject = JSONObject()): JSONObject {
        if (!context.unlocked()) throw Failure("UNLOCK_REQUIRED")
        val json = context.contentResolver.call(Uri.parse(AUDIO),"recording/$method",args.toString(),null)
            ?.getString("result") ?: throw Failure("UNAVAILABLE")
        val result = JSONObject(json)
        if (!result.optBoolean("ok")) throw Failure(result.optString("code"))
        return result.getJSONObject("result")
    }

    fun status(command: String = "status"): State {
        if (Demo.enabled) {
            if (command != "status") demoMode = command
            val active = demoMode != "stop"
            return State(active,demoMode=="pause",active && demoMode!="pause",false,350)
        }
        val s = request(command)
        if (command == "start") return status()
        return State(s.getBoolean("enabled"),s.getBoolean("manuallyPaused"),
            s.getBoolean("recording") && !s.optBoolean("silenced"),s.optString("source")=="call",s.optInt("rms"))
    }

    private fun speech(from: Long, to: Long, lines: MutableList<Line>) {
        val page = request("transcript",JSONObject().put("from",from).put("to",to).put("maxChars",12000))
        if (page.getBoolean("truncated") && to-from > 1) {
            val mid = (from+to)/2
            speech(from,mid,lines)
            speech(mid,to,lines)
            return
        }
        val array = page.getJSONArray("utterances")
        repeat(array.length()) {
            val u = array.getJSONObject(it)
            lines.add(Line(u.getLong("start"),u.getLong("end"),u.getString("text"),u.getString("source")=="call",
                u.opt("segmentId") as? String,(u.opt("offsetMs") as? Number)?.toLong(),
                u.opt("model") as? String,u.opt("modelVersion") as? String,
                u.optString("audioState","unknown"),u.optBoolean("speech"),u.optBoolean("media")))
        }
    }

    fun refreshAudio(db: Store, date: LocalDate) = synchronized(lock) {
        val day=db.readRaw(date)
        val current=mutableMapOf<String,String>()
        day.lines.filter { it.audioState!="deleted" }.mapNotNull { it.segmentId }.distinct().chunked(200).forEach { ids ->
            val state=request("audioState",JSONObject().put("ids",org.json.JSONArray(ids)))
            for (id in ids) current[id]=state.getString(id)
        }
        val changes=day.lines.mapNotNull { l ->
            current[l.segmentId]?.takeIf { it!=l.audioState }?.let { l.copy(audioState=it) }
        }
        if (changes.isNotEmpty()) db.save(Journal(date,changes))
    }

    fun sync(full: Boolean = false) = synchronized(lock) {
        val db = context.store()
        if (Demo.enabled) {
            if (db.days().isEmpty()) Demo.seed(db)
            return@synchronized
        }
        val now = System.currentTimeMillis()
        val last = prefs.getLong("last",0)
        val start = if (full || last>now) now-DAY else maxOf(now-DAY,last-15*MIN)
        val segments = mutableListOf<Segment>()
        var until = now
        while (until > start) {
            val rows = request("list",JSONObject().put("from",start).put("until",until).put("limit",100))
                .getJSONArray("segments")
            repeat(rows.length()) {
                val r = rows.getJSONObject(it)
                val at = r.getLong("startedAt")
                segments += Segment(r.getString("segmentId"),at,at+r.getLong("durationMs"),r.getString("source")=="call",r.optBoolean("speech"))
            }
            if (rows.length() < 100) break
            until = segments.last().start
        }
        val lines = mutableListOf<Line>()
        var end = now
        while (end > start) {
            val from = maxOf(start,end-60*MIN)
            speech(from,end,lines)
            end = from
        }
        val events = mutableListOf<Event>()
        var seq = prefs.getLong("seq",0)
        do {
            val page = request("events",JSONObject().put("since",seq).put("limit",100))
            val array = page.getJSONArray("events")
            repeat(array.length()) {
                val e = array.getJSONObject(it)
                val type = e.getString("type")
                if (type in eventTypes) events += Event(e.getLong("at"),type)
            }
            seq = page.getLong("next")
        } while (page.getBoolean("more"))
        if (!context.unlocked()) throw Failure("UNLOCK_REQUIRED")
        val dates = (segments.map { it.start } + lines.map { it.start } + events.map { it.at })
            .map { it.local().toLocalDate() }.distinct()
        for (date in dates) {
            val range = date.start() until date.plusDays(1).start()
            db.save(Journal(date,lines.filter { it.start in range },segments.filter { it.start in range },
                events.filter { it.at in range }))
        }
        prefs.edit().putLong("seq",seq).putLong("last",now).apply()
        Cloud(context.applicationContext).enqueue(db)
        VoiceBook(context.applicationContext).schedule()
    }

    fun schedule() {
        if (Demo.enabled) return
        val jobs = context.getSystemService(JobScheduler::class.java)
        if (jobs.getPendingJob(1) == null) jobs.schedule(JobInfo.Builder(1,ComponentName(context,RefreshJob::class.java))
            .setPeriodic(30*MIN).setPersisted(true).build())
    }

    companion object {
        private val lock = Any()
        private var demoMode = "resume"
        private val eventTypes = setOf("started","stopped","paused","resumed","gap","recovered","silenced","unsilenced","segmentOpened")
    }
}

class RefreshJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        if (!unlocked() || Demo.enabled) return false
        worker.execute {
            runCatching { Engine(applicationContext).sync(true) }
            jobFinished(params,false)
        }
        return true
    }
    override fun onStopJob(params: JobParameters) = false
}
