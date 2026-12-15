package org.taku.vault

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

/** Custom tactile Taku OS toggle switch (matte ink off, Signal Orange on). */
internal class TakuSwitchView(
    context: Context,
    private val style: VaultStyle,
    initialChecked: Boolean,
    private val onToggle: (Boolean) -> Unit,
) : View(context) {
    private var checked: Boolean = initialChecked
    private var thumbProgress: Float = if (initialChecked) 1f else 0f
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val trackRect = RectF()
    private var animator: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
        setOnClickListener {
            setChecked(!checked, animate = true)
            onToggle(checked)
        }
    }

    fun setChecked(value: Boolean, animate: Boolean = false) {
        if (checked == value) return
        checked = value
        animator?.cancel()
        val target = if (checked) 1f else 0f
        if (animate) {
            animator = ValueAnimator.ofFloat(thumbProgress, target).apply {
                duration = 180L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    thumbProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            thumbProgress = target
            invalidate()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(style.dp(48), style.dp(28))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f
        trackRect.set(0f, 0f, w, h)
        trackPaint.color = blendColor(Color.parseColor("#D4D4DA"), style.accent, thumbProgress)
        canvas.drawRoundRect(trackRect, r, r, trackPaint)
        val pad = style.dp(3).toFloat()
        val thumbR = (h - pad * 2f) / 2f
        val minCx = pad + thumbR
        val maxCx = w - pad - thumbR
        val cx = minCx + (maxCx - minCx) * thumbProgress
        canvas.drawCircle(cx, h / 2f, thumbR, thumbPaint)
    }

    private fun blendColor(c1: Int, c2: Int, ratio: Float): Int {
        val inv = 1f - ratio
        val r = (Color.red(c1) * inv + Color.red(c2) * ratio).toInt()
        val g = (Color.green(c1) * inv + Color.green(c2) * ratio).toInt()
        val b = (Color.blue(c1) * inv + Color.blue(c2) * ratio).toInt()
        return Color.rgb(r, g, b)
    }
}

/** Tactile physical credit-card preview widget (updates live in Editor & reveals in Detail). */
internal class TakuCardVisualView(
    context: Context,
    private val style: VaultStyle,
) : LinearLayout(context) {
    private val brandLabel: TextView
    private val numberLabel: TextView
    private val holderLabel: TextView
    private val expiryLabel: TextView
    private val cvvBadge: TextView
    private val bgDrawable: GradientDrawable

    init {
        orientation = LinearLayout.VERTICAL
        setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        bgDrawable = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.parseColor("#232327"), Color.parseColor("#141416")),
        ).apply {
            cornerRadius = style.dp(20).toFloat()
            setStroke(style.dp(1).coerceAtLeast(1), Color.parseColor("#34343B"))
        }
        background = bgDrawable
        setPadding(style.dp(20), style.dp(18), style.dp(20), style.dp(18))

        // Top row: EMV metallic chip + Brand wordmark
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chip = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#E6D19C"), Color.parseColor("#B89852")),
            ).apply { cornerRadius = style.dp(5).toFloat() }
            layoutParams = LayoutParams(style.dp(34), style.dp(24))
        }
        topRow.addView(chip)

        val spacer = View(context).apply { layoutParams = LayoutParams(0, 1, 1f) }
        topRow.addView(spacer)

        brandLabel = TextView(context).apply {
            text = "CARD"
            setTextColor(Color.parseColor("#FFF3EFE4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = style.headingFont
            letterSpacing = 0.14f
        }
        topRow.addView(brandLabel)
        addView(topRow)

        // Card Number
        numberLabel = TextView(context).apply {
            text = "••••  ••••  ••••  ••••"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19.5f)
            typeface = style.headingFont
            letterSpacing = 0.08f
            setPadding(0, style.dp(22), 0, style.dp(20))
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
        holderCol.addView(TextView(context).apply {
            text = "CARDHOLDER"
            setTextColor(Color.parseColor("#8A8A96"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            letterSpacing = 0.1f
        })
        holderLabel = TextView(context).apply {
            text = "TAKU OWNER"
            setTextColor(Color.parseColor("#F4F4F6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = style.mediumFont
        }
        holderCol.addView(holderLabel)
        bottomRow.addView(holderCol)

        val expCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = style.dp(16)
            }
        }
        expCol.addView(TextView(context).apply {
            text = "EXPIRES"
            setTextColor(Color.parseColor("#8A8A96"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            letterSpacing = 0.1f
        })
        expiryLabel = TextView(context).apply {
            text = "MM/YY"
            setTextColor(Color.parseColor("#F4F4F6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = style.mediumFont
        }
        expCol.addView(expiryLabel)
        bottomRow.addView(expCol)

        cvvBadge = TextView(context).apply {
            text = "CVV •••"
            setTextColor(Color.parseColor("#FFF0EA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = style.mediumFont
            background = style.rounded(Color.parseColor("#33FF5A1F"), 8f, Color.parseColor("#66FF5A1F"), 1f)
            setPadding(style.dp(8), style.dp(4), style.dp(8), style.dp(4))
        }
        bottomRow.addView(cvvBadge)
        addView(bottomRow)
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
        val colors = when (normBrand) {
            "visa" -> intArrayOf(Color.parseColor("#1D263B"), Color.parseColor("#11141C"))
            "mastercard" -> intArrayOf(Color.parseColor("#2A1D1B"), Color.parseColor("#141416"))
            "amex" -> intArrayOf(Color.parseColor("#18302E"), Color.parseColor("#101918"))
            else -> intArrayOf(Color.parseColor("#232327"), Color.parseColor("#141416"))
        }
        bgDrawable.colors = colors
        numberLabel.text = displayNumber.ifBlank { "••••  ••••  ••••  ••••" }
        holderLabel.text = holder.ifBlank { "CARDHOLDER" }.uppercase(Locale.ROOT)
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
                background = style.rounded(style.chipBg, 4f)
                layoutParams = LayoutParams(0, style.dp(5), 1f).apply {
                    if (i < 3) marginEnd = style.dp(5)
                }
            }
            bars.add(seg)
            row.addView(seg)
        }
        addView(row)
        labelText = TextView(context).apply {
            text = "Enter a password or tap Generate"
            setTextColor(style.muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = style.bodyFont
            setPadding(0, style.dp(4), 0, 0)
        }
        addView(labelText)
    }

    fun update(password: String) {
        val st = evaluatePasswordStrength(password)
        val activeColor = when (st.score) {
            1 -> style.danger
            2 -> style.warn
            3 -> style.success
            4 -> Color.parseColor("#0F6B3A")
            else -> style.chipBg
        }
        bars.forEachIndexed { idx, view ->
            view.background = style.rounded(if (idx < st.score) activeColor else style.chipBg, 4f)
        }
        labelText.text = if (st.score == 0) {
            "Enter a password or tap Generate"
        } else {
            "Strength: ${st.label} (${password.length} chars)"
        }
        labelText.setTextColor(if (st.score == 0) style.muted else activeColor)
    }
}

/** Smooth tactile Taku Bottom-Sheet Modal Dialog (FLAG_SECURE enforced). */
internal object TakuSheet {
    fun show(
        activity: Activity,
        style: VaultStyle,
        title: String,
        subtitle: String? = null,
        headerAction: View? = null,
        contentBuilder: (Dialog) -> View,
    ): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val sheet = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(style.wall)
                val r = style.dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(0, style.dp(10), 0, style.dp(20))
        }

        // Tactile grab pill
        val handle = View(activity).apply {
            background = style.rounded(Color.parseColor("#C9C9D2"), 999f)
            layoutParams = LinearLayout.LayoutParams(style.dp(40), style.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = style.dp(12)
            }
        }
        sheet.addView(handle)

        // Header Row
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(20), 0, style.dp(20), style.dp(12))
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = title
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = style.headingFont
        })
        if (!subtitle.isNullOrBlank()) {
            titleCol.addView(TextView(activity).apply {
                text = subtitle
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = style.bodyFont
                setPadding(0, style.dp(2), 0, 0)
            })
        }
        header.addView(titleCol)
        if (headerAction != null) {
            header.addView(headerAction)
        } else {
            header.addView(style.pill("✕", style.chipBg, style.ink, textSizeSp = 13f, padH = 11, padV = 6).apply {
                setOnClickListener { dialog.dismiss() }
            })
        }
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
            setPadding(style.dp(20), style.dp(2), style.dp(20), style.dp(12))
            addView(contentBuilder(dialog))
        }
        scroll.addView(bodyHolder)
        sheet.addView(scroll)

        dialog.setContentView(sheet)
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            setDimAmount(0.45f)
        }
        dialog.show()
        return dialog
    }
}
