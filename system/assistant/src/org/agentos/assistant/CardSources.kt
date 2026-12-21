package org.agentos.assistant

import android.app.KeyguardManager
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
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
    private const val HEADING = "sensor.heading"
    private const val USAGE = "usage.apps"
    private val sensors = mapOf(HEADING to Sensor.TYPE_ROTATION_VECTOR)
    private val names = sensors.keys + USAGE
    private fun prefs(c: Context) = c.getSharedPreferences("source-consent", 0)
    private fun permission(c: Context, name: String) = prefs(c).getString(name, "needsConsent")!!
    private fun allowed(c: Context, name: String) = permission(c, name) == "ok" &&
        !c.getSystemService(KeyguardManager::class.java).isDeviceLocked &&
        c.getSystemService(UserManager::class.java).let { it.isUserUnlocked && it.isUserForeground }
    private class Lease(val context: Context, val uid: Int, val name: String, val hz: Int, val args: JSONObject) {
        val id = UUID.randomUUID().toString()
        var opened = false
        var output: ParcelFileDescriptor? = null
        var listener: AutoCloseable? = null
        val latest = ArrayBlockingQueue<JSONObject>(1)
        fun emit(value: JSONObject) {
            latest.poll()
            latest.offer(value)
        }
        @Synchronized fun close() {
            leases.remove(id)
            listener?.close()
            listener = null
            runCatching { output?.close() }
            output = null
        }
    }
    private val leases = ConcurrentHashMap<String, Lease>()
    private val expiry = Executors.newSingleThreadScheduledExecutor()
    private val workers = Executors.newFixedThreadPool(8)
    private val sensorThread by lazy { HandlerThread("card-sensors").apply { start() } }

    @JvmStatic fun call(c: Context, uid: Int, method: String, raw: String?, gateway: Boolean): Bundle {
        val result = JSONObject()
        try {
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
        val args = p.optJSONObject("args") ?: JSONObject()
        when (method) {
            "sources/list" -> return JSONObject().put("sources", JSONArray(names.map { key ->
                JSONObject().put("id", key).put("modes", JSONArray(if (key in sensors) listOf("read","stream") else listOf("read","watch")))
                    .put("maxHz", if (key in sensors) 60 else 0).put("permission", permission(c, key))
                    .put("provider", provider(key)).put("available", key !in sensors || sensor(c, key) != null)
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
            synchronized(this) {
                val edit = prefs(c).edit().putString(name, status)
                if (status != "ok") edit.remove("last.$name")
                check(edit.commit())
            }
            if (status != "ok") leases.values.filter { it.name == name }.forEach { it.close() }
            return JSONObject().put("status", status)
        }
        require(args.length() == 0 || name == USAGE && args.length() == 1 && args.getString("window") == "today")
        if (!allowed(c,name)) return observation(name, null, permission(c,name).takeUnless { it == "ok" } ?: "denied")
        if (method == "sources/last") return prefs(c).getString("last.$name",null)?.let { JSONObject(it).put("status","stale") } ?: observation(name,null,"empty")
        if (method == "sources/read") {
            if (name !in sensors) return read(c, name, args)
            val lease = Lease(c,uid,name,10,args)
            val listener = listen(lease)
            try {
                val value = lease.latest.poll(1500, TimeUnit.MILLISECONDS)
                return if (value != null && allowed(c,name)) remember(c, name, value) else observation(name,null)
            } finally { listener.close() }
        }
        require(method == if (name in sensors) "sources/stream" else "sources/watch")
        val lease = Lease(c,uid,name,p.optInt("hz",30).coerceIn(1,60),args)
        synchronized(this) {
            require(leases.size < 8)
            leases[lease.id] = lease
        }
        expiry.schedule({ lease.close() }, 120, TimeUnit.SECONDS)
        val authority = if (gateway) AgentGatewayProtocol.AUTHORITY else "org.agentos.assistant.open-access"
        return JSONObject().put("lease",lease.id).put("streamUri","content://$authority/source-events/${lease.id}")
    }

    @JvmStatic fun open(id: String, uid: Int): ParcelFileDescriptor {
        val l = leases[id] ?: throw FileNotFoundException("STREAM_EXPIRED")
        synchronized(l) {
            if (l.uid != uid || l.opened || !allowed(l.context,l.name)) throw FileNotFoundException("DENIED")
            l.opened = true
            val pipe = ParcelFileDescriptor.createPipe()
            l.output = pipe[1]
            workers.execute {
                var last: JSONObject? = null
                try {
                    synchronized(l) {
                        if (leases[id] == l && l.name in sensors) l.listener = listen(l)
                    }
                    ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).bufferedWriter().use { writer ->
                        var seq = 0L
                        var next = 0L
                        while (leases[id] == l && allowed(l.context,l.name)) {
                            val value = if (l.name in sensors) l.latest.poll(1, TimeUnit.SECONDS) ?: continue
                            else {
                                if (SystemClock.elapsedRealtime() < next) { Thread.sleep(500); continue }
                                next = SystemClock.elapsedRealtime() + 60_000
                                read(l.context,l.name,l.args)
                            }
                            if (!allowed(l.context,l.name)) break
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

    private fun sensor(c: Context,name: String) = c.getSystemService(SensorManager::class.java).getDefaultSensor(sensors.getValue(name))
    private fun listen(l: Lease): AutoCloseable {
        val sm = l.context.getSystemService(SensorManager::class.java)
        val device = sensor(l.context,l.name) ?: error("UNAVAILABLE")
        val listener = object: SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            override fun onSensorChanged(event: SensorEvent) {
                val matrix = FloatArray(9)
                SensorManager.getRotationMatrixFromVector(matrix,event.values)
                val rotation = l.context.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(0)?.rotation ?: 0
                val axes = intArrayOf(SensorManager.AXIS_X,SensorManager.AXIS_Y,SensorManager.AXIS_MINUS_X,SensorManager.AXIS_MINUS_Y)
                if (rotation != 0) SensorManager.remapCoordinateSystem(matrix, axes[rotation], axes[(rotation+1)%4], matrix)
                val angle = SensorManager.getOrientation(matrix,FloatArray(3))[0]
                val degrees = (Math.toDegrees(angle.toDouble()) + 360) % 360
                val data = JSONObject().put("degrees",degrees).put("accuracy",event.accuracy)
                    .put("timestampNs",event.timestamp).put("reference","magnetic")
                l.emit(observation(l.name,data))
            }
        }
        check(sm.registerListener(listener,device,1_000_000/l.hz,Handler(sensorThread.looper)))
        return AutoCloseable { sm.unregisterListener(listener) }
    }

    private fun provider(name: String) = if (name in sensors) "Android SensorManager" else "Android UsageStatsManager"
    private fun observation(name: String, data: Any?, status: String = if (data == null) "unavailable" else "ok") =
        JSONObject().put("source",JSONObject().put("id",name).put("provider",provider(name)))
            .put("status",status).put("value",data ?: JSONObject.NULL)
            .put("observedAt",if (data == null) JSONObject.NULL else System.currentTimeMillis())

    @Synchronized private fun remember(c: Context,name: String,o: JSONObject): JSONObject {
        if (!allowed(c,name)) return observation(name,null,"denied")
        if (o.optString("status") == "ok") prefs(c).edit().putString("last.$name",o.toString()).apply()
        return o
    }

    private fun read(c: Context,name: String,args: JSONObject): JSONObject {
        val data = runCatching { SourceAdapters(c).resolve(name).read(args) }.getOrNull()
        return remember(c,name,observation(name,data))
    }
}
