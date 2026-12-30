/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island

import android.graphics.Rect
import android.graphics.RectF
import android.os.IBinder
import android.os.InputConfig
import android.view.InputWindowHandle
import android.view.View
import android.window.WindowInfosListener

/** SystemUI already has ACCESS_SURFACE_FLINGER. Observe only while recording. The listener
 * provides top-to-bottom windows in physical coordinates. Retain no titles or client identities. */
internal class RecordingExposure : WindowInfosListener() {
    private data class Layer(val display: Int, val windowBinder: IBinder?, val bounds: Rect, val touchable: Boolean)
    @Volatile private var layers: List<Layer>? = null

    @Synchronized fun start() {
        val initial = register()
        if (layers == null) onWindowInfosChanged(initial.first, initial.second)
    }

    fun close() = unregister()

    @Synchronized override fun onWindowInfosChanged(windows: Array<InputWindowHandle>, displays: Array<DisplayInfo>) {
        layers = windows.mapNotNull { window ->
            val flags = window.inputConfig
            if (flags and (InputConfig.NOT_VISIBLE or InputConfig.SPY) != 0 || window.alpha <= 0f) return@mapNotNull null
            val display = displays.firstOrNull { it.mDisplayId == window.displayId } ?: return@mapNotNull null
            val bounds = RectF(window.frame)
            display.mTransform.mapRect(bounds)
            Layer(window.displayId, window.windowToken, Rect().also { bounds.round(it) },
                flags and (InputConfig.NOT_TOUCHABLE or InputConfig.NO_INPUT_CHANNEL) == 0)
        }
    }

    fun visible(view: View): Boolean {
        val windowBinder = view.windowToken ?: return false
        val display = view.display ?: return false
        val rect = Rect()
        if (!view.isShown || !view.isEnabled || !view.isClickable || !view.getGlobalVisibleRect(rect) ||
            rect.width() != view.width || rect.height() != view.height || rect.isEmpty) return false
        var ancestor: View? = view
        while (ancestor != null) {
            if (ancestor.alpha <= 0f) return false
            ancestor = ancestor.parent as? View
        }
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
}
