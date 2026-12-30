package android.view

import android.graphics.Rect
import android.graphics.Region
import android.os.Process

class Window { fun addFlags(flags: Int) {} }
class MotionEvent
object Gravity { const val TOP = 1; const val END = 2; const val CENTER_HORIZONTAL = 4 }
class WindowManager {
    class LayoutParams(w: Int, h: Int, val type: Int, val flags: Int, format: Int) {
        companion object {
            const val TYPE_APPLICATION = 1
            const val FLAG_NOT_TOUCHABLE = 16
            const val FLAG_SECURE = 1
            const val FLAG_NOT_FOCUSABLE = 2
            const val FLAG_NOT_TOUCH_MODAL = 4
            const val FLAG_SHOW_WHEN_LOCKED = 8
            // Pinned WindowManagerPolicy layers. SHOW_WHEN_LOCKED cannot reorder these.
            const val TYPE_STATUS_BAR_ADDITIONAL = 16
            const val TYPE_NOTIFICATION_SHADE = 17
            const val TYPE_STATUS_BAR_SUB_PANEL = 18
            const val TYPE_NAVIGATION_BAR_PANEL = 2024
        }
        var gravity = 0
        var x = 0
        var y = 0
        var title = ""
        var alpha = 1f
    }
    var coveringLayer = 0
        set(value) { field = value; sync() }
    // Window type and z-order are independent. Decorations have window alpha 1
    // even when most pixels (including the stop control) are transparent.
    private var decor: InputWindowHandle? = null
    fun decorate(height: Int, type: Int, uid: Int, config: Int, touches: List<Rect>) {
        decor = InputWindowHandle(object : android.os.IBinder {}, Rect(0, 0, 400, height),
            inputConfig = config, layoutParamsType = type, ownerUid = uid, touchableRegion = Region(touches))
        sync()
    }
    fun sync() {
        val stack = mutableListOf<Pair<Int,InputWindowHandle>>()
        fun frame() = android.graphics.Rect(0,0,400,800)
        view?.let {
            val disabled = params!!.flags and LayoutParams.FLAG_NOT_TOUCHABLE != 0
            stack.add(params!!.type to InputWindowHandle(it.windowToken, frame(),
                inputConfig = if (disabled) android.os.InputConfig.NOT_TOUCHABLE else 0))
        }
        decor?.let { stack.add(25 to it) }
        // A newly opened panel goes above a pre-existing panel at the same level.
        if (coveringLayer > 0) stack.add(0, coveringLayer to InputWindowHandle(
            if (coveringLayer == 17) android.window.WindowInfosListener.shade else object : android.os.IBinder {}, frame()))
        android.window.WindowInfosListener.update(stack.sortedByDescending { it.first }.map { it.second }.toTypedArray())
    }
    fun touchStop(): Boolean {
        val target = view ?: return false
        if (!exposed() || !target.isEnabled || !target.isClickable ||
            params!!.flags and LayoutParams.FLAG_NOT_TOUCHABLE != 0) return false
        target.click()
        return true
    }
    fun exposed() = params!!.type > coveringLayer && view!!.isShown
    var view: android.widget.Button? = null
    var params: LayoutParams? = null
    fun updateViewLayout(v: android.widget.Button, p: LayoutParams) { params = p }
    fun addView(v: android.widget.Button, p: LayoutParams) { view = v; params = p; v.isAttachedToWindow = true; sync() }
    fun removeViewImmediate(v: android.widget.Button) { view = null; v.isAttachedToWindow = false; sync() }
}
class WindowInsets {
    object Type { @JvmStatic fun systemBars() = 1; @JvmStatic fun displayCutout() = 2 }
    class Insets { @JvmField val left = 0; @JvmField val right = 0; @JvmField val top = 0; @JvmField val bottom = 0 }
    fun getInsets(mask: Int) = Insets()
}
class Display {
    companion object { const val DEFAULT_DISPLAY = 0; const val STATE_OFF = 1 }
    val displayId = 0
    var state = 2
}
class InputWindowHandle(val windowToken: android.os.IBinder, val frame: android.graphics.Rect,
    val displayId: Int = 0, val inputConfig: Int = 0, val alpha: Float = 1f,
    val layoutParamsType: Int = WindowManager.LayoutParams.TYPE_APPLICATION,
    val ownerUid: Int = Process.myUid(), val touchableRegion: Region = Region(listOf(frame)))

open class View(val context: android.content.Context) {
    var isAttachedToWindow = false
    var isShown = true
    var isEnabled = true
    var isClickable = true
    var alpha = 1f
    var parent: Any? = null
    var windowToken: android.os.IBinder = object : android.os.IBinder {}
    val display get() = context.display
    val width = 168
    val height = 48
    var clipped = false
    fun getGlobalVisibleRect(r: android.graphics.Rect): Boolean {
        r.right = if (clipped) width - 2 else width
        r.bottom = height
        return true
    }
    fun getLocationOnScreen(p:IntArray) { p[0] = 90; p[1] = 40 }
}
