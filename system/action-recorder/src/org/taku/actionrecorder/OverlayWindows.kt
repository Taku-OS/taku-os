package org.taku.actionrecorder

import android.util.Log
import android.view.SurfaceControl
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager

/**
 * Marks a Taku overlay as a system application overlay (hidden API, platform-signed apps with
 * SYSTEM_APPLICATION_OVERLAY), so a non-touchable full-screen layer never blocks touches to the
 * app beneath it. Unavailable on other builds, where the window stays an ordinary overlay.
 */
internal fun markSystemOverlay(params: WindowManager.LayoutParams) {
    try {
        WindowManager.LayoutParams::class.java
            .getMethod("setSystemApplicationOverlay", Boolean::class.javaPrimitiveType)
            .invoke(params, true)
    } catch (_: Throwable) {
    }
}

/**
 * SystemUI already has the bitmap when it announces a screenshot. Exclude only Sidekick's
 * own layers at draw time so the underlying app remains visible in captures and mirrors.
 * A GONE window can get a new layer even when ViewRoot reuses its SurfaceControl wrapper.
 */
internal fun View.excludeSidekickFromCapture() {
    val view = this
    viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
        private var excludedLayer: Int? = null

        override fun onPreDraw(): Boolean {
            val root = view.rootSurfaceControl ?: return true
            try {
                val surface = CaptureMethods.surface.invoke(root) as SurfaceControl
                if (!surface.isValid) return true
                val layer = CaptureMethods.layerId.invoke(surface) as Int
                if (layer != excludedLayer) {
                    SurfaceControl.Transaction().use { transaction ->
                        CaptureMethods.skip.invoke(transaction, surface, true)
                        root.applyTransactionOnDraw(transaction)
                    }
                    excludedLayer = layer
                }
            } catch (failure: ReflectiveOperationException) {
                // Non-platform builds may not expose these APIs. Keep the overlay usable.
                view.viewTreeObserver.removeOnPreDrawListener(this)
                Log.w("Sidekick", "Cannot exclude overlay from screen capture", failure)
            }
            return true
        }
    })
}

private object CaptureMethods {
    val surface by lazy { Class.forName("android.view.ViewRootImpl").getMethod("getSurfaceControl") }
    val layerId by lazy { SurfaceControl::class.java.getMethod("getLayerId") }
    val skip by lazy {
        SurfaceControl.Transaction::class.java.getMethod(
            "setSkipScreenshot", SurfaceControl::class.java, Boolean::class.javaPrimitiveType)
    }
}
