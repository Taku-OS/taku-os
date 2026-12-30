package android.telephony
open class TelephonyCallback { interface CallStateListener { fun onCallStateChanged(state: Int) } }
class TelephonyManager {
    companion object { const val CALL_STATE_IDLE = 0; const val ACTION_PHONE_STATE_CHANGED = "phone" }
    var callState = 0
    var listener: TelephonyCallback.CallStateListener? = null
    fun registerTelephonyCallback(e: java.util.concurrent.Executor, cb: TelephonyCallback) {
        listener = cb as TelephonyCallback.CallStateListener
    }
    fun unregisterTelephonyCallback(cb: TelephonyCallback) { listener = null }
}
