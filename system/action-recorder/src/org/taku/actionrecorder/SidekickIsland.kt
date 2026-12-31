package org.taku.actionrecorder

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * The AI Sidekick card at the top of the screen, in the Dynamic Island style of the design
 * system ("Dynamic Island / Saved confirmation", Figma 2001:1965): Taku's eyes, a short body and
 * a scrolling row of chips. It confirms a save, shows a translation, explains a failure, or asks
 * about a Shortcut suggestion.
 */
internal class SidekickIsland(context: Context, private val style: RecorderStyle) : LinearLayout(context) {
    data class Chip(val label: String, val onClick: () -> Unit)

    private val density = resources.displayMetrics.density
    // The island always uses the inverse content scale on its black surface.
    private fun inverseContent(token: Int) = Color.argb(Color.alpha(context.getColor(token)), 255, 255, 255)

    private val body = TextView(context).apply {
        // Hanken Grotesk/Body/18 Tall, Labels/Secondary (dark).
        typeface = style.body
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setLineHeight(TypedValue.COMPLEX_UNIT_SP, 18f * 1.55f)
        letterSpacing = -0.01f
        setTextColor(inverseContent(R.color.taku_content_800))
        maxHeight = minOf(dp(320), resources.displayMetrics.heightPixels / 3)
        isVerticalScrollBarEnabled = true
        movementMethod = android.text.method.ScrollingMovementMethod.getInstance()
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val chipRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val chipScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        clipToPadding = false
        addView(chipRow, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.BLACK) // Dynamic Island/Surface
            cornerRadius = dp(40).toFloat()
        }
        clipToOutline = true
        setPadding(dp(16), dp(16), dp(16), dp(16))
        addView(eyes(), LayoutParams(dp(32), dp(32)))
        addView(body, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(4)
        })
        // The chips run past the right padding to the island edge and are clipped there.
        addView(chipScroll, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16)
            marginEnd = -dp(16)
        })
    }

    /** Taku's eyes: two 6 × 12 pills, 4dp apart, in a 32dp box. */
    private fun eyes(): View = FrameLayout(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        val pair = LinearLayout(context).apply {
            orientation = HORIZONTAL
            repeat(2) { index ->
                addView(View(context).apply {
                    background = GradientDrawable().apply {
                        setColor(Color.WHITE)
                        cornerRadius = dp(6).toFloat()
                    }
                }, LayoutParams(dp(6), dp(12)).apply { if (index == 1) marginStart = dp(4) })
            }
        }
        addView(pair, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    fun show(text: CharSequence, chips: List<Chip>) {
        body.text = text
        body.scrollTo(0, 0)
        chipRow.removeAllViews()
        chips.forEachIndexed { index, chip ->
            chipRow.addView(chip(chip), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply {
                if (index > 0) marginStart = dp(8)
            })
        }
        // Keep the last chip clear of the clipped edge when the row scrolls to its end.
        chipRow.setPadding(0, 0, if (chips.isEmpty()) 0 else dp(16), 0)
        chipScroll.visibility = if (chips.isEmpty()) GONE else VISIBLE
        chipScroll.scrollTo(0, 0)
    }

    private fun chip(chip: Chip) = TextView(context).apply {
        // Mobile Button on Fills/Control Background with Hanken Grotesk/Label/16 Tall.
        text = chip.label
        typeface = style.medium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setLineHeight(TypedValue.COMPLEX_UNIT_SP, 24f)
        letterSpacing = -0.01f
        setTextColor(inverseContent(R.color.taku_content_900))
        gravity = Gravity.CENTER
        maxLines = 1
        setPadding(dp(12), 0, dp(12), 0)
        background = GradientDrawable().apply {
            setColor(inverseContent(R.color.taku_content_200))
            cornerRadius = dp(9999).toFloat()
        }
        isFocusable = true
        setOnClickListener { chip.onClick() }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    companion object {
        /** Dynamic Island/Expanded Width; narrower screens keep 8dp on each side. */
        const val WIDTH = 396
        const val TOP = 8
    }
}

/**
 * The full-screen glow while AI Sidekick works on a selection (Figma "Working", 1064:1365): four
 * inset shadows that follow the screen's rounded corners, each 32dp blurred and offset 4dp
 * inward from one edge (green from the bottom, light blue from the left, orange from the right,
 * blue from the top). Never touchable. Figma blends the top and bottom shadows with
 * plus-lighter; an overlay cannot blend with the app beneath it, so they are drawn normally.
 */
internal class SidekickGlowView(context: Context) : View(context) {
    private class Shadow(val dx: Float, val dy: Float, val color: Int)

    private val density = resources.displayMetrics.density
    private val shadows = listOf(
        Shadow(0f, -4f, 0xFF3CFF00.toInt()),
        Shadow(4f, 0f, 0xFF82D5FF.toInt()),
        Shadow(-4f, 0f, 0xFFFF663B.toInt()),
        Shadow(0f, 4f, 0xFF4766FF.toInt()),
    )
    // CSS blur 32dp is a Gaussian with sigma 16dp. Android's radius r gives sigma 0.57735r + 0.5.
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        maskFilter = BlurMaskFilter((16f * density - 0.5f) / 0.57735f, BlurMaskFilter.Blur.NORMAL)
    }
    private val screen = Path()
    private val frame = Path()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun cornerRadius(): Float =
        display?.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius?.toFloat()?.takeIf { it > 0f }
            ?: (FALLBACK_CORNER * density)

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = cornerRadius()
        val outside = 64f * density
        screen.reset()
        screen.addRoundRect(0f, 0f, w, h, r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(screen)
        for (shadow in shadows) {
            val dx = shadow.dx * density
            val dy = shadow.dy * density
            frame.reset()
            frame.fillType = Path.FillType.EVEN_ODD
            frame.addRect(-outside, -outside, w + outside, h + outside, Path.Direction.CW)
            frame.addRoundRect(dx, dy, w + dx, h + dy, r, r, Path.Direction.CW)
            paint.color = shadow.color
            canvas.drawPath(frame, paint)
        }
        canvas.restore()
    }

    private companion object {
        /** Corner Radius/48 Phone Frame, when the display reports no rounded corner. */
        const val FALLBACK_CORNER = 48f
    }
}
