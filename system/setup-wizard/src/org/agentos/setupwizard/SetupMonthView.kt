// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.format.DateFormat
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.agentos.design.TakuIcon
import org.agentos.design.TakuIcons
import org.agentos.design.TakuText
import org.agentos.design.TakuTheme
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.time.temporal.WeekFields
import kotlin.math.abs

/** 05.9–05.10. Only tapping a day changes the draft. Browsing leaves the selection intact. */
internal class SetupMonthView(
    private val ui: WizardUi,
    initial: LocalDate,
    private val minimum: LocalDate,
    private val maximum: LocalDate,
    private val select: (LocalDate) -> Unit,
) : LinearLayout(ui.dialogContext) {
    private val locale = resources.configuration.locales[0]
    private val firstDay = WeekFields.of(locale).firstDayOfWeek
    private val monthFormat = DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, "yMMMM"), locale)
    private val spokenDate = DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL).withLocale(locale)
    private val secondary = context.getColor(R.color.setup_picker_secondary)
    var selectedDate = initial.coerceIn(minimum, maximum)
        private set
    private var month = YearMonth.from(selectedDate)
    private val heading = ui.label("", TakuText.TITLE_20).apply {
        transformationMethod = null
        gravity = Gravity.CENTER
        isAccessibilityHeading = true
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val previous = arrow(-1)
    private val next = arrow(1)
    private val days = ArrayList<TextView>(42)
    private val highlight = LayerDrawable(arrayOf(GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(context.getColor(R.color.setup_selected_day))
    })).apply {
        setLayerSize(0, ui.dp(42), ui.dp(42))
        setLayerGravity(0, Gravity.CENTER)
    }

    init {
        orientation = VERTICAL
        val header = row(ui.dp(48))
        header.addView(previous, column())
        header.addView(heading, column(5f))
        header.addView(next, column())
        val weekdays = row(ui.dp(34))
        repeat(7) { i ->
            val day = firstDay.plus(i.toLong())
            weekdays.addView(ui.label(day.getDisplayName(TextStyle.NARROW_STANDALONE, locale),
                TakuText.LABEL_14, secondary).apply {
                gravity = Gravity.CENTER
                contentDescription = day.getDisplayName(TextStyle.FULL, locale)
            }, column())
        }
        repeat(6) { week ->
            // Round the 49dp pitch cumulatively so the six rows occupy 293dp
            // even at fractional densities. The last row needs no trailing gap.
            val height = if (week == 5) ui.dp(48) else ui.dp(49 * (week + 1)) - ui.dp(49 * week)
            val line = row(height, if (week == 0) 3 else 0)
            repeat(7) {
                val cell = TextView(context).apply {
                    gravity = Gravity.CENTER
                    isFocusable = true
                    setOnClickListener {
                        val date = tag as? LocalDate ?: return@setOnClickListener
                        if (!ui.active || !isAttachedToWindow) return@setOnClickListener
                        selectedDate = date
                        render()
                        select(date)
                    }
                }
                days.add(cell)
                line.addView(cell, column())
            }
        }
        render()
    }

    private fun row(heightPx: Int, topGapDp: Int = 0) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        minimumHeight = heightPx
        this@SetupMonthView.addView(this, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            .apply { topMargin = ui.dp(topGapDp) })
    }

    private fun column(weight: Float = 1f) = LayoutParams(0, LayoutParams.MATCH_PARENT, weight)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val size = minOf(ui.dp(42), w / 7 - ui.dp(2)).coerceAtLeast(1)
        highlight.setLayerSize(0, size, size)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // A short viewport can end halfway through the selected week at large font sizes.
        if (changed) days.firstOrNull { it.isSelected && it.visibility == VISIBLE }?.let { cell ->
            cell.requestRectangleOnScreen(Rect(0, 0, cell.width, cell.height + ui.dp(12)), true)
        }
    }

    private fun arrow(direction: Int) = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER
        val left = (direction < 0) != (resources.configuration.layoutDirection == LAYOUT_DIRECTION_RTL)
        TakuIcons.apply(this, if (left) TakuIcon.CHEVRON_LEFT else TakuIcon.CHEVRON_RIGHT, ui.colors.iconsPrimary, 20f)
        isFocusable = true
        setOnClickListener { browse(direction) }
    }

    private fun browse(direction: Int) {
        val target = month.plusMonths(direction.toLong())
        if (target.atEndOfMonth() < minimum || target.atDay(1) > maximum) return
        month = target
        render()
    }

    private fun render() {
        heading.text = monthFormat.format(month.atDay(1))
        previous.contentDescription = monthFormat.format(month.minusMonths(1).atDay(1))
        next.contentDescription = monthFormat.format(month.plusMonths(1).atDay(1))
        previous.visibility = if (month.atDay(1) > minimum) VISIBLE else INVISIBLE
        next.visibility = if (month.atEndOfMonth() < maximum) VISIBLE else INVISIBLE
        // Detach the drawable from its previous host before assigning it to an earlier cell.
        days.forEach { it.background = null }
        monthCells(month, firstDay).forEachIndexed { i, date ->
            val cell = days[i]
            val visible = date != null && date in minimum..maximum
            cell.visibility = if (visible) VISIBLE else INVISIBLE
            cell.tag = date
            if (date == null || !visible) return@forEachIndexed
            cell.text = String.format(locale, "%d", date.dayOfMonth)
            cell.contentDescription = spokenDate.format(date)
            cell.isSelected = date == selectedDate
            TakuTheme.text(cell, if (cell.isSelected) TakuText.TITLE_16 else TakuText.BODY_16_24, ui.colors.labelsPrimary)
            cell.transformationMethod = null
            if (cell.isSelected) cell.background = highlight
        }
    }

    // Preserve horizontal month swipes while letting the parent scroll on short screens.
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var startX = 0f
    private var startY = 0f

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x
                startY = event.y
            }
            MotionEvent.ACTION_MOVE -> if (abs(event.x - startX) > maxOf(slop.toFloat(), abs(event.y - startY))) {
                parent.requestDisallowInterceptTouchEvent(true)
                return true
            }
        }
        return false
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility") // Swipe equivalent of the two focusable month buttons.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP && abs(event.x - startX) > maxOf(ui.dp(48).toFloat(), abs(event.y - startY))) {
            browse(if ((event.x < startX) != (layoutDirection == View.LAYOUT_DIRECTION_RTL)) 1 else -1)
        }
        return true
    }
}
