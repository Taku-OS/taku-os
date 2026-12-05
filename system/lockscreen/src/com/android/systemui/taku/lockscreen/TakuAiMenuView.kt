package com.android.systemui.taku.lockscreen

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.TextView

/**
 * The AI shortcuts menu (Figma 979:746), opened with the Taku button: the AI actions apps put on their
 * notifications ([TakuLockscreenAi.MenuItem]), as white pills around the button, over a light veil
 * that rises from the bottom (620 dp, `rgba(227,227,227,0)` → `0.9`); the cards behind are blurred by
 * the section. Labels are the apps' exact titles; when two read the same, each pill also shows its
 * app's icon.
 *
 * Placement follows the frame: two pills flank the button 16 dp from it, centred on it; a row above,
 * 8 dp over the button, holds two pills 16 dp apart (one alone is centred). One item goes above; two
 * flank the button; three flank it with one above; four fill both rows. A tap outside the pills
 * closes the menu.
 */
class TakuAiMenuView(context: Context) : ViewGroup(context) {
    private val density = resources.displayMetrics.density
    private val veil = Paint()
    private var items: List<TakuLockscreenAi.MenuItem> = emptyList()
    private val pills = ArrayList<TextView>()
    /** The Taku button's centre and radius, in this view's coordinates. */
    private var orbX = 0f
    private var orbY = 0f
    private var orbRadius = 0f

    var onPick: ((TakuLockscreenAi.MenuItem) -> Unit)? = null
    var onDismiss: (() -> Unit)? = null

    init {
        setWillNotDraw(false)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun show(menu: List<TakuLockscreenAi.MenuItem>, centerX: Float, centerY: Float, radius: Float) {
        items = menu
        orbX = centerX
        orbY = centerY
        orbRadius = radius
        pills.forEach(::removeView)
        pills.clear()
        val repeated = menu.groupingBy { it.label.toString() }.eachCount().filterValues { it > 1 }.keys
        menu.forEach { item ->
            val pill = pill(item, showIcon = item.label.toString() in repeated)
            pills += pill
            addView(pill)
        }
        requestLayout()
        invalidate()
    }

    private fun pill(item: TakuLockscreenAi.MenuItem, showIcon: Boolean): TextView = TextView(context).apply {
        text = item.label
        typeface = TakuLockscreenFonts.hankenGroteskMedium
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setLineHeight((16f * 1.5f * resources.displayMetrics.scaledDensity).toInt())
        letterSpacing = -0.01f
        setTextColor(INK)
        includeFontPadding = false
        gravity = Gravity.CENTER
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        val h = dp(16f).toInt()
        val v = dp(8f).toInt()
        setPadding(h, v, h, v)
        background = GradientDrawable().apply {
            setColor(PILL)
            cornerRadius = dp(PILL_HEIGHT_DP)
        }
        if (showIcon) {
            item.appIcon?.constantState?.newDrawable()?.mutate()?.let { icon ->
                val size = dp(16f).toInt()
                icon.setBounds(0, 0, size, size)
                setCompoundDrawablesRelative(icon, null, null, null)
                compoundDrawablePadding = dp(4f).toInt()
            }
        }
        contentDescription = item.label
        setOnClickListener { onPick?.invoke(item) }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val margin = dp(SIDE_MARGIN_DP)
        val gap = dp(GAP_DP)
        // Flanking pills fit between the screen edge and the button; the top row shares the width.
        val flank = (orbX - orbRadius - gap - margin).toInt().coerceAtLeast(0)
        val top = ((width - 2 * margin - gap) / 2f).toInt().coerceAtLeast(0)
        val slots = slots(pills.size)
        pills.forEachIndexed { index, pill ->
            val max = if (slots[index].row == 1) flank else if (pills.size == 1 || slots[index].alone) width - 2 * margin.toInt() else top
            pill.measure(MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST),
                MeasureSpec.makeMeasureSpec(dp(PILL_HEIGHT_DP).toInt(), MeasureSpec.EXACTLY))
        }
        setMeasuredDimension(width, height)
        veil.shader = LinearGradient(0f, height - dp(VEIL_DP), 0f, height.toFloat(), VEIL_TOP, VEIL_BOTTOM, Shader.TileMode.CLAMP)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val gap = dp(GAP_DP)
        val slots = slots(pills.size)
        val topRow = pills.filterIndexed { index, _ -> slots[index].row == 0 }
        val rowBottom = orbY - orbRadius - dp(ROW_GAP_DP)
        // The top row: one centred, or two meeting 16 dp apart over the button's centre.
        if (topRow.size == 1) {
            val pill = topRow[0]
            place(pill, orbX - pill.measuredWidth / 2f, rowBottom - pill.measuredHeight)
        } else if (topRow.size == 2) {
            place(topRow[0], orbX - gap / 2f - topRow[0].measuredWidth, rowBottom - topRow[0].measuredHeight)
            place(topRow[1], orbX + gap / 2f, rowBottom - topRow[1].measuredHeight)
        }
        pills.forEachIndexed { index, pill ->
            val slot = slots[index]
            if (slot.row != 1) return@forEachIndexed
            val y = orbY - pill.measuredHeight / 2f
            if (slot.left) place(pill, orbX - orbRadius - gap - pill.measuredWidth, y)
            else place(pill, orbX + orbRadius + gap, y)
        }
    }

    private fun place(pill: TextView, x: Float, y: Float) {
        pill.layout(x.toInt(), y.toInt(), x.toInt() + pill.measuredWidth, y.toInt() + pill.measuredHeight)
    }

    private data class Slot(val row: Int, val left: Boolean = false, val alone: Boolean = false)

    /** Row 0 is above the button, row 1 beside it (Figma 979:772). */
    private fun slots(count: Int): List<Slot> = when (count) {
        1 -> listOf(Slot(0, alone = true))
        2 -> listOf(Slot(1, left = true), Slot(1))
        3 -> listOf(Slot(1, left = true), Slot(1), Slot(0, alone = true))
        else -> listOf(Slot(0), Slot(0), Slot(1, left = true), Slot(1)).take(count)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, height - dp(VEIL_DP), width.toFloat(), height.toFloat(), veil)
    }

    /** Modal: a tap that is not on a pill closes the menu (the Taku button above it closes it too). */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) onDismiss?.invoke()
        return true
    }

    private fun dp(value: Float) = value * density

    companion object {
        const val PILL_HEIGHT_DP = 40f
        const val GAP_DP = 16f
        const val ROW_GAP_DP = 8f
        const val SIDE_MARGIN_DP = 8f
        const val VEIL_DP = 620f
        /** Blur on the cards behind the veil (Figma 979:767). */
        const val BEHIND_BLUR_DP = 12f
        private val PILL = Color.argb(0.92f, 1f, 1f, 1f)
        private val INK = Color.argb(0.8f, 0f, 0f, 0f)
        private val VEIL_TOP = Color.argb(0f, 227 / 255f, 227 / 255f, 227 / 255f)
        private val VEIL_BOTTOM = Color.argb(0.9f, 227 / 255f, 227 / 255f, 227 / 255f)
    }
}
