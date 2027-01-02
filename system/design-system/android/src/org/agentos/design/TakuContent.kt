package org.agentos.design

import android.content.Context
import android.content.res.Configuration
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.text.BreakIterator
import java.util.Locale

/**
 * A card of content on the canvas: the primary background, 24dp corners that also clip its children, and
 * in the dark, where that surface nearly matches the canvas, a lit edge. Children stack vertically.
 * Give it a click or long-click listener and the whole card answers the press.
 */
class TakuContentCard @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    LinearLayout(context, attrs, defStyleAttr) {
    private var showsPress = false

    init {
        orientation = VERTICAL
        clipToOutline = true
        val side = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        val vertical = TakuTheme.dpInt(context, TakuSpace.REGULAR)
        setPadding(side, vertical, side, vertical)
        refresh()
    }

    fun refresh() {
        val colors = TakuTheme.colors(this)
        background = TakuShapes.fill(context, colors.backgroundsPrimary, TakuRadius.CARDS_AND_MENUS, colors.separatorsCardEdge, TakuSize.DIVIDER)
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        // Only on a change, so an owner that fades the card out keeps its own alpha.
        if (isPressed == showsPress) return
        showsPress = isPressed
        alpha = if (isPressed) TakuOpacity.PRESSED else 1f
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}

internal object NameInitial {
    /** The first character as a reader sees it (a whole emoji, an accented letter), in capitals; empty without a name. */
    fun of(name: CharSequence?): String {
        val text = name?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return ""
        val end = BreakIterator.getCharacterInstance(Locale.ROOT).run { setText(text); next() }
        return text.substring(0, end).uppercase(Locale.ROOT)
    }
}

/** Avatar sizes: 32, 40 and 56dp. */
enum class TakuAvatarSize(internal val extent: Float, internal val icon: Float, internal val text: TakuTextStyle) {
    SMALL(TakuSize.BUTTON_COMPACT, TakuSize.BUTTON_ICON_DEFAULT, TakuText.LABEL_14),
    MEDIUM(TakuSize.BUTTON_DEFAULT, TakuSize.ICON_BUTTON_ICON_COMFORTABLE, TakuText.LABEL_18),
    LARGE(TakuSize.LIST_ROW_MIN_HEIGHT, TakuSize.ICON, TakuText.TITLE_24_COMPACT),
}

/**
 * A person as the first character of their name on a circle, or a person glyph while there is no name.
 * It decorates the name beside it, so accessibility skips it.
 */
class TakuAvatar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    FrameLayout(context, attrs, defStyleAttr) {
    private val initial = TextView(context)
    private val person = ImageView(context)
    var size = TakuAvatarSize.MEDIUM
        set(value) { field = value; refresh() }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        initial.gravity = Gravity.CENTER
        addView(initial, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(person, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        refresh()
    }

    fun setName(name: CharSequence?) { initial.text = NameInitial.of(name); refresh() }

    fun refresh() {
        val colors = TakuTheme.colors(this)
        background = TakuShapes.fill(context, colors.fillsControlBackground, TakuRadius.FULL)
        TakuTheme.text(initial, size.text, colors.labelsPrimary)
        TakuIcons.fit(person, TakuIcon.PERSON, colors.iconsSecondary, size.icon, size.extent)
        val named = initial.text.isNotEmpty()
        initial.visibility = if (named) VISIBLE else GONE
        person.visibility = if (named) GONE else VISIBLE
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val extent = MeasureSpec.makeMeasureSpec(TakuTheme.dpInt(context, size.extent), MeasureSpec.EXACTLY)
        super.onMeasure(extent, extent)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}

/**
 * What a page or list shows when it has nothing: a title, and where they help an icon, a line of
 * explanation and one action. It centers its parts; the page places it.
 */
class TakuEmptyState @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    LinearLayout(context, attrs, defStyleAttr) {
    private val iconView = ImageView(context)
    private val title = TextView(context)
    private val message = TextView(context)
    /** The one action, hidden until [setAction]. */
    @JvmField val actionButton = TakuButton(context)
    var icon: TakuIcon? = null
        set(value) { field = value; refresh() }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        val side = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        val vertical = TakuTheme.dpInt(context, TakuSpace.SPACIOUS)
        setPadding(side, vertical, side, vertical)
        val tile = TakuTheme.dpInt(context, TakuSpace.SCREEN)
        addView(iconView, LayoutParams(tile, tile).apply { bottomMargin = TakuTheme.dpInt(context, TakuSpace.RELAXED) })
        for (text in listOf(title, message)) {
            text.gravity = Gravity.CENTER
            text.visibility = GONE
            addView(text, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        title.isAccessibilityHeading = true
        (message.layoutParams as LayoutParams).topMargin = TakuTheme.dpInt(context, TakuSpace.SMALL)
        addView(actionButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            .apply { topMargin = TakuTheme.dpInt(context, TakuSpace.RELAXED) })
        actionButton.visibility = GONE
        refresh()
    }

    fun setTitle(text: CharSequence?) = show(title, text)
    fun setMessage(text: CharSequence?) = show(message, text)

    /** Shows the primary action; a null [label] hides it. */
    fun setAction(label: CharSequence?, onClick: View.OnClickListener?) {
        show(actionButton, label)
        actionButton.refresh()
        actionButton.setOnClickListener(onClick)
    }

    private fun show(view: TextView, text: CharSequence?) {
        view.text = text
        view.visibility = if (text.isNullOrEmpty()) GONE else VISIBLE
        refresh()
    }

    fun refresh() {
        val colors = TakuTheme.colors(this)
        iconView.visibility = if (icon == null) GONE else VISIBLE
        iconView.background = TakuShapes.fill(context, colors.backgroundsPrimary, TakuRadius.CARDS_AND_MENUS, colors.separatorsCardEdge, TakuSize.DIVIDER)
        icon?.let { TakuIcons.fit(iconView, it, colors.iconsSecondary, TakuSize.ICON, TakuSpace.SCREEN) }
        TakuTheme.text(title, TakuText.LABEL_18_TALL, colors.labelsPrimary)
        TakuTheme.text(message, TakuText.BODY_14, colors.labelsSecondary)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}
