package org.agentos.suiji

import android.app.job.*
import android.content.*
import android.net.*
import android.os.*
import android.util.Base64
import org.json.*
import java.security.MessageDigest
import java.time.LocalDate
import java.util.concurrent.Executors
import kotlin.math.ceil

class Corrections(private val ctx: Context) {
    private val prefs=ctx.getSharedPreferences("suiji.cloud",0)
    private val cloud=Cloud(ctx)
    private val layers=cloud.layers
    private val since get()=prefs.getLong("audio",0)
    private val calls get()=prefs.getLong("calls",0)
    private val policy get()=prefs.getString("retention",AudioCorrection.DEFAULT_RETENTION)!!
    private val days get()=prefs.getInt("days",7)
    private val cap get()=prefs.getInt("dailyCapCents",100)
    private fun spent(day: String)=if (prefs.getString("day",null)==day) prefs.getLong("spent",0) else 0L

    fun settings(args: JSONObject=JSONObject()): JSONObject = synchronized(lock) {
        if (args.length()>0) {
            for (k in args.keys()) require(when (k) {
                "enabled","calls" -> args.get(k) is Boolean
                "retention" -> args.get(k) in listOf("immediate","days","cap")
                "days" -> args.get(k) is Int && args.getInt(k) in 1..3650
                "dailyCapCents" -> args.get(k) is Int && args.getInt(k) in 1..10000
                else -> false
            })
            val enable=args.optBoolean("enabled",since>0)
            require(enable || !args.optBoolean("calls",false))
            val now=System.currentTimeMillis()
            val edit=prefs.edit().putLong("audio",if (enable) since.takeIf { it>0 } ?: now else 0L)
                .putLong("calls",if (enable && args.optBoolean("calls",calls>0)) calls.takeIf { it>0 } ?: now else 0L)
                .putInt("dailyCapCents",args.optInt("dailyCapCents",cap))
                .putString("retention",args.optString("retention",policy)).putInt("days",args.optInt("days",days))
            cloud.consent(enable,edit)
            val jobs=ctx.getSystemService(JobScheduler::class.java)
            fun schedule(id: Int) {
                val job=JobInfo.Builder(id,ComponentName(ctx,CorrectionJob::class.java))
                    .setPeriodic(if (id==2) 15*MIN else 60*MIN).setPersisted(true)
                if (id==2) job.setRequiresCharging(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                check(jobs.schedule(job.build())==JobScheduler.RESULT_SUCCESS)
            }
            if (enable) schedule(2) else jobs.cancel(2)
            if (policy!="cap") schedule(3) else jobs.cancel(3)
        }
        JSONObject().put("enabled",since>0).put("since",since).put("calls",calls>0).put("callsSince",calls)
            .put("retention",policy).put("days",days).put("dailyCapCents",cap)
            .put("usedMicros",spent(LocalDate.now().toString())).put("model",AudioCorrection.MODEL)
            .put("last",prefs.getString("last","none"))
    }

    private fun ready(): Boolean {
        val power=ctx.getSystemService(PowerManager::class.java)
        val net=ctx.getSystemService(ConnectivityManager::class.java)
        val caps=net.getNetworkCapabilities(net.activeNetwork) ?: return false
        return !Demo.enabled && since>0 && !power.isInteractive &&
            power.currentThermalStatus<PowerManager.THERMAL_STATUS_MODERATE &&
            ctx.getSystemService(BatteryManager::class.java).isCharging &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun engine(line: Line, action: String): JSONObject {
        val args=JSONObject().put("action",action).put("segmentId",line.segmentId)
            .put("start",line.start).put("durationMs",line.end-line.start)
            .put("source",if (line.call) "call" else "ambient")
        val reply=JSONObject(ctx.contentResolver.call(Uri.parse(AUDIO),"recording/correction",args.toString(),null)!!
            .getString("result")!!)
        if (!reply.getBoolean("ok")) throw Failure(reply.optString("code"))
        return reply.getJSONObject("result")
    }

    private fun expire(line: Line) = synchronized(lock) {
        val value=layers.read(line,true) ?: return@synchronized
        if (!AudioCorrection.dueForDeletion(policy,System.currentTimeMillis()-value.createdAt,days)) return@synchronized
        if (!line.speech || line.background || value.kind!="live" || value.confidence==null ||
            !Guard.accept(line.text,value.text,line.end-line.start,value.confidence)) return@synchronized
        val done=layers.marker(line,"deleted")
        if (done.exists()) return@synchronized
        // A rename alone can be lost on power loss. Flush both parent directories
        // before requesting irreversible deletion, including on a later retention sweep.
        for (name in listOf("journal","layers")) {
            val fd=android.system.Os.open(ctx.filesDir.resolve(name).path,android.system.OsConstants.O_RDONLY,0)
            try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
        }
        try {
            check(engine(line,"delete").getBoolean("deleted"))
        } catch (e: Failure) { if (e.code!="NOT_FOUND") throw e }
        done.createNewFile()
    }

    fun run(cleanup: Boolean, active: ()->Boolean) {
        if (Demo.enabled || !cleanup && !ready()) return
        val db=ctx.store()
        val epoch=since
        val now=System.currentTimeMillis()
        for (date in db.days().asReversed()) {
            if (!active()) return
            if (!cleanup && date<epoch.local().toLocalDate()) continue
            for (talk in db.read(date).talks) {
                if (!cleanup && (talk.start<epoch || now-talk.end<2*MIN)) continue
                for (line in talk.lines) {
                    if (!active()) return
                    if (line.audioState!="available" || !line.speech || line.segmentId==null || line.offsetMs!=0L) continue
                    if (line.corrected!=null) { runCatching { expire(line) }; continue }
                    if (cleanup || line.background || line.call && (calls==0L || talk.start<calls)) continue
                    val marker=layers.marker(line,"listened")
                    if (marker.exists()) continue
                    fun allowed()=active() && epoch==since && ready() && (!line.call || calls in 1..talk.start)
                    if (!allowed()) return
                    val wav=try { engine(line,"sample").getString("wav") } catch (e: Failure) {
                        if (e.code=="NOT_FOUND" || e.code=="UNAVAILABLE") continue
                        throw e
                    }
                    val day=LocalDate.now().toString()
                    // Charge before sending. On an ambiguous failure keep the full reservation.
                    synchronized(lock) {
                        if (!allowed() || spent(day)+RESERVE>cap*10000L) return
                        check(prefs.edit().putString("day",day).putLong("spent",spent(day)+RESERVE)
                            .putString("last","reserved").commit())
                        check(marker.createNewFile())
                    }
                    val (reply,cost)=try {
                        cloud.post(AudioCorrection.payload(wav),true) { allowed() && LocalDate.now().toString()==day }
                    } catch (_: Exception) {
                        prefs.edit().putString("last","failed").apply()
                        return
                    }
                    require(cost.isFinite() && cost>=0)
                    check(prefs.edit().putLong("spent",spent(day)-RESERVE+ceil(cost*1e6).toLong()).commit())
                    if (!allowed()) return
                    val hash=MessageDigest.getInstance("SHA-256").digest(Base64.decode(wav,Base64.NO_WRAP))
                        .joinToString("") { "%02x".format(it) }
                    if (reply.opt("kind")=="media") layers.marker(line,"media").createNewFile()
                    val value=AudioCorrection.validate(line,reply,hash,System.currentTimeMillis())
                    prefs.edit().putString("last",if (value==null) "rejected" else "accepted").apply()
                    if (value!=null) {
                        layers.publish(line,value)
                        expire(line)
                    }
                }
            }
        }
    }
    companion object {
        private const val RESERVE=5000L
        private val lock=Any()
    }
}

class CorrectionJob: JobService() {
    private val jobs=java.util.concurrent.ConcurrentHashMap<Int,JobParameters>()
    override fun onStartJob(params: JobParameters): Boolean {
        jobs[params.jobId]=params
        pool.execute {
            runCatching { Corrections(applicationContext).run(params.jobId==3) { jobs[params.jobId]===params } }
            if (jobs.remove(params.jobId,params)) jobFinished(params,false)
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { jobs.remove(params.jobId,params); return false }
    companion object { private val pool=Executors.newSingleThreadExecutor() }
}
