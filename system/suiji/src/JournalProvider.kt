package org.agentos.suiji

import android.content.*
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate

/** Same unlocked journal and engine commands as the activity. No transcript in errors or logs. */
class JournalProvider : ContentProvider() {
    override fun onCreate() = true

    private fun authorize(ctx: Context, uid: Int) {
        val trusted = uid in listOf(0,1000,2000,android.os.Process.myUid()) ||
            ctx.packageManager.checkSignatures(uid,1000) == PackageManager.SIGNATURE_MATCH
        if (!trusted) {
            runCatching {
                ctx.contentResolver.call(Uri.parse("content://org.agentos.assistant.permissions"),"check",
                    JSONObject().put("uid",uid).put("scope","taku.control").toString(),null)
            }
            throw Failure("PERMISSION_DENIED")
        }
        if (!ctx.unlocked()) throw Failure("UNLOCK_REQUIRED")
    }

    // The shell's content write command streams stdin. The secret never enters argv.
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (uri.encodedPath!="/key/save" || mode!="w" || uri.query!=null || uri.fragment!=null)
            throw java.io.FileNotFoundException("UNSUPPORTED_OPERATION")
        val ctx = requireNotNull(context)
        val uid = Binder.getCallingUid()
        val identity = Binder.clearCallingIdentity()
        try {
            authorize(ctx,uid)
            val (reader,writer) = ParcelFileDescriptor.createReliablePipe()
            Thread {
                try {
                    ParcelFileDescriptor.AutoCloseInputStream(reader).use {
                        val bytes = it.readNBytes(513)
                        require(bytes.size in 1..512)
                        Cloud(ctx).save(String(bytes,Charsets.UTF_8).trim())
                    }
                } catch (_: Exception) {
                    // No exception text. The caller checks key/status after EOF.
                }
            }.start()
            return writer
        } catch (failure: Failure) {
            throw SecurityException(failure.code)
        } finally { Binder.restoreCallingIdentity(identity) }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = requireNotNull(context)
        val uid = Binder.getCallingUid()
        val identity = Binder.clearCallingIdentity()
        val reply = try {
            authorize(ctx,uid)
            if (method=="key/save") Cloud(ctx).save(requireNotNull(extras?.getString("key")))
            val result = execute(ctx,method,JSONObject(arg ?: "{}"))
            if (!ctx.unlocked()) throw Failure("UNLOCK_REQUIRED")
            JSONObject().put("ok",true).put("result",result)
        } catch (e: Exception) {
            JSONObject().put("ok",false).put("code",when(e) {
                is Failure -> e.code
                is IllegalArgumentException, is org.json.JSONException, is java.time.DateTimeException -> "INVALID_ARGUMENT"
                else -> "UNAVAILABLE"
            })
        } finally { Binder.restoreCallingIdentity(identity) }
        return Bundle().apply { putString("result",reply.toString()) }
    }

    private fun execute(ctx: Context, method: String, args: JSONObject): Any {
        val db = ctx.store()
        val engine = Engine(ctx)
        val offset = args.optInt("offset",0)
        require(offset >= 0)
        val date = args.optString("date").takeIf { it.isNotEmpty() }?.let { LocalDate.parse(it) } ?: LocalDate.now()
        return when (method) {
            "help" -> "speakers(action,date,start,rawIds,confirmSoloOwner,confirm,rawId,label,name,offset), status, sync, days, day(date,offset), lines(date,start,offset), search(q), start, pause, resume, stop, open, play, pausePlayback, closePlayback, key/save, key/remove, key/status, cloud(enabled), correction(enabled,calls,retention,days,dailyCapCents)"
            "speakers" -> {
                val result=VoiceBook(ctx).execute(args)
                if (args.optString("action","status") !in listOf("status","list")) host.get()?.let { activity ->
                    activity.runOnUiThread {
                        if (activity.active && ctx.unlocked()) {
                            activity.sheet?.dismiss()
                            activity.loadDay(activity.date,if (activity.screen=="script") "script" else "day")
                        }
                    }
                }
                result
            }
            "correction" -> {
                val result=Corrections(ctx).settings(args)
                if (args.length()>0) host.get()?.let { activity ->
                    activity.runOnUiThread {
                        if (activity.active && activity.sheet!=null && ctx.unlocked()) {
                            activity.sheet?.dismiss()
                            activity.loadDay(activity.date,"sheet")
                        }
                    }
                }
                result
            }
            "key/status", "key/save", "key/remove", "cloud" -> {
                val cloud = Cloud(ctx)
                if (method=="key/remove") cloud.remove()
                if (method=="cloud" && args.has("enabled")) {
                    require(args.get("enabled") is Boolean)
                    cloud.setEnabled(args.getBoolean("enabled"))
                }
                if (method=="key/remove" || method=="cloud" && args.has("enabled")) {
                    host.get()?.let { activity ->
                        activity.runOnUiThread {
                            if (activity.active && ctx.unlocked()) {
                                activity.sheet?.dismiss()
                                activity.loadDay(activity.date)
                            }
                        }
                    }
                }
                cloud.status()
            }
            "open", "play", "pausePlayback", "closePlayback" -> {
                val activity = host.get() ?: throw Failure("FOREGROUND_REQUIRED")
                val name = args.optString("screen","day")
                val i = args.optInt("index",0)
                val silent = args.optBoolean("silent")
                val start = args.optLong("start",-1)
                val q = args.optString("q")
                val layer=args.optString("layer","default")
                require(layer in listOf("default","raw","cleaned","corrected"))
                require(name in listOf("day","month","search","sheet","note","script") && i>=0)
                val talk = if (method=="open" && name in listOf("note","script")) {
                    val day = db.read(date)
                    (if (start<0) day.cards.lastOrNull() ?: day.talks.lastOrNull() else day.talks.find { it.start==start })
                        ?: throw Failure("NOT_FOUND")
                } else null
                if (method=="play" && (screen!="script" || i>=lines)) throw Failure("LINE_REQUIRED")
                activity.runOnUiThread {
                    if (!activity.active || !ctx.unlocked()) return@runOnUiThread
                    with(activity) {
                        when (method) {
                            "open" -> {
                                sheet?.dismiss()
                                requestedLayer=if (name=="script") layer else "default"
                                selected=talk
                                cited=if (name=="script") listOf(i) else emptyList()
                                when (name) {
                                    "search" -> { query=q; search() }
                                    "month" -> month()
                                    else -> loadDay(date,name)
                                }
                            }
                            "play" -> lineViews.getOrNull(i)?.let { if (screen=="script") {
                                player.silentOnce=silent
                                it.performClick()
                            } }
                            "pausePlayback" -> player.pause()
                            "closePlayback" -> player.stop()
                        }
                    }
                }
                "REQUESTED"
            }
            "status","start","pause","resume","stop" -> {
                val s = engine.status(method)
                JSONObject().put("enabled",s.enabled).put("paused",s.paused).put("recording",s.recording)
                    .put("dark",dark).put("cards",count).put("lineCount",lines).put("days",db.days().size)
                    .put("call",s.call).put("rms",s.rms).put("bytes",db.bytes()).put("audioRetention",Corrections(ctx).settings())
                    .put("textRetention","indefinite").put("screen",screen).put("playing",playing).put("positionMs",position)
            }
            "sync" -> { engine.sync(true); db.days().size }
            "days" -> JSONArray(db.days().map { it.toString() })
            "day" -> {
                val d = db.read(date)
                JSONObject().put("talks",JSONArray(d.talks.drop(offset).take(100).map {
                    JSONObject().put("start",it.start).put("end",it.end).put("call",it.call)
                        .put("title",it.note.title).put("gist",it.note.gist).put("citations",JSONArray(it.note.citations))
                        .put("fragment",it.fragment).put("lines",it.lines.size)
                })).put("gaps",JSONArray(d.gaps(System.currentTimeMillis()).map {
                    JSONArray(listOf(it.start,it.end,it.reason))
                })).put("count",d.cards.size).put("spokenMs",d.spoken)
            }
            "lines" -> {
                if (!Demo.enabled) engine.refreshAudio(db,date)
                val day = db.read(date)
                val start = args.getLong("start")
                val talk = day.talks.find { it.start == start } ?: throw Failure("NOT_FOUND")
                JSONArray(talk.lines.drop(offset).take(100).map {
                    it.provenance()
                })
            }
            "search" -> {
                val q=args.getString("q")
                val hits=db.search(q)
                if (!Demo.enabled) hits.map { it.date }.distinct().forEach { engine.refreshAudio(db,it) }
                JSONArray(db.search(q).map {
                JSONObject().put("date",it.date.toString()).put("start",it.talk.start).put("index",it.index)
                    .put("text",it.talk.lines[it.index].text).put("line",it.talk.lines[it.index].provenance())
                })
            }
            else -> throw Failure("UNSUPPORTED_OPERATION")
        }
    }

    companion object {
        @Volatile var host = java.lang.ref.WeakReference<MainActivity>(null)
        @Volatile var dark = false
        @Volatile var count = 0
        @Volatile var lines = 0
        @Volatile var screen = "closed"
        @Volatile var playing = false
        @Volatile var position = 0
    }

    override fun getType(uri: Uri) = "application/json"
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
}

fun Journal.segment(line: Line): Segment? {
    val id=line.segmentId ?: return null
    val offset=line.offsetMs ?: return null
    if (line.audioState!="available") return null
    return Segment(id,line.start-offset,line.end,line.call)
}

fun Line.provenance(): JSONObject {
    fun layer(value: Derived?)=value?.json()?.put("start",start)?.put("end",end)
        ?.put("segmentId",segmentId)?.put("offsetMs",offsetMs) ?: JSONObject.NULL
    return JSONObject().put("id",id).put("text",text).put("start",start).put("end",end)
        .put("source",if (call) "call" else "ambient").put("audioState",audioState)
        .put("segmentId",segmentId ?: JSONObject.NULL).put("offsetMs",offsetMs ?: JSONObject.NULL)
        .put("model",model ?: JSONObject.NULL).put("modelVersion",modelVersion ?: JSONObject.NULL)
        .put("speech",speech).put("deviceMedia",media).put("modelMedia",modelMedia)
        .put("cleaned",layer(cleaned)).put("corrected",layer(corrected))
}
