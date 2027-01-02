package org.agentos.design

import android.content.Context
import android.content.res.Configuration
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView

private fun bareEditText(context: Context): EditText = EditText(context).apply {
    background = null
    setPadding(0, 0, 0, 0)
    isSingleLine = true
}

/**
 * A borderless pill field with an optional caption label and error text (Figma Mobile / Text Field).
 * Read and edit the text through [editText]. A [multiline] field grows with its text.
 */
class TakuTextField @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    LinearLayout(context, attrs, defStyleAttr) {
    private val label = TextView(context)
    private val row = LinearLayout(context)
    @JvmField val editText: EditText = bareEditText(context)
    private val reveal = ImageButton(context)
    private val error = TextView(context)
    private var revealed = false

    /** A password field: masked, with an eye button that reveals it. */
    var secure = false
        set(value) {
            field = value
            applyInputType()
            refresh()
        }

    /**
     * Several lines instead of one: Enter starts a new line, and the field grows from three lines to
     * eight, then scrolls (set `editText.minLines` and `maxLines` after this for other limits). The
     * corners keep the radius the one-line pill has. A [secure] field stays on one line.
     */
    var multiline = false
        set(value) {
            field = value
            applyInputType()
            refresh()
        }

    private fun applyInputType() {
        val lines = multiline && !secure
        editText.inputType = InputType.TYPE_CLASS_TEXT or when {
            secure -> InputType.TYPE_TEXT_VARIATION_PASSWORD
            lines -> InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            else -> 0
        }
        editText.minLines = if (lines) 3 else 1
        editText.maxLines = if (lines) 8 else 1
        editText.gravity = Gravity.START or if (lines) Gravity.TOP else Gravity.CENTER_VERTICAL
        // The padding belongs to the text, so a tap above or below the lines still lands in it.
        val vertical = if (lines) TakuTheme.dpInt(context, TakuSpace.REGULAR) else 0
        editText.setPadding(0, vertical, 0, vertical)
        row.layoutParams = row.layoutParams.apply {
            height = if (lines) LayoutParams.WRAP_CONTENT else TakuTheme.dpInt(context, TakuSize.FIELD_HEIGHT)
        }
    }

    init {
        orientation = VERTICAL
        row.orientation = HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.addView(editText, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        row.addView(reveal, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        reveal.setOnClickListener { revealed = !revealed; refresh() }
        addView(label)
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, TakuTheme.dpInt(context, TakuSize.FIELD_HEIGHT)))
        addView(error)
        label.visibility = GONE
        error.visibility = GONE
        error.accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        refresh()
    }

    fun setLabel(text: CharSequence?) {
        label.text = text
        label.visibility = if (text.isNullOrEmpty()) GONE else VISIBLE
        refresh()
    }

    /** Error text below the field in the destructive color; the field itself gets no outline. */
    fun setError(text: CharSequence?) {
        error.text = text
        error.visibility = if (text.isNullOrEmpty()) GONE else VISIBLE
        refresh()
    }

    fun refresh() {
        val colors = TakuTheme.colors(this)
        val gap = TakuTheme.dpInt(context, TakuSpace.SMALL)
        TakuTheme.text(label, TakuText.CAPTION_12_COMPACT, colors.labelsSecondary)
        TakuTheme.text(error, TakuText.CAPTION_12_COMPACT, colors.labelsDestructive)
        TakuTheme.text(editText, TakuText.BODY_16_24, colors.labelsPrimary)
        editText.setHintTextColor(colors.labelsPlaceholder)
        editText.transformationMethod = if (secure && !revealed) PasswordTransformationMethod.getInstance() else null
        row.background = TakuShapes.fill(context, colors.fillsControlBackground,
            if (multiline && !secure) TakuRadius.CARDS_AND_MENUS else TakuRadius.FULL)
        val side = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        row.setPadding(side, 0, side, 0)
        (label.layoutParams as LayoutParams?)?.bottomMargin = gap
        (error.layoutParams as LayoutParams?)?.topMargin = gap
        reveal.visibility = if (secure) VISIBLE else GONE
        reveal.background = null
        reveal.contentDescription = if (revealed) "Hide password" else "Show password"
        TakuIcons.apply(reveal, if (revealed) TakuIcon.EYE_OFF else TakuIcon.EYE_ON, colors.iconsPrimary, TakuSize.FIELD_ICON)
        reveal.setPadding(gap, 0, 0, 0)
        if (label.text.isNotEmpty()) editText.contentDescription = label.text
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        editText.isEnabled = enabled
        reveal.isEnabled = enabled
        alpha = if (enabled) 1f else TakuOpacity.DISABLED
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}

/** The floating search input: popup surface on compact glass, search glyph and a clear button (Figma Floating Input). */
class TakuSearchField @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) :
    LinearLayout(context, attrs, defStyleAttr) {
    private val searchIcon = android.widget.ImageView(context)
    @JvmField val editText: EditText = bareEditText(context)
    private val clear = ImageButton(context)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(searchIcon)
        addView(editText, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(clear)
        clear.contentDescription = "Clear search"
        clear.setOnClickListener { editText.text = null }
        editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = refresh()
        })
        refresh()
    }

    fun refresh() {
        val colors = TakuTheme.colors(this)
        val filled = !editText.text.isNullOrEmpty()
        background = TakuGlassDrawable(this, TakuGlassPreset.COMPACT_SURFACES, colors.overlaysPopupSurface, colors, TakuRadius.FULL)
        val side = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        val gap = TakuTheme.dpInt(context, TakuSpace.SMALL)
        setPadding(side, 0, side, 0)
        TakuIcons.apply(searchIcon, TakuIcon.SEARCH, if (filled) colors.iconsPrimary else colors.iconsPlaceholder, TakuSize.FIELD_ICON)
        searchIcon.setPadding(0, 0, gap, 0)
        TakuTheme.text(editText, TakuText.BODY_16_24, colors.labelsPrimary)
        editText.setHintTextColor(colors.labelsPlaceholder)
        clear.background = null
        clear.setPadding(gap, 0, 0, 0)
        TakuIcons.apply(clear, TakuIcon.CLOSE, colors.iconsPrimary, TakuSize.FIELD_ICON)
        clear.visibility = if (filled) View.VISIBLE else View.GONE
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(TakuTheme.dpInt(context, TakuSize.FIELD_HEIGHT), MeasureSpec.EXACTLY))

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        editText.isEnabled = enabled
        clear.isEnabled = enabled
        alpha = if (enabled) 1f else TakuOpacity.DISABLED
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onConfigurationChanged(newConfig: Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}
