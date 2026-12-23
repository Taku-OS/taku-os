package org.agentos.design

import android.app.Dialog
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import org.agentos.design.glass.WindowBackdrop

/** Window-level glass: the scrim dim and real backdrop blur that Android gives windows. */
object TakuWindows {
    /**
     * Dims behind [window] with Overlays/Scrim (black 48%) and, where cross-window blur is on, blurs
     * behind it ([blurDp], the CSS radius from [TakuBlur] or [TakuGlass]).
     */
    @JvmStatic
    fun scrim(window: Window, blurDp: Float) {
        window.setBackgroundDrawable(ColorDrawable(0))
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.setDimAmount(android.graphics.Color.alpha(TakuColors.LIGHT.overlaysScrim) / 255f)
        if (blurDp > 0f && crossWindowBlur(window.context)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            window.attributes = window.attributes.apply { blurBehindRadius = TakuTheme.dpInt(window.context, blurDp) }
        }
    }

    /**
     * Whether windows can blur what is behind them right now: false with battery saver, the
     * developer option "Allow window-level blurs" off, or hardware without it.
     */
    @JvmStatic
    fun crossWindowBlur(context: Context): Boolean =
        context.getSystemService(WindowManager::class.java)?.isCrossWindowBlurEnabled == true

    /**
     * Frosts what is behind [window]'s background (σ [blurDp]), for glass dialogs and sheets: their
     * content cannot read another window, so the window blurs it. The blurred region is rounded to
     * [radiusDp] × (1 + corner smoothing), which keeps it inside the card's smoothed outline.
     */
    @JvmStatic
    fun glass(window: Window, blurDp: Float, radiusDp: Float) {
        val context = window.context
        org.agentos.design.glass.WindowBackdrop.background(window, TakuTheme.dp(context, blurDp),
            TakuTheme.dp(context, radiusDp * (1f + TakuShape.CORNER_SMOOTHING)))
    }
}

enum class TakuToastTone { SUCCESS, ERROR, INFO }

/**
 * A one-line status pill: a 6dp tone dot and the message over the popup surface. The design sets no
 * position or duration; [show] places it above the bottom edge for [durationMs].
 */
object TakuToast {
    @JvmStatic
    fun view(context: Context, tone: TakuToastTone, message: CharSequence, colors: TakuColors): View {
        val pill = LinearLayout(context)
        pill.orientation = LinearLayout.HORIZONTAL
        pill.gravity = Gravity.CENTER_VERTICAL
        val side = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        val vertical = TakuTheme.dpInt(context, TakuSpace.REGULAR)
        pill.setPadding(side, vertical, side, vertical)
        pill.minimumHeight = TakuTheme.dpInt(context, TakuSize.TOAST_MIN_HEIGHT)
        pill.background = android.graphics.drawable.LayerDrawable(arrayOf(
            TakuShapes.fill(context, colors.fillsControlBackground, TakuRadius.FULL),
            TakuShapes.fill(context, colors.overlaysPopupSurface, TakuRadius.FULL)))
        val dot = View(context)
        dot.background = TakuShapes.fill(context, when (tone) {
            TakuToastTone.SUCCESS -> colors.accentsGreen
            TakuToastTone.ERROR -> colors.accentsRed
            TakuToastTone.INFO -> colors.accentsBrand
        }, TakuRadius.FULL)
        val size = TakuTheme.dpInt(context, TakuSize.STATUS_DOT)
        pill.addView(dot, LinearLayout.LayoutParams(size, size).apply { marginEnd = TakuTheme.dpInt(context, TakuSpace.SMALL) })
        val text = TextView(context)
        text.text = message
        text.isSingleLine = true
        TakuTheme.text(text, TakuText.BODY_16_24, colors.labelsPrimary)
        pill.addView(text)
        pill.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        return pill
    }

    @JvmStatic
    @JvmOverloads
    fun show(anchor: View, tone: TakuToastTone, message: CharSequence, durationMs: Long = 3000): PopupWindow {
        val context = anchor.context
        val window = PopupWindow(view(context, tone, message, TakuTheme.colors(anchor)),
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, false)
        window.setBackgroundDrawable(ColorDrawable(0))
        window.isTouchable = false
        window.showAtLocation(anchor.rootView, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0,
            TakuTheme.dpInt(context, TakuSize.TOUCH_TARGET + TakuSpace.STANDARD))
        Handler(Looper.getMainLooper()).postDelayed({ if (window.isShowing) window.dismiss() }, durationMs)
        return window
    }
}

/**
 * The card dialogs and sheets share: control fill under the popup surface, 40dp radius, 16dp padding
 * and gap; [glass] puts that fill over liquid glass.
 */
private fun overlayCard(context: Context, colors: TakuColors, glass: TakuGlassPreset?): LinearLayout {
    val card = LinearLayout(context)
    card.orientation = LinearLayout.VERTICAL
    val padding = TakuTheme.dpInt(context, TakuSpace.STANDARD)
    card.setPadding(padding, padding, padding, padding)
    card.dividerDrawable = android.graphics.drawable.ShapeDrawable().apply { intrinsicHeight = padding; paint.color = 0 }
    card.showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
    card.background = overlaySurface(card, colors, glass)
    return card
}

private fun overlaySurface(card: View, colors: TakuColors, glass: TakuGlassPreset?): android.graphics.drawable.Drawable {
    val fill = TakuColor.over(colors.overlaysPopupSurface, colors.fillsControlBackground)
    return if (glass != null) TakuGlassDrawable(card, glass, fill, colors, TakuRadius.SHEETS)
    else TakuShapes.fill(card.context, fill, TakuRadius.SHEETS)
}

private fun flatCardBackground(card: View, colors: TakuColors, fill: Int) =
    TakuGlassDrawable(card, TakuGlassPreset.LIGHT, fill, colors, TakuRadius.SHEETS).apply {
        glass.smoothing = 0f
    }

private fun flatBackdrop(window: Window, frost: Float = TakuGlassPreset.LIGHT.frost) {
    // Flat uses the 8dp window blur radius (about 4dp Gaussian sigma on Android).
    TakuWindows.scrim(window, TakuBlur.BASE)
    WindowBackdrop.background(window, TakuTheme.dp(window.context, frost),
        TakuTheme.dp(window.context, TakuRadius.SHEETS))
}

private fun title(context: Context, text: CharSequence, colors: TakuColors,
                  style: TakuTextStyle = TakuText.LABEL_16_TALL) = TextView(context).apply {
    this.text = text
    gravity = Gravity.CENTER
    isAccessibilityHeading = true
    TakuTheme.text(this, style, colors.labelsPrimary)
}

/**
 * A centered confirmation, input or destructive dialog over the scrim (Figma Mobile / Dialog). Build it,
 * then call [show]. While the action runs call [setBusy]: the confirmation shows its busy label and is
 * disabled; Cancel stays enabled. Pass [flatSurface] for the Flat variant with a single fill,
 * circular corners and an 18sp heading.
 */
class TakuDialog @JvmOverloads constructor(context: Context, private val flatSurface: Int? = null) : Dialog(context) {
    private val colors = TakuTheme.colors(context)
    private val card = overlayCard(context, colors, glass = null)
    @JvmField val cancelButton = TakuButton(context)
    @JvmField val confirmButton = TakuButton(context)
    private val actionGap = TakuTheme.dpInt(context, TakuSpace.SMALL)
    private var adaptiveActions = false
    private val buttons = object : LinearLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            val half = (available - actionGap) / 2
            val stack = adaptiveActions && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED &&
                listOf(cancelButton, confirmButton).any { button ->
                    Layout.getDesiredWidth(button.text, button.paint) +
                        button.compoundPaddingLeft + button.compoundPaddingRight > half
                }
            val axis = if (stack) VERTICAL else HORIZONTAL
            if (orientation != axis) {
                orientation = axis
                for (button in listOf(cancelButton, confirmButton)) {
                    button.wrapLabel = stack
                    button.layoutParams = (button.layoutParams as LayoutParams).apply {
                        width = if (stack) ViewGroup.LayoutParams.MATCH_PARENT else 0
                        weight = if (stack) 0f else 1f
                        marginEnd = if (!stack && button === cancelButton) actionGap else 0
                        bottomMargin = if (stack && button === cancelButton) actionGap else 0
                    }
                }
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
    private var confirmLabel: CharSequence = ""
    private var busyLabel: CharSequence? = null
    private var glass = false

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        buttons.orientation = LinearLayout.HORIZONTAL
        cancelButton.hierarchy = TakuButtonHierarchy.SECONDARY
        confirmButton.hierarchy = TakuButtonHierarchy.PRIMARY
        buttons.addView(cancelButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = actionGap })
        buttons.addView(confirmButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        cancelButton.setOnClickListener { cancel() }
    }

    /** Stack actions if either translated or enlarged label cannot fit in a half-width button. */
    fun setAdaptiveActions(value: Boolean) {
        adaptiveActions = value
        buttons.requestLayout()
    }

    /** Glass/Light surface with backdrop blur, for dialogs over conversation content. */
    fun setGlass(value: Boolean) { glass = value }

    private fun addText(view: TextView) {
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        if (flatSurface != null) {
            // TextView applies line spacing between baselines only. Center the outer lines
            // in their design line boxes too, without fixing the number of lines.
            val leading = view.lineHeight - view.paint.getFontMetricsInt(null)
            params.topMargin = leading / 2
            params.bottomMargin = leading - params.topMargin
        }
        card.addView(view, params)
    }

    /**
     * Sets the content. [message] is the body text; [body] replaces it for input dialogs (a
     * [TakuTextField]). [destructive] makes the confirmation red (Delete, Uninstall).
     */
    @JvmOverloads
    fun setContent(title: CharSequence, message: CharSequence?, cancel: CharSequence, confirm: CharSequence,
                   onConfirm: Runnable, destructive: Boolean = false, body: View? = null, busy: CharSequence? = null) {
        card.removeAllViews()
        addText(title(context, title, colors, if (flatSurface != null) TakuText.TITLE_18 else TakuText.LABEL_16_TALL))
        if (message != null) addText(TextView(context).apply {
            text = message
            TakuTheme.text(this, TakuText.BODY_16_24, colors.labelsSecondary)
        })
        if (body != null) card.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = TakuTheme.dpInt(context, TakuSpace.SECTION - TakuSpace.STANDARD) })
        cancelButton.text = cancel
        confirmLabel = confirm
        busyLabel = busy
        confirmButton.text = confirm
        confirmButton.hierarchy = if (destructive) TakuButtonHierarchy.DESTRUCTIVE else TakuButtonHierarchy.PRIMARY
        confirmButton.setOnClickListener { onConfirm.run() }
        card.addView(buttons)
    }

    fun setBusy(busy: Boolean) {
        confirmButton.isEnabled = !busy
        confirmButton.text = if (busy && busyLabel != null) busyLabel else confirmLabel
        setCancelable(!busy)
    }

    override fun onStart() {
        super.onStart()
        val window = window ?: return
        setContentView(card)
        card.background = flatSurface?.let { flatCardBackground(card, colors, it) }
            ?: overlaySurface(card, colors, if (glass) TakuGlassPreset.LIGHT else null)
        val margin = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        val width = minOf(TakuTheme.dpInt(context, TakuSize.DIALOG_WIDTH), context.resources.displayMetrics.widthPixels - 2 * margin)
        window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        if (flatSurface != null) flatBackdrop(window) else {
            TakuWindows.scrim(window, TakuBlur.SM)
            if (glass) TakuWindows.glass(window, TakuGlassPreset.LIGHT.frost, TakuRadius.SHEETS)
        }
    }
}

/**
 * Decides when a floating window must be laid out again to clear the keyboard. Android fits such a window
 * above the keyboard, but only during a window layout, and Android 16 lays windows out before it marks the
 * keyboard visible: the window hears of the keyboard through its insets and stays behind it.
 */
internal class KeyboardFit {
    private var visible = false
    private var overlap = 0

    /** Whether these insets need a new window layout: the keyboard came, went, or covers the window differently. */
    fun needsLayout(visible: Boolean, overlap: Int): Boolean {
        val needed = visible != this.visible || (overlap > 0 && overlap != this.overlap)
        this.visible = visible
        this.overlap = overlap
        return needed
    }
}

/**
 * A floating sheet near the bottom edge: title, content and a full-width Cancel (Figma Mobile / Bottom
 * Sheet). Selection sheets hold a [TakuListGroup] of select rows; action sheets hold [TakuMenuItem]s.
 * The sheet stays above the keyboard; where it is taller than the room left, the content scrolls between
 * the title and Cancel.
 */
class TakuBottomSheet @JvmOverloads constructor(
    context: Context, private val actions: Boolean = false, private val flatSelection: Boolean = false,
) : Dialog(context) {
    private val colors = TakuTheme.colors(context)
    private val card = overlayCard(context, colors, glass = if (actions) TakuGlassPreset.SOFT else null)
    private val body = ScrollView(context)
    private val keyboardFit = KeyboardFit()
    @JvmField val cancelButton = TakuButton(context)

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        body.isVerticalScrollBarEnabled = false
        body.overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
        cancelButton.hierarchy = TakuButtonHierarchy.SECONDARY
        cancelButton.setOnClickListener { cancel() }
    }

    var cardFillColor: Int? = null
    private var widthDp = TakuSize.SHEET_WIDTH
    private var sideInsetDp = TakuSpace.STANDARD
    private var cornerDp = TakuRadius.SHEETS
    private var picker = false

    /** A picker owns its title, scroll area and action row. The sheet owns the window and scrim. */
    fun setPickerContent(content: View, fill: Int, widthDp: Float, sideInsetDp: Float, radiusDp: Float) {
        picker = true
        this.widthDp = widthDp
        this.sideInsetDp = sideInsetDp
        cornerDp = radiusDp
        cardFillColor = fill
        card.setPadding(0, 0, 0, 0)
        card.removeAllViews()
        card.addView(content, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    fun setContent(title: CharSequence, content: View, cancel: CharSequence) {
        card.removeAllViews()
        val heading = title(context, title, colors)
        if (flatSelection) {
            heading.minimumHeight = heading.lineHeight
            cancelButton.size = TakuButtonSize.COMFORTABLE
        }
        card.addView(heading)
        // The setup time-zone ListView owns scrolling and sizes itself against the card.
        val viewport = if (flatSelection) content else {
            body.removeAllViews()
            body.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            body
        }
        card.addView(viewport, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        cancelButton.text = cancel
        card.addView(cancelButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    override fun onStart() {
        super.onStart()
        val window = window ?: return
        setContentView(card)
        val margin = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        cardFillColor?.let {
            card.background = when {
                picker -> GradientDrawable().apply {
                    setColor(it)
                    cornerRadius = TakuTheme.dp(context, cornerDp)
                }
                flatSelection -> flatCardBackground(card, colors, it)
                else -> TakuShapes.fill(context, it, cornerDp)
            }
        }
        val side = TakuTheme.dpInt(context, sideInsetDp)
        val width = minOf(TakuTheme.dpInt(context, widthDp), context.resources.displayMetrics.widthPixels - 2 * side)
        window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        window.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        window.attributes = window.attributes.apply {
            y = margin
            if (flatSelection || picker) {
                // The bottom margin and padding already clear the gesture handle. Keep the
                // system inset for navigation buttons, cutouts and taller navigation bars.
                val insets = window.windowManager.currentWindowMetrics.windowInsets
                if (insets.getInsets(WindowInsets.Type.tappableElement() or WindowInsets.Type.displayCutout()).bottom == 0 &&
                    insets.getInsets(WindowInsets.Type.navigationBars()).bottom <= 2 * margin) {
                    fitInsetsSides = fitInsetsSides and WindowInsets.Side.BOTTOM.inv()
                }
            }
        }
        when {
            picker -> TakuWindows.scrim(window, TakuBlur.BASE)
            flatSelection -> flatBackdrop(window, TakuBlur.LG)
            else -> {
                TakuWindows.scrim(window, TakuBlur.SM)
                TakuWindows.glass(window, if (actions) TakuGlassPreset.SOFT.frost else TakuBlur.LG, cornerDp)
            }
        }
        window.decorView.setOnApplyWindowInsetsListener { decor, insets ->
            val keyboard = WindowInsets.Type.ime()
            // Resubmitting the attributes, even unchanged, makes Android lay this window out again.
            if (keyboardFit.needsLayout(insets.isVisible(keyboard), insets.getInsets(keyboard).bottom)) {
                onWindowAttributesChanged(window.attributes)
            }
            decor.onApplyWindowInsets(insets)
        }
    }
}

/** The top bar: 40dp glass controls at both ends and a centered title (Figma Mobile / Header). */
class TakuHeader @JvmOverloads constructor(context: Context, attrs: android.util.AttributeSet? = null, defStyleAttr: Int = 0) :
    LinearLayout(context, attrs, defStyleAttr) {
    @JvmField val leading = TakuFloatingControl(context)
    @JvmField val trailing = TakuFloatingControl(context)
    private val title = TextView(context)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val padding = TakuTheme.dpInt(context, TakuSpace.STANDARD)
        val gap = TakuTheme.dpInt(context, TakuSpace.SMALL)
        setPadding(padding, padding, padding, padding)
        minimumHeight = TakuTheme.dpInt(context, TakuSize.HEADER_HEIGHT)
        leading.size = TakuFloatingSize.MEDIUM
        trailing.size = TakuFloatingSize.MEDIUM
        title.gravity = Gravity.CENTER
        title.isSingleLine = true
        title.isAccessibilityHeading = true
        addView(leading)
        addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = gap; marginEnd = gap })
        addView(trailing)
        leading.visibility = INVISIBLE
        trailing.visibility = INVISIBLE
        refresh()
    }

    fun setTitle(text: CharSequence?) { title.text = text }

    /** Shows the leading or trailing control with [icon]; null hides it but keeps its space. */
    fun setAction(trailingSide: Boolean, icon: TakuIcon?, description: CharSequence?, onClick: View.OnClickListener?) {
        val control = if (trailingSide) trailing else leading
        control.visibility = if (icon == null) INVISIBLE else VISIBLE
        if (icon != null) control.icon = icon
        control.contentDescription = description
        control.setOnClickListener(onClick)
    }

    fun refresh() = TakuTheme.text(title, TakuText.LABEL_18_TALL, TakuTheme.colors(this).labelsPrimary)

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}
