package android.view
class Window { fun addFlags(flags: Int) {} }
object WindowManager { object LayoutParams { const val FLAG_SECURE = 1 } }
class WindowInsets {
    object Type { @JvmStatic fun systemBars() = 1; @JvmStatic fun displayCutout() = 2 }
    class Insets { @JvmField val left = 0; @JvmField val right = 0; @JvmField val top = 0; @JvmField val bottom = 0 }
    fun getInsets(mask: Int) = Insets()
}
