package org.taku.surf

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import java.net.URI
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class SurfGlyph(val resource: Int) {
    BACK(R.drawable.ic_taku_arrow_left),
    FORWARD(R.drawable.ic_taku_arrow_right),
    RELOAD(R.drawable.ic_taku_refresh),
    TABS(R.drawable.ic_taku_copy),
    MORE(R.drawable.ic_taku_more),
    CLOSE(R.drawable.ic_taku_close),
    ADD(R.drawable.ic_taku_plus),
    GLOBE(R.drawable.ic_taku_internet),
    SETTINGS(R.drawable.ic_taku_settings),
    CODE(R.drawable.ic_taku_code),
    EXTERNAL(R.drawable.ic_taku_arrow_up_right_from_square),
    SEARCH(R.drawable.ic_taku_search),
    LOCK(R.drawable.ic_taku_lock),
    STAR(R.drawable.ic_taku_star),
    STAR_FILLED(R.drawable.ic_taku_star_filled),
    HISTORY(R.drawable.ic_taku_history),
    SHARE(R.drawable.ic_taku_share),
    DESKTOP(R.drawable.ic_taku_desktop),
    READER(R.drawable.ic_taku_reader),
    CHEVRON_UP(R.drawable.ic_taku_chevron_up),
    CHEVRON_DOWN(R.drawable.ic_taku_chevron_down),
    TRASH(R.drawable.ic_taku_trash),
    HOME(R.drawable.ic_taku_home),
}

internal class SurfStyle(private val context: Context) {
    val ink = context.getColor(R.color.taku_text_primary)
    val muted = context.getColor(R.color.taku_text_secondary)
    val subtle = context.getColor(R.color.taku_content_500)
    val wall = context.getColor(R.color.taku_surface_page)
    val surface = context.getColor(R.color.taku_surface_card)
    val control = context.getColor(R.color.taku_surface_control)
    val controlSoft = context.getColor(R.color.taku_content_100)
    val border = context.getColor(R.color.taku_border)
    val borderStrong = context.getColor(R.color.taku_content_300)
    val orange = context.getColor(R.color.taku_status_attention)
    val orangeSoft = 0x1AFF5A1F
    val success = context.getColor(R.color.taku_status_success_strong)
    val error = context.getColor(R.color.taku_status_error)
    val errorSurface = context.getColor(R.color.taku_status_error_surface)
    val heading = context.resources.getFont(R.font.space_grotesk_regular)
    val body = context.resources.getFont(R.font.hanken_grotesk_regular)
    val medium = context.resources.getFont(R.font.hanken_grotesk_medium)

    private val pastels = intArrayOf(
        context.getColor(R.color.taku_sage),
        context.getColor(R.color.taku_peach),
        context.getColor(R.color.taku_sand),
        context.getColor(R.color.taku_lavender),
        context.getColor(R.color.taku_rose),
        context.getColor(R.color.taku_mist),
    )

    fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()

    fun shape(color: Int, radius: Int, stroke: Int? = null, strokeWidthDp: Int = 1) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(strokeWidthDp), stroke)
    }

    fun topSheetShape(color: Int, radius: Int = 24) = GradientDrawable().apply {
        setColor(color)
        val r = dp(radius).toFloat()
        cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
    }

    fun card(radius: Int = 16, stroke: Int = border, strokeWidthDp: Int = 1) =
        shape(surface, radius, stroke, strokeWidthDp)

    fun ripple(color: Int, radius: Int, stroke: Int? = null, strokeWidthDp: Int = 1): RippleDrawable {
        val highlight = if (color == ink || color == orange) 0x33FFFFFF else border
        return RippleDrawable(
            ColorStateList.valueOf(highlight),
            shape(color, radius, stroke, strokeWidthDp),
            shape(Color.WHITE, radius),
        )
    }

    fun text(value: CharSequence, size: Float = 15f, color: Int = ink, face: Typeface = body) =
        TextView(context).apply {
            text = value
            textSize = size
            typeface = face
            setTextColor(color)
        }

    fun sectionLabel(value: CharSequence) = text(value.toString().uppercase(Locale.getDefault()), 11.5f, muted, medium).apply {
        letterSpacing = 0.08f
    }

    fun sheetHandle() = View(context).apply {
        background = shape(borderStrong, 2)
    }

    fun pill(label: CharSequence, active: Boolean = false, accent: Boolean = false, onClick: () -> Unit) =
        TextView(context).apply {
            text = label
            textSize = 13f
            typeface = medium
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            val bg = when {
                active && accent -> orange
                active -> ink
                else -> controlSoft
            }
            val fg = if (active) surface else ink
            setTextColor(fg)
            background = ripple(bg, 18, if (active) null else border)
            setPaddingRelative(dp(12), dp(6), dp(12), dp(6))
            minHeight = dp(34)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    fun action(label: CharSequence, primary: Boolean, accent: Boolean = false, onClick: () -> Unit) = Button(context).apply {
        text = label
        textSize = 15f
        typeface = medium
        isAllCaps = false
        letterSpacing = 0f
        val bg = when {
            primary && accent -> orange
            primary -> ink
            else -> controlSoft
        }
        setTextColor(if (primary) surface else ink)
        background = ripple(bg, 14, if (primary) null else border)
        stateListAnimator = null
        minimumWidth = dp(48)
        minimumHeight = dp(44)
        minHeight = dp(44)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        setOnClickListener { onClick() }
    }

    fun icon(glyph: SurfGlyph, label: CharSequence, tint: Int = ink, sizeDp: Int = 20, onClick: () -> Unit) =
        ImageButton(context).apply {
            setImageResource(glyph.resource)
            imageTintList = ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(context.getColor(R.color.taku_content_400), tint),
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            val pad = ((48 - sizeDp) / 2).coerceAtLeast(8)
            setPadding(dp(pad), dp(pad), dp(pad), dp(pad))
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            background = ripple(Color.TRANSPARENT, 14)
            contentDescription = label
            tooltipText = label
            setOnClickListener { onClick() }
        }

    fun pastelFor(key: String?): Int {
        val normalized = key?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normalized.isEmpty()) return controlSoft
        return pastels[abs(normalized.hashCode()) % pastels.size]
    }

    fun monogramBadge(label: String, key: String? = label, sizeDp: Int = 36, radiusDp: Int = 11): TextView {
        val letter = label.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•"
        return TextView(context).apply {
            text = letter
            textSize = if (sizeDp >= 40) 16f else if (sizeDp >= 32) 14f else 11f
            typeface = heading
            setTextColor(ink)
            gravity = Gravity.CENTER
            background = shape(pastelFor(key), radiusDp)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    fun siteIconBadge(label: String, url: String?, sizeDp: Int = 44, radiusDp: Int = 14): FrameLayout {
        val host = displayHost(url)
        val fallback = monogramBadge(label, host.ifEmpty { label }, sizeDp = sizeDp, radiusDp = radiusDp)
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val frame = FrameLayout(context).apply {
            background = shape(surface, radiusDp)
            clipToOutline = true
            addView(fallback, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(image, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }

        fun applyIcon(bmp: android.graphics.Bitmap) {
            if (bmp.isRecycled) return
            image.setImageBitmap(bmp)
            image.visibility = View.VISIBLE
            fallback.visibility = View.GONE
            frame.background = shape(surface, radiusDp)
            frame.foreground = shape(Color.TRANSPARENT, radiusDp, border)
        }

        val favicons = SurfFavicons.get(context)
        val cached = favicons.getCached(url)
        if (cached != null) {
            applyIcon(cached)
        } else if (!url.isNullOrBlank()) {
            favicons.load(url) { bmp ->
                if (bmp != null) {
                    applyIcon(bmp)
                }
            }
        }
        return frame
    }

    fun createTabCountButton(label: CharSequence, onClick: () -> Unit): Pair<FrameLayout, TextView> {
        val badge = TextView(context).apply {
            text = "0"
            textSize = 11f
            typeface = medium
            setTextColor(ink)
            gravity = Gravity.CENTER
            background = shape(Color.TRANSPARENT, 6, ink, strokeWidthDp = 2)
            includeFontPadding = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val container = FrameLayout(context).apply {
            background = ripple(Color.TRANSPARENT, 14)
            contentDescription = label
            tooltipText = label
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            addView(badge, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
        }
        return container to badge
    }

    fun displayHost(url: String?): String {
        if (url.isNullOrBlank()) return ""
        return try {
            val host = URI(url).host?.lowercase(Locale.ROOT)?.removePrefix("www.")
            if (!host.isNullOrBlank()) host else url
        } catch (_: Exception) {
            url.removePrefix("https://").removePrefix("http://").removePrefix("www.").substringBefore('/')
        }
    }

    fun relativeTime(timestampMs: Long): String {
        val diff = (System.currentTimeMillis() - timestampMs).coerceAtLeast(0L)
        val minutes = diff / 60_000L
        return when {
            minutes < 1 -> context.getString(R.string.surf_just_now)
            minutes < 60 -> context.getString(R.string.surf_minutes_ago, minutes.toInt())
            minutes < 24 * 60 -> context.getString(R.string.surf_hours_ago, (minutes / 60).toInt())
            else -> context.getString(R.string.surf_days_ago, (minutes / (24 * 60)).toInt())
        }
    }
}
