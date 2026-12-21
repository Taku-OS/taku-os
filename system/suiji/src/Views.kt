package org.agentos.suiji

import android.app.Activity
import android.graphics.*
import android.text.*
import android.text.style.TypefaceSpan
import android.view.*
import android.widget.*
import org.agentos.design.*
import java.time.LocalDate

const val MATCH = -1
const val WRAP = -2
fun LocalDate.short() = "$monthValue/$dayOfMonth"
fun LocalDate.week() = "一二三四五六日"[dayOfWeek.value-1]
fun duration(ms: Long): String {
    if (ms<=0) return "0 分鐘"
    val m = ((ms+MIN/2) / MIN).coerceAtLeast(1)
    return if (m < 60) "$m 分鐘" else "${m/60} 小時 ${m%60} 分"
}

open class Views : Activity() {
    val colors by lazy { TakuTheme.colors(this) }
    val ink get() = colors.labelsSolid
    val sub get() = colors.labelsTertiary
    val paper get() = colors.backgroundsPrimary
    val canvas get() = colors.backgroundsSecondary
    val fill get() = colors.fillsControlBackground
    fun dp(n: Int) = if (n < 0) n else TakuTheme.dpInt(this,n.toFloat())
    fun View.round(color: Int, radius: Int = 24) { background = TakuShapes.fill(context,color,radius.toFloat()) }
    fun View.pad(x: Int, y: Int = x) = setPadding(dp(x),dp(y),dp(x),dp(y))
    fun View.tap(block: () -> Unit) {
        isSoundEffectsEnabled = false
        isFocusable = true
        setOnClickListener { block() }
    }
    fun LinearLayout.put(v: View, w: Int = MATCH, h: Int = WRAP, weight: Float = 0f, top: Int = 0, left: Int = 0) {
        addView(v,LinearLayout.LayoutParams(dp(w),dp(h),weight).apply { topMargin = dp(top); marginStart = dp(left) })
    }
    fun col() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    fun LinearLayout.space() = put(View(context),0,0,1f)
    fun nums(s: String): CharSequence {
        val text = SpannableString(s)
        val font = TakuTheme.typeface(this,TakuText.EMPHASIS_16)
        Regex("[0-9]+([:/–.][0-9]+)*").findAll(s).forEach {
            text.setSpan(TypefaceSpan(font),it.range.first,it.range.last+1,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return text
    }
    fun label(s: String, style: TakuTextStyle = TakuText.BODY_14, color: Int = colors.labelsPrimary) =
        TextView(this).apply {
            text = nums(s)
            TakuTheme.text(this,style,color)
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
        }
    fun hint(s: String) = label(s,TakuText.BODY_14,sub).apply { pad(6,12) }
    fun icon(glyph: TakuIcon, desc: String, block: () -> Unit) = ImageView(this).apply {
        TakuIcons.apply(this,glyph,ink,22f)
        contentDescription = desc
        tap(block)
    }
    fun action(s: String, block: () -> Unit) = TakuButton(this).apply { text = s; tap(block) }
    fun dot(active: Boolean, call: Boolean = false) = FrameLayout(this).apply {
        val color = if (call) colors.accentsBrand else if (active) ink else colors.labelsQuaternary
        addView(View(context).apply { round(color) },FrameLayout.LayoutParams(dp(8),dp(8),Gravity.CENTER))
        if (active) addView(View(context).apply {
            background = TakuShapes.fill(context,Color.TRANSPARENT,12f,color,1.5f)
            animation = android.view.animation.AnimationSet(false).apply {
                addAnimation(android.view.animation.ScaleAnimation(.5f,1.5f,.5f,1.5f,dp(9).toFloat(),dp(9).toFloat()).apply {
                    duration = 2200; repeatCount = -1
                })
                addAnimation(android.view.animation.AlphaAnimation(.6f,0f).apply { duration = 2200; repeatCount = -1 })
            }
        },FrameLayout.LayoutParams(dp(18),dp(18),Gravity.CENTER))
    }

    fun matrix(day: Journal, now: Long, compact: Boolean = false) = object : View(this) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val gaps = day.gaps(now)
        val rows = if (compact) 1 else 6
        override fun onMeasure(w: Int, h: Int) {
            val width = MeasureSpec.getSize(w)
            setMeasuredDimension(width,if (compact) dp(14) else width/4)
        }
        override fun onDraw(c: Canvas) {
            val step = width/24f
            val radius = (step - dp(if (compact) 2 else 3))/2
            for (hour in 0..23) for (r in 0 until rows) {
                val start = day.date.atTime(hour,r*10).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                val end = start + 60*MIN/rows
                val overlaps = day.cards.filter { it.start < end && it.end > start }
                val amount = overlaps.sumOf { minOf(end,it.end)-maxOf(start,it.start) }
                val gap = !compact && gaps.any { it.start < end && it.end > start }
                paint.style = if (gap) Paint.Style.STROKE else Paint.Style.FILL
                paint.strokeWidth = dp(1).toFloat()
                paint.color = when {
                    gap -> colors.accentsRed
                    overlaps.any { it.call } -> colors.accentsBrand
                    amount > 0 -> ink
                    else -> fill
                }
                if (start > now) paint.alpha = paint.alpha*2/5
                else if (compact && amount > 0 && !overlaps.any { it.call })
                    paint.alpha = if (amount > 25*MIN) 255 else if (amount > 8*MIN) 158 else 78
                c.drawCircle(step*(hour+.5f),height*(r+.5f)/rows,radius.coerceAtLeast(1f),paint)
            }
        }
    }
    fun axis() = row().apply {
        for (h in 0..18 step 6) put(label("$h",TakuText.EMPHASIS_12,colors.labelsQuaternary),0,WRAP,1f)
    }
}
