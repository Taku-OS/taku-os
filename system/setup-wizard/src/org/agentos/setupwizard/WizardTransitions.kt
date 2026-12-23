// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.StateListAnimator
import android.animation.ValueAnimator
import android.app.Dialog
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.ImageButton
import android.widget.Space
import org.agentos.design.TakuBottomSheet
import org.agentos.design.TakuButton
import org.agentos.design.TakuIconButton

private fun View.pressFeedback() {
    fun scale(target: Float) = ObjectAnimator.ofPropertyValuesHolder(this,
        PropertyValuesHolder.ofFloat(View.SCALE_X, target),
        PropertyValuesHolder.ofFloat(View.SCALE_Y, target)
    ).apply {
        duration = 190
        interpolator = PathInterpolator(.2f, .78f, .15f, 1f)
    }
    stateListAnimator = StateListAnimator().apply {
        addState(intArrayOf(android.R.attr.state_enabled, android.R.attr.state_pressed), scale(.965f))
        addState(intArrayOf(), scale(1f))
    }
}

internal fun WizardUi.prepareMotion(old: WizardUi?) {
    for (container in listOf(top, footer)) {
        for (i in 0 until container.childCount) {
            val button = container.getChildAt(i)
            if (button is TakuButton || button is TakuIconButton || button is ImageButton) button.pressFeedback()
        }
    }
    val clear = page == Page.WELCOME || page == Page.READY
    val zoom = old?.sky?.scaleX ?: if (openingTime != null) 1f else 1.015f
    val haze = old?.mist?.alpha ?: 0f
    animateFrames(1100) {
        sky.scaleX = mix(zoom, if (clear) 1f else 1.07f, phase(it, 0, 1100))
        sky.scaleY = sky.scaleX
        mist.alpha = mix(haze, if (clear) 0f else .43f, phase(it, 0, 800))
    }
    if (clear || previous == null || previous == page) return
    val offset = dp(if (previous.ordinal < page.ordinal) 29 else -29)
    var duration = 365
    for (i in 0 until body.childCount) {
        val child = body.getChildAt(i)
        if (child is Space) continue
        val length = duration
        val alpha = child.alpha
        animateFrames(length.toLong()) {
            val p = phase(it, 0, length)
            child.translationX = offset * (1 - p)
            child.alpha = alpha * p
        }
        duration += 45
    }
    animateFrames(390) {
        val p = phase(it, 0, 390)
        footer.alpha = mix(.1f, 1f, p)
        footer.translationY = dp(12) * (1 - p)
    }
}

// Dialogs own focus, so their entrance cannot depend on the paused page's clock.
internal fun WizardUi.showDialog(dialog: Dialog) {
    val window = dialog.window ?: return dialog.show()
    val sheet = dialog is TakuBottomSheet
    window.setWindowAnimations(0)
    if (sheet) window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
    dialog.show()
    val panel = window.findViewById<ViewGroup>(android.R.id.content) ?: return
    if (!motionEnabled) {
        window.setDimAmount(.48f)
        return
    }
    val length = if (sheet) 500 else 380
    fun present(time: Long) {
        window.setDimAmount(.48f * phase(time, 0, 230, easeOut))
        val p = phase(time, 0, length)
        panel.alpha = if (sheet && panel.height > 0) 1f else p
        if (sheet) panel.translationY = panel.height * 1.2f * (1 - p)
        else {
            panel.scaleX = mix(.91f, 1f, p)
            panel.scaleY = panel.scaleX
        }
    }
    present(0)
    val animation = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = length.toLong()
        interpolator = LinearInterpolator()
        addUpdateListener { present((it.animatedFraction * length).toLong()) }
    }
    // Start after layout so the first sheet translation uses the actual panel height.
    val start = object : View.OnLayoutChangeListener {
        override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int,
                                    oldL: Int, oldT: Int, oldR: Int, oldB: Int) {
            if (v.height <= 0) return
            v.removeOnLayoutChangeListener(this)
            if (active && dialog.isShowing) animation.start()
        }
    }
    panel.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = Unit
        override fun onViewDetachedFromWindow(view: View) {
            view.removeOnAttachStateChangeListener(this)
            view.removeOnLayoutChangeListener(start)
            animation.cancel()
        }
    })
    if (panel.isLaidOut) animation.start() else panel.addOnLayoutChangeListener(start)
}
