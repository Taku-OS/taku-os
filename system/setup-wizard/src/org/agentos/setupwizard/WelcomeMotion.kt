// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import java.lang.reflect.Method

/** Shared by the full-window opening and the scrollable, tappable resting face. */
internal class EyeMark(context: Context) : View(context) {
    val frame = WelcomeFrame()
    private val density = resources.displayMetrics.density
    private val face = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.setup_sleep) }
    private val eye = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.setup_eyes) }

    override fun onDraw(canvas: Canvas) = drawFace(canvas, width * .5f, height * .5f, width.toFloat(), height.toFloat())

    fun drawFace(canvas: Canvas, x: Float, y: Float, w: Float, h: Float, eyes: Boolean = true) {
        val radius = frame.radius * density
        if (frame.shrink == 0f) canvas.drawColor(face.color)
        else canvas.drawRoundRect(x - w / 2, y - h / 2, x + w / 2, y + h / 2, radius, radius, face)
        if (eyes) drawEyes(canvas, x, y)
    }

    fun drawEyes(canvas: Canvas, x: Float, y: Float) {
        val rx = frame.width * density / 2
        val ry = frame.height * density / 2
        val cy = y + frame.lookY * density
        for (i in 0..1) {
            val cx = x + (frame.lookX + (2 * i - 1) * frame.offset) * density
            canvas.drawRoundRect(cx - rx, cy - ry, cx + rx, cy + ry, rx, ry / 2, eye)
        }
    }

    /** Both eyes, plus a pixel of antialiasing, lie within this centered [box]. */
    fun eyesFit(box: View) = box.width > 0 &&
        frame.eyesHalfWidth * density + 1 <= box.width / 2f &&
        frame.eyesHalfHeight * density + 1 <= box.height / 2f
}

/** Boot plays W01–W02. Start gathering at W04 after handoff. A tap still replays from zero. */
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
    private var warmed = false
    // What the full-window curtain currently draws. Redraw it only when that changes or moves.
    private var faceMode = -1
    val openingTime: Long? get() = if (opening) ui.motion.time - start else null
    private var waitForBoot = ui.openingTime == WelcomeFrame.BOOT_HANDOFF
    private var deadline = 0L
    private val curtain = object : View(ui.context) {
        override fun onTouchEvent(event: MotionEvent): Boolean {
            // As soon as controls appear, touches outside the shrinking face reach them.
            if (event.actionMasked == MotionEvent.ACTION_DOWN && frame.controls > 0f) {
                markBounds()
                if (!bounds.contains(event.x.toInt(), event.y.toInt())) return false
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            if (faceMode == FACE_MARK) return
            val p = frame.shrink
            if (p > 0f) markBounds()
            mark.drawFace(canvas,
                mix(width * .5f, bounds.exactCenterX(), p), mix(height * .5f, bounds.exactCenterY(), p),
                mix(width.toFloat(), bounds.width().toFloat(), p), mix(height.toFloat(), bounds.height().toFloat(), p),
                eyes = faceMode == FACE_CURTAIN)
        }
    }
    // Above the static full-window face, so a frame damages only the eyes' box.
    private val eyes = object : View(ui.context) {
        override fun onDraw(canvas: Canvas) = mark.drawEyes(canvas,
            curtain.left + curtain.width * .5f - left, curtain.top + curtain.height * .5f - top)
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
        curtain.setOnClickListener { tap() }
        curtain.visibility = View.GONE
        ui.root.addView(curtain, MATCH_PARENT, MATCH_PARENT)
        eyes.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        eyes.visibility = View.INVISIBLE
        ui.root.addView(eyes, FrameLayout.LayoutParams(
            ui.dp(WelcomeFrame.EYES_BOX_WIDTH), ui.dp(WelcomeFrame.EYES_BOX_HEIGHT), Gravity.CENTER))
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
            if (!ui.activity.isChangingConfigurations) showBars(fade = false)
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

    private fun showBars(fade: Boolean = true) {
        if (!barsHidden) return
        barsHidden = false
        val controller = ui.activity.window.insetsController ?: return
        // The navigation bar returns at once. The status bar fades in (W07) through an inset
        // animation, which also carries its alpha; without motion, or if Android declines the
        // animation, it is simply shown.
        controller.show(WindowInsets.Type.navigationBars())
        val animate = fade && fadeStatusBar && ui.motionEnabled
        fadeStatusBar = false
        if (!animate) return controller.show(WindowInsets.Type.statusBars())
        // A boot-time resource change can detach HOME during W07. Android forbids
        // starting another insets animation inside its cancellation callback.
        fun restoreAfterCancellation() {
            if (!ui.active || !ui.root.isAttachedToWindow) return
            ui.root.post {
                if (ui.active && ui.root.isAttachedToWindow && !barsHidden &&
                    ui.root.windowInsetsController === controller) {
                    controller.show(WindowInsets.Type.statusBars())
                }
            }
        }
        try {
            controller.controlWindowInsetsAnimation(WindowInsets.Type.statusBars(), STATUS_FADE_MS,
                android.view.animation.DecelerateInterpolator(), null,
                object : android.view.WindowInsetsAnimationControlListener {
                    override fun onReady(animation: android.view.WindowInsetsAnimationController, types: Int) {
                        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                            duration = STATUS_FADE_MS
                            interpolator = android.view.animation.DecelerateInterpolator()
                            addUpdateListener {
                                if (!animation.isReady) return@addUpdateListener
                                val f = it.animatedFraction
                                animation.setInsetsAndAlpha(animation.shownStateInsets, f, f)
                            }
                            doOnEnd { if (animation.isReady) animation.finish(true) }
                        }.start()
                    }
                    override fun onFinished(animation: android.view.WindowInsetsAnimationController) = Unit
                    override fun onCancelled(animation: android.view.WindowInsetsAnimationController?) {
                        restoreAfterCancellation()
                    }
                })
        } catch (_: RuntimeException) {
            restoreAfterCancellation()
        }
    }

    // Set when the opening hides the bars, so the W07 fade runs once per opening.
    private var fadeStatusBar = false

    private fun android.animation.ValueAnimator.doOnEnd(block: () -> Unit) =
        addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) = block()
        })

    private fun stop() {
        opening = false
        curtain.visibility = View.GONE
        mark.visibility = View.VISIBLE
        ui.content.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        showBars()
    }

    /**
     * I01: a tap on the face skips to the welcome frame while the face is still wider than
     * 120 dp; once it has shrunk to the mark, the tap replays W01–W08 instead. Back always skips.
     */
    private fun tap() {
        if (!opening) return
        if (frame.shrink > 0f) markBounds()
        val width = mix(curtain.width.toFloat(), bounds.width().toFloat(), frame.shrink) /
            ui.context.resources.displayMetrics.density
        if (width > TAP_SKIP_WIDTH_DP) skip() else play()
    }

    fun skip(): Boolean {
        if (!opening) return false
        stop()
        woke = false
        start = ui.motion.time
        render(start)
        return true
    }

    private fun markBounds() {
        mark.getDrawingRect(bounds)
        ui.root.offsetDescendantRectToMyCoords(mark, bounds)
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
                    fadeStatusBar = true
                }
            }
        } else showBars()
        // The opaque face covers the page until it starts to shrink. Keep the page invisible
        // there, except for one frame before gather: drawing it once under the face uploads
        // the sky texture, the track masks and the title and button glyphs before the reveal.
        val covered = opening && frame.shrink <= 0f
        val warm = covered && !warmed && time >= 1200
        if (warm) warmed = true
        val behind = if (covered && !warm) View.INVISIBLE else View.VISIBLE
        ui.sky.visibility = behind
        ui.content.visibility = behind
        ui.top.alpha = if (warm) 1f else frame.controls
        title.alpha = if (warm) 1f else frame.heading
        title.translationY = ui.dp(18) * (1 - frame.heading)
        ui.footer.alpha = if (warm) 1f else frame.footer
        ui.footer.translationY = ui.dp(18) * (1 - frame.footer)
        orbit.render(time, if (warm) 1f else frame.rings, frame.innerScale, frame.outerScale)
        drawFace()
    }

    /** The curtain draws the face until it lands on the resting mark. While the face fills
     * the window only the eyes change, so they move to a small overlay of their own. */
    private fun drawFace() {
        val mode = when {
            !opening || frame.shrink >= 1f -> FACE_MARK
            frame.shrink <= 0f && mark.eyesFit(eyes) -> FACE_FILL
            else -> FACE_CURTAIN
        }
        if (mode == FACE_CURTAIN || mode != faceMode) curtain.invalidate()
        faceMode = mode
        eyes.visibility = if (mode == FACE_FILL) View.VISIBLE else View.INVISIBLE
        if (mode == FACE_FILL) eyes.invalidate()
        mark.visibility = if (mode == FACE_MARK) View.VISIBLE else View.INVISIBLE
        if (mode == FACE_MARK) mark.invalidate()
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

    private fun bootAnimationRunning(): Boolean = try {
        systemPropertyGet?.invoke(null, "init.svc.bootanim") == "running"
    } catch (_: ReflectiveOperationException) {
        false
    }

    private companion object {
        const val TAP_SKIP_WIDTH_DP = 120f
        // W07: the status bar fades in over 520 ms (motion.json, ease-out).
        const val STATUS_FADE_MS = 520L
        const val FACE_MARK = 0
        const val FACE_FILL = 1
        const val FACE_CURTAIN = 2

        // SystemProperties is available to the platform-signed app but absent from the host SDK.
        // Resolve it once, not on every 32 ms poll. Some emulators omit the boot service
        // entirely. Never wait on a missing property.
        val systemPropertyGet: Method? by lazy {
            try {
                Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            } catch (_: ReflectiveOperationException) {
                null
            }
        }
    }
}
