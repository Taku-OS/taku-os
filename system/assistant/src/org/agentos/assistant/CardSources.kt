package org.agentos.assistant

import android.app.KeyguardManager
import android.content.Context
import android.os.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Both content providers enter here after caller checks. No card-supplied URI is resolved. */
internal object CardSources {
    private const val SHORTCUT = "shortcut.result"
    private const val USAGE = "usage.apps"
    private val names = SourceDescription.all.keys
    private val sensors = SourceDescription.all.filterValues { it.sensor != null }.keys
    private fun prefs(c: Context) = c.getSharedPreferences("source-consent", 0)
    private fun permission(c: Context, name: String) = prefs(c).getString(name, "needsConsent")!!
    private fun allowed(c: Context, name: String) = permission(c, name) == "ok" &&
        !c.getSystemService(KeyguardManager::class.java).isDeviceLocked &&
        c.getSystemService(UserManager::class.java).let { it.isUserUnlocked && it.isUserForeground }
    private class Lease(val context: Context, val uid: Int, val name: String, val hz: Int, val args: JSONObject) {
        val id = UUID.randomUUID().toString()
        var opened = false
        var expiryTask: java.util.concurrent.ScheduledFuture<*>? = null
        var output: ParcelFileDescriptor? = null
        var listener: AutoCloseable? = null
        val latest = ArrayBlockingQueue<JSONObject>(1)
        fun emit(value: JSONObject) {
            latest.poll()
            latest.offer(value)
        }
        @Synchronized fun close() {
            leases.remove(id)
            expiryTask?.cancel(false)
            expiryTask = null
            listener?.close()
            listener = null
            runCatching { output?.close() }
            output = null
        }
    }
    private val leases = ConcurrentHashMap<String, Lease>()
    private val expiry = java.util.concurrent.ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val workers = Executors.newFixedThreadPool(8)


    @JvmStatic fun call(c: Context, uid: Int, method: String, raw: String?, gateway: Boolean): Bundle {
        val result = JSONObject()
        try {
            // Providers and SharedPreferences are already scoped to their Android user.
            // Never apply a cross-profile app call to the provider owner's grants.
            require(uid in setOf(0,1000,2000) || UserHandle.getUserHandleForUid(uid) == android.os.Process.myUserHandle())
            require((raw?.length ?: 0) <= 8192)
            val p = JSONObject(raw ?: "{}")
            val answer = execute(c.applicationContext, uid, method, p, gateway)
            result.put("ok", true).put("result", answer)
        } catch (_: IllegalArgumentException) {
            result.put("ok", false).put("code", "INVALID_ARGUMENT")
        } catch (_: Exception) {
            result.put("ok", false).put("code", "SOURCE_UNAVAILABLE")
        }
        return Bundle().apply { putString("result", result.toString()) }
    }

    private fun execute(c: Context, uid: Int, method: String, p: JSONObject, gateway: Boolean): JSONObject {
        val name = p.optString("source")
        val rawArgs = p.optJSONObject("args") ?: JSONObject()
        val args = JSONObject().also { sorted ->
            rawArgs.keys().asSequence().sorted().forEach { sorted.put(it,rawArgs.get(it)) }
        }
        when (method) {
            "sources/list" -> return JSONObject().put("sources", JSONArray(names.map { key ->
                SourceAdapters(c).resolve(key).describe().put("permission",permission(c,key))
                    .put("available",key !in sensors || SensorSource(c,key).available())
            }))
            "sources/grants" -> return JSONObject().also { o -> names.forEach { o.put(it, permission(c,it)) } }
            "sources/close" -> {
                leases[p.getString("lease")]?.let { require(it.uid == uid); it.close() }
                return JSONObject().put("closed", true)
            }
        }
        require(name in names)
        if (method == "sources/consent") {
            val status = when (p.getString("operation")) {
                "grant" -> "ok"
                "deny" -> "denied"
                "revoke" -> "needsConsent"
                else -> throw IllegalArgumentException()
            }
            if (name == SHORTCUT && status == "ok") require(args.length() == 4 && args.has("shortcutId") && args.has("revision") && args.has("appId") && args.has("output"))
            synchronized(this) {
                val edit = prefs(c).edit().putString(name, status)
                if (name == SHORTCUT) {
                    edit.putString("shortcut.scope",if (status == "ok") args.toString() else null)
                    edit.remove("last.$name")
                }
                if (status != "ok") edit.remove("last.$name")
                check(edit.commit())
            }
            if (status != "ok" || name == SHORTCUT) leases.values.filter { it.name == name }.forEach { it.close() }
            c.contentResolver.notifyChange(android.net.Uri.parse("content://${AgentGatewayProtocol.AUTHORITY}/sources/grants/$name"),null,false)
            return JSONObject().put("status", status)
        }
        when (name) {
            "memory.query","weather.current" -> require(args.length() == 1 && args.getString("resourceId").length in 1..256)
            SHORTCUT -> if (permission(c,name) == "ok" && args.toString() != prefs(c).getString("shortcut.scope",null))
                return observation(name,null,"needsConsent")
            USAGE -> require(args.keys().asSequence().all { it == "package" || it == "window" } &&
                args.optString("window","today") == "today" &&
                (!args.has("package") || args.getString("package").matches(Regex("[a-zA-Z0-9_.]{1,255}"))))
            else -> require(args.length() == 0)
        }
        if (!allowed(c,name)) return observation(name, null, permission(c,name).takeUnless { it == "ok" } ?: "denied")
        if (name in sensors && (!SensorSource(c,name).available() || name == "sensor.steps" &&
            c.checkSelfPermission(android.Manifest.permission.ACTIVITY_RECOGNITION) != android.content.pm.PackageManager.PERMISSION_GRANTED))
            return observation(name,null)
        if (method == "sources/last") {
            val cached = prefs(c).getString("last.$name",null)?.let(::JSONObject)
            return cached?.takeIf { it.getJSONObject("source").optString("scope") == args.toString() }
                ?.put("status","stale") ?: observation(name,null,"empty")
        }
        if (method == "sources/read") {
            return read(c,name,args)
        }
        require(method == if (name in sensors) "sources/stream" else "sources/watch")
        val lease = Lease(c,uid,name,p.optInt("hz",SourceDescription.all.getValue(name).defaultHz).coerceIn(1,60),args)
        synchronized(this) {
            if (!allowed(c,name) || name == SHORTCUT && prefs(c).getString("shortcut.scope",null) != args.toString())
                return observation(name,null,"denied")
            require(leases.size < 8)
            leases[lease.id] = lease
        }
        lease.expiryTask = expiry.schedule({ lease.close() }, 120, TimeUnit.SECONDS)
        val authority = if (gateway) AgentGatewayProtocol.AUTHORITY else "org.agentos.assistant.open-access"
        return JSONObject().put("lease",lease.id).put("streamUri","content://$authority/source-events/${lease.id}")
    }

    @JvmStatic fun open(id: String, uid: Int): ParcelFileDescriptor {
        val l = leases[id] ?: throw FileNotFoundException("STREAM_EXPIRED")
        synchronized(l) {
            if (leases[id] !== l || l.uid != uid || l.opened || !allowed(l.context,l.name)) throw FileNotFoundException("DENIED")
            l.opened = true
            val pipe = ParcelFileDescriptor.createPipe()
            l.output = pipe[1]
            workers.execute {
                var last: JSONObject? = null
                try {
                    synchronized(l) {
                        if (leases[id] == l) {
                            if (l.name in sensors) l.listener = SourceAdapters(l.context).resolve(l.name).stream(l.hz) { l.emit(observation(l.name,it)) }
                            else {
                                l.listener = SourceAdapters(l.context).resolve(l.name).watch(l.args,Runnable { l.emit(JSONObject()) })
                                l.emit(JSONObject())
                            }
                        }
                    }
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).bufferedWriter().use { writer ->
                        var seq = 0L
                        while (leases[id] == l && allowed(l.context,l.name)) {
                            val sample = l.latest.poll(1,TimeUnit.SECONDS) ?: continue
                            val value = if (l.name in sensors) sample else read(l.context,l.name,l.args)
                            if (leases[id] !== l || !allowed(l.context,l.name)) break
                            writer.write(JSONObject().put("seq", ++seq).put("observation",value).toString())
                            writer.newLine()
                            writer.flush()
                            last = value
                        }
                    }
                } catch (_: Exception) {
                    // The reader may close at any time, including during a write.
                } finally {
                    l.close()
                    last?.let { remember(l.context,l.name,it) }
                }
            }
            return pipe[0]
        }
    }

    private fun provider(name: String) = SourceDescription.all.getValue(name).provider
    private fun observation(name: String, data: Any?, status: String = if (data == null) "unavailable" else "ok") =
        JSONObject().put("source",JSONObject().put("id",name).put("provider",provider(name)).put("scope","{}"))
            .put("status",status).put("value",data ?: JSONObject.NULL)
            .put("observedAt",if (data == null) JSONObject.NULL else System.currentTimeMillis())

    @Synchronized private fun remember(c: Context,name: String,o: JSONObject): JSONObject {
        if (!allowed(c,name)) return observation(name,null,"denied")
        if (name == SHORTCUT && o.getJSONObject("source").optString("scope") != prefs(c).getString("shortcut.scope",null))
            return observation(name,null,"denied")
        if (o.optString("status") == "ok") prefs(c).edit().putString("last.$name",o.toString()).apply()
        return o
    }

    private fun read(c: Context,name: String,args: JSONObject): JSONObject {
        val data = runCatching { SourceAdapters(c).resolve(name).read(args) }.getOrNull()
        if (data == null && name == SHORTCUT && allowed(c,name)) {
            val prior = prefs(c).getString("last.$name",null)?.let(::JSONObject)
            if (prior != null && prior.getJSONObject("source").optString("scope") == args.toString())
                return prior.put("status","stale")
        }
        if (data == null || data.toString().toByteArray().size > 120000) return observation(name,null)
        val o = observation(name,data)
        o.getJSONObject("source").put("scope",args.toString())
        if (name == SHORTCUT) {
            o.getJSONObject("source").put("provider",data.getString("appId")).put("receipt",data.getString("receipt"))
        }
        if (data.has("observedAt")) o.put("observedAt",data.getLong("observedAt"))
        if (name == "location.current" && System.currentTimeMillis()-data.getLong("observedAt") > 300_000) o.put("status","stale")
        return remember(c,name,o)
    }
}
