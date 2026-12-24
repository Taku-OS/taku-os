// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.graphics.Rect
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import android.view.animation.PathInterpolator

/** The activity observes events before the button and the scrolling body can claim them. */
internal class FinishGesture(private val ui: WizardUi, gestures: Boolean = usesGestureNavigation(ui.context)) {
    private val drag = FinishDrag(ui.context.resources.displayMetrics.density, gestures)
    private val accessibility = ui.context.getSystemService(AccessibilityManager::class.java)
    private var rebound: AnimatorSet? = null
    private var cancelledChild = false

    init { ui.onDispose(::settle) }

    fun settle() {
        drag.cancel()
        rebound?.cancel()
        rebound = null
        ui.content.translationY = 0f
        ui.content.alpha = 1f
    }

    // On short screens allow scrolling to read the whole message before swiping out.
    private fun canReadMore(event: MotionEvent): Boolean {
        val scroll = ui.body.parent as? View ?: return false
        if (!scroll.canScrollVertically(1)) return false
        val bounds = Rect()
        return scroll.getGlobalVisibleRect(bounds) && bounds.contains(event.x.toInt(), event.y.toInt())
    }

    private val MotionEvent.obscured: Boolean
        get() = flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0

    fun touch(event: MotionEvent): Boolean {
        if (!ui.active) return false
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            cancelledChild = false
            settle()
        } else if (cancelledChild && !drag.tracking) {
            return true
        }
        if (event.obscured || event.pointerCount != 1 || action == MotionEvent.ACTION_CANCEL ||
            event.buttonState and MotionEvent.BUTTON_PRIMARY.inv() != 0) {
            drag.cancel()
            restore()
            return cancelChild(event)
        }
        if (action == MotionEvent.ACTION_DOWN) {
            if (accessibility?.isTouchExplorationEnabled != true && !canReadMore(event)) {
                drag.begin(event.getPointerId(0), event.x, event.y)
            }
            return false
        }

        if (!drag.tracking) return false
        // Android can batch a move away and back into the same event.
        val pointer = event.getPointerId(0)
        for (i in 0 until event.historySize) {
            drag.move(pointer, event.getHistoricalX(i), event.getHistoricalY(i))
        }
        if (!drag.move(pointer, event.x, event.y)) {
            restore()
            return cancelChild(event)
        }
        if (action == MotionEvent.ACTION_UP) {
            // Rebound only after a rejected gesture or a failed provisioning write.
            // Keep the released pose while Android resolves the next HOME.
            if (!drag.release() || !ui.activity.complete()) restore()
        } else if (drag.gestures && ui.motionEnabled) {
            ui.content.translationY = drag.translationY
            ui.content.alpha = drag.alpha
        }
        return drag.moved && cancelChild(event)
    }

    // Native ACTION_CANCEL prevents the synthetic click at its source. Only cancel this
    // touch stream, so a new tap or a TalkBack action is never blocked by a timeout.
    private fun cancelChild(event: MotionEvent): Boolean {
        if (cancelledChild) return true
        cancelledChild = true
        event.action = MotionEvent.ACTION_CANCEL
        return false
    }

    private fun restore() {
        val view = ui.content
        if (view.translationY == 0f && view.alpha == 1f) return
        if (!ui.motionEnabled) {
            settle()
            return
        }
        // F06 and F07 start at the displayed position and opacity, with distinct curves.
        rebound?.cancel()
        rebound = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(view, View.TRANSLATION_Y, 0f).apply {
                    duration = 400
                    interpolator = PathInterpolator(.2f, .78f, .15f, 1f)
                },
                ObjectAnimator.ofFloat(view, View.ALPHA, 1f).apply {
                    duration = 320
                    interpolator = PathInterpolator(.25f, .1f, .25f, 1f)
                }
            )
            start()
        }
    }

    fun motion(event: MotionEvent): Boolean {
        if (!ui.active || event.actionMasked != MotionEvent.ACTION_SCROLL || event.obscured ||
            canReadMore(event)) return false
        val config = ViewConfiguration.get(ui.context)
        // Android's VSCROLL is positive for wheel up, opposite to the handoff's deltaY.
        val dy = -event.getAxisValue(MotionEvent.AXIS_VSCROLL) * config.scaledVerticalScrollFactor
        val dx = event.getAxisValue(MotionEvent.AXIS_HSCROLL) * config.scaledHorizontalScrollFactor
        if (!drag.acceptsWheel(dx, dy, event.metaState and KeyEvent.META_CTRL_ON != 0)) return false
        ui.activity.complete()
        return true
    }

    fun key(event: KeyEvent): Boolean {
        if (!ui.active || drag.tracking || event.keyCode != KeyEvent.KEYCODE_DPAD_UP ||
            !event.hasNoModifiers() || event.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0 ||
            ui.activity.currentFocus?.onCheckIsTextEditor() == true) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) ui.activity.complete()
        return true
    }
}
