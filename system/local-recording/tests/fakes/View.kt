package android.view
class Window { fun addFlags(flags: Int) {} }
class MotionEvent
object Gravity { const val TOP = 1; const val END = 2 }
class WindowManager {
    class LayoutParams(w: Int, h: Int, val type: Int, val flags: Int, format: Int) {
        companion object {
            const val FLAG_SECURE = 1
            const val FLAG_NOT_FOCUSABLE = 2
            const val FLAG_NOT_TOUCH_MODAL = 4
            const val FLAG_SHOW_WHEN_LOCKED = 8
            const val TYPE_STATUS_BAR_ADDITIONAL = 9
        }
        var gravity = 0
        var x = 0
        var y = 0
        var title = ""
        var alpha = 1f
    }
    var view: android.widget.Button? = null
    var params: LayoutParams? = null
    fun updateViewLayout(v: android.widget.Button, p: LayoutParams) { params = p }
    fun addView(v: android.widget.Button, p: LayoutParams) { view = v; params = p; v.isAttachedToWindow = true }
    fun removeViewImmediate(v: android.widget.Button) { view = null; v.isAttachedToWindow = false }
}
class WindowInsets {
    object Type { @JvmStatic fun systemBars() = 1; @JvmStatic fun displayCutout() = 2 }
    class Insets { @JvmField val left = 0; @JvmField val right = 0; @JvmField val top = 0; @JvmField val bottom = 0 }
    fun getInsets(mask: Int) = Insets()
}
