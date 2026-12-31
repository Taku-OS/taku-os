package android.view

import org.taku.actionrecorder.excludeSidekickFromCapture

// Host doubles for the draw lifecycle and the platform-only methods used via reflection.
internal class SurfaceControl {
    var layerId = -1
    val isValid get() = layerId >= 0

    class Transaction : AutoCloseable {
        var skipped: SurfaceControl? = null
        fun setSkipScreenshot(surface: SurfaceControl, skip: Boolean) {
            check(skip && surface.isValid)
            skipped = surface
        }
        override fun close() = Unit
    }
}

internal class ViewRootImpl {
    val surfaceControl = SurfaceControl()
    val excluded = mutableListOf<Int>()
    fun applyTransactionOnDraw(transaction: SurfaceControl.Transaction): Boolean {
        check(transaction.skipped === surfaceControl)
        excluded.add(surfaceControl.layerId)
        return true
    }
}

internal class ViewTreeObserver {
    fun interface OnPreDrawListener { fun onPreDraw(): Boolean }
    private val listeners = mutableListOf<OnPreDrawListener>()
    fun addOnPreDrawListener(listener: OnPreDrawListener) { listeners.add(listener) }
    fun removeOnPreDrawListener(listener: OnPreDrawListener) { listeners.remove(listener) }
    fun draw() { check(listeners.toList().all { it.onPreDraw() }) }
}

internal class View {
    val viewTreeObserver = ViewTreeObserver()
    var rootSurfaceControl: ViewRootImpl? = null
}

internal fun testSidekickCapture() {
    val windows = List(3) { View().apply { excludeSidekickFromCapture() } }
    windows.forEachIndexed { index, window ->
        window.viewTreeObserver.draw()
        val root = ViewRootImpl()
        window.rootSurfaceControl = root
        window.viewTreeObserver.draw()
        check(root.excluded.isEmpty())
        root.surfaceControl.layerId = index
        repeat(3) { window.viewTreeObserver.draw() }
        check(root.excluded == listOf(index))
        // After hiding and showing the window, the wrapper survives but its layer changes.
        root.surfaceControl.layerId = index + windows.size
        window.viewTreeObserver.draw()
        check(root.excluded == listOf(index, index + windows.size))
    }
}
