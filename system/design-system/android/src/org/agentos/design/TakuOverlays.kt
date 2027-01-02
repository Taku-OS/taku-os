package org.agentos.design

import android.app.Dialog
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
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

/** The one thing a toast offers to do, such as Undo or Change. */
class TakuToastAction(@JvmField val label: CharSequence, @JvmField val onClick: Runnable)

/**
 * A one-line status pill: a 6dp tone dot and the message over the popup surface. The design sets no
 * position or duration; [show] places it above the bottom edge. With a [TakuToastAction] the message
 * can take two lines beside a compact button, and the toast stays longer.
 */
object TakuToast {
    private const val MESSAGE_MS = 3000L
    private const val ACTION_MS = 5000L

    @JvmStatic
    fun view(context: Context, tone: TakuToastTone, message: CharSequence, colors: TakuColors): View =
        pill(context, tone, message, colors)

    /** The toast with its action; [action] runs once, on the first click. A host that shows this view itself removes it. */
    @JvmStatic
    fun view(context: Context, tone: TakuToastTone, message: CharSequence, colors: TakuColors, action: TakuToastAction): View {
        val pill = pill(context, tone, message, colors)
        val text = pill.getChildAt(pill.childCount - 1) as TextView
        text.isSingleLine = false
        text.maxLines = 2
        text.ellipsize = TextUtils.TruncateAt.END
        // Of a message and a button too wide together, the message gives way.
        text.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        val edge = TakuTheme.dpInt(context, TakuSpace.SMALL)
        pill.setPaddingRelative(pill.paddingStart, edge, edge, edge)
        // The button colors itself from the views above it, and must match the pill it was given.
        TakuTheme.setAppearance(pill, if (colors === TakuColors.DARK) TakuTheme.Appearance.DARK else TakuTheme.Appearance.LIGHT)
        var taken = false
        pill.addView(TakuButton(context).apply {
            hierarchy = TakuButtonHierarchy.SECONDARY
            size = TakuButtonSize.COMPACT
            this.text = action.label
            refresh()
            setOnClickListener {
                if (taken) return@setOnClickListener
                taken = true
                action.onClick.run()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { marginStart = TakuTheme.dpInt(context, TakuSpace.REGULAR) })
        return pill
    }

    private fun pill(context: Context, tone: TakuToastTone, message: CharSequence, colors: TakuColors): LinearLayout {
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
    fun show(anchor: View, tone: TakuToastTone, message: CharSequence, durationMs: Long = MESSAGE_MS): PopupWindow {
        val window = ToastWindow(view(anchor.context, tone, message, TakuTheme.colors(anchor)), ViewGroup.LayoutParams.WRAP_CONTENT)
        window.isTouchable = false
        window.show(anchor, durationMs)
        return window
    }

    /**
     * Shows the toast with [action]. Its button closes the toast, then runs the action, once. Touches
     * beside the toast reach the app, and a keyboard stays open. It stays for [durationMs], or longer
     * where accessibility settings ask for more time to act.
     */
    @JvmStatic
    @JvmOverloads
    fun show(anchor: View, tone: TakuToastTone, message: CharSequence, action: TakuToastAction, durationMs: Long = ACTION_MS): PopupWindow {
        val context = anchor.context
        lateinit var window: ToastWindow
        val pill = view(context, tone, message, TakuTheme.colors(anchor), TakuToastAction(action.label) {
            window.dismiss()
            action.onClick.run()
        })
        val room = context.resources.displayMetrics.widthPixels - 2 * TakuTheme.dpInt(context, TakuSpace.STANDARD)
        pill.measure(View.MeasureSpec.makeMeasureSpec(room, View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED)
        window = ToastWindow(pill, pill.measuredWidth)
        val time = context.getSystemService(AccessibilityManager::class.java)?.getRecommendedTimeoutMillis(durationMs.toInt(),
            AccessibilityManager.FLAG_CONTENT_TEXT or AccessibilityManager.FLAG_CONTENT_CONTROLS)?.toLong() ?: durationMs
        window.show(anchor, time)
        return window
    }
}

/** A toast's window. It closes after a while, or with the window it is over, and then holds on to neither. */
private class ToastWindow(pill: View, width: Int) :
    PopupWindow(pill, width, ViewGroup.LayoutParams.WRAP_CONTENT, false), View.OnAttachStateChangeListener {
    private val timer = Handler(Looper.getMainLooper())
    private val timeout = Runnable { dismiss() }
    private var host: View? = null

    fun show(anchor: View, durationMs: Long) {
        // Not the anchor itself: a toast about a removed row stays after the row is gone.
        val root = anchor.rootView
        setBackgroundDrawable(ColorDrawable(0))
        showAtLocation(root, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0,
            TakuTheme.dpInt(anchor.context, TakuSize.TOUCH_TARGET + TakuSpace.STANDARD))
        host = root
        root.addOnAttachStateChangeListener(this)
        timer.postDelayed(timeout, durationMs)
    }

    override fun dismiss() {
        timer.removeCallbacks(timeout)
        host?.removeOnAttachStateChangeListener(this)
        host = null
        super.dismiss()
    }

    override fun onViewAttachedToWindow(view: View) = Unit
    override fun onViewDetachedFromWindow(view: View) = dismiss()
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
    private val viewport = scrollingContent(context)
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
    private var refitsForKeyboard = false
    private val keyboardFit = KeyboardFit()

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
        viewport.removeAllViews()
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
        refitsForKeyboard = false
    }

    /**
     * Puts [content] between the title and the actions: fields, an excerpt card, a group of choices.
     * The dialog stays clear of the keyboard; content taller than the room left scrolls between the
     * title and the actions, which stay in view. Content that scrolls itself goes in [setContent]'s body.
     */
    @JvmOverloads
    fun setCustomContent(title: CharSequence, content: View, cancel: CharSequence, confirm: CharSequence,
                         onConfirm: Runnable, destructive: Boolean = false, busy: CharSequence? = null) {
        // First, as it frees [content] from where an earlier call put it.
        setContent(title, null, cancel, confirm, onConfirm, destructive, viewport, busy)
        viewport.addView(content, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        viewport.scrollTo(0, 0)
        viewport.layoutParams = (viewport.layoutParams as LinearLayout.LayoutParams).apply { weight = 1f }
        refitsForKeyboard = true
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
        if (refitsForKeyboard) refitForKeyboard(window, keyboardFit)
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

/** Lays the dialog's [window] out again whenever the keyboard changes the room it has ([KeyboardFit]). */
private fun Dialog.refitForKeyboard(window: Window, fit: KeyboardFit) {
    window.decorView.setOnApplyWindowInsetsListener { decor, insets ->
        val keyboard = WindowInsets.Type.ime()
        // Resubmitting the attributes, even unchanged, makes Android lay this window out again.
        if (fit.needsLayout(insets.isVisible(keyboard), insets.getInsets(keyboard).bottom)) {
            onWindowAttributesChanged(window.attributes)
        }
        decor.onApplyWindowInsets(insets)
    }
}

/** The part of a dialog or sheet that scrolls when its window is too short for it. */
private fun scrollingContent(context: Context) = ScrollView(context).apply {
    isVerticalScrollBarEnabled = false
    overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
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
    private val body = scrollingContent(context)
    private val keyboardFit = KeyboardFit()
    @JvmField val cancelButton = TakuButton(context)

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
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
        refitForKeyboard(window, keyboardFit)
    }
}

/**
 * The top bar: 40dp glass controls at both ends and a centered title (Figma Mobile / Header). A second
 * trailing control ([setSecondaryAction]) sits before the trailing one.
 */
class TakuHeader @JvmOverloads constructor(context: Context, attrs: android.util.AttributeSet? = null, defStyleAttr: Int = 0) :
    LinearLayout(context, attrs, defStyleAttr) {
    @JvmField val leading = TakuFloatingControl(context)
    @JvmField val trailing = TakuFloatingControl(context)
    /** The second trailing control; it takes no space until [setSecondaryAction] shows it. */
    @JvmField val trailingSecondary = TakuFloatingControl(context)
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
        trailingSecondary.size = TakuFloatingSize.MEDIUM
        title.gravity = Gravity.CENTER
        title.isSingleLine = true
        title.ellipsize = TextUtils.TruncateAt.END
        title.isAccessibilityHeading = true
        addView(leading)
        addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = gap; marginEnd = gap })
        addView(trailingSecondary, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = gap })
        addView(trailing)
        leading.visibility = INVISIBLE
        trailing.visibility = INVISIBLE
        trailingSecondary.visibility = GONE
        refresh()
    }

    fun setTitle(text: CharSequence?) {
        title.text = text
        // In its fixed width the title may only redraw, and its place depends on how long it is.
        requestLayout()
    }

    /** Shows the leading or trailing control with [icon]; null hides it but keeps its space. */
    fun setAction(trailingSide: Boolean, icon: TakuIcon?, description: CharSequence?, onClick: View.OnClickListener?) =
        bind(if (trailingSide) trailing else leading, INVISIBLE, icon, description, onClick)

    /** Shows a second trailing control, before the trailing one, with [icon]; null removes it and its space. */
    fun setSecondaryAction(icon: TakuIcon?, description: CharSequence?, onClick: View.OnClickListener?) =
        bind(trailingSecondary, GONE, icon, description, onClick)

    /** Marks the leading or trailing control with a brand dot, as for unread reminders. It is only seen: say it in the control's description too. */
    fun setActionBadge(trailingSide: Boolean, shown: Boolean) {
        (if (trailingSide) trailing else leading).badged = shown
    }

    /** [setActionBadge] for the second trailing control. */
    fun setSecondaryActionBadge(shown: Boolean) {
        trailingSecondary.badged = shown
    }

    private fun bind(control: TakuFloatingControl, hidden: Int, icon: TakuIcon?, description: CharSequence?, onClick: View.OnClickListener?) {
        control.visibility = if (icon == null) hidden else VISIBLE
        if (icon != null) control.icon = icon
        control.contentDescription = description
        control.setOnClickListener(onClick)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        title.translationX = if (trailingSecondary.visibility == GONE) 0f else towardCenter()
    }

    /** With two controls on one side the title's space is off center: how far its text can move back to the middle. */
    private fun towardCenter(): Float {
        val text = title.layout ?: return 0f
        val slack = maxOf(0, title.width - Math.ceil(text.getLineWidth(0).toDouble()).toInt()) / 2
        return ((width - title.left - title.right) / 2).coerceIn(-slack, slack).toFloat()
    }

    fun refresh() = TakuTheme.text(title, TakuText.LABEL_18_TALL, TakuTheme.colors(this).labelsPrimary)

    override fun onAttachedToWindow() { super.onAttachedToWindow(); refresh() }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration?) { super.onConfigurationChanged(newConfig); refresh() }
}
