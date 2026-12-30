package android.window

import android.view.InputWindowHandle

abstract class WindowInfosListener {
    class DisplayInfo(val mDisplayId: Int = 0, val mTransform: android.graphics.Matrix = android.graphics.Matrix())
    companion object {
        var listener: WindowInfosListener? = null
        val shade = object : android.os.IBinder {}
        var windows = emptyArray<InputWindowHandle>()
        fun update(stack: Array<InputWindowHandle>) {
            windows = stack
            listener?.onWindowInfosChanged(windows, arrayOf(DisplayInfo()))
        }
    }
    abstract fun onWindowInfosChanged(windows: Array<InputWindowHandle>, displays: Array<DisplayInfo>)
    fun register(): Pair<Array<InputWindowHandle>, Array<DisplayInfo>> {
        listener = this
        return Pair(windows, arrayOf(DisplayInfo()))
    }
    fun unregister() { listener = null }
}
