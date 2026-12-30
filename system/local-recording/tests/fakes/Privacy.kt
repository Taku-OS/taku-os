package android.hardware

class SensorPrivacyManager {
    object Sensors { const val MICROPHONE = 1 }
    fun interface Listener { fun onChange(sensor: Int, blocked: Boolean) }
    private var listener: Listener? = null
    fun addSensorPrivacyListener(sensor: Int, executor: java.util.concurrent.Executor, value: Listener) {
        listener = value
    }
    fun toggle(value: Boolean) { blocked = value; listener!!.onChange(Sensors.MICROPHONE, value) }
    var blocked = false
    fun isSensorPrivacyEnabled(sensor: Int) = blocked
}
