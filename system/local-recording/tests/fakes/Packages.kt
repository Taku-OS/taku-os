package android.content.pm

object ServiceInfo { const val FOREGROUND_SERVICE_TYPE_MICROPHONE = 128 }
class ProviderInfo { @JvmField val packageName = "org.agentos.audio" }
class PackageManager {
    companion object {
        const val PERMISSION_GRANTED = 0
        const val SIGNATURE_MATCH = 0
        const val FEATURE_TELEPHONY_CALLING = "phone"
    }
    fun hasSystemFeature(key: String) = true
    fun resolveContentProvider(authority: String, flags: Int) = ProviderInfo()
    fun checkSignatures(first: String, second: String) = 0
    fun checkSignatures(first: Int, second: Int) = if (second % 100000 == 10234) 0 else -1
}
