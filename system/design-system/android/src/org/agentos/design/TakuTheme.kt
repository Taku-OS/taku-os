package org.agentos.design

import android.content.Context
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.widget.TextView

/**
 * The design system's entry point for Kotlin and Java. Colors follow the context's night mode
 * unless a view pins an appearance with [setAppearance]; text styles load the bundled fonts by
 * resource name, so the same code works in an app that compiles the library's `res/` and in a
 * platform module (SystemUI, Launcher) that links `taku-design-system` statically.
 */
object TakuTheme {
    enum class Appearance { SYSTEM, LIGHT, DARK }

    private val pinned = java.util.WeakHashMap<View, Appearance>()
    private val typefaces = HashMap<String, Typeface>()

    /**
     * Pins [view] and its descendants to an appearance; SYSTEM follows the configuration again.
     * Call on the main thread, before the views below it are styled.
     */
    @JvmStatic
    fun setAppearance(view: View, appearance: Appearance) {
        if (appearance == Appearance.SYSTEM) pinned.remove(view) else pinned[view] = appearance
    }

    /** The appearance [view] renders in: the nearest pinned ancestor, else the configuration's. */
    @JvmStatic
    fun isDark(view: View): Boolean {
        var current: Any? = view
        while (current is View) {
            when (pinned[current]) {
                Appearance.DARK -> return true
                Appearance.LIGHT -> return false
                else -> {}
            }
            current = current.parent
        }
        return isDark(view.context)
    }

    @JvmStatic
    fun isDark(context: Context): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    @JvmStatic
    fun colors(context: Context): TakuColors = if (isDark(context)) TakuColors.DARK else TakuColors.LIGHT

    @JvmStatic
    fun colors(view: View): TakuColors = if (isDark(view)) TakuColors.DARK else TakuColors.LIGHT

    @JvmStatic
    fun dp(context: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)

    @JvmStatic
    fun dpInt(context: Context, value: Float): Int = Math.round(dp(context, value))

    /**
     * The bundled face for [style]; for Chinese, Japanese or full-width [sample] text, Noto Sans SC
     * (Medium above weight 400). Falls back to the system sans-serif at the same weight when the
     * font resource is not packaged.
     */
    @JvmStatic
    @JvmOverloads
    fun typeface(context: Context, style: TakuTextStyle, sample: CharSequence? = null): Typeface {
        val font = if (sample != null && containsCjk(sample)) (if (style.weight > 400) "noto_sans_sc_medium" else "noto_sans_sc_regular") else style.font
        synchronized(typefaces) {
            typefaces[font]?.let { return it }
        }
        @Suppress("DiscouragedApi")
        val id = context.resources.getIdentifier(font, "font", context.packageName)
        val loaded = (if (id != 0) runCatching { context.resources.getFont(id) }.getOrNull() else null)
            ?: Typeface.create(Typeface.SANS_SERIF, style.weight, false)
        synchronized(typefaces) { typefaces[font] = loaded }
        return loaded
    }

    /** Applies [style] to [view]: face, size, line height and tracking. Color is left to the caller. */
    @JvmStatic
    fun text(view: TextView, style: TakuTextStyle) {
        val cjk = containsCjk(view.text)
        view.typeface = typeface(view.context, style, view.text)
        view.includeFontPadding = false
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, style.sizeSp)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            view.setLineHeight(TypedValue.COMPLEX_UNIT_SP, style.lineHeightSp)
        } else {
            val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, style.lineHeightSp, view.resources.displayMetrics)
            view.setLineHeight(Math.round(px))
        }
        view.letterSpacing = if (cjk) 0f else style.letterSpacingEm
        if (style.titleCase) view.transformationMethod = TitleCase
    }

    /** Applies [style] and [color] (ARGB) to [view]. */
    @JvmStatic
    fun text(view: TextView, style: TakuTextStyle, color: Int) {
        text(view, style)
        view.setTextColor(color)
    }

    @JvmStatic
    fun containsCjk(text: CharSequence): Boolean {
        for (char in text) {
            val code = char.code
            if (code in 0x2E80..0x2FDF || code in 0x3000..0x30FF || code in 0x3400..0x4DBF ||
                code in 0x4E00..0x9FFF || code in 0xF900..0xFAFF || code in 0xFF00..0xFFEF) return true
        }
        return false
    }
}
