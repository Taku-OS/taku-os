package com.android.systemui.taku.lockscreen

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Date
import kotlin.math.abs

/**
 * One notification card in the Figma style (979:574):
 *
 * - compact (979:680): 72 dp, 48 dp picture, title (Body/Medium/xl) and one line below it;
 * - expanded (979:642): app header, a message panel (picture, sender, time, conversation, text) and up
 *   to two buttons, the last one primary.
 *
 * Tapping opens the notification, swiping sideways dismisses it (when the notification allows it) and
 * buttons run their actions; all three go through [Callbacks] to [TakuLockscreenNotifications].
 */
class TakuNotificationCardView(context: Context) : FrameLayout(context) {
    interface Callbacks {
        fun onOpen(key: String)
        fun onDismiss(key: String)
        fun onAction(key: String, index: Int)
        /** A long press on an expandable card: open or close its expanded form. */
        fun onToggleExpanded(key: String) {}
        /** A tap inside the app's own expanded layout. */
        fun onAppIntent(key: String, intent: android.app.PendingIntent) {}
        /** An AI action button (the app's agent prompt): run it. */
        fun onAiAction(key: String, index: Int) {}
        fun onAiTone(key: String, tone: String, draft: String) {}
        fun onAiSend(key: String, text: String) {}
        fun onAiCancel(key: String) {}
        /** The run's consent question: "Allow" ([allow] true) or "Don't allow". */
        fun onAiConsent(key: String, allow: Boolean) {}
        /** The draft field gained or lost focus: the lock screen needs the keyboard while it has it. */
        fun onDraftFocus(focused: Boolean) {}
    }

    var callbacks: Callbacks? = null
    var card: TakuNotificationCard? = null
        private set

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFling = ViewConfiguration.get(context).scaledMinimumFlingVelocity * 4

    init {
        background = GradientDrawable().apply {
            setColor(CARD_FILL)
            cornerRadius = dp(24f)
        }
        foreground = RippleDrawable(ColorStateList.valueOf(PRESSED), null,
            GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(24f) })
        val pad = dp(12f).toInt()
        setPadding(pad, pad, pad, pad)
        isClickable = true
        setOnClickListener { card?.let { callbacks?.onOpen(it.key) } }
        // Long press: expand what the app defined, or a short nudge when there is nothing to expand.
        setOnLongClickListener {
            val current = card ?: return@setOnLongClickListener false
            if (current.expandable) {
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                callbacks?.onToggleExpanded(current.key)
            } else {
                nudge()
            }
            true
        }
    }

    /** Shown expanded (the user long-pressed it, and the app defined an expanded form). */
    var expanded = false
        private set

    /** The AI action running or finished on this card, shown inside its expanded form. */
    private var aiRun: TakuAiRun? = null

    fun bind(card: TakuNotificationCard, expanded: Boolean = false, run: TakuAiRun? = null) {
        val previous = this.card
        val show = (expanded || run != null) && card.expandable
        this.card = card
        if (previous != null && previous.sameContent(card) && show == this.expanded && run == aiRun) return
        // Keep what the user typed into a draft across a rebind of the same draft.
        val typed = draftField?.text?.toString()?.takeIf { aiRun?.generation == run?.generation && run?.state == TakuAiRun.State.READY }
        this.expanded = show
        aiRun = run
        draftField = null
        removeAllViews()
        addView(if (show) expandedContent(card) else compactContent(card))
        if (typed != null) draftField?.setText(typed)
        contentDescription = listOfNotNull(card.appLabel, card.title, card.text).joinToString(", ")
        isClickable = card.clickable
        isLongClickable = true
    }

    /**
     * Nothing to expand: the card swells a little and settles back, with the system's "rejected"
     * haptic, so the press is answered without changing anything.
     */
    fun nudge() {
        performHapticFeedback(android.view.HapticFeedbackConstants.REJECT)
        animate().cancel()
        pivotX = width / 2f
        pivotY = height / 2f
        animate().scaleX(NUDGE_SCALE).scaleY(NUDGE_SCALE).setDuration(NUDGE_IN_MS)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withEndAction {
                animate().scaleX(1f).scaleY(1f).setDuration(NUDGE_OUT_MS)
                    .setInterpolator(android.view.animation.OvershootInterpolator(2f)).start()
            }
            .start()
    }

    // region Layouts

    private fun compactContent(card: TakuNotificationCard): View {
        minimumHeight = dp(72f - 24f).toInt()
        val hasPicture = card.image != null
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(48f).toInt())
        }
        row.addView(picture(card, 48f, 12f), LinearLayout.LayoutParams(dp(48f).toInt(), dp(48f).toInt())
            .apply { marginEnd = dp(8f).toInt() })
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        column.addView(text(card.title, TakuLockscreenFonts.hankenGroteskMedium, 18f, 1.55f, INK_900))
        val line = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // Figma 979:680 / 979:687: the second line is the notification text; without text it names the
        // app, marked with the app icon (shown here only when the picture is not already the app icon).
        val body = card.text
        if (body == null && hasPicture) line.addView(appIcon(card), LinearLayout.LayoutParams(dp(16f).toInt(), dp(16f).toInt())
            .apply { marginEnd = dp(4f).toInt() })
        line.addView(text(body ?: card.appLabel, TakuLockscreenFonts.hankenGrotesk, 14f, 1.42f, INK_700))
        column.addView(line)
        row.addView(column, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun expandedContent(card: TakuNotificationCard): View {
        minimumHeight = 0
        val details = card.details
        val gap = dp(12f).toInt()
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(appIcon(card), LinearLayout.LayoutParams(dp(16f).toInt(), dp(16f).toInt())
            .apply { marginEnd = dp(4f).toInt() })
        header.addView(text(card.appLabel, TakuLockscreenFonts.hankenGrotesk, 14f, 1.42f, INK_800),
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        // Where Figma has "Message 2/3": the app's summary text (`setSummaryText`), when it sets one.
        details?.summary?.let { header.addView(text(it, TakuLockscreenFonts.hankenGrotesk, 14f, 1.42f, INK_800)) }
        column.addView(header)

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply { setColor(PANEL_FILL); cornerRadius = dp(12f) }
            setPadding(dp(8f).toInt(), dp(8f).toInt(), dp(8f).toInt(), dp(12f).toInt())
        }
        panel.addView(picture(card, 32f, 6f), LinearLayout.LayoutParams(dp(32f).toInt(), dp(32f).toInt())
            .apply { marginEnd = dp(11f).toInt() })
        val message = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(text(details?.bigTitle ?: card.title, TakuLockscreenFonts.hankenGroteskMedium, 16f, 1.5f, INK_900),
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 0f)
                .apply { marginEnd = dp(8f).toInt() })
        if (card.showWhen) {
            top.addView(text(DateFormat.getTimeFormat(context).format(Date(card.whenMillis)),
                TakuLockscreenFonts.hankenGrotesk, 14f, 1.42f, INK_700))
        }
        top.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        card.context?.let {
            top.addView(text(it, TakuLockscreenFonts.hankenGrotesk, 14f, 1.42f, INK_700).apply {
                maxWidth = dp(120f).toInt()
            })
        }
        message.addView(top)
        val below = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(8f).toInt() }
        when {
            // A conversation: its latest messages, sender above each.
            details?.messages?.isNotEmpty() == true -> details.messages.forEach { item ->
                val row = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                item.sender?.let { row.addView(text(it, TakuLockscreenFonts.hankenGroteskMedium, 14f, 1.42f, INK_900)) }
                item.text?.let { row.addView(text(it, TakuLockscreenFonts.hankenGrotesk, 14f, 1.42f, INK_800, maxLines = 3)) }
                message.addView(row, LinearLayout.LayoutParams(below))
            }
            // Big text: all of it (up to a screenful).
            else -> (details?.bigText ?: card.text)?.let {
                val lines = if (details?.bigText != null) BIG_TEXT_LINES else 4
                message.addView(text(it, TakuLockscreenFonts.hankenGrotesk, 14f, 1.42f, INK_800, maxLines = lines),
                    LinearLayout.LayoutParams(below))
            }
        }
        // Inbox: one line each.
        details?.lines?.forEach {
            message.addView(text(it, TakuLockscreenFonts.hankenGrotesk, 14f, 1.42f, INK_800),
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(4f).toInt() })
        }
        panel.addView(message, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        // The message panel, and under it inside the same panel the AI run (Figma 979:1113).
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = panel.background
            clipChildren = false
            clipToPadding = false
        }
        panel.background = null
        box.addView(panel, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        aiRun?.let { run ->
            box.addView(aiSection(card, run), LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(4f).toInt(); marginEnd = dp(4f).toInt(); bottomMargin = dp(4f).toInt() })
        }
        clipChildren = false
        column.clipChildren = false
        column.addView(box, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(4f).toInt() })
        details?.let { extraBlock(card, it) }?.let { block ->
            column.addView(block, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = gap })
        }

        if (card.actions.isNotEmpty() && aiRun == null) {
            val buttons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            card.actions.forEachIndexed { position, action ->
                val primary = action.agent != null || (position == card.actions.lastIndex && card.actions.none { it.agent != null })
                buttons.addView(button(card.key, action, primary),
                    LinearLayout.LayoutParams(0, dp(40f).toInt(), 1f).apply {
                        if (position > 0) marginStart = dp(8f).toInt()
                    })
            }
            column.addView(buttons, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = gap })
        }
        return column
    }

    /** Big picture, progress, or the app's own expanded layout, under the message panel. */
    private fun extraBlock(card: TakuNotificationCard, details: TakuCardDetails): View? {
        details.custom?.let { remote ->
            val frame = FrameLayout(context).apply {
                background = GradientDrawable().apply { setColor(PANEL_FILL); cornerRadius = dp(12f) }
                clipToOutline = true
            }
            val view = TakuRemoteViews.inflate(remote, context, frame) { intent -> callbacks?.onAppIntent(card.key, intent) }
                ?: return null
            frame.addView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            return frame
        }
        details.picture?.let { icon ->
            val drawable = try { icon.loadDrawable(context) } catch (error: RuntimeException) { null } ?: return null
            return ImageView(context).apply {
                setImageDrawable(drawable)
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.CENTER_CROP
                maxHeight = dp(PICTURE_MAX_DP).toInt()
                contentDescription = details.pictureDescription
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, dp(12f))
                    }
                }
                clipToOutline = true
            }
        }
        if (details.progressMax > 0 || details.indeterminate) {
            return android.widget.ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                isIndeterminate = details.indeterminate
                max = details.progressMax.coerceAtLeast(1)
                progress = details.progress
                progressTintList = ColorStateList.valueOf(FOREGROUND)
                progressBackgroundTintList = ColorStateList.valueOf(BUTTON_FILL)
                indeterminateTintList = ColorStateList.valueOf(FOREGROUND)
            }
        }
        return null
    }

    private var draftField: android.widget.EditText? = null

    /**
     * The AI run inside the expanded card (Figma 979:783, 979:1033): while working, a glowing box;
     * a reply draft as an editable field with Shorter / Warmer / Cooler and Cancel / Send reply; a
     * result as text with Close; a missing consent as a question with Don't allow / Allow
     * ([consentSection]). Nothing is sent without "Send reply".
     */
    private fun aiSection(card: TakuNotificationCard, run: TakuAiRun): View {
        val section = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        if (run.state == TakuAiRun.State.CONSENT) return consentSection(section, card, run)
        val glow = TakuAiGlowDrawable(density, working = run.state == TakuAiRun.State.WORKING)
        val box: TextView = when {
            run.state == TakuAiRun.State.READY && run.mode == TakuAgentAction.RESULT_REPLY ->
                android.widget.EditText(context).also { field ->
                    draftField = field
                    field.setText(run.text)
                    field.inputType = android.text.InputType.TYPE_CLASS_TEXT or
                        android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    field.maxLines = 6
                    // The lock screen's window takes no input until asked: ask on the first touch, so the
                    // field can take focus and the keyboard; give it back when the field loses focus.
                    field.setOnTouchListener { _, event ->
                        if (event.actionMasked == MotionEvent.ACTION_DOWN && !field.hasFocus()) callbacks?.onDraftFocus(true)
                        false
                    }
                    field.setOnFocusChangeListener { _, focused -> if (!focused) callbacks?.onDraftFocus(false) }
                }
            else -> TextView(context)
        }
        box.apply {
            text = when (run.state) {
                TakuAiRun.State.WORKING -> run.text ?: TakuAiStrings.working(context, run.mode)
                TakuAiRun.State.READY -> run.text
                TakuAiRun.State.FAILED, TakuAiRun.State.CONSENT -> TakuAiStrings.failed(context, run.error, run.reason)
            }
            typeface = TakuLockscreenFonts.hankenGrotesk
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineHeight(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f * 1.42f, resources.displayMetrics).toInt())
            letterSpacing = -0.01f
            includeFontPadding = false
            setTextColor(if (run.state == TakuAiRun.State.READY) INK_800 else INK_700)
            background = glow
            val pad = dp(8f).toInt()
            setPadding(pad, pad, pad, pad)
            minHeight = dp(56f).toInt()
        }
        section.addView(box, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        if (run.state == TakuAiRun.State.WORKING) glow.start(box)

        if (run.state == TakuAiRun.State.READY && run.mode == TakuAgentAction.RESULT_REPLY) {
            val tones = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            tones.addView(ImageView(context).apply { setImageBitmap(TakuAiIconAssets.wand) },
                LinearLayout.LayoutParams(dp(16f).toInt(), dp(16f).toInt()).apply { marginEnd = dp(8f).toInt() })
            TakuAiStrings.tones(context).forEach { (tone, label) ->
                tones.addView(text(label, TakuLockscreenFonts.hankenGroteskMedium, 14f, 1.42f, INK_800).apply {
                    background = GradientDrawable().apply { setColor(TONE_FILL); cornerRadius = dp(16f) }
                    setPadding(dp(12f).toInt(), dp(4f).toInt(), dp(12f).toInt(), dp(4f).toInt())
                    isClickable = true
                    setOnClickListener { callbacks?.onAiTone(card.key, tone, draftField?.text?.toString() ?: run.text.orEmpty()) }
                }, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8f).toInt() })
            }
            section.addView(tones, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8f).toInt() })
        }

        val buttons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val sendable = run.state == TakuAiRun.State.READY && run.mode == TakuAgentAction.RESULT_REPLY
        buttons.addView(plainButton(
            if (sendable || run.state == TakuAiRun.State.WORKING) context.getString(android.R.string.cancel)
            else TakuAiStrings.close(context), primary = !sendable && run.state != TakuAiRun.State.WORKING,
        ) { callbacks?.onAiCancel(card.key) }, LinearLayout.LayoutParams(0, dp(40f).toInt(), 1f))
        if (sendable) {
            buttons.addView(plainButton(TakuAiStrings.sendReply(context), primary = true) {
                callbacks?.onAiSend(card.key, draftField?.text?.toString() ?: run.text.orEmpty())
            }, LinearLayout.LayoutParams(0, dp(40f).toInt(), 1f).apply { marginStart = dp(8f).toInt() })
        }
        section.addView(buttons, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(16f).toInt() })
        return section
    }

    /**
     * A run waiting for the user's consent, where its result would appear: the still AI box with the
     * question (the app named, what is allowed) and what is sent, then "Don't allow" (secondary) and
     * "Allow" (primary) in the card's button style. Allow goes straight to the working glow.
     */
    private fun consentSection(section: LinearLayout, card: TakuNotificationCard, run: TakuAiRun): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = TakuAiGlowDrawable(density, working = false)
            val pad = dp(8f).toInt()
            setPadding(pad, pad, pad, pad)
            minimumHeight = dp(56f).toInt()
        }
        box.addView(text(TakuAiStrings.consentTitle(context, card.appLabel, run.needs),
            TakuLockscreenFonts.hankenGroteskMedium, 14f, 1.42f, INK_900, maxLines = 3))
        box.addView(text(TakuAiStrings.consentBody(context, card.appLabel, run.needs, run.permissionMode),
            TakuLockscreenFonts.hankenGrotesk, 14f, 1.42f, INK_700, maxLines = 8),
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4f).toInt() })
        section.addView(box, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        val buttons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(plainButton(TakuAiStrings.dontAllow(context), primary = false) {
            callbacks?.onAiConsent(card.key, false)
        }, LinearLayout.LayoutParams(0, dp(40f).toInt(), 1f))
        buttons.addView(plainButton(TakuAiStrings.allow(context), primary = true) {
            callbacks?.onAiConsent(card.key, true)
        }, LinearLayout.LayoutParams(0, dp(40f).toInt(), 1f).apply { marginStart = dp(8f).toInt() })
        section.addView(buttons, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(16f).toInt() })
        return section
    }

    private fun plainButton(label: CharSequence, primary: Boolean, onClick: () -> Unit): TextView =
        text(label, TakuLockscreenFonts.hankenGrotesk, 16f, 1.5f, if (primary) Color.WHITE else FOREGROUND).apply {
            gravity = Gravity.CENTER
            val shape = GradientDrawable().apply {
                setColor(if (primary) FOREGROUND else BUTTON_FILL)
                cornerRadius = dp(20f)
            }
            background = RippleDrawable(ColorStateList.valueOf(if (primary) PRESSED_ON_DARK else PRESSED), shape, null)
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun button(key: String, action: TakuCardAction, primary: Boolean): TextView =
        text(action.title, TakuLockscreenFonts.hankenGrotesk, 16f, 1.5f, if (primary) Color.WHITE else FOREGROUND).apply {
            gravity = Gravity.CENTER
            val shape = GradientDrawable().apply {
                setColor(if (primary) FOREGROUND else BUTTON_FILL)
                cornerRadius = dp(20f)
            }
            background = RippleDrawable(ColorStateList.valueOf(if (primary) PRESSED_ON_DARK else PRESSED), shape, null)
            setPadding(dp(12f).toInt(), 0, dp(12f).toInt(), 0)
            isClickable = true
            if (action.agent != null) {
                // An AI action: the sparkle before the app's own title (Figma 979:783), and Taku runs it.
                val sparkle = android.graphics.drawable.BitmapDrawable(resources, TakuAiIconAssets.sparkle).apply {
                    val size = dp(16f).toInt()
                    setBounds(0, 0, size, size)
                    setTint(if (primary) Color.WHITE else FOREGROUND)
                }
                setCompoundDrawablesRelative(sparkle, null, null, null)
                compoundDrawablePadding = dp(4f).toInt()
                setOnClickListener { callbacks?.onAiAction(key, action.index) }
            } else {
                setOnClickListener { callbacks?.onAction(key, action.index) }
            }
        }

    private fun picture(card: TakuNotificationCard, sizeDp: Float, radiusDp: Float): ImageView =
        ImageView(context).apply {
            // The group's count badge sits on it (TakuNotificationGroupView).
            tag = PICTURE_TAG
            scaleType = ImageView.ScaleType.CENTER_CROP
            val image: Drawable? = card.image?.let { icon ->
                try {
                    icon.loadDrawable(context)
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Notification picture unavailable for ${card.key}", error)
                    null
                }
            }
            setImageDrawable(image ?: card.appIcon)
            if (image != null) {
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) =
                        outline.setRoundRect(0, 0, view.width, view.height, dp(radiusDp))
                }
            }
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            minimumWidth = dp(sizeDp).toInt()
        }

    private fun appIcon(card: TakuNotificationCard): ImageView = ImageView(context).apply {
        setImageDrawable(card.appIcon)
        scaleType = ImageView.ScaleType.FIT_CENTER
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun text(
        value: CharSequence,
        face: Typeface,
        sizeSp: Float,
        lineHeight: Float,
        color: Int,
        maxLines: Int = 1,
    ): TextView = TextView(context).apply {
        text = value
        typeface = face
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        letterSpacing = -0.01f
        setLineHeight(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp * lineHeight,
            resources.displayMetrics).toInt())
        includeFontPadding = false
        setTextColor(color)
        this.maxLines = maxLines
        if (maxLines == 1) setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
    }

    // endregion

    // region Swipe to dismiss

    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var velocity: VelocityTracker? = null

    /** Tracks the gesture; returns true once it is a sideways drag owned by this card. */
    private fun track(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                dragging = false
                animate().cancel()
                velocity?.recycle()
                velocity = VelocityTracker.obtain()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (!dragging && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.5f) {
                    dragging = true
                    downX = event.rawX
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
        }
        velocity?.addMovement(event)
        return dragging
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean = track(event)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val wasDragging = dragging
        val start = event.actionMasked == MotionEvent.ACTION_DOWN
        if (!start || !wasDragging) track(event)
        if (!dragging) return super.onTouchEvent(event) || start
        if (!wasDragging) {
            // The press turned into a drag: drop the pressed state without clicking.
            val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
            super.onTouchEvent(cancel)
            cancel.recycle()
        }
        val dx = event.rawX - downX
        val dismissable = card?.dismissable == true
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                translationX = if (dismissable) dx else dx * RESISTANCE
                alpha = 1f - (abs(translationX) / width.coerceAtLeast(1)).coerceAtMost(1f) * 0.6f
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocity?.computeCurrentVelocity(1000)
                val vx = velocity?.xVelocity ?: 0f
                val flung = abs(vx) > minFling && (vx > 0) == (dx > 0)
                val far = abs(dx) > width * DISMISS_FRACTION
                if (event.actionMasked == MotionEvent.ACTION_UP && dismissable && (far || flung)) settleOut(dx)
                else settleBack()
                dragging = false
                velocity?.recycle()
                velocity = null
            }
        }
        return true
    }

    private fun settleOut(dx: Float) {
        val key = card?.key ?: return settleBack()
        animate().translationX(if (dx >= 0) width.toFloat() else -width.toFloat()).alpha(0f)
            .setDuration(SETTLE_MS)
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    animate().setListener(null)
                    callbacks?.onDismiss(key)
                }
            })
            .start()
    }

    private fun settleBack() {
        animate().translationX(0f).alpha(1f).setDuration(SETTLE_MS).setListener(null).start()
    }

    /** A recycled card (or one whose dismissal failed) returns to rest. */
    fun resetSwipe() {
        animate().cancel()
        translationX = 0f
        alpha = 1f
    }

    // endregion

    private fun dp(value: Float) = value * density

    companion object {
        private val TONE_FILL = Color.argb(0.48f, 1f, 1f, 1f)
        /** BigTextStyle shows this many lines at most. */
        const val BIG_TEXT_LINES = 12
        const val PICTURE_MAX_DP = 240f
        const val NUDGE_SCALE = 1.03f
        const val NUDGE_IN_MS = 110L
        const val NUDGE_OUT_MS = 260L
        /** Tag of the card's picture view. */
        const val PICTURE_TAG = "taku_card_picture"
        private const val TAG = "TakuNotificationCard"
        /** surface/700: white at 64 %. */
        private val CARD_FILL = Color.argb(0.64f, 1f, 1f, 1f)
        /** content/100: black at 6 %. */
        private val PANEL_FILL = Color.argb(0.06f, 0f, 0f, 0f)
        /** content/200: black at 8 %. */
        private val BUTTON_FILL = Color.argb(0.08f, 0f, 0f, 0f)
        private val PRESSED = Color.argb(0.08f, 0f, 0f, 0f)
        private val PRESSED_ON_DARK = Color.argb(0.16f, 1f, 1f, 1f)
        /** main/foreground. */
        private val FOREGROUND = Color.rgb(0x1B, 0x1B, 0x1B)
        private val INK_900 = Color.argb(0.92f, 0f, 0f, 0f)
        private val INK_800 = Color.argb(0.8f, 0f, 0f, 0f)
        private val INK_700 = Color.argb(0.64f, 0f, 0f, 0f)
        private const val RESISTANCE = 0.15f
        private const val DISMISS_FRACTION = 0.4f
        private const val SETTLE_MS = 200L
    }
}
