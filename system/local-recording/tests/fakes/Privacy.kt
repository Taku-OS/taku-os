package android.hardware

class SensorPrivacyManager {
    object Sensors { const val MICROPHONE = 1 }
    var blocked = false
    fun isSensorPrivacyEnabled(sensor: Int) = blocked
}
