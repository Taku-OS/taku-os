package org.taku.surf

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.agentos.design.TakuButton
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuColors
import org.agentos.design.TakuDialog
import org.agentos.design.TakuIcon
import org.agentos.design.TakuIconButton
import org.agentos.design.TakuIcons
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuTextStyle
import org.agentos.design.TakuTheme
import org.agentos.design.TakuToast
import org.agentos.design.TakuToastTone
import org.agentos.design.TakuViews
import java.net.URI
import java.util.Locale
import java.util.WeakHashMap

/** Surf's glyphs: the design system's (TakuIcon) where one fits, Surf's own drawable where it has none. */
internal enum class SurfGlyph(val icon: TakuIcon?, val local: Int = 0) {
    BACK(TakuIcon.ARROW_LEFT),
    FORWARD(TakuIcon.ARROW_RIGHT),
    TABS(TakuIcon.COPY),
    MORE(TakuIcon.MORE),
    CLOSE(TakuIcon.CLOSE),
    ADD(TakuIcon.PLUS),
    GLOBE(TakuIcon.INTERNET),
    SEARCH(TakuIcon.SEARCH),
    LOCK(TakuIcon.LOCK),
    BOOKMARK(TakuIcon.SAVED_LINE),
    BOOKMARKED(TakuIcon.SAVED_FILLED),
    HISTORY(TakuIcon.CLOCK),
    SHARE(TakuIcon.SHARE),
    CHEVRON_UP(TakuIcon.CHEVRON_UP),
    CHEVRON_DOWN(TakuIcon.CHEVRON_DOWN),
    TRASH(TakuIcon.TRASH),

    // The design system has no reload, reader or desktop-site glyph; these stay Surf's own.
    RELOAD(null, R.drawable.ic_taku_refresh),
    READER(null, R.drawable.ic_taku_reader),
    DESKTOP(null, R.drawable.ic_taku_desktop),
}

/** A color role of the design system, e.g. `TakuColors::labelsPrimary`. */
internal typealias SurfInk = (TakuColors) -> Int

/**
 * Surf's view helpers on the shared design system (org.agentos.design): library components where
 * one fits, and token-styled views for what the library has no component for (site icons, tab
 * previews, the tab counter). The activity handles uiMode changes itself, so the views styled here
 * register their colors and [restyle] repaints them when the appearance switches; the library's
 * components restyle themselves.
 */
internal class SurfStyle(private val context: Context) {
    private val painters = WeakHashMap<View, (View, TakuColors) -> Unit>()

    val colors: TakuColors get() = TakuTheme.colors(context)

    /** JetBrains Mono from the design system's fonts, for code; TakuText has no monospace style. */
    val mono: Typeface by lazy { runCatching { context.resources.getFont(R.font.jetbrains_mono_regular) }.getOrDefault(Typeface.MONOSPACE) }

    fun dp(value: Float): Int = TakuTheme.dpInt(context, value)

    /** Paints [view] for the current appearance now and again on every [restyle]; a later call replaces the painter. */
    @Suppress("UNCHECKED_CAST")
    fun <T : View> themed(view: T, paint: T.(TakuColors) -> Unit): T {
        painters[view] = { target, colors -> (target as T).paint(colors) }
        view.paint(colors)
        return view
    }

    /** Repaints every themed view after the appearance changed. */
    fun restyle() {
        val current = colors
        painters.entries.toList().forEach { (view, paint) -> paint(view, current) }
    }

    fun text(value: CharSequence, type: TakuTextStyle, ink: SurfInk = TakuColors::labelsPrimary): TextView =
        themed(TextView(context).apply {
            text = value
            TakuTheme.text(this, type)
        }) { setTextColor(ink(it)) }

    fun singleLine(view: TextView, where: TextUtils.TruncateAt = TextUtils.TruncateAt.END) = view.apply {
        maxLines = 1
        isSingleLine = true
        ellipsize = where
    }

    /** A smoothed-corner fill (TakuShapes) in a design-system color, optionally stroked. */
    fun <T : View> fill(view: T, ink: SurfInk, radius: Float, stroke: SurfInk? = null, strokeDp: Float = 0f): T = themed(view) {
        background = TakuShapes.fill(context, ink(it), radius, stroke?.invoke(it) ?: 0, strokeDp)
    }

    /** The Settings Group card surface (Fills/Tag Background, 24dp), for cards that are not a TakuListGroup. */
    fun <T : View> card(view: T, radius: Float = TakuRadius.CARDS_AND_MENUS): T = fill(view, TakuColors::fillsTagBackground, radius).apply {
        clipToOutline = true
    }

    fun drawable(glyph: SurfGlyph, color: Int, sizeDp: Float): Drawable? {
        glyph.icon?.let { return TakuIcons.drawable(context, it, color, sizeDp) }
        return context.getDrawable(glyph.local)?.mutate()?.apply {
            setTint(color)
            val size = dp(sizeDp)
            setBounds(0, 0, size, size)
        }
    }

    /** Shows [glyph] in [view] at [sizeDp] in [ink]; call again to change it. */
    fun <T : ImageView> glyph(view: T, glyph: SurfGlyph, sizeDp: Float, ink: SurfInk): T = themed(view) {
        setImageDrawable(drawable(glyph, ink(it), sizeDp))
        scaleType = ImageView.ScaleType.CENTER
    }

    fun glyph(glyph: SurfGlyph, sizeDp: Float, ink: SurfInk): ImageView = glyph(ImageView(context).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, glyph, sizeDp, ink)

    fun button(
        label: CharSequence,
        hierarchy: TakuButtonHierarchy,
        size: TakuButtonSize = TakuButtonSize.DEFAULT,
        icon: TakuIcon? = null,
        onClick: () -> Unit,
    ) = TakuButton(context).apply {
        text = label
        this.hierarchy = hierarchy
        this.size = size
        this.icon = icon
        ellipsize = TextUtils.TruncateAt.END
        setOnClickListener { onClick() }
    }

    fun iconButton(
        icon: TakuIcon,
        label: CharSequence,
        hierarchy: TakuButtonHierarchy = TakuButtonHierarchy.TERTIARY,
        size: TakuButtonSize = TakuButtonSize.DEFAULT,
        onClick: () -> Unit,
    ) = TakuIconButton(context).apply {
        this.hierarchy = hierarchy
        this.size = size
        this.icon = icon
        contentDescription = label
        tooltipText = label
        setOnClickListener { onClick() }
    }

    /**
     * A compact Tertiary icon button for a [SurfGlyph] that may be Surf's own (TakuIconButton shows
     * only TakuIcon): no fill, Labels/Solid glyph, the library's pressed and disabled opacity.
     */
    fun glyphButton(onClick: () -> Unit): ImageButton = object : ImageButton(context) {
        override fun drawableStateChanged() {
            super.drawableStateChanged()
            TakuViews.stateAlpha(this)
        }
    }.apply {
        background = null
        setPadding(0, 0, 0, 0)
        setOnClickListener { onClick() }
    }

    fun showGlyph(button: ImageButton, glyph: SurfGlyph, label: CharSequence) {
        glyph(button, glyph, TakuSize.ICON_BUTTON_ICON_COMPACT, TakuColors::labelsSolid)
        button.contentDescription = label
        button.tooltipText = label
    }

    /** A horizontal row with the library's pressed (0.8) and disabled (0.4) opacity, for list rows the library has no type for. */
    fun pressable(): LinearLayout = object : LinearLayout(context) {
        override fun drawableStateChanged() {
            super.drawableStateChanged()
            TakuViews.stateAlpha(this)
        }

        override fun setEnabled(enabled: Boolean) {
            super.setEnabled(enabled)
            TakuViews.stateAlpha(this)
        }
    }.apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    /**
     * A list row with a leading image (TakuListRow has no leading slot): Body/16 title and Caption
     * subtitle on the row's 56dp minimum, [trailing] at the end. Put it in a TakuListGroup.
     */
    fun leadingRow(leading: View, leadingDp: Float, title: String, subtitle: String?, trailing: View?, onClick: (() -> Unit)?): LinearLayout =
        pressable().apply {
            val vertical = dp(TakuSpace.REGULAR)
            setPadding(0, vertical, 0, vertical)
            minimumHeight = dp(TakuSize.LIST_ROW_MIN_HEIGHT)
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
            addView(leading, LinearLayout.LayoutParams(dp(leadingDp), dp(leadingDp)).apply { marginEnd = dp(TakuSpace.REGULAR) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(singleLine(text(title, TakuText.BODY_16_24)))
                if (!subtitle.isNullOrBlank()) {
                    addView(singleLine(text(subtitle, TakuText.CAPTION_12_COMPACT, TakuColors::labelsSecondary)).apply {
                        textDirection = View.TEXT_DIRECTION_LTR
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(TakuSpace.EXTRA_TIGHT)
                    })
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (trailing != null) {
                addView(trailing, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(TakuSpace.SMALL)
                })
            }
        }

    /** A centered message on a card, for empty lists. */
    fun emptyCard(message: CharSequence): LinearLayout = card(LinearLayout(context)).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(TakuSpace.RELAXED), dp(TakuSpace.LARGE), dp(TakuSpace.RELAXED), dp(TakuSpace.LARGE))
        addView(text(message, TakuText.BODY_16_24, TakuColors::labelsSecondary).apply { gravity = Gravity.CENTER })
    }

    /** A multi-line input on the text field's fill. TakuTextField is one 48dp line; Surf's User-Agent and scripts need several. */
    fun multilineField(hint: CharSequence, code: Boolean): EditText = themed(EditText(context).apply {
        this.hint = hint
        gravity = Gravity.TOP or Gravity.START
        TakuTheme.text(this, if (code) TakuText.BODY_14 else TakuText.BODY_16_24)
        if (code) typeface = mono
        setPaddingRelative(dp(TakuSpace.STANDARD), dp(TakuSpace.REGULAR), dp(TakuSpace.STANDARD), dp(TakuSpace.REGULAR))
    }) {
        background = TakuShapes.fill(context, it.fillsControlBackground, TakuRadius.COMPACT_CARDS)
        setTextColor(it.labelsPrimary)
        setHintTextColor(it.labelsPlaceholder)
    }

    /** A small label on a pill (the design system has no tag component). */
    fun tag(value: CharSequence, ink: SurfInk = TakuColors::labelsSecondary, fillInk: SurfInk = TakuColors::fillsControlBackground) =
        fill(text(value, TakuText.LABEL_12, ink), fillInk, TakuRadius.FULL).apply {
            setPaddingRelative(dp(TakuSpace.SMALL), dp(TakuSpace.EXTRA_TIGHT), dp(TakuSpace.SMALL), dp(TakuSpace.EXTRA_TIGHT))
        }

    /** A centered confirmation (TakuDialog). The confirmation is destructive: everything Surf confirms deletes data. */
    fun confirm(title: CharSequence, confirmLabel: CharSequence, onConfirm: () -> Unit) {
        val dialog = TakuDialog(context)
        dialog.setContent(title, null, context.getText(android.R.string.cancel), confirmLabel, {
            dialog.dismiss()
            onConfirm()
        }, destructive = true)
        dialog.show()
    }

    /** A TakuToast over [anchor]'s window; the platform toast while that window is gone. */
    fun toast(anchor: View, tone: TakuToastTone, message: CharSequence, long: Boolean = false) {
        if (anchor.windowToken == null) {
            Toast.makeText(context, message, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            return
        }
        val shown = TakuToast.show(anchor, tone, message, if (long) LONG_TOAST_MS else SHORT_TOAST_MS)
        // TakuToast keeps one line; Surf's error messages can be longer, so they wrap instead of being cut.
        val pill = shown.contentView as? ViewGroup ?: return
        for (index in 0 until pill.childCount) (pill.getChildAt(index) as? TextView)?.apply {
            isSingleLine = false
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
        }
    }

    fun toast(anchor: View, tone: TakuToastTone, message: Int, long: Boolean = false) =
        toast(anchor, tone, context.getText(message), long)

    fun monogramBadge(label: String, sizeDp: Float): TextView {
        val letter = label.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "•"
        val type = when {
            sizeDp >= 40f -> TakuText.EMPHASIS_20
            sizeDp >= 32f -> TakuText.EMPHASIS_16
            else -> TakuText.EMPHASIS_12
        }
        return fill(text(letter, type), TakuColors::fillsControlBackground, badgeRadius(sizeDp)).apply {
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    fun siteIconBadge(label: String, url: String?, sizeDp: Float): FrameLayout {
        val radius = badgeRadius(sizeDp)
        val fallback = monogramBadge(label, sizeDp)
        val image = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val frame = FrameLayout(context).apply {
            clipToOutline = true
            addView(fallback, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(image, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        }
        themed(frame) {
            background = TakuShapes.fill(context, it.backgroundsPrimary, radius)
            foreground = if (getChildAt(1)?.visibility == View.VISIBLE) TakuShapes.fill(context, 0, radius, it.separatorsDefault, TakuSize.DIVIDER) else null
        }

        fun applyIcon(bmp: android.graphics.Bitmap) {
            if (bmp.isRecycled) return
            image.setImageBitmap(bmp)
            image.visibility = View.VISIBLE
            fallback.visibility = View.GONE
            frame.foreground = TakuShapes.fill(context, 0, radius, colors.separatorsDefault, TakuSize.DIVIDER)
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

    /** An app or site icon bitmap on the badge shape. */
    fun bitmapBadge(bitmap: android.graphics.Bitmap, sizeDp: Float): ImageView = fill(ImageView(context).apply {
        setImageBitmap(bitmap)
        scaleType = ImageView.ScaleType.CENTER_CROP
        clipToOutline = true
    }, TakuColors::fillsControlBackground, badgeRadius(sizeDp))

    private fun badgeRadius(sizeDp: Float) = if (sizeDp >= 40f) TakuRadius.MEDIUM_ELEMENTS else TakuRadius.SMALL_ELEMENTS

    /** The dock's tab counter: the open-tab count in an outlined square. The library has no counter control. */
    fun createTabCountButton(label: CharSequence, onClick: () -> Unit): Pair<FrameLayout, TextView> {
        val badge = fill(text("0", TakuText.LABEL_12, TakuColors::labelsSolid), { 0 }, TakuRadius.SMALL, TakuColors::labelsSolid, TakuSpace.EXTRA_TIGHT).apply {
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val container = object : FrameLayout(context) {
            override fun drawableStateChanged() {
                super.drawableStateChanged()
                TakuViews.stateAlpha(this)
            }
        }.apply {
            contentDescription = label
            tooltipText = label
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            val extent = dp(TakuSize.ICON - TakuSpace.EXTRA_TIGHT)
            addView(badge, FrameLayout.LayoutParams(extent, extent, Gravity.CENTER))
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

    private companion object {
        const val SHORT_TOAST_MS = 2000L
        const val LONG_TOAST_MS = 3500L
    }
}
