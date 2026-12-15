package com.android.systemui.taku.lockscreen

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RenderEffect
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import com.android.internal.widget.LockPatternUtils
import com.android.keyguard.NumPadButton
import com.android.keyguard.PasswordTextView
import java.util.concurrent.Executor

/**
 * The PIN entry the iPhone way (bouncer, [TakuBouncerSection]): no field, no border, no delete or enter
 * glyphs; a row of hollow dots, one per digit of the user's PIN, that fill as digits are typed. When the
 * last digit is typed the PIN is checked at once; a wrong PIN shakes the row, and the stock controller
 * clears the entry for the next try.
 *
 * Only the drawing and the confirm tap change. The stock [PasswordTextView] stays in place (drawn fully
 * transparent) and keeps the typed digits, TalkBack's announcements and the input lock during a check;
 * the stock controller still checks the PIN, counts failures and runs lockout. Confirming taps the
 * stock enter key, which stays in the layout but hidden.
 *
 * The PIN length comes from `LockPatternUtils.getPinLength`. Without it (a PIN set before Android
 * stored lengths), the dots appear as digits are typed and the enter key is an "OK" label.
 */
class TakuPinEntry(
    private val lockPatternUtils: LockPatternUtils,
    private val userId: () -> Int,
    private val background: Executor,
) {
    private val main = Handler(Looper.getMainLooper())
    private var dots: Dots? = null
    private var host: ViewGroup? = null
    private var shake: ValueAnimator? = null

    /** The user's PIN length, or [LockPatternUtils.PIN_LENGTH_UNAVAILABLE]; null while not read yet. */
    private var pinLength: Int? = null
    private var loading = false
    /** The enter key was tapped for this many digits; waiting for the result. */
    private var submitted = 0

    /** Known PIN length (the dots to draw), or 0. */
    private val knownLength: Int
        get() = pinLength?.takeIf { it >= MIN_LENGTH } ?: 0

    /** The PIN bouncer is showing [entry] with [enter] and [delete]; called before every frame. */
    fun sync(entry: PasswordTextView, enter: NumPadButton?, delete: NumPadButton?) {
        loadPinLength()
        val dots = attach(entry)
        val typed = entry.getText().length
        val length = knownLength
        dots.total = length
        dots.entered = typed
        dots.setBounds(entry.left, entry.top, entry.right, entry.bottom)

        delete?.let { label(it, it.contentDescription ?: "", visible = typed > 0) }
        enter?.let {
            // Known length: confirmed automatically, so no enter key. Unknown: an "OK" label.
            label(it, it.context.getString(android.R.string.ok), visible = length == 0 && typed > 0)
        }

        when {
            length > 0 && typed == length && submitted == 0 && entry.isEnabled -> {
                submitted = typed
                enter?.performClick()
            }
            submitted > 0 && typed == 0 -> {
                // The stock controller cleared the entry and gave input back: a wrong PIN. (After a
                // correct one the entry stays locked until the bouncer has gone.)
                submitted = 0
                if (entry.isEnabled) shake(entry.resources.displayMetrics.density)
            }
            submitted > 0 && typed < submitted -> submitted = 0
        }
    }

    /** The bouncer is gone or shows another input: forget the attempt and read the length again next time. */
    fun reset() {
        submitted = 0
        pinLength = null
        shake?.cancel()
        dots?.offset = 0f
    }

    /** For `cmd statusbar lockscreen state` → bouncer.pin. */
    fun stateJson(): org.json.JSONObject = org.json.JSONObject()
        .put("length", knownLength.takeIf { it > 0 } ?: org.json.JSONObject.NULL)
        .put("entered", dots?.entered ?: 0)

    private fun loadPinLength() {
        if (pinLength != null || loading) return
        loading = true
        val user = userId()
        background.execute {
            val length = try {
                lockPatternUtils.getPinLength(user)
            } catch (error: RuntimeException) {
                LockPatternUtils.PIN_LENGTH_UNAVAILABLE
            }
            main.post {
                loading = false
                pinLength = length
                host?.invalidate()
            }
        }
    }

    /** The dots sit in the entry's parent's overlay, over the transparent entry. */
    private fun attach(entry: PasswordTextView): Dots {
        val parent = entry.parent as ViewGroup
        val drawable = dots ?: Dots(entry.resources.displayMetrics.density).also { dots = it }
        if (host !== parent) {
            host?.overlay?.remove(drawable)
            parent.overlay.add(drawable)
            host = parent
        }
        return drawable
    }

    private fun label(button: NumPadButton, text: CharSequence, visible: Boolean) {
        val current = button.drawable
        if (current !is Label || current.text != text.toString()) {
            button.setImageDrawable(Label(text.toString(), button.resources.displayMetrics.scaledDensity))
        }
        val visibility = if (visible) View.VISIBLE else View.INVISIBLE
        if (button.visibility != visibility) button.visibility = visibility
    }

    private fun shake(density: Float) {
        val drawable = dots ?: return
        shake?.cancel()
        shake = ValueAnimator.ofFloat(*SHAKE_DP.map { it * density }.toFloatArray()).apply {
            duration = SHAKE_MS
            interpolator = LinearInterpolator()
            addUpdateListener {
                drawable.offset = it.animatedValue as Float
                drawable.invalidateSelf()
            }
            start()
        }
    }

    /** iPhone passcode dots: 13 dp hollow circles, 24 dp apart, filled as digits are typed. */
    private class Dots(private val density: Float) : Drawable() {
        var total = 0
        var entered = 0
            set(value) {
                if (field != value) invalidateSelf()
                field = value
            }
        var offset = 0f
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            setStyle(Paint.Style.STROKE)
            color = Color.WHITE
            strokeWidth = STROKE_DP * density
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

        override fun draw(canvas: Canvas) {
            val count = if (total > 0) total else entered
            if (count == 0 || bounds.isEmpty) return
            val radius = RADIUS_DP * density
            val step = SPACING_DP * density
            val first = bounds.exactCenterX() - (count - 1) * step / 2f + offset
            val y = bounds.exactCenterY()
            for (index in 0 until count) {
                val x = first + index * step
                if (index < entered) canvas.drawCircle(x, y, radius, fill)
                canvas.drawCircle(x, y, radius - ring.strokeWidth / 2f, ring)
            }
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** A text button face ("Delete", "OK") in place of the stock glyph, like the iPhone's. */
    private class Label(val text: String, scaledDensity: Float) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = LABEL_SP * scaledDensity
            textAlign = Paint.Align.CENTER
            typeface = TakuLockscreenFonts.hankenGroteskMedium
        }

        override fun draw(canvas: Canvas) {
            val y = bounds.exactCenterY() - (paint.ascent() + paint.descent()) / 2f
            canvas.drawText(text, bounds.exactCenterX(), y, paint)
        }

        override fun getIntrinsicWidth(): Int = paint.measureText(text).toInt()
        override fun getIntrinsicHeight(): Int = (paint.descent() - paint.ascent()).toInt()
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        const val MIN_LENGTH = 4
        const val RADIUS_DP = 6.5f
        const val STROKE_DP = 1.5f
        const val SPACING_DP = 24f
        const val LABEL_SP = 17f
        const val SHAKE_MS = 450L
        /** A damped side-to-side shake, in dp. */
        val SHAKE_DP = floatArrayOf(0f, -18f, 15f, -11f, 7f, -3f, 0f)
        /** The stock entry and PIN shapes draw nothing (they keep their text and accessibility). */
        val INVISIBLE: RenderEffect =
            RenderEffect.createColorFilterEffect(PorterDuffColorFilter(Color.TRANSPARENT, PorterDuff.Mode.SRC_IN))
    }
}
