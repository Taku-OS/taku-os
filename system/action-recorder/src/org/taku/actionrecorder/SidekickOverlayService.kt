package org.taku.actionrecorder

import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/**
 * The **AI Sidekick** overlay for the Taku Shortcut Engine, following the "Long Press" design
 * (Figma 1064:1026).
 *
 * Broker status supplies the context, ordered actions and physical edge. The island is reserved
 * for feedback and suggestions, never a second screenshot menu.
 *
 * Every action goes through the same Broker methods agents use (`shortcuts/sidekick/quickAction`,
 * `run` and `respond`).
 */
class SidekickOverlayService : Service() {
    companion object {
        const val ACTION_START = "org.taku.actionrecorder.SIDEKICK_START"
        const val ACTION_STOP = "org.taku.actionrecorder.SIDEKICK_STOP"
        private const val CHANNEL_ID = "taku_ai_sidekick"
        private const val NOTIFICATION_ID = 4108
        private const val POLL_MS = 450L
        private const val MANUAL_IDLE_MS = 15_000L
        private const val FEEDBACK_MS = 3_200L
        private const val SAVED_MS = 5_000L
        private const val FAILURE_MS = 8_000L
        private const val TRANSLATION_MS = 60_000L
        private const val MAX_SHORTCUTS = 5
        /** Figma places the resting rail 159dp down a 917dp screen. */
        private const val RAIL_TOP_FRACTION = 159f / 917f
        private const val KEY_QUICK = "quick:"
        private const val KEY_SHORTCUT = "shortcut:"
        private val NOTEBOOK = ComponentName("org.agentos.notebook", "org.agentos.notebook.NotebookLauncher")

        @Volatile
        var running: Boolean = false
            private set
    }

    private enum class IslandKind { NONE, SUGGESTION, TRANSIENT }

    private val main = Handler(Looper.getMainLooper())
    private val pollIo = Executors.newSingleThreadExecutor { r -> Thread(r, "taku-sidekick-poll").apply { isDaemon = true } }
    private val actionIo = Executors.newSingleThreadExecutor { r -> Thread(r, "taku-sidekick-act").apply { isDaemon = true } }
    private val pollInFlight = AtomicBoolean(false)
    private lateinit var client: ShortcutClient
    private lateinit var overlayContext: Context
    private lateinit var wm: WindowManager
    private lateinit var style: RecorderStyle

    private var glow: SidekickGlowView? = null
    private var glowEnabled = false
    private var hint: SidekickPressHint? = null
    private var rail: SidekickRail? = null
    private var island: SidekickIsland? = null
    private var decoration: FrameLayout? = null
    private var railParams: WindowManager.LayoutParams? = null

    private var railActions: List<RailAction> = emptyList()
    private var selection: JSONObject? = null
    /** The visible selection was saved: Save shows the confirmation again instead of a second card. */
    private var selectionSaved = false
    private var savedId: String? = null
    private var edge = Gravity.RIGHT
    @Volatile private var actionGeneration = 0
    private var pollFailed = false
    private var railTop: Int? = null
    private var lastRenderSignature = ""
    private var lastFeedbackAtMs = 0L
    private var executing = false
    @Volatile private var polling = false
    private var islandKind = IslandKind.NONE
    private var islandSuggestionId = ""
    private var dismissedId: String? = null
    private val manualTimeout = Runnable { dismissManual() }
    private var resultId: String? = null
    private val hideIslandRunnable = Runnable { finishIsland() }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!polling) return
            pollSidekick()
            main.postDelayed(this, POLL_MS)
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
                NotificationChannel(CHANNEL_ID, getString(R.string.sidekick_channel), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                },
            )
        }
        // The rail no longer has a badge to open Shortcuts; the notification does.
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, ActionRecorderActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.sidekick_notification_title))
            .setContentText(getString(R.string.sidekick_notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    // ---- Windows ----

    private fun overlayParams(width: Int, height: Int, touchable: Boolean, gravity: Int, title: String) =
        WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
            PixelFormat.TRANSLUCENT,
        ).apply {
            this.gravity = gravity
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            this.title = title
            // Keep decorations subject to the same overlay restrictions as the rail. A single
            // non-touchable layer at the platform opacity limit lets touches reach the app.
            if (!touchable) alpha = getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch
        }

    /** Added bottom to top: glow, press hint (behind the rail), rail, island. */
    private fun ensureOverlayAttached() {
        if (rail != null) return
        val glowView = SidekickGlowView(overlayContext).apply { visibility = View.GONE }
        val hintView = SidekickPressHint(overlayContext, style)
        val backdrop = FrameLayout(overlayContext).apply {
            visibility = View.GONE
            addView(glowView)
            addView(hintView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or edge))
        }
        val railView = SidekickRail(overlayContext, object : SidekickRail.Listener {
            override fun onPressedChanged(index: Int) {
                hint?.show(index, railActions.getOrNull(index)?.label.orEmpty())
                updateDecorationVisibility()
                if (index >= 0) main.removeCallbacks(manualTimeout) else resetManualTimeout()
            }

            override fun onActivate(index: Int) {
                railActions.getOrNull(index)?.let { activate(it) }
            }

            override fun onDrag(dy: Int) {
                resetManualTimeout()
                moveRail(dy)
            }

            override fun onDismiss(outside: Boolean) {
                // An island chip is also outside the rail. Let it receive the tap.
                if (!outside || islandKind == IslandKind.NONE) dismissManual()
            }
        }).apply { visibility = View.GONE }
        val islandView = SidekickIsland(overlayContext, style).apply { visibility = View.GONE }

        val top = Gravity.TOP or edge
        val glowLp = overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, false, Gravity.TOP or Gravity.START, "Taku Sidekick Glow")
        val railLp = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, true, top, "Taku Sidekick Rail")
        val islandLp = overlayParams(islandWidth(), WindowManager.LayoutParams.WRAP_CONTENT, true, Gravity.TOP or Gravity.CENTER_HORIZONTAL, "Taku Sidekick Island").apply {
            y = dp(SidekickIsland.TOP)
        }
        runCatching {
            listOf(backdrop, railView, islandView).forEach { it.excludeSidekickFromCapture() }
            wm.addView(backdrop, glowLp)
            wm.addView(railView, railLp)
            wm.addView(islandView, islandLp)
        }.onFailure {
            android.widget.Toast.makeText(this, R.string.sidekick_unavailable, android.widget.Toast.LENGTH_SHORT).show()
            listOf(backdrop, railView, islandView).forEach { v -> runCatching { wm.removeView(v) } }
            return
        }
        glow = glowView
        hint = hintView
        rail = railView
        island = islandView
        decoration = backdrop
        railParams = railLp
    }

    private fun removeOverlay() {
        listOf(island, rail, decoration).forEach { v -> v?.let { runCatching { wm.removeView(it) } } }
        glow = null
        glowEnabled = false
        hint = null
        rail = null
        island = null
        decoration = null
        resultId = null
        railParams = null
        railActions = emptyList()
        islandKind = IslandKind.NONE
        islandSuggestionId = ""
        lastRenderSignature = ""
    }

    private fun screenHeight(): Int = wm.currentWindowMetrics.bounds.height()

    private fun islandWidth(): Int =
        minOf(dp(SidekickIsland.WIDTH), wm.currentWindowMetrics.bounds.width() - dp(16))

    private fun systemBars() = wm.currentWindowMetrics.windowInsets.getInsets(WindowInsets.Type.systemBars())

    /** Places the rail (and the label frame 24dp above it), keeping it between the system bars. */
    private fun placeRail(requestedTop: Int) {
        val railLp = railParams ?: return
        val windowHeight = dp(RailGeometry.pressedHeight(railActions.size))
        val bars = systemBars()
        val top = requestedTop.coerceIn(bars.top, maxOf(bars.top, screenHeight() - bars.bottom - windowHeight))
        railTop = top
        railLp.y = top
        rail?.let { runCatching { wm.updateViewLayout(it, railLp) } }
        hint?.let {
            it.layoutParams = (it.layoutParams as FrameLayout.LayoutParams).apply {
                gravity = Gravity.TOP or edge
                topMargin = top - dp(SidekickPressHint.OUTSET)
            }
        }
    }

    private fun moveRail(dy: Int) = placeRail((railTop ?: 0) + dy)

    // ---- State ----

    private fun pollSidekick() {
        if (!pollInFlight.compareAndSet(false, true)) return
        pollIo.execute {
            try {
                val res = client.sidekickStatus()
                if (res !is ShortcutClient.Result.Ok) {
                    main.post {
                        if (!polling) return@post
                        if (selection != null && !pollFailed && res is ShortcutClient.Result.Error &&
                            res.code !in setOf("USER_LOCKED", "USER_UNAVAILABLE", "ANDROID_USER_CHANGED")) {
                            showTransient(failureMessage(res), emptyList(), FAILURE_MS)
                        } else if (!pollFailed) hideIsland()
                        actionGeneration++
                        executing = false
                        pollFailed = true
                        selection = null
                        showRail(emptyList(), false)
                        lastRenderSignature = ""
                    }
                    return@execute
                }
                val data = res.data
                if (!data.optBoolean("enabled", false)) {
                    main.post { stopCleanly() }
                    return@execute
                }
                main.post { if (polling) { pollFailed = false; renderState(data) } }
            } finally {
                pollInFlight.set(false)
            }
        }
    }

    private fun renderState(data: JSONObject) {
        val hidden = data.optBoolean("pausedForRecording") || data.optBoolean("suppressed") ||
            data.optBoolean("capturePending")
        data.optJSONObject("lastExecution")?.let(::announceExecution)

        val nextSelection = data.optJSONObject("selection")
        // A poll started before navigation/dismissal may still contain the old rail.
        if (dismissedId != null && nextSelection?.optString("selectionId") == dismissedId) return
        val nextMatched = data.optJSONArray("matchedShortcuts") ?: JSONArray()
        val suggestion = data.optJSONObject("pendingSuggestion")
        val saved = savedId?.takeIf { it == nextSelection?.optString("selectionId") } ?: savedSelectionId(data.optJSONObject("lastQuickAction"))
        val buttons = data.optJSONArray("actions") ?: JSONArray()
        val nextEdge = if (data.optString("position") == "left") Gravity.LEFT else Gravity.RIGHT
        val sig = buildString {
            append(hidden).append('|')
            append(nextSelection?.optString("selectionId").orEmpty()).append('|')
            append(saved).append('|').append(nextEdge).append('|').append(buttons).append('|')
            append(nextMatched.toString()).append('|')
            append(suggestion?.optString("suggestionId").orEmpty()).append('|')
            append(executing).append('|')
            append(islandKind)
        }
        if (sig == lastRenderSignature) return
        lastRenderSignature = sig

        if (hidden || (nextSelection == null && selection?.optString("scene") == "manual")) {
            actionGeneration++
            executing = false
            selection = null
            showRail(emptyList(), glowing = false)
            hideIsland()
            return
        }
        if (nextSelection != null && nextSelection.optString("selectionId") != selection?.optString("selectionId")) {
            actionGeneration++
            rail?.cancelPress()
            executing = false
            hideIsland()
        }
        if (edge != nextEdge) {
            edge = nextEdge
            val left = edge == Gravity.LEFT
            rail?.mirror(left)
            hint?.mirror(left)
            glow?.scaleX = if (left) -1f else 1f
            railParams?.gravity = Gravity.TOP or edge
            railTop = null
        }
        selection = nextSelection
        selectionSaved = nextSelection != null && saved == nextSelection.optString("selectionId")
        val actions = when {
            nextSelection != null -> (0 until buttons.length()).map { index ->
                val button = buttons.getJSONObject(index)
                val id = button.getString("id")
                val label = button.getString(if (Locale.getDefault().language == "zh") "labelZh" else "label")
                val icon = if (id == "save" && selectionSaved) drawable(R.drawable.ic_sidekick_saved)
                    else shortcutIcon(button.getString("icon"))
                RailAction(KEY_QUICK + id, label, icon)
            }
            else -> (0 until minOf(nextMatched.length(), MAX_SHORTCUTS)).mapNotNull { i ->
                val item = nextMatched.optJSONObject(i) ?: return@mapNotNull null
                val title = item.optString("title", "Shortcut")
                RailAction(
                    KEY_SHORTCUT + item.optString("shortcutId"),
                    item.optString("shortLabel").ifEmpty { title },
                    shortcutIcon(item.optString("icon", "sparkles")),
                )
            }
        }
        showRail(actions, glowing = nextSelection != null || executing)
        renderSuggestion(suggestion?.takeIf {
            nextSelection == null || (nextSelection.optString("scene") == "selection" &&
                nextSelection.optString("selectionId") == it.optString("selectionId"))
        })
    }

    /** The selection id the last successful Save stored, so its icon turns orange. */
    private fun savedSelectionId(last: JSONObject?): String? =
        last?.takeIf { it.optString("action") == "save" && it.optString("status") == "succeeded" }
            ?.optString("selectionId")?.takeIf { it.isNotEmpty() && it != "null" }

    private fun resetManualTimeout() {
        main.removeCallbacks(manualTimeout)
        if (selection?.optString("scene") == "manual" && !executing && islandKind == IslandKind.NONE) {
            main.postDelayed(manualTimeout, MANUAL_IDLE_MS)
        }
    }

    private fun dismissManual() {
        val current = selection?.takeIf { it.optString("scene") == "manual" } ?: return
        dismissContext(current.getString("selectionId"))
    }

    private fun dismissContext(id: String) {
        hideContext(id)
        pollIo.execute {
            val result = client.dismissSidekick(id)
            main.post {
                if (!polling) return@post
                if (result is ShortcutClient.Result.Error && dismissedId == id && selection == null) {
                    dismissedId = null
                    showTransient(failureMessage(result), emptyList(), FAILURE_MS)
                }
                pollSidekick()
            }
        }
    }

    private fun hideContext(id: String) {
        dismissedId = id
        actionGeneration++
        executing = false
        selection = null
        showRail(emptyList(), glowing = false)
        hideIsland()
        lastRenderSignature = ""
    }

    private fun showRail(actions: List<RailAction>, glowing: Boolean) {
        val railView = rail ?: return
        if (actions.map { it.key } != railActions.map { it.key }) railView.cancelPress()
        val shapeChanged = actions.size != railActions.size
        railActions = actions
        railView.setActions(actions)
        hint?.setActionCount(actions.size)
        val visible = actions.isNotEmpty()
        val manual = visible && selection?.optString("scene") == "manual"
        resetManualTimeout()
        // Only an explicitly summoned rail takes Back. Outside touches pass to the app.
        railParams?.let { lp ->
            val old = lp.flags
            val outside = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            val noFocus = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            lp.flags = if (manual) (old and noFocus.inv()) or outside else (old and outside.inv()) or noFocus
            if (lp.flags != old) {
                railView.handleBack(manual)
                wm.updateViewLayout(railView, lp)
            }
        }
        railView.visibility = if (visible) View.VISIBLE else View.GONE
        // The hint shows itself only while an action is pressed.
        if (!visible) {
            hint?.show(-1, "")
            updateDecorationVisibility()
        }
        if (visible && (shapeChanged || railTop == null)) {
            val windowHeight = dp(RailGeometry.pressedHeight(actions.size))
            val restingOffset = (windowHeight - dp(RailGeometry.restingHeight(actions.size))) / 2
            val defaultTop = (screenHeight() * RAIL_TOP_FRACTION).roundToInt() - restingOffset
            placeRail(railTop ?: defaultTop)
        }
        setGlow(glowing)
    }

    private fun updateDecorationVisibility() {
        val visible = glow?.visibility == View.VISIBLE || hint?.visibility == View.VISIBLE
        decoration?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun setGlow(on: Boolean) {
        val view = glow ?: return
        // A replacement screenshot can arrive while the previous glow is still fading out.
        if (on == glowEnabled) return
        glowEnabled = on
        view.animate().cancel()
        if (on) {
            view.alpha = 0f
            view.visibility = View.VISIBLE
            updateDecorationVisibility()
            view.animate().alpha(1f).setDuration(if (ValueAnimator.areAnimatorsEnabled()) 220L else 0L).start()
        } else {
            view.animate().alpha(0f).setDuration(if (ValueAnimator.areAnimatorsEnabled()) 220L else 0L)
                .withEndAction {
                    view.visibility = View.GONE
                    updateDecorationVisibility()
                }.start()
        }
    }

    private fun drawable(res: Int): Drawable = overlayContext.getDrawable(res)!!

    private fun shortcutIcon(name: String): Drawable = when (name) {
        "bookmark" -> drawable(R.drawable.ic_sidekick_save)
        "translate" -> drawable(R.drawable.ic_sidekick_translate)
        "copy" -> drawable(R.drawable.ic_taku_copy).mutate().apply { setTint(android.graphics.Color.WHITE) }
        "play" -> drawable(R.drawable.ic_taku_play).mutate().apply { setTint(android.graphics.Color.WHITE) }
        "note" -> drawable(R.drawable.ic_taku_edit).mutate().apply { setTint(android.graphics.Color.WHITE) }
        else -> SidekickGlyphDrawable(name, android.graphics.Color.WHITE)
    }

    // ---- Actions ----

    private fun activate(action: RailAction) {
        when {
            action.key.startsWith(KEY_QUICK) -> {
                val current = selection ?: return
                val id = action.key.removePrefix(KEY_QUICK)
                val selectionId = current.getString("selectionId")
                if (id == "save" && selectionSaved) showSaved(selectionId) else runQuickAction(id, selectionId)
            }
            action.key.startsWith(KEY_SHORTCUT) -> runShortcut(action.key.removePrefix(KEY_SHORTCUT), action.label)
        }
    }

    private fun runQuickAction(action: String, selectionId: String) {
        if (executing || selectionId.isEmpty()) return
        executing = true
        setGlow(true)
        val generation = ++actionGeneration
        if (resultId != null) hideIsland()
        main.removeCallbacks(manualTimeout)
        if (action == "send_to_agent") showTransient(getString(R.string.sidekick_sending), emptyList(), null)
        if (action == "extract_text") showTransient(getString(R.string.sidekick_extracting), emptyList(), null)
        if (action == "translate") showTransient(getString(R.string.sidekick_translating), emptyList(), null)
        val language = if (action == "translate") Locale.getDefault().toLanguageTag() else null
        actionIo.execute {
            val res = client.sidekickQuickAction(action, selectionId, language) {
                polling && generation == actionGeneration
            }
            main.post {
                if (generation != actionGeneration || !polling) return@post
                executing = false
                when (res) {
                    is ShortcutClient.Result.Ok -> {
                        when {
                            res.data.has("note") -> {
                                savedId = selectionId
                                showSaved(selectionId)
                            }
                            res.data.has("translation") ->
                                showTextResult(selectionId, res.data.getString("translation"), R.string.sidekick_action_translate)
                            res.data.has("extractedText") ->
                                showTextResult(selectionId, res.data.getString("extractedText"), R.string.sidekick_action_extract_text)
                            res.data.optBoolean("opened") -> hideContext(selectionId)
                            res.data.has("opened") && !res.data.getBoolean("opened") ->
                                showTransient(getString(R.string.sidekick_sent_not_opened), emptyList(), FAILURE_MS)
                            else -> hideIsland()
                        }
                        // Re-poll instead of rendering a stale status bundled with a slow action.
                        lastRenderSignature = ""
                        pollSidekick()
                    }
                    is ShortcutClient.Result.Error -> {
                        showQuickActionFailure(action, selectionId, res)
                        lastRenderSignature = ""
                    }
                }
            }
        }
    }

    private fun showSaved(selectionId: String) {
        showTransient(
            getString(R.string.sidekick_saved),
            listOf(SidekickIsland.Chip(getString(R.string.sidekick_go_to_notebook)) {
                finishIsland()
                openNotebook()
            }),
            SAVED_MS, selectionId,
        )
    }

    private fun showTextResult(selectionId: String, text: String, clipboardLabel: Int) {
        showTransient(
            text,
            listOf(
                SidekickIsland.Chip(getString(R.string.sidekick_copy)) {
                    getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText(getString(clipboardLabel), text))
                    finishIsland()
                },
                SidekickIsland.Chip(getString(R.string.sidekick_done)) { finishIsland() },
            ),
            TRANSLATION_MS, selectionId,
        )
    }

    private fun failureMessage(error: ShortcutClient.Result.Error): String =
        when (SidekickFeedback.from(error.code, error.reason)) {
            SidekickFeedback.EXPIRED -> getString(R.string.sidekick_selection_gone)
            SidekickFeedback.TIMEOUT -> getString(R.string.sidekick_timeout)
            SidekickFeedback.AI_OFF -> getString(R.string.sidekick_ai_off)
            SidekickFeedback.DENIED -> getString(R.string.sidekick_denied)
            SidekickFeedback.NO_TEXT -> getString(R.string.sidekick_no_text)
            SidekickFeedback.DETAIL -> error.message
            SidekickFeedback.UNAVAILABLE -> getString(R.string.sidekick_unavailable)
        }

    private fun showQuickActionFailure(action: String, selectionId: String, error: ShortcutClient.Result.Error) {
        val expired = error.code == "SIDEKICK_SELECTION_EXPIRED"
        val message = failureMessage(error)
        val chips = buildList {
            if (!expired && action != "send_to_agent") add(SidekickIsland.Chip(getString(R.string.sidekick_try_again)) { runQuickAction(action, selectionId) })
            add(SidekickIsland.Chip(getString(R.string.sidekick_done)) { hideIsland() })
        }
        showTransient(message, chips, FAILURE_MS)
    }

    private fun openNotebook() {
        // The merged Memory app owns the library on new images. Older builds still ship
        // the standalone Notebook launcher and do not understand the saved-page intent.
        val opened = runCatching {
            startActivity(Intent().setComponent(NOTEBOOK).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.recoverCatching {
            startActivity(Intent().setClassName("org.agentos.memory", "org.agentos.memory.MemoryActivity")
                .putExtra("page", "saved").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        if (!opened) showTransient(getString(R.string.sidekick_notebook_unavailable), emptyList(), FEEDBACK_MS)
    }

    private fun runShortcut(shortcutId: String, label: String) {
        if (executing) return
        executing = true
        showTransient(getString(R.string.sidekick_running, label), emptyList(), null)
        actionIo.execute {
            val res = client.sidekickRun(shortcutId)
            main.post {
                executing = false
                when (res) {
                    is ShortcutClient.Result.Ok -> announceStatus(res.data.optJSONObject("execution"), label)
                    is ShortcutClient.Result.Error -> showTransient(getString(R.string.sidekick_failed, label, res.code), emptyList(), FEEDBACK_MS)
                }
                lastRenderSignature = ""
            }
        }
    }

    private fun respondToSuggestion(suggestionId: String, action: String, title: String) {
        if (executing) return
        executing = true
        if (action == "confirm") showTransient(getString(R.string.sidekick_running, title), emptyList(), null) else hideIsland()
        actionIo.execute {
            val res = client.sidekickRespond(suggestionId, action)
            main.post {
                executing = false
                when (res) {
                    is ShortcutClient.Result.Ok -> {
                        if (action == "confirm") announceStatus(res.data.optJSONObject("execution"), title)
                        res.data.optJSONObject("status")?.let {
                            lastRenderSignature = ""
                            renderState(it)
                        }
                    }
                    is ShortcutClient.Result.Error -> {
                        if (action == "confirm") showTransient(getString(R.string.sidekick_failed, title, res.code), emptyList(), FEEDBACK_MS)
                        lastRenderSignature = ""
                    }
                }
            }
        }
    }

    /** A Shortcut run finished elsewhere (an automatic Sidekick run): say how it went. */
    private fun announceExecution(lastExec: JSONObject) {
        val doneAt = lastExec.optLong("completedAtMs", 0L)
        if (doneAt <= lastFeedbackAtMs || doneAt <= 0L) return
        lastFeedbackAtMs = doneAt
        if (islandKind == IslandKind.TRANSIENT) return
        when (lastExec.optString("status")) {
            "succeeded", "failed" -> announceStatus(lastExec, lastExec.optString("title", "Shortcut"))
        }
    }

    private fun announceStatus(exec: JSONObject?, title: String) {
        exec?.optLong("completedAtMs", 0L)?.takeIf { it > lastFeedbackAtMs }?.let { lastFeedbackAtMs = it }
        val message = when (exec?.optString("status")) {
            "succeeded" -> getString(R.string.sidekick_succeeded, title)
            "queued", "running", "stopping" -> getString(R.string.sidekick_running_background, title)
            "cancelled" -> getString(R.string.sidekick_cancelled, title)
            else -> getString(R.string.sidekick_failed, title, exec?.optString("error", "error") ?: "error")
        }
        showTransient(message, emptyList(), FEEDBACK_MS)
    }

    // ---- Island ----

    private fun renderSuggestion(suggestion: JSONObject?) {
        if (islandKind == IslandKind.TRANSIENT) return
        if (suggestion == null) {
            if (islandKind == IslandKind.SUGGESTION) hideIsland()
            return
        }
        val suggestionId = suggestion.optString("suggestionId")
        if (islandKind == IslandKind.SUGGESTION && suggestionId == islandSuggestionId) return
        val title = suggestion.optString("title", "AI Sidekick")
        val prompt = suggestion.optString("prompt", "Run this shortcut?")
        val snippet = suggestion.optString("snippet")
        val body = if (snippet.isEmpty()) prompt else "$prompt\n“$snippet”"
        showIsland(
            body,
            listOf(
                SidekickIsland.Chip(suggestion.optString("confirmLabel", "Confirm")) { respondToSuggestion(suggestionId, "confirm", title) },
                SidekickIsland.Chip(getString(R.string.sidekick_not_now)) { respondToSuggestion(suggestionId, "dismiss", title) },
            ),
            IslandKind.SUGGESTION,
            null,
        )
        islandSuggestionId = suggestionId
    }

    private fun showTransient(text: CharSequence, chips: List<SidekickIsland.Chip>, autoHideMs: Long?, completedId: String? = null) =
        showIsland(text, chips, IslandKind.TRANSIENT, autoHideMs, completedId)

    private fun showIsland(
        text: CharSequence,
        chips: List<SidekickIsland.Chip>,
        kind: IslandKind,
        autoHideMs: Long?,
        completedId: String? = null,
    ) {
        val view = island ?: return
        main.removeCallbacks(manualTimeout)
        main.removeCallbacks(hideIslandRunnable)
        resultId = completedId
        view.show(text, chips)
        val wasHidden = view.visibility != View.VISIBLE
        islandKind = kind
        if (kind != IslandKind.SUGGESTION) islandSuggestionId = ""
        view.visibility = View.VISIBLE
        if (wasHidden && ValueAnimator.areAnimatorsEnabled()) {
            view.alpha = 0f
            view.scaleX = 0.94f
            view.scaleY = 0.94f
            view.pivotY = 0f
            view.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180L).start()
        }
        if (autoHideMs != null) main.postDelayed(hideIslandRunnable, autoHideMs)
    }

    /** Only a completed action closes its own rail. Errors and suggestions remain retryable. */
    private fun finishIsland() {
        val id = resultId
        if (id != null && selection?.optString("selectionId") == id) dismissContext(id) else hideIsland()
    }

    private fun hideIsland() {
        resultId = null
        main.removeCallbacks(hideIslandRunnable)
        island?.visibility = View.GONE
        val wasTransient = islandKind == IslandKind.TRANSIENT
        islandKind = IslandKind.NONE
        islandSuggestionId = ""
        resetManualTimeout()
        if (!executing && selection == null) setGlow(false)
        // A suggestion that waited behind a result shows again on the next poll.
        if (wasTransient) lastRenderSignature = ""
    }

    private fun dp(v: Int): Int = style.dp(v)
}
