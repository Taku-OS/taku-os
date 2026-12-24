// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.view.accessibility.AccessibilityManager

/** Shared by the full-window opening and the scrollable, tappable resting face. */
internal class EyeMark(context: Context) : View(context) {
    val frame = WelcomeFrame()
    private val density = resources.displayMetrics.density
    private val face = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.setup_sleep) }
    private val eye = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.setup_eyes) }

    override fun onDraw(canvas: Canvas) = drawFace(canvas, width * .5f, height * .5f, width.toFloat(), height.toFloat())

    fun drawFace(canvas: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val radius = frame.radius * density
        if (frame.shrink == 0f) canvas.drawColor(face.color)
        else canvas.drawRoundRect(x - w / 2, y - h / 2, x + w / 2, y + h / 2, radius, radius, face)
        val rx = frame.width * density / 2
        val ry = frame.height * density / 2
        val cy = y + frame.lookY * density
        for (i in 0..1) {
            val cx = x + (frame.lookX + (2 * i - 1) * frame.offset) * density
            canvas.drawRoundRect(cx - rx, cy - ry, cx + rx, cy + ry, rx, ry / 2, eye)
        }
    }
}

/** The boot ZIP holds closed eyes. W01 starts only when the focused HOME can show them. */
internal class WelcomeMotion(
    private val ui: WizardUi,
    private val mark: EyeMark,
    private val orbit: Orbit,
    private val title: View
) {
    private val frame = mark.frame
    private val bounds = Rect()
    private var start = 0L
    // Keep the W09/W10 delay relative to the start of the original wake sequence.
    private var woke = false
    private var opening = false
    private var barsHidden = false
    val openingTime: Long? get() = if (opening) ui.motion.time - start else null
    private var waitForBoot = ui.openingTime == 0L
    private var deadline = 0L
    private val curtain = object : View(ui.context) {
        override fun onTouchEvent(event: MotionEvent): Boolean {
            // As soon as controls appear, touches outside the shrinking face reach them.
            if (event.actionMasked == MotionEvent.ACTION_DOWN && frame.controls > 0f &&
                !bounds.contains(event.x.toInt(), event.y.toInt())) return false
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            val p = frame.shrink
            if (p > 0f) {
                mark.getDrawingRect(bounds)
                ui.root.offsetDescendantRectToMyCoords(mark, bounds)
            }
            mark.drawFace(canvas,
                mix(width * .5f, bounds.exactCenterX(), p), mix(height * .5f, bounds.exactCenterY(), p),
                mix(width.toFloat(), bounds.width().toFloat(), p), mix(height.toFloat(), bounds.height().toFloat(), p))
        }
    }

    private val begin = object : Runnable {
        override fun run() {
            if (!ui.active || !ui.activity.hasWindowFocus()) return
            if (waitForBoot && opening && SystemClock.uptimeMillis() < deadline && bootAnimationRunning()) {
                ui.root.postDelayed(this, 32)
                return
            }
            waitForBoot = false
            ui.motion.runWhileVisible(true)
        }
    }

    init {
        curtain.id = R.id.setup_skip_intro
        curtain.contentDescription = ui.text(R.string.setup_skip_intro)
        curtain.isFocusable = true
        curtain.setOnClickListener { skip() }
        curtain.visibility = View.GONE
        ui.root.addView(curtain, MATCH_PARENT, MATCH_PARENT)
        mark.id = R.id.setup_replay
        mark.contentDescription = ui.text(R.string.setup_replay)
        mark.setOnClickListener { play() }
        enableReplay(ui.motionEnabled)
        if (ui.openingTime != null &&
            ui.context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled != true) {
            play(ui.openingTime)
        }
        ui.motion.loop(::render) {
            stop()
            woke = false
            start = ui.motion.time
            render(start)
        }
        ui.onDispose {
            ui.root.removeCallbacks(begin)
            if (!ui.activity.isChangingConfigurations) showBars()
        }
    }

    fun enableReplay(enabled: Boolean) {
        mark.isClickable = enabled
        mark.isFocusable = enabled
        mark.importantForAccessibility = if (enabled) View.IMPORTANT_FOR_ACCESSIBILITY_YES
            else View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun play(elapsed: Long = 0L) {
        if (!ui.motionEnabled || !ui.active) return
        start = ui.motion.time - elapsed
        opening = true
        woke = true
        curtain.visibility = View.VISIBLE
        mark.visibility = View.INVISIBLE
        ui.content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        render(ui.motion.time)
    }

    private fun showBars() {
        if (!barsHidden) return
        ui.activity.window.insetsController?.show(WindowInsets.Type.systemBars())
        barsHidden = false
    }

    private fun stop() {
        opening = false
        curtain.visibility = View.GONE
        mark.visibility = View.VISIBLE
        ui.content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        showBars()
    }

    fun skip(): Boolean {
        if (!opening) return false
        stop()
        woke = false
        start = ui.motion.time
        render(start)
        return true
    }

    private fun render(now: Long) {
        val time = now - start
        frame.sample(time, woke)
        if (opening && time >= WelcomeFrame.END) stop()
        if (opening && time < 1850) {
            if (!barsHidden) {
                ui.activity.window.insetsController?.let {
                    it.hide(WindowInsets.Type.systemBars())
                    barsHidden = true
                }
            }
        } else showBars()
        // Defer the sky texture upload until after the blink, before the first reveal.
        val behind = if (opening && time < 1200) View.INVISIBLE else View.VISIBLE
        ui.sky.visibility = behind
        ui.content.visibility = behind
        ui.top.alpha = frame.controls
        title.alpha = frame.heading
        title.translationY = ui.dp(18) * (1 - frame.heading)
        ui.footer.alpha = frame.footer
        ui.footer.translationY = ui.dp(18) * (1 - frame.footer)
        orbit.render(time, frame.rings, frame.innerScale, frame.outerScale)
        if (opening) curtain.invalidate() else mark.invalidate()
    }

    fun focus(visible: Boolean) {
        ui.root.removeCallbacks(begin)
        if (!visible) {
            ui.motion.runWhileVisible(false)
            return
        }
        if (waitForBoot) deadline = SystemClock.uptimeMillis() + 3000
        ui.root.post(begin)
    }

    // SystemProperties is available to the platform-signed app but absent from the host SDK.
    // Some emulators omit the boot service entirely. Never wait on a missing property.
    private fun bootAnimationRunning(): Boolean = try {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, "init.svc.bootanim") == "running"
    } catch (_: ReflectiveOperationException) {
        false
    }
}
