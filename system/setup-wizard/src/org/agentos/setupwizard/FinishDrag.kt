// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import kotlin.math.abs

/** I04/I05. Work in physical pixels for input and use design dp for the visual displacement. */
internal class FinishDrag(private val density: Float, val gestures: Boolean) {
    private var pointer = -1
    private var startX = 0f
    private var startY = 0f
    private var dx = 0f
    private var up = 0f

    val tracking get() = pointer >= 0
    var moved = false
        private set
    private val distance get() = if (gestures) (up / density).coerceIn(0f, 240f) else 0f
    val translationY get() = -.62f * distance * density
    val alpha get() = 1f - distance / 340f

    fun begin(id: Int, x: Float, y: Float) {
        pointer = id
        startX = x
        startY = y
        dx = 0f
        up = 0f
        moved = false
    }

    fun move(id: Int, x: Float, y: Float): Boolean {
        if (!tracking || id != pointer) {
            cancel()
            return false
        }
        dx = x - startX
        up = startY - y
        if (abs(dx) > 6f * density || abs(up) > 6f * density) moved = true
        return true
    }

    fun cancel() {
        pointer = -1
    }

    fun release(): Boolean {
        // Compare the actual pointer deltas, even when the visual drag has already reached its cap.
        val enter = tracking && gestures && isHomeSwipe(dx, up, density)
        cancel()
        return enter
    }

    fun acceptsWheel(horizontal: Float, vertical: Float, ctrl: Boolean) =
        gestures && !tracking && !ctrl && vertical > 8f * density && vertical > abs(horizontal)
}
