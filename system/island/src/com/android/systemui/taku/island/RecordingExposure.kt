/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RegionIterator
import android.os.IBinder
import android.os.InputConfig
import android.os.Process
import android.view.InputWindowHandle
import android.view.View
import android.view.WindowManager
import android.window.WindowInfosListener

/** Observe the top-to-bottom window stack only while starting. SystemUI already has
 * ACCESS_SURFACE_FLINGER. Retain no window titles or client identities. */
internal class RecordingExposure : WindowInfosListener() {
    private data class Layer(val display: Int, val windowBinder: IBinder?, val bounds: Rect, val touchable: Boolean)
    @Volatile private var layers: List<Layer>? = null

    @Synchronized fun start() {
        val initial = register()
        if (layers == null) onWindowInfosChanged(initial.first, initial.second)
    }

    fun close() = unregister()

    @Synchronized override fun onWindowInfosChanged(windows: Array<InputWindowHandle>, displays: Array<DisplayInfo>) {
        layers = buildList {
            for (window in windows) {
                val flags = window.inputConfig
                if (flags and (InputConfig.NOT_VISIBLE or InputConfig.SPY) != 0 || window.alpha <= 0f) continue
                val display = displays.firstOrNull { it.mDisplayId == window.displayId } ?: continue
                val touchable = flags and (InputConfig.NOT_TOUCHABLE or InputConfig.NO_INPUT_CHANNEL) == 0
                fun addLayer(frame: Rect) {
                    val bounds = RectF(frame)
                    display.mTransform.mapRect(bounds)
                    add(Layer(window.displayId, window.windowToken, Rect().also { bounds.round(it) }, touchable))
                }
                // ScreenDecorations.getWindowLayoutBaseParams uses a translucent, slippery
                // SystemUI panel for both HWC and edge strips. With accessibility touches
                // enabled, RegionInterceptingFrameLayout exposes only the interactive pieces.
                if (window.ownerUid == Process.myUid() &&
                    window.layoutParamsType == WindowManager.LayoutParams.TYPE_NAVIGATION_BAR_PANEL &&
                    flags and InputConfig.SLIPPERY != 0) {
                    if (touchable) {
                        val parts = RegionIterator(window.touchableRegion)
                        val part = Rect()
                        while (parts.next(part)) addLayer(part)
                    }
                } else {
                    addLayer(window.frame)
                }
            }
        }
    }

    fun visible(view: View): Boolean {
        val windowBinder = view.windowToken ?: return false
        val display = view.display ?: return false
        val rect = Rect()
        if (!usable(view, rect)) return false
        val point = IntArray(2)
        view.getLocationOnScreen(point)
        rect.offsetTo(point[0], point[1])
        for (layer in layers ?: return false) {
            if (layer.display != display.displayId) continue
            if (layer.windowBinder == windowBinder) return layer.touchable && layer.bounds.contains(rect)
            if (Rect.intersects(layer.bounds, rect)) return false
        }
        return false
    }

    companion object {
        // Local control health only. This cannot tell whether another window is above it.
        fun usable(view: View, rect: Rect = Rect()): Boolean {
            if (!view.isAttachedToWindow || !view.isShown || !view.isEnabled || !view.isClickable ||
                !view.getGlobalVisibleRect(rect) || rect.width() != view.width ||
                rect.height() != view.height || rect.isEmpty) return false
            var ancestor: View? = view
            while (ancestor != null) {
                if (ancestor.alpha <= 0f) return false
                ancestor = ancestor.parent as? View
            }
            return true
        }
    }
}
