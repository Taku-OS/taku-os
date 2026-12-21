package org.taku.actionrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/**
 * Right-edge floating **AI Sidekick Quick Action Bar** for Taku Shortcut Engine.
 *
 * Polls authoritative Sidekick state from `taku_broker` (`shortcuts/sidekick/status`):
 * - Docks cleanly to the right edge of the screen with an active indicator dot + sparkle emblem.
 * - Shows shortcuts available for the active foreground app (e.g. Moon+ Reader) as crisp icons.
 * - Surfaces real-time context-aware suggestion cards (e.g. "Save highlighted passage to Taku
 *   Notebook?") when the user highlights text or interacts with an app element.
 */
class SidekickOverlayService : Service() {
    companion object {
        const val ACTION_START = "org.taku.actionrecorder.SIDEKICK_START"
        const val ACTION_STOP = "org.taku.actionrecorder.SIDEKICK_STOP"
        private const val CHANNEL_ID = "taku_ai_sidekick"
        private const val NOTIFICATION_ID = 4108

        @Volatile
        var running: Boolean = false
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private val pollIo = Executors.newSingleThreadExecutor { r -> Thread(r, "taku-sidekick-poll").apply { isDaemon = true } }
    private val actionIo = Executors.newSingleThreadExecutor { r -> Thread(r, "taku-sidekick-act").apply { isDaemon = true } }
    private val pollInFlight = AtomicBoolean(false)
    private lateinit var client: ShortcutClient
    private lateinit var overlayContext: Context
    private lateinit var wm: WindowManager
    private lateinit var style: RecorderStyle

    private var rootRow: LinearLayout? = null
    private var rootParams: WindowManager.LayoutParams? = null
    private var railContainer: LinearLayout? = null
    private var suggestionCard: LinearLayout? = null
    private var feedbackChip: TextView? = null
    private var hideFeedbackRunnable: Runnable? = null

    private var lastRenderSignature: String = ""
    private var lastFeedbackAtMs: Long = 0L
    private var barCollapsedIdle: Boolean = false
    private var executing: Boolean = false
    private var polling: Boolean = false

    private var dragStartRawY = 0f
    private var dragStartParamY = 0
    private var dragMoved = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling) return
            pollSidekick()
            main.postDelayed(this, 450L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        client = ShortcutClient(this)
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        overlayContext = createWindowContext(display, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        wm = overlayContext.getSystemService(WindowManager::class.java)
        style = RecorderStyle(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCleanly()
            return START_NOT_STICKY
        }
        running = true
        startForegroundQuiet()
        ensureOverlayAttached()
        if (!polling) {
            polling = true
            main.removeCallbacks(pollRunnable)
            main.post(pollRunnable)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        polling = false
        running = false
        main.removeCallbacksAndMessages(null)
        removeOverlay()
        pollIo.shutdownNow()
        actionIo.shutdownNow()
        super.onDestroy()
    }

    private fun stopCleanly() {
        polling = false
        running = false
        main.removeCallbacksAndMessages(null)
        removeOverlay()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startForegroundQuiet() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Taku AI Sidekick", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Active while AI Sidekick Quick Action Bar follows along"
                    setShowBadge(false)
                },
            )
        }
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AI Sidekick active")
            .setContentText("Watching app context for quick shortcut suggestions")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    private fun ensureOverlayAttached() {
        if (rootRow != null) return
        val row = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            clipChildren = false
            clipToPadding = false
        }

        val feedback = TextView(overlayContext).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = style.medium
            background = rounded(Color.parseColor("#161618"), 14f, Color.parseColor("#FF5A1F"), 1f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            elevation = dp(6).toFloat()
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
        }
        feedbackChip = feedback

        val card = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.parseColor("#FFFFFF"), 20f, Color.parseColor("#E6E2D8"), 1f)
            elevation = dp(10).toFloat()
            setPadding(dp(14), dp(14), dp(14), dp(14))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(264), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(10)
            }
        }
        suggestionCard = card

        val rail = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(Color.parseColor("#F0161618"), 24f, Color.parseColor("#34343B"), 1f)
            elevation = dp(8).toFloat()
            setPadding(dp(6), dp(10), dp(6), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
        }
        railContainer = rail

        row.addView(feedback)
        row.addView(card)
        row.addView(rail)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = 0
            y = 0
        }

        wm.addView(row, params)
        rootRow = row
        rootParams = params
        renderIdleRail()
    }

    private fun removeOverlay() {
        rootRow?.let { v -> runCatching { wm.removeView(v) } }
        rootRow = null
        rootParams = null
        railContainer = null
        suggestionCard = null
        feedbackChip = null
    }

    private fun pollSidekick() {
        if (!pollInFlight.compareAndSet(false, true)) return
        pollIo.execute {
            try {
                val res = client.sidekickStatus()
                if (res !is ShortcutClient.Result.Ok) return@execute
                val data = res.data
                if (!data.optBoolean("enabled", false)) {
                    main.post { stopCleanly() }
                    return@execute
                }
                main.post { renderState(data) }
            } finally {
                pollInFlight.set(false)
            }
        }
    }

    private fun renderState(data: JSONObject) {
        val matched = data.optJSONArray("matchedShortcuts") ?: JSONArray()
        val suggestion = data.optJSONObject("pendingSuggestion")
        val lastExec = data.optJSONObject("lastExecution")
        val pausedForRec = data.optBoolean("pausedForRecording", false)

        if (lastExec != null) {
            val doneAt = lastExec.optLong("completedAtMs", 0L)
            if (doneAt > lastFeedbackAtMs && doneAt > 0L) {
                lastFeedbackAtMs = doneAt
                val st = lastExec.optString("status")
                val title = lastExec.optString("title", "Shortcut")
                if (st == "succeeded") {
                    showFeedback("✓ $title")
                } else if (st == "failed") {
                    showFeedback("Failed: ${lastExec.optString("error", "error")}")
                }
            }
        }

        val sig = buildString {
            append(pausedForRec).append('|')
            append(data.optString("activePackage")).append('|')
            append(data.optString("activeScreen")).append('|')
            append(matched.toString()).append('|')
            append(suggestion?.optString("suggestionId").orEmpty()).append('|')
            append(executing).append('|')
            append(barCollapsedIdle)
        }
        if (sig == lastRenderSignature) return
        lastRenderSignature = sig

        rootRow?.visibility = if (pausedForRec) View.GONE else View.VISIBLE
        if (pausedForRec) return

        renderRail(data.optString("activeAppLabel"), matched)
        renderSuggestionCard(suggestion)
    }

    private fun renderIdleRail() {
        val rail = railContainer ?: return
        rail.removeAllViews()
        rail.addView(buildSidekickHeaderBadge(compact = true))
    }

    private fun renderRail(appLabel: String, matched: JSONArray) {
        val rail = railContainer ?: return
        rail.removeAllViews()

        if (matched.length() == 0) {
            rail.background = rounded(Color.parseColor("#E0161618"), 20f, Color.parseColor("#34343B"), 1f)
            rail.setPadding(dp(5), dp(10), dp(5), dp(10))
            rail.addView(buildSidekickHeaderBadge(compact = true))
            return
        }

        rail.background = rounded(Color.parseColor("#F2161618"), 24f, Color.parseColor("#383842"), 1f)
        rail.setPadding(dp(6), dp(10), dp(6), dp(10))
        rail.addView(buildSidekickHeaderBadge(compact = false))

        // Hairline divider between active indicator and app shortcut icons
        rail.addView(View(overlayContext).apply {
            setBackgroundColor(Color.parseColor("#2F2F37"))
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(1)).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        })

        val count = minOf(matched.length(), 5)
        for (i in 0 until count) {
            val item = matched.optJSONObject(i) ?: continue
            val shortcutId = item.optString("shortcutId")
            val iconName = item.optString("icon", "sparkles")
            val title = item.optString("title", "Shortcut")
            val shortLabel = item.optString("shortLabel", title.take(10))

            val btnWrap = LinearLayout(overlayContext).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) topMargin = dp(8)
                }
                contentDescription = title
                setOnClickListener {
                    if (executing) return@setOnClickListener
                    executing = true
                    showFeedback("Running $shortLabel…", autoHide = false)
                    actionIo.execute {
                        val res = client.sidekickRun(shortcutId)
                        main.post {
                            executing = false
                            when (res) {
                                is ShortcutClient.Result.Ok -> {
                                    val exec = res.data.optJSONObject("execution")
                                    when (exec?.optString("status")) {
                                        "succeeded" -> showFeedback("✓ $title")
                                        "queued", "running", "stopping" -> showFeedback("Running $shortLabel in background…")
                                        "cancelled" -> showFeedback("Cancelled · $shortLabel")
                                        else -> showFeedback("Failed: ${exec?.optString("error", "error")}")
                                    }
                                }
                                is ShortcutClient.Result.Error -> showFeedback("Error: ${res.code}")
                            }
                            lastRenderSignature = ""
                        }
                    }
                }
            }
            val iconCircle = SidekickGlyphView(overlayContext, iconName, Color.WHITE, Color.parseColor("#25252C")).apply {
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            }
            btnWrap.addView(iconCircle)
            btnWrap.addView(TextView(overlayContext).apply {
                text = shortLabel.take(9)
                setTextColor(Color.parseColor("#D4D2CC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = style.medium
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setPadding(0, dp(3), 0, 0)
            })
            rail.addView(btnWrap)
        }
    }

    private fun buildSidekickHeaderBadge(compact: Boolean): LinearLayout {
        val touchSlop = ViewConfiguration.get(overlayContext).scaledTouchSlop
        val col = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            contentDescription = "AI Sidekick active"
        }
        // Glowing orange active indicator dot
        col.addView(View(overlayContext).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#FF5A1F"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                bottomMargin = dp(5)
            }
        })
        col.addView(SidekickGlyphView(overlayContext, "sparkles", Color.parseColor("#FF5A1F"), Color.parseColor("#2A221F")).apply {
            val sz = if (compact) dp(28) else dp(34)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
        })
        if (!compact) {
            col.addView(TextView(overlayContext).apply {
                text = "SIDEKICK"
                setTextColor(Color.parseColor("#FF8A5C"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f)
                letterSpacing = 0.08f
                typeface = style.medium
                setPadding(0, dp(4), 0, 0)
            })
        }

        // Allow smooth vertical dragging along the right edge; tap opens Shortcuts.
        col.setOnTouchListener { _, ev ->
            val lp = rootParams ?: return@setOnTouchListener false
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawY = ev.rawY
                    dragStartParamY = lp.y
                    dragMoved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.rawY - dragStartRawY
                    if (abs(dy) > touchSlop) dragMoved = true
                    if (dragMoved) {
                        lp.y = (dragStartParamY + dy.roundToInt()).coerceIn(-dp(280), dp(280))
                        rootRow?.let { runCatching { wm.updateViewLayout(it, lp) } }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragMoved) {
                        val open = Intent(this, ActionRecorderActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                        runCatching { startActivity(open) }
                    }
                    true
                }
                else -> false
            }
        }
        return col
    }

    private fun renderSuggestionCard(suggestion: JSONObject?) {
        val card = suggestionCard ?: return
        if (suggestion == null) {
            card.visibility = View.GONE
            card.removeAllViews()
            return
        }
        card.removeAllViews()
        val suggestionId = suggestion.optString("suggestionId")
        val title = suggestion.optString("title", "AI Sidekick")
        val prompt = suggestion.optString("prompt", "Run this shortcut?")
        val confirmLabel = suggestion.optString("confirmLabel", "Confirm")
        val snippet = suggestion.optString("snippet")

        // Header row: Orange Sidekick badge + Dismiss X
        val header = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        header.addView(TextView(overlayContext).apply {
            text = "●  AI SIDEKICK"
            setTextColor(Color.parseColor("#FF5A1F"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            letterSpacing = 0.08f
            typeface = style.medium
            background = rounded(Color.parseColor("#FFF0EA"), 999f, null, 0f)
            setPadding(dp(8), dp(3), dp(8), dp(3))
        })
        header.addView(View(overlayContext).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        header.addView(TextView(overlayContext).apply {
            text = "×"
            setTextColor(Color.parseColor("#67645E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(dp(8), 0, dp(2), 0)
            contentDescription = "Dismiss suggestion"
            setOnClickListener { respondToSuggestion(suggestionId, "dismiss", title) }
        })
        card.addView(header)

        // Question prompt
        card.addView(TextView(overlayContext).apply {
            text = prompt
            setTextColor(Color.parseColor("#18181B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = style.medium
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = if (snippet.isNotEmpty()) dp(8) else dp(12)
            }
        })

        // Highlighted passage / context preview
        if (snippet.isNotEmpty()) {
            val quoteRow = LinearLayout(overlayContext).apply {
                orientation = LinearLayout.HORIZONTAL
                background = rounded(Color.parseColor("#F6F4EE"), 12f, Color.parseColor("#E6E2D8"), 1f)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            }
            quoteRow.addView(View(overlayContext).apply {
                background = rounded(Color.parseColor("#FF5A1F"), 4f, null, 0f)
                layoutParams = LinearLayout.LayoutParams(dp(3), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    marginEnd = dp(8)
                }
            })
            quoteRow.addView(TextView(overlayContext).apply {
                text = "“$snippet”"
                setTextColor(Color.parseColor("#3E3C38"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = style.body
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            card.addView(quoteRow)
        }

        // Actions: Confirm (Taku Orange) + Not now
        val actions = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        actions.addView(TextView(overlayContext).apply {
            text = "Not now"
            setTextColor(Color.parseColor("#67645E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = style.medium
            background = rounded(Color.parseColor("#EFECE4"), 12f, null, 0f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { respondToSuggestion(suggestionId, "dismiss", title) }
        })
        actions.addView(View(overlayContext).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
        actions.addView(TextView(overlayContext).apply {
            text = if (executing) "Saving…" else confirmLabel
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = style.medium
            background = rounded(Color.parseColor("#FF5A1F"), 12f, null, 0f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { respondToSuggestion(suggestionId, "confirm", title) }
        })
        card.addView(actions)
        card.visibility = View.VISIBLE
    }

    private fun respondToSuggestion(suggestionId: String, action: String, title: String) {
        if (executing) return
        executing = true
        if (action == "confirm") {
            showFeedback("Saving…", autoHide = false)
        }
        actionIo.execute {
            val res = client.sidekickRespond(suggestionId, action)
            main.post {
                executing = false
                when (res) {
                    is ShortcutClient.Result.Ok -> {
                        if (action == "confirm") {
                            val exec = res.data.optJSONObject("execution")
                            when (exec?.optString("status")) {
                                "succeeded" -> showFeedback("✓ Saved · $title")
                                "queued", "running", "stopping" -> showFeedback("Running $title in background…")
                                "cancelled" -> showFeedback("Cancelled · $title")
                                else -> showFeedback("Action failed (${exec?.optString("error", "error")})")
                            }
                        }
                        res.data.optJSONObject("status")?.let {
                            lastRenderSignature = ""
                            renderState(it)
                        }
                    }
                    is ShortcutClient.Result.Error -> {
                        if (action == "confirm") showFeedback("Could not complete (${res.code})")
                        lastRenderSignature = ""
                    }
                }
            }
        }
    }

    private fun showFeedback(message: String, autoHide: Boolean = true) {
        val chip = feedbackChip ?: return
        hideFeedbackRunnable?.let { main.removeCallbacks(it) }
        chip.text = message
        chip.visibility = View.VISIBLE
        if (autoHide) {
            val r = Runnable { chip.visibility = View.GONE }
            hideFeedbackRunnable = r
            main.postDelayed(r, 3200L)
        }
    }

    private fun dp(v: Int): Int = style.dp(v)

    private fun rounded(fill: Int, radiusDp: Float, stroke: Int?, strokeWidthDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fill)
            cornerRadius = dp(radiusDp.roundToInt()).toFloat()
            if (stroke != null && strokeWidthDp > 0f) {
                setStroke(dp(strokeWidthDp.roundToInt()).coerceAtLeast(1), stroke)
            }
        }

    /** Clean vector-drawn circular icon badge for Sidekick shortcuts (zero raster assets). */
    private class SidekickGlyphView(
        context: Context,
        private val icon: String,
        private val fgColor: Int,
        private val bgColor: Int,
    ) : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bgColor }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) / 2f
            canvas.drawCircle(cx, cy, r, bgPaint)
            strokePaint.strokeWidth = (r * 0.13f).coerceAtLeast(2f)
            val s = r * 0.48f

            when (icon) {
                "bookmark" -> {
                    val p = Path().apply {
                        moveTo(cx - s * 0.65f, cy - s * 0.85f)
                        lineTo(cx + s * 0.65f, cy - s * 0.85f)
                        lineTo(cx + s * 0.65f, cy + s * 0.85f)
                        lineTo(cx, cy + s * 0.35f)
                        lineTo(cx - s * 0.65f, cy + s * 0.85f)
                        close()
                    }
                    canvas.drawPath(p, strokePaint)
                }
                "note" -> {
                    canvas.drawRoundRect(RectF(cx - s * 0.7f, cy - s * 0.8f, cx + s * 0.7f, cy + s * 0.8f), s * 0.2f, s * 0.2f, strokePaint)
                    canvas.drawLine(cx - s * 0.35f, cy - s * 0.25f, cx + s * 0.35f, cy - s * 0.25f, strokePaint)
                    canvas.drawLine(cx - s * 0.35f, cy + s * 0.15f, cx + s * 0.2f, cy + s * 0.15f, strokePaint)
                }
                "search" -> {
                    canvas.drawCircle(cx - s * 0.15f, cy - s * 0.15f, s * 0.55f, strokePaint)
                    canvas.drawLine(cx + s * 0.25f, cy + s * 0.25f, cx + s * 0.75f, cy + s * 0.75f, strokePaint)
                }
                "copy" -> {
                    canvas.drawRoundRect(RectF(cx - s * 0.2f, cy - s * 0.7f, cx + s * 0.7f, cy + s * 0.35f), s * 0.15f, s * 0.15f, strokePaint)
                    canvas.drawRoundRect(RectF(cx - s * 0.7f, cy - s * 0.25f, cx + s * 0.25f, cy + s * 0.75f), s * 0.15f, s * 0.15f, strokePaint)
                }
                "play" -> {
                    val p = Path().apply {
                        moveTo(cx - s * 0.4f, cy - s * 0.65f)
                        lineTo(cx + s * 0.65f, cy)
                        lineTo(cx - s * 0.4f, cy + s * 0.65f)
                        close()
                    }
                    canvas.drawPath(p, fillPaint)
                }
                "bolt" -> {
                    val p = Path().apply {
                        moveTo(cx + s * 0.1f, cy - s * 0.85f)
                        lineTo(cx - s * 0.55f, cy + s * 0.1f)
                        lineTo(cx, cy + s * 0.1f)
                        lineTo(cx - s * 0.15f, cy + s * 0.85f)
                        lineTo(cx + s * 0.55f, cy - s * 0.1f)
                        lineTo(cx, cy - s * 0.1f)
                        close()
                    }
                    canvas.drawPath(p, fillPaint)
                }
                else -> {
                    // 4-point Taku sparkle star
                    val p = Path().apply {
                        moveTo(cx, cy - s * 0.9f)
                        quadTo(cx + s * 0.14f, cy - s * 0.14f, cx + s * 0.9f, cy)
                        quadTo(cx + s * 0.14f, cy + s * 0.14f, cx, cy + s * 0.9f)
                        quadTo(cx - s * 0.14f, cy + s * 0.14f, cx - s * 0.9f, cy)
                        quadTo(cx - s * 0.14f, cy - s * 0.14f, cx, cy - s * 0.9f)
                        close()
                    }
                    canvas.drawPath(p, fillPaint)
                }
            }
        }
    }
}
