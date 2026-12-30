package android.net
class Uri(val authority: String) {
    companion object { @JvmStatic fun parse(text: String) = Uri(text.substringAfter("://")) }
}
