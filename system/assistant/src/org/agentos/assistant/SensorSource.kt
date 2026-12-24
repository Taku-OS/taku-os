package org.agentos.assistant

import android.content.Context
import android.hardware.*
import android.os.Handler
import android.os.HandlerThread
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

internal class SensorSource(private val c: Context, private val name: String) : SourceAdapter {
    companion object {
        private val sensorThread by lazy { HandlerThread("card-sensors").apply { start() } }
    }
    private val spec = SourceDescription.all.getValue(name)
    private val sm = c.getSystemService(SensorManager::class.java)
    private val sensor get() = sm.getDefaultSensor(requireNotNull(spec.sensor))
    fun available() = sensor != null && (spec.sensorPermission == null ||
        c.checkSelfPermission(spec.sensorPermission) == android.content.pm.PackageManager.PERMISSION_GRANTED)
    override fun describe() = spec.json()
    override fun read(resource: JSONObject): JSONObject {
        val first = ArrayBlockingQueue<JSONObject>(1)
        val subscription = stream(spec.defaultHz) { first.offer(it) }
        try { return first.poll(1500,TimeUnit.MILLISECONDS) ?: error("UNAVAILABLE") }
        finally { subscription.close() }
    }
    override fun watch(resource: JSONObject, invalidated: Runnable): AutoCloseable = error("USE_STREAM")
    override fun stream(hz: Int, consumer: (JSONObject) -> Unit): AutoCloseable {
        val device = sensor ?: error("UNAVAILABLE")
        val listener = object: SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            var lastNs = 0L
            override fun onSensorChanged(event: SensorEvent) {
                if (event.timestamp-lastNs < 900_000_000L/hz) return
                lastNs = event.timestamp
                if (device.type != Sensor.TYPE_ROTATION_VECTOR) {
                    val data = JSONObject().put("timestampNs",event.timestamp).put("accuracy",event.accuracy)
                    if (event.values.size >= 3) {
                        data.put("x",event.values[0].toDouble()).put("y",event.values[1].toDouble()).put("z",event.values[2].toDouble())
                    } else data.put("reading",event.values[0].toDouble())
                    consumer(data)
                    return
                }
                val matrix = FloatArray(9)
                SensorManager.getRotationMatrixFromVector(matrix,event.values)
                val rotation = c.getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(0)?.rotation ?: 0
                val axes = intArrayOf(SensorManager.AXIS_X,SensorManager.AXIS_Y,SensorManager.AXIS_MINUS_X,SensorManager.AXIS_MINUS_Y)
                if (rotation != 0) SensorManager.remapCoordinateSystem(matrix, axes[rotation], axes[(rotation+1)%4], matrix)
                val angle = SensorManager.getOrientation(matrix,FloatArray(3))[0]
                val degrees = (Math.toDegrees(angle.toDouble()) + 360) % 360
                val data = JSONObject().put("degrees",degrees).put("accuracy",event.accuracy)
                    .put("timestampNs",event.timestamp).put("reference","magnetic")
                consumer(data)
            }
        }
        check(sm.registerListener(listener,device,1_000_000/hz,Handler(sensorThread.looper)))
        return AutoCloseable { sm.unregisterListener(listener) }
    }

}
