package org.agentos.suiji

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Kept outside the journal, summaries and correction queues. No voiceprints here. */
class VoiceBook(private val context:Context) {
    private val db=context.store()
    private val engine=Engine(context)
    private val prefs=context.getSharedPreferences("speakerLabels",0)
    private fun audio(action:String,args:JSONObject=JSONObject()) =
        engine.request("voices",args.put("action",action))

    fun status():JSONObject {
        if (Demo.enabled) return JSONObject()
        val state=audio("status")
        val since=state.getLong("since")
        synchronized(lock) {
            if (since!=prefs.getLong("since",0L)) prefs.edit().clear().putLong("since",since).commit()
        }
        return state
    }

    fun label(talk:Talk,line:Line):JSONObject? {
        val row=prefs.getString(line.id,null)?.let(::JSONObject) ?: return null
        if (row.optLong("talk")!=talk.start || !row.has("label")) return null
        val key=row.getString("label")
        val name=prefs.getString("name:${talk.start}:$key",null)
        return row.put("display",name ?: when(key) {
            "owner" -> "我"
            "local" -> "本機端"
            "remote" -> "對方端"
            else -> "說話人 $key"
        })
    }

    fun execute(args:JSONObject):JSONObject {
        require(!Demo.enabled)
        val action=args.optString("action","status")
        if (action=="remove") {
            val result=audio("remove")
            synchronized(lock) { check(prefs.edit().clear().commit()) }
            return result
        }
        val state=status()
        if (action=="status") return state
        val talk=db.read(LocalDate.parse(args.getString("date"))).talks.find { it.start==args.getLong("start") }
            ?: throw Failure("NOT_FOUND")
        val lines=talk.lines
        if (action=="enrol") {
            require(!state.getBoolean("enabled") && args.opt("confirmSoloOwner")==true)
            val selection=args.getJSONArray("rawIds")
            require(selection.length() in 1..16)
            val ids=List(selection.length()) {
                val line=lines.find { l -> l.id==selection.getString(it) } ?: throw Failure("INVALID_ARGUMENT")
                require(eligible(line))
                line.segmentId!!
            }
            audio("enrol",JSONObject().put("ids",JSONArray(ids)).put("confirmSoloOwner",true))
            return status()
        }
        if (!state.getBoolean("enabled")) throw Failure("ENROL_REQUIRED")
        val since=state.getLong("since")
        when(action) {
            "list" -> Unit
            "analyse" -> {
                require(args.opt("confirm")==true)
                analyse(talk,since,true)
            }
            "assign","rename" -> synchronized(lock) {
                require(prefs.getLong("since",0)==since)
                val editor=prefs.edit()
                if (action=="assign") {
                    val line=lines.find { it.id==args.getString("rawId") } ?: throw Failure("INVALID_ARGUMENT")
                    val key=args.getString("label")
                    require(key in manual)
                    val row=JSONObject().put("talk",talk.start).put("model","manual/1")
                        .put("createdAt",System.currentTimeMillis())
                    if (key.isNotEmpty()) row.put("label",key).put("confidence",1)
                    editor.putString(line.id,row.toString())
                } else {
                    val key=args.getString("label")
                    require(lines.any { label(talk,it)?.getString("label")==key })
                    val name=args.getString("name").trim()
                    require(name.length<=32 && name.none { it.isISOControl() })
                    editor.putString("name:${talk.start}:$key",name.ifEmpty { null })
                }
                check(editor.commit())
            }
            else -> throw Failure("INVALID_ARGUMENT")
        }
        val offset=args.optInt("offset",0)
        require(offset>=0)
        val rows=JSONArray()
        lines.drop(offset).take(100).forEachIndexed { i,line ->
            val row=label(talk,line) ?: prefs.getString(line.id,null)?.let(::JSONObject)?.takeIf { it.optLong("talk")==talk.start }?.put("label","unknown") ?: JSONObject().put("label","unknown")
            rows.put(row.put("rawId",line.id).put("index",i+offset))
        }
        return state.put("lines",rows).put("total",lines.size)
    }

    private fun analyse(talk:Talk,since:Long,explicit:Boolean) {
        require(talk.end<=System.currentTimeMillis()-2*MIN)
        val candidates=talk.lines.filter { line ->
            val previous=prefs.getString(line.id,null)?.let(::JSONObject)
            val known=previous?.optLong("talk")==talk.start
            (!known || explicit && previous.optString("model")!="manual/1") &&
                (eligible(line) || line.call && line.speech && line.segmentId!=null)
        }
        for (batch in candidates.chunked(12)) {
            val result=audio("analyse",JSONObject().put("ids",JSONArray(batch.map { it.segmentId })))
            val rows=result.getJSONArray("labels")
            synchronized(lock) {
                require(result.getLong("since")==since && prefs.getLong("since",0)==since)
                val editor=prefs.edit()
                for (line in batch) {
                    if (prefs.getString(line.id,null)?.let(::JSONObject)?.optString("model")=="manual/1") continue
                    val row=(0 until rows.length()).map { rows.getJSONObject(it) }.find {
                        it.getString("id")==line.segmentId && it.getLong("start")==line.start &&
                            it.getLong("duration")==line.end-line.start
                    } ?: JSONObject().put("model",result.getString("model"))
                    row.put("talk",talk.start).put("createdAt",System.currentTimeMillis())
                    editor.putString(line.id,row.toString())
                }
                check(editor.commit())
            }
        }
    }

    fun schedule() {
        if (System.currentTimeMillis()-lastAttempt in 0L until MIN || !running.compareAndSet(false,true)) return
        lastAttempt=System.currentTimeMillis()
        executor.execute {
            try {
                val since=status().optLong("since")
                if (since>0) {
                    val now=System.currentTimeMillis()
                    // Revisit the same 24-hour import horizon as Engine.sync plus the
                    // preceding local day for late sessions across midnight.
                    val oldest=maxOf(since,now-DAY-2*MIN).local().toLocalDate()
                    for (day in db.days().filter { it>=oldest }.sorted()) {
                        if (!context.unlocked()) break
                        for (talk in db.read(day).talks) {
                            if (talk.start>=since && talk.end<=now-2*MIN) analyse(talk,since,false)
                        }
                    }
                }
            } catch (_:Exception) {
                // Lock, thermal pause or engine replacement. Retry missing batches on next sync.
            } finally { running.set(false) }
        }
    }

    companion object {
        private val lock=Any()
        @Volatile private var lastAttempt=0L
        private val running=AtomicBoolean()
        private val executor=Executors.newSingleThreadExecutor()
        val manual=listOf("","owner","A","B","C","D","E","F")
        fun eligible(l:Line)=!l.call && l.speech && !l.background && l.audioState=="available" &&
            l.segmentId!=null && l.offsetMs==0L && l.end-l.start in 3000L..7999L
    }
}
