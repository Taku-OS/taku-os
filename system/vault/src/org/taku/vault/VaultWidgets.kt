package org.taku.vault

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.agentos.design.TakuBlur
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuColors
import org.agentos.design.TakuIcon
import org.agentos.design.TakuIconButton
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuTextStyle
import org.agentos.design.TakuTheme
import org.agentos.design.TakuWindows
import java.util.Locale

/**
 * Tactile physical credit-card preview widget (updates live in Editor & reveals in Detail).
 * App-local: the design system has no card preview. A payment card is dark in both appearances,
 * so it draws with the dark palette, as the library pins the solid floating control to light.
 */
internal class TakuCardVisualView(
    context: Context,
    private val style: VaultStyle,
) : LinearLayout(context) {
    private val palette = TakuColors.DARK
    private val brandLabel: TextView
    private val numberLabel: TextView
    private val holderLabel: TextView
    private val expiryLabel: TextView
    private val cvvBadge: TextView

    init {
        orientation = LinearLayout.VERTICAL
        setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        background = TakuShapes.fill(context, palette.backgroundsSecondary, TakuRadius.CARDS_AND_MENUS, palette.separatorsDefault, TakuSize.DIVIDER)
        val pad = style.dp(TakuSpace.RELAXED)
        setPadding(pad, pad, pad, pad)

        // Top row: EMV chip + Brand wordmark
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chip = View(context).apply {
            background = TakuShapes.fill(context, palette.accentsYellow, TakuRadius.SMALL)
            layoutParams = LayoutParams(style.dp(TakuSpace.LARGE), style.dp(TakuSpace.SECTION))
        }
        topRow.addView(chip)

        val spacer = View(context).apply { layoutParams = LayoutParams(0, 1, 1f) }
        topRow.addView(spacer)

        brandLabel = cardText("CARD", TakuText.EMPHASIS_14, palette.labelsSecondary)
        topRow.addView(brandLabel)
        addView(topRow)

        // Card Number
        numberLabel = cardText("••••  ••••  ••••  ••••", TakuText.EMPHASIS_20, palette.labelsPrimary).apply {
            setPadding(0, style.dp(TakuSpace.SECTION), 0, style.dp(TakuSpace.RELAXED))
        }
        addView(numberLabel)

        // Bottom row: Cardholder + Expiry + CVV
        val bottomRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val holderCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        holderCol.addView(cardText("CARDHOLDER", TakuText.LABEL_12, palette.labelsTertiary))
        holderLabel = cardText("TAKU OWNER", TakuText.LABEL_14, palette.labelsPrimary)
        holderCol.addView(holderLabel)
        bottomRow.addView(holderCol)

        val expCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = style.dp(TakuSpace.STANDARD)
            }
        }
        expCol.addView(cardText("EXPIRES", TakuText.LABEL_12, palette.labelsTertiary))
        expiryLabel = cardText("MM/YY", TakuText.LABEL_14, palette.labelsPrimary)
        expCol.addView(expiryLabel)
        bottomRow.addView(expCol)

        cvvBadge = cardText("CVV •••", TakuText.LABEL_12, palette.accentsBrand).apply {
            background = TakuShapes.fill(context, palette.fillsControlBackground, TakuRadius.SMALL_ELEMENTS)
            setPadding(style.dp(TakuSpace.SMALL), style.dp(TakuSpace.TIGHT), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.TIGHT))
        }
        bottomRow.addView(cvvBadge)
        addView(bottomRow)
    }

    private fun cardText(value: String, textStyle: TakuTextStyle, color: Int): TextView = TextView(context).apply {
        text = value
        TakuTheme.text(this, textStyle, color)
    }

    fun bind(
        brand: String,
        displayNumber: String,
        holder: String,
        expiry: String,
        cvvDisplay: String = "•••",
    ) {
        val normBrand = brand.lowercase(Locale.ROOT)
        brandLabel.text = when (normBrand) {
            "visa" -> "VISA"
            "mastercard" -> "MASTERCARD"
            "amex" -> "AMEX"
            "discover" -> "DISCOVER"
            "unionpay" -> "UNIONPAY"
            "jcb" -> "JCB"
            else -> "TAKU CARD"
        }
        numberLabel.text = displayNumber.ifBlank { "••••  ••••  ••••  ••••" }
        holderLabel.text = holder.ifBlank { "CARDHOLDER" }.uppercase(Locale.ROOT)
        // The holder may be written in Chinese: pick the face for the new text.
        TakuTheme.text(holderLabel, TakuText.LABEL_14, palette.labelsPrimary)
        expiryLabel.text = expiry.ifBlank { "MM/YY" }
        cvvBadge.text = "CVV $cvvDisplay"
    }
}

/** 4-segment Password Strength Meter with live label. */
internal class PasswordStrengthView(
    context: Context,
    private val style: VaultStyle,
) : LinearLayout(context) {
    private val bars = ArrayList<View>(4)
    private val labelText: TextView

    init {
        orientation = LinearLayout.VERTICAL
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (i in 0 until 4) {
            val seg = View(context).apply {
                background = TakuShapes.fill(context, style.colors.separatorsDefault, TakuRadius.MINIMAL)
                layoutParams = LayoutParams(0, style.dp(TakuSpace.TIGHT), 1f).apply {
                    if (i < 3) marginEnd = style.dp(TakuSpace.TIGHT)
                }
            }
            bars.add(seg)
            row.addView(seg)
        }
        addView(row)
        labelText = style.text("Enter a password or tap Generate", TakuText.CAPTION_12_COMPACT, style.colors.labelsSecondary).apply {
            setPadding(0, style.dp(TakuSpace.SMALL), 0, 0)
        }
        addView(labelText)
    }

    fun update(password: String) {
        val st = evaluatePasswordStrength(password)
        val activeColor = when (st.score) {
            1 -> style.colors.accentsRed
            2 -> style.colors.accentsYellow
            3, 4 -> style.colors.accentsGreen
            else -> style.colors.separatorsDefault
        }
        bars.forEachIndexed { idx, view ->
            view.background = TakuShapes.fill(context, if (idx < st.score) activeColor else style.colors.separatorsDefault, TakuRadius.MINIMAL)
        }
        labelText.text = if (st.score == 0) {
            "Enter a password or tap Generate"
        } else {
            "Strength: ${st.label} (${password.length} chars)"
        }
        labelText.setTextColor(if (st.score == 1) style.colors.labelsDestructive else style.colors.labelsSecondary)
    }
}

/**
 * The Vault's sheet (FLAG_SECURE enforced): a floating card near the bottom edge like the design
 * system's bottom sheet, with a scrolling body. App-local because the library's [org.agentos.design.TakuBottomSheet]
 * holds a short list and a Cancel button, while these sheets hold long forms with their own actions.
 */
internal object TakuSheet {
    fun show(
        activity: Activity,
        style: VaultStyle,
        title: String,
        subtitle: String? = null,
        contentBuilder: (Dialog) -> View,
    ): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)
        val colors = style.colors
        val pad = style.dp(TakuSpace.STANDARD)

        val sheet = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = TakuShapes.fill(activity, style.overlaySurface(), TakuRadius.SHEETS)
            setPadding(0, pad, 0, pad)
        }

        // Header Row
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(TakuSpace.RELAXED), 0, pad, style.dp(TakuSpace.REGULAR))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = style.dp(TakuSpace.SMALL)
            }
        }
        titleCol.addView(style.text(title, TakuText.LABEL_18_TALL).apply { isAccessibilityHeading = true })
        if (!subtitle.isNullOrBlank()) {
            titleCol.addView(style.text(subtitle, TakuText.CAPTION_12_COMPACT, colors.labelsSecondary).apply {
                setPadding(0, style.dp(TakuSpace.EXTRA_TIGHT), 0, 0)
            })
        }
        header.addView(titleCol)
        header.addView(TakuIconButton(activity).apply {
            icon = TakuIcon.CLOSE
            hierarchy = TakuButtonHierarchy.SECONDARY
            size = TakuButtonSize.DEFAULT
            contentDescription = "Close"
            setOnClickListener { dialog.dismiss() }
        })
        sheet.addView(header)

        // Scrollable sheet body
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }
        val bodyHolder = FrameLayout(activity).apply {
            setPadding(pad, style.dp(TakuSpace.EXTRA_TIGHT), pad, 0)
            addView(contentBuilder(dialog))
        }
        scroll.addView(bodyHolder)
        sheet.addView(scroll)

        dialog.setContentView(sheet)
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            TakuWindows.scrim(this, TakuBlur.SM)
            setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            val width = minOf(style.dp(TakuSize.SHEET_WIDTH), activity.resources.displayMetrics.widthPixels - 2 * pad)
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            attributes = attributes.apply { y = pad }
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.show()
        return dialog
    }
}
