package org.taku.ai

import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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

/** Custom tactile Taku OS toggle switch (zero stock Android Switch). */
internal class TakuSwitchView(
    context: Context,
    private val style: TakuAiStyle,
) : View(context) {
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private var checked = false
    private var fraction = 0f
    private var animator: ValueAnimator? = null
    var onCheckedChanged: ((Boolean) -> Unit)? = null

    init {
        isClickable = true
        setOnClickListener {
            if (!isEnabled) return@setOnClickListener
            setChecked(!checked, animate = true)
            onCheckedChanged?.invoke(checked)
        }
    }

    fun setChecked(value: Boolean, animate: Boolean = false) {
        if (checked == value && !animate) {
            fraction = if (value) 1f else 0f
            invalidate()
            return
        }
        checked = value
        animator?.cancel()
        if (!animate) {
            fraction = if (value) 1f else 0f
            invalidate()
            return
        }
        val target = if (value) 1f else 0f
        animator = ValueAnimator.ofFloat(fraction, target).apply {
            duration = 170L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                fraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(style.dp(46), style.dp(27))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f
        val offColor = Color.parseColor("#D4D4DC")
        trackPaint.color = blendColor(offColor, style.accent, fraction)
        trackPaint.alpha = if (isEnabled) 255 else 120
        canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)

        val pad = style.dp(3).toFloat()
        val thumbR = (h - pad * 2f) / 2f
        val cx = pad + thumbR + (w - (pad + thumbR) * 2f) * fraction
        canvas.drawCircle(cx, h / 2f, thumbR, thumbPaint)
    }

    private fun blendColor(from: Int, to: Int, ratio: Float): Int {
        val inv = 1f - ratio
        val r = (Color.red(from) * inv + Color.red(to) * ratio).toInt()
        val g = (Color.green(from) * inv + Color.green(to) * ratio).toInt()
        val b = (Color.blue(from) * inv + Color.blue(to) * ratio).toInt()
        return Color.rgb(r, g, b)
    }
}

/** Tactile bottom-sheet dialog matching Taku OS design language (replaces AlertDialog). */
internal class TakuSheet(
    context: Context,
    private val style: TakuAiStyle,
    title: String,
    subtitle: String? = null,
    secure: Boolean = false,
) : Dialog(context) {
    val body: LinearLayout

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#55000000"))
            setOnClickListener { dismiss() }
        }
        val sheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(style.card)
                val r = style.dp(24).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(style.dp(20), style.dp(12), style.dp(20), style.dp(24))
            setOnClickListener { /* consume backdrop taps */ }
        }
        val handle = View(context).apply {
            background = style.rounded(Color.parseColor("#D5D5DC"), 999f)
            layoutParams = LinearLayout.LayoutParams(style.dp(40), style.dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = style.dp(14)
            }
        }
        sheet.addView(handle)

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = style.dp(if (subtitle != null) 4 else 14)
            }
        }
        headerRow.addView(TextView(context).apply {
            text = title
            setTextColor(style.ink)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = style.headingFont
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        headerRow.addView(style.pill("Close", style.chipBg, style.muted, textSizeSp = 12f, padH = 11, padV = 5).apply {
            setOnClickListener { dismiss() }
        })
        sheet.addView(headerRow)

        if (!subtitle.isNullOrEmpty()) {
            sheet.addView(TextView(context).apply {
                text = subtitle
                setTextColor(style.muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = style.bodyFont
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = style.dp(14)
                }
            })
        }

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        scroll.addView(body)
        sheet.addView(scroll)

        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        root.addView(sheet, lp)
        setContentView(root)
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            if (secure) addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
}

internal object TakuAiLabels {
    val FEATURE_SCENES: List<Pair<String, String>> = listOf(
        "assistant" to "Main assistant",
        "ime.vision" to "Keyboard vision",
        "screen" to "Screen vision",
        "memory.text" to "Memory",
        "jev" to "Jev decision",
        "org.agentos.assistant.text" to "App text",
    )

    fun sceneTitle(scene: String): String =
        FEATURE_SCENES.firstOrNull { it.first == scene }?.second ?: scene

    fun groupDisplayName(group: AiGroup): String {
        return when (group.id) {
            "default-text" -> "Default text"
            "default-vision" -> "Default vision"
            "default-jev" -> "Default decision"
            "default-assistant" -> "Default assistant"
            else -> {
                val n = group.name.trim()
                if (n.isEmpty() || n == group.id || n.contains("/") || n.startsWith("route-") || n.startsWith("route/")) {
                    "Custom model group"
                } else n
            }
        }
    }

    fun modelDisplayName(id: String, models: List<AiModel>): String {
        val exact = models.firstOrNull { it.id == id }?.name
        if (!exact.isNullOrBlank() && exact != id && !exact.contains("/")) return exact
        val tail = id.substringAfterLast('/')
        if (tail.isEmpty() || tail.equals("local", true) || tail.equals("model", true)) return id
        return tail.replace(Regex("[-_]+"), " ")
            .split(' ')
            .joinToString(" ") { w ->
                if (w.equals("gpt", true)) "GPT"
                else w.replaceFirstChar { it.uppercaseChar() }
            }
    }

    fun compatibleGroup(scene: String, group: AiGroup, models: List<AiModel>): Boolean {
        val m = models.firstOrNull { it.id == "group/${group.id}" } ?: return false
        val isDecision = m.kind == "decision"
        return when (scene) {
            "jev" -> isDecision && m.textInput
            "memory.text" -> m.textInput
            else -> !isDecision && if (scene == "ime.vision" || scene == "screen") m.imageInput else m.textInput
        }
    }

    fun compatibleModel(scene: String, model: AiModel): Boolean {
        if (model.id.startsWith("group/")) return false
        val isDecision = model.kind == "decision"
        return when (scene) {
            "jev" -> isDecision && model.textInput
            "memory.text" -> model.textInput
            else -> !isDecision && if (scene == "ime.vision" || scene == "screen") model.imageInput else model.textInput
        }
    }

    fun consumerName(consumer: String): String = when (consumer) {
        "ime" -> "Input method"
        "memory" -> "Memory"
        "agent-ui" -> "Agent UI cards"
        "org.agentos.audio" -> "Voice translation"
        "org.agentos.notebook" -> "Notebook"
        "org.taku.surf", "org.agentos.surf" -> "Taku Surf"
        "org.agentos.vault" -> "Taku Vault"
        else -> consumer
    }

    fun formatLimitMetrics(metrics: List<LimitMetric>): List<Pair<String, String>> {
        val byKey = LinkedHashMap<String, String>()
        for (m in metrics) {
            if (m.key.isNotEmpty() && m.value.isNotEmpty()) byKey[m.key] = m.value
        }
        val out = ArrayList<Pair<String, String>>()
        byKey["rateLimits.planType"]?.let { plan ->
            out.add("Plan" to plan.replaceFirstChar { it.uppercaseChar() })
        }
        byKey["rateLimits.primary.usedPercent"]?.let { used ->
            out.add("Current window" to used)
        }
        byKey["rateLimits.primary.resetsAt"]?.let { resets ->
            out.add("Resets" to resets)
        }
        byKey["rateLimits.secondary.usedPercent"]?.let { used ->
            out.add("Secondary window" to used)
        }
        byKey["rateLimits.credits.balance"]?.takeIf { it != "0" }?.let { bal ->
            out.add("Extra credits" to bal)
        }
        if (out.isEmpty()) {
            // Fallback for non-Codex metrics: show at most 6 clean entries without raw dotted prefixes.
            metrics.filter { !it.key.startsWith("rateLimitsByLimitId.") }.take(6).forEach { m ->
                val clean = (m.label.ifEmpty { m.key }).substringAfterLast('.')
                    .replace(Regex("([a-z])([A-Z])"), "$1 $2")
                    .replaceFirstChar { it.uppercaseChar() }
                out.add(clean to m.value)
            }
        }
        return out
    }

    fun friendlyError(code: String): String = when (code) {
        "INVALID_ARGUMENT" -> "Check the settings and try again."
        "INVALID_CONNECTION" -> "Choose an available connection and model."
        "APP_NOT_FOUND" -> "This app is no longer registered for System AI."
        "FEATURE_UNAVAILABLE" -> "Install or enable that Taku app first."
        "ASSISTANT_MODE_NOT_MAGPIE" -> "Switch the main assistant to a Magpie model first."
        "SETTINGS_CHANGED" -> "Settings changed elsewhere. Refreshed."
        "INVALID_CREDENTIAL" -> "Invalid API key or credential format."
        "SECRET_EMPTY" -> "Please enter a non-empty secret."
        "TASKS_RUNNING" -> "Wait for running agent tasks to finish first."
        "ERR_INVALID_CREDENTIALS" -> "Email or password is incorrect."
        "ERR_TRANSIENT_OFFLINE" -> "Network offline. Try again shortly."
        "ERR_USER_LOCKED" -> "Unlock the device to access account credentials."
        "BROWSER_UNAVAILABLE" -> "No browser available to complete sign-in."
        "MAGPIE_MANAGEMENT_UNAVAILABLE" -> "Magpie console is currently unavailable."
        "INVALID_PERMISSION_MODE" -> "Unsupported permission mode. Choose Deny, Manual, Auto, or YOLO."
        "RUNTIME_NOT_FOUND" -> "That agent runtime profile was not found."
        "RUNTIME_DOWNLOAD_FAILED" -> "Download interrupted. Check the network and retry."
        "RUNTIME_INVALID_MANIFEST", "RUNTIME_DOWNLOAD_UNAVAILABLE" -> "Download unavailable on this system image."
        "RUNTIME_STORAGE_ERROR" -> "Check free space and retry."
        "RUNTIME_INTEGRITY_FAILED" -> "File verification failed. Retry the download."
        "RUNTIME_DOWNLOAD_BUSY" -> "Another download is in progress."
        "RUNTIME_ACTIVE" -> "Switch to another runtime before removing this download."
        "RUNTIME_COST_CHANGED" -> "The download needs more data than shown. Review the new size to continue."
        "RUNTIME_ADDRESS_REFUSED" -> "The download server resolved to a blocked address. Check the network or DNS and retry."
        "RUNTIME_UNAVAILABLE" -> "The runtime service did not respond. Retry, or choose another runtime."
        "RUNTIME_NOT_INSTALLED" -> "Runtime binary or bridge endpoint is not installed/configured yet."
        "INVALID_RUNTIME_CONFIG" -> "Invalid runtime settings. Use loopback (127.0.0.1:port) or tls:// with SPKI pin."
        "UNSUPPORTED_RUNTIME_CAPABILITY" -> "The active runtime does not support that capability."
        else -> code
    }
}
