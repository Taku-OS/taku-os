package android.provider
object Settings { object Global { @JvmStatic fun getUriFor(key: String) = android.net.Uri(key) } }
