package org.taku.actionrecorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuIcon
import org.agentos.design.TakuIconButton
import org.agentos.design.TakuMenuItem
import org.agentos.design.TakuPopupMenu
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuStatusIndicator
import org.agentos.design.TakuStatusTone
import org.agentos.design.TakuText
import org.agentos.design.TakuTextField
import org.agentos.design.TakuToast
import org.agentos.design.TakuToastTone
import org.json.JSONArray
import org.json.JSONObject

/**
 * Foreground service hosting the live recording overlays:
 * 1. Full-screen non-touchable thin semi-transparent blue edge glow ([EdgeGlowView]).
 * 2. Small global floating control menu anchored at the bottom-right edge of the screen.
 *
 * The menu follows the system appearance with Taku design-system components. Overlay windows have
 * no backdrop to frost, so its surfaces use the popup menu's opaque surface
 * ([TakuPopupMenu.opaqueSurface]), as the library does where glass cannot frost.
 */
class RecordingOverlayService : Service() {
    companion object {
        const val ACTION_START = "org.taku.actionrecorder.OVERLAY_START"
        const val ACTION_STOP = "org.taku.actionrecorder.OVERLAY_STOP"
        const val EXTRA_RECORDING_ID = "recordingId"
        const val EXTRA_DRAFT_ID = "draftId"
        private const val CHANNEL_ID = "taku_live_recording"
        private const val NOTIFICATION_ID = 4107

        /** The overlay buttons' touch areas, unchanged: drawer 44dp, pill 40dp, picker header 34dp. */
        private const val DRAWER_SLOT_DP = 44f
        private const val PILL_SLOT_DP = 40f
        private const val HEADER_SLOT_DP = 34f

        @Volatile
        var activeRecordingId: String? = null
            private set

        @Volatile
        var activeDraftId: String? = null
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()
    private lateinit var client: ShortcutClient
    private lateinit var overlayContext: Context
    private lateinit var wm: WindowManager
    private lateinit var style: RecorderStyle

    private data class PickerChoice(
        val token: String,
        val nodeId: Int,
        val className: String,
        val resourceId: String,
        val text: String,
        val contentDescription: String,
        val heading: Boolean,
        val readField: String?,
        val previewValue: String,
    )

    private var recordingId: String? = null
    private var draftId: String? = null
    private var draftRevision: Int = 1
    private var stepCount: Int = 0
    private var lastObservedSteps: Int = -1
    private var lastObservedSkipped: Int = 0
    private var paused: Boolean = false
    private var expanded: Boolean = false
    private var pickerOpen: Boolean = false
    private var stopping: Boolean = false

    private var glowView: EdgeGlowView? = null
    private var menuRoot: LinearLayout? = null
    private var menuParams: WindowManager.LayoutParams? = null
    private var drawerView: LinearLayout? = null
    private var pickerCard: LinearLayout? = null
    private var pillView: LinearLayout? = null
    private var noticeChip: FrameLayout? = null
    private var statusIndicator: TakuStatusIndicator? = null
    private var expandBtn: TakuIconButton? = null
    private var pauseBtn: RecorderIconButton? = null
    private var hideNoticeRunnable: Runnable? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            pollStatus()
            main.postDelayed(this, 500L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        client = ShortcutClient(this)
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        overlayContext = createWindowContext(display, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        wm = overlayContext.getSystemService(WindowManager::class.java)
        style = RecorderStyle(overlayContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopAndCleanup(openReview = false)
            return START_NOT_STICKY
        }
        val recId = intent?.getStringExtra(EXTRA_RECORDING_ID)
        val dId = intent?.getStringExtra(EXTRA_DRAFT_ID)
        if (recId.isNullOrBlank() || dId.isNullOrBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }
        recordingId = recId
        draftId = dId
        activeRecordingId = recId
        activeDraftId = dId
        paused = false
        expanded = false
        pickerOpen = false
        stopping = false
        lastObservedSteps = -1
        lastObservedSkipped = 0

        startForegroundQuiet()
        showOverlays()
        main.removeCallbacks(pollRunnable)
        main.post(pollRunnable)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(pollRunnable)
        removeOverlays()
        activeRecordingId = null
        activeDraftId = null
        io.shutdownNow()
        super.onDestroy()
    }

    private fun startForegroundQuiet() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Action Recording",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Recording shortcut")
            .setContentText("Actions are being recorded automatically")
            .setSmallIcon(R.drawable.ic_action_recorder)
            .setOngoing(true)
            .build()
        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }

    private fun showOverlays() {
        removeOverlays()

        // 1. Full-screen thin semi-transparent blue edge glow (100% pass-through to touch).
        val glow = EdgeGlowView(overlayContext)
        val glowParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            title = "Taku Recording Glow"
            markSystemOverlay(this)
        }
        try {
            wm.addView(glow, glowParams)
            glowView = glow
        } catch (_: Exception) {
            glowView = null
        }

        // 2. Global small floating menu anchored at bottom-right.
        val root = buildFloatingMenu()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = dp(14)
            y = dp(64)
            title = "Taku Recording Menu"
            markSystemOverlay(this)
        }
        try {
            wm.addView(root, params)
            menuRoot = root
            menuParams = params
        } catch (_: Exception) {
            menuRoot = null
            menuParams = null
        }
    }

    private fun removeOverlays() {
        glowView?.let { v ->
            try {
                wm.removeView(v)
            } catch (_: Exception) {
            }
        }
        glowView = null
        menuRoot?.let { v ->
            try {
                wm.removeView(v)
            } catch (_: Exception) {
            }
        }
        menuRoot = null
        menuParams = null
        drawerView = null
        pickerCard = null
        pillView = null
        noticeChip = null
        statusIndicator = null
    }

    private fun setMenuFocusable(focusable: Boolean) {
        val root = menuRoot ?: return
        val params = menuParams ?: return
        val nextFlags = if (focusable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        if (nextFlags == params.flags) return
        params.flags = nextFlags
        try {
            wm.updateViewLayout(root, params)
        } catch (_: Exception) {
        }
    }

    private fun closePicker() {
        pickerOpen = false
        pickerCard?.visibility = View.GONE
        setMenuFocusable(false)
    }

    private fun showNotice(message: String, isWarning: Boolean, tone: TakuToastTone = if (isWarning) TakuToastTone.ERROR else TakuToastTone.INFO) {
        val chip = noticeChip ?: return
        hideNoticeRunnable?.let { main.removeCallbacks(it) }
        chip.removeAllViews()
        chip.addView(noticeToast(message, tone), FrameLayout.LayoutParams(-1, -2))
        chip.visibility = View.VISIBLE
        val hide = Runnable { chip.visibility = View.GONE }
        hideNoticeRunnable = hide
        main.postDelayed(hide, if (isWarning) 4500L else 2500L)
    }

    /**
     * The library's toast (tone dot and message) on the opaque popup surface, its text allowed to
     * wrap within the notice width: the library toast is one line, and skip reasons can be longer.
     */
    private fun noticeToast(message: String, tone: TakuToastTone): View {
        val toast = TakuToast.view(overlayContext, tone, message, style.colors)
        toast.background = TakuShapes.fill(
            overlayContext,
            TakuPopupMenu.opaqueSurface(style.colors),
            TakuRadius.CARDS_AND_MENUS,
            style.colors.separatorsDefault,
            TakuSize.DIVIDER,
        )
        val group = toast as? ViewGroup
        if (group != null) {
            for (i in 0 until group.childCount) {
                (group.getChildAt(i) as? TextView)?.let {
                    it.isSingleLine = false
                    it.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                }
            }
        }
        return toast
    }

    /** An opaque overlay surface: the popup surface over the primary background, with a hairline edge. */
    private fun overlaySurface(radiusDp: Float) = TakuShapes.fill(
        overlayContext,
        TakuPopupMenu.opaqueSurface(style.colors),
        radiusDp,
        style.colors.separatorsDefault,
        TakuSize.DIVIDER,
    )

    /** Restyles the menu's own surfaces after a light/dark switch; library controls restyle themselves. */
    private fun restyleOverlay() {
        val next = RecorderStyle(overlayContext)
        if (next.dark == style.dark) return
        style = next
        pillView?.background = overlaySurface(TakuRadius.FULL)
        drawerView?.background = overlaySurface(TakuRadius.FULL)
        pickerCard?.background = overlaySurface(TakuRadius.CARDS_AND_MENUS)
        noticeChip?.visibility = View.GONE
    }

    private fun buildFloatingMenu(): LinearLayout {
        val wrapper = object : LinearLayout(overlayContext) {
            override fun onConfigurationChanged(newConfig: Configuration?) {
                super.onConfigurationChanged(newConfig)
                restyleOverlay()
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }

        // Transient notice for skipped taps / recording feedback (the library's toast).
        val notice = FrameLayout(overlayContext).apply {
            elevation = dp(10).toFloat()
            visibility = View.GONE
        }
        noticeChip = notice
        wrapper.addView(
            notice,
            LinearLayout.LayoutParams(dp(248), -2).apply { bottomMargin = dp(TakuSpace.SMALL) },
        )

        // Optional inline picker card (for Capture output / Page check) right above the menu.
        val picker = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.VERTICAL
            background = overlaySurface(TakuRadius.CARDS_AND_MENUS)
            val p = dp(TakuSpace.INTERMEDIATE)
            setPadding(p, p, p, p)
            elevation = dp(12).toFloat()
            visibility = View.GONE
        }
        pickerCard = picker
        wrapper.addView(
            picker,
            LinearLayout.LayoutParams(dp(268), -2).apply { bottomMargin = dp(TakuSpace.SMALL) },
        )

        // Expandable compact vertical icon stack above the pill.
        val drawer = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = overlaySurface(TakuRadius.FULL)
            val p = dp(TakuSpace.TIGHT)
            setPadding(p, p, p, p)
            elevation = dp(10).toFloat()
            visibility = View.GONE
        }
        drawer.addView(
            overlaySlot(
                overlayIconBtn(RecorderGlyph.EYE, "Capture output") {
                    openLivePicker(forOutput = true)
                },
                DRAWER_SLOT_DP,
            ),
        )
        drawer.addView(
            overlaySlot(
                overlayIconBtn(RecorderGlyph.PAGE_CHECK, "Add page check") {
                    openLivePicker(forOutput = false)
                },
                DRAWER_SLOT_DP,
            ),
        )
        drawer.addView(
            overlaySlot(
                overlayIconBtn(RecorderGlyph.UNDO, "Undo last step") {
                    undoLastLiveStep()
                },
                DRAWER_SLOT_DP,
            ),
        )
        // Pause shows a library glyph and resume an app glyph, so it uses the app's icon button.
        val pBtn = RecorderIconButton(overlayContext).apply {
            hierarchy = TakuButtonHierarchy.TERTIARY
            glyph = RecorderGlyph.PAUSE
            contentDescription = "Pause recording"
            tooltipText = "Pause recording"
            setOnClickListener { togglePause() }
        }
        pauseBtn = pBtn
        drawer.addView(overlaySlot(pBtn, DRAWER_SLOT_DP))
        drawerView = drawer
        wrapper.addView(
            drawer,
            LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(TakuSpace.SMALL) },
        )

        // Compact bottom-right capsule pill: [status dot + count] [expand ^] [Stop ■]
        val pill = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = overlaySurface(TakuRadius.FULL)
            setPadding(dp(TakuSpace.REGULAR), dp(3), dp(TakuSpace.TIGHT), dp(3))
            elevation = dp(10).toFloat()
        }
        pillView = pill

        // Recording status: active while recording, idle while paused, with the recorded-step count.
        val status = TakuStatusIndicator(overlayContext).apply {
            tone = TakuStatusTone.ACTIVE
            setText("0")
            minimumWidth = dp(18)
        }
        statusIndicator = status
        pill.addView(status, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(TakuSpace.TIGHT) })

        val exp = overlayIconBtn(RecorderGlyph.CHEVRON_UP, "Expand recorder tools") {
            toggleExpanded()
        } as TakuIconButton
        expandBtn = exp
        pill.addView(overlaySlot(exp, PILL_SLOT_DP))

        val stopBtn = overlayIconBtn(
            RecorderGlyph.STOP,
            "Stop recording",
            TakuButtonHierarchy.DESTRUCTIVE,
        ) {
            stopAndCleanup(openReview = true)
        }
        pill.addView(overlaySlot(stopBtn, PILL_SLOT_DP))

        attachVerticalDrag(pill)
        wrapper.addView(pill, LinearLayout.LayoutParams(-2, -2))
        return wrapper
    }

    private fun attachVerticalDrag(handle: View) {
        val slop = ViewConfiguration.get(overlayContext).scaledTouchSlop
        var startRawY = 0f
        var startParamY = 0
        var dragging = false
        handle.setOnTouchListener { _, event ->
            val p = menuParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawY = event.rawY
                    startParamY = p.y
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = startRawY - event.rawY // Gravity.BOTTOM: higher on screen = larger y
                    if (!dragging && abs(dy) > slop) dragging = true
                    if (dragging) {
                        val maxY = (resources.displayMetrics.heightPixels - dp(160)).coerceAtLeast(dp(120))
                        p.y = (startParamY + dy.roundToInt()).coerceIn(dp(24), maxY)
                        try {
                            menuRoot?.let { wm.updateViewLayout(it, p) }
                        } catch (_: Exception) {
                        }
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val wasDragging = dragging
                    dragging = false
                    wasDragging
                }
                else -> false
            }
        }
    }

    private fun toggleExpanded() {
        expanded = !expanded
        if (!expanded) {
            closePicker()
        }
        drawerView?.visibility = if (expanded) View.VISIBLE else View.GONE
        expandBtn?.icon = if (expanded) TakuIcon.CHEVRON_DOWN else TakuIcon.CHEVRON_UP
        expandBtn?.contentDescription = if (expanded) "Collapse recorder tools" else "Expand recorder tools"
    }

    private fun togglePause() {
        val recId = recordingId ?: return
        val nextPaused = !paused
        io.execute {
            val res = client.setRecordingPaused(recId, nextPaused)
            main.post {
                if (res is ShortcutClient.Result.Ok) {
                    paused = res.data.optBoolean("paused", nextPaused)
                    glowView?.setPaused(paused)
                    pauseBtn?.glyph = if (paused) RecorderGlyph.PLAY else RecorderGlyph.PAUSE
                    pauseBtn?.contentDescription = if (paused) "Resume recording" else "Pause recording"
                    statusIndicator?.tone = if (paused) TakuStatusTone.IDLE else TakuStatusTone.ACTIVE
                    showNotice(if (paused) "Recording paused" else "Recording resumed", isWarning = false)
                }
            }
        }
    }

    private fun undoLastLiveStep() {
        val dId = draftId ?: return
        io.execute {
            val getRes = client.getDraft(dId)
            if (getRes !is ShortcutClient.Result.Ok) return@execute
            val rev = getRes.data.getInt("draftRevision")
            val def = getRes.data.getJSONObject("definition")
            val steps = def.optJSONArray("steps") ?: JSONArray()
            if (steps.length() <= 1) {
                main.post { showNotice("No recorded steps to undo", isWarning = false) }
                return@execute
            }
            val nextSteps = JSONArray()
            for (i in 0 until steps.length() - 1) nextSteps.put(steps.getJSONObject(i))
            val nextDef = JSONObject(def.toString()).put("steps", nextSteps)
            val updRes = client.updateDraft(dId, rev, nextDef)
            main.post {
                if (updRes is ShortcutClient.Result.Ok) {
                    showNotice("Undid last step", isWarning = false, tone = TakuToastTone.SUCCESS)
                    pollStatus()
                }
            }
        }
    }

    private fun openLivePicker(forOutput: Boolean) {
        val recId = recordingId ?: return
        val card = pickerCard ?: return
        if (pickerOpen) {
            closePicker()
            return
        }
        io.execute {
            val res = client.inspectRecording(recId)
            val existingOutputs = HashSet<String>()
            val dId = draftId
            if (dId != null) {
                val draftRes = client.getDraft(dId)
                if (draftRes is ShortcutClient.Result.Ok) {
                    val steps = draftRes.data.optJSONObject("definition")?.optJSONArray("steps")
                    if (steps != null) {
                        for (i in 0 until steps.length()) {
                            val s = steps.getJSONObject(i)
                            if (s.optString("op") == "read") {
                                val out = s.optString("output").trim()
                                if (out.isNotEmpty()) existingOutputs.add(out)
                            }
                        }
                    }
                }
            }
            main.post {
                if (res !is ShortcutClient.Result.Ok) {
                    showNotice("Open an app first to pick controls", isWarning = false)
                    return@post
                }
                val snap = res.data.getJSONObject("snapshot")
                val nodesById = HashMap<Int, JSONObject>()
                val nodesArr = snap.getJSONArray("nodes")
                for (i in 0 until nodesArr.length()) {
                    val n = nodesArr.getJSONObject(i)
                    nodesById[n.getInt("id")] = n
                }
                val tokensArr = res.data.getJSONArray("tokens")
                val choices = ArrayList<PickerChoice>()
                for (i in 0 until tokensArr.length()) {
                    val t = tokensArr.getJSONObject(i)
                    val nodeId = t.getInt("nodeId")
                    val n = nodesById[nodeId] ?: continue
                    val rfArr = t.getJSONArray("readFields")
                    if (forOutput && rfArr.length() == 0) continue
                    val stateObj = n.optJSONObject("state")
                    val className = if (n.isNull("className")) "" else n.optString("className")
                    val resourceId = if (n.isNull("resourceId")) "" else n.optString("resourceId")
                    val text = if (n.isNull("text")) "" else n.optString("text")
                    val desc = if (n.isNull("contentDescription")) "" else n.optString("contentDescription")
                    val heading = stateObj?.optBoolean("heading", false) == true
                    val readField = if (rfArr.length() > 0) rfArr.getString(0) else null
                    val previewValues = t.optJSONObject("previewValues")
                    val previewVal = if (readField != null && previewValues != null && !previewValues.isNull(readField)) {
                        previewValues.opt(readField)?.toString().orEmpty()
                    } else {
                        text.ifBlank { desc }
                    }
                    choices.add(
                        PickerChoice(
                            token = t.getString("token"),
                            nodeId = nodeId,
                            className = className,
                            resourceId = resourceId,
                            text = text,
                            contentDescription = desc,
                            heading = heading,
                            readField = readField,
                            previewValue = previewVal,
                        ),
                    )
                }
                if (choices.isEmpty()) {
                    showNotice(
                        if (forOutput) "No readable text found on this screen" else "No controls detected on this screen",
                        isWarning = false,
                    )
                    return@post
                }
                populatePickerCard(card, forOutput, choices, existingOutputs)
                pickerOpen = true
                card.visibility = View.VISIBLE
            }
        }
    }

    private fun describeChoiceRole(choice: PickerChoice): String {
        val simpleClass = choice.className.substringAfterLast('.')
        val resTail = choice.resourceId.substringAfterLast('/').trim()
        return when {
            choice.className == "android.webkit.WebView" -> "Document title"
            choice.heading -> "Page heading"
            resTail.isNotEmpty() -> humanizeIdentifier(resTail)
            simpleClass == "Button" -> "Button"
            simpleClass == "ImageButton" -> "Icon button"
            simpleClass == "CheckBox" || simpleClass == "Switch" -> "Toggle"
            simpleClass == "EditText" -> "Text field"
            simpleClass == "TextView" -> "Text"
            simpleClass == "View" && choice.contentDescription.isNotBlank() -> "Link / Control"
            simpleClass.isNotEmpty() -> simpleClass
            else -> "Control #${choice.nodeId}"
        }
    }

    private fun describeChoiceKindTag(choice: PickerChoice): String {
        val simpleClass = choice.className.substringAfterLast('.')
        val resTail = choice.resourceId.substringAfterLast('/').trim()
        return when {
            choice.className == "android.webkit.WebView" -> "WebView · document title"
            choice.heading -> "Heading · $simpleClass"
            resTail.isNotEmpty() -> "$resTail · $simpleClass"
            simpleClass.isNotEmpty() -> simpleClass
            else -> "Control"
        }
    }

    /**
     * Derives a stable, deterministic output identifier strictly from non-value control metadata
     * (never from the transient value being captured, such as `$127.40`).
     */
    private fun suggestOutputName(choice: PickerChoice, existingOutputs: Set<String>): String {
        val resTail = choice.resourceId.substringAfterLast('/').trim()
        val raw = when {
            resTail.isNotEmpty() -> resTail
            choice.className == "android.webkit.WebView" -> "page_title"
            choice.heading -> "page_heading"
            choice.readField == "text" && choice.contentDescription.isNotBlank() && choice.contentDescription != choice.text ->
                choice.contentDescription
            choice.readField == "contentDescription" && choice.text.isNotBlank() && choice.text != choice.contentDescription ->
                choice.text
            choice.readField == "checked" && (choice.contentDescription.isNotBlank() || choice.text.isNotBlank()) ->
                choice.contentDescription.ifBlank { choice.text }
            choice.className.endsWith("CheckBox") || choice.className.endsWith("Switch") -> "toggle_state"
            choice.className.endsWith("Button") -> "button_label"
            choice.className.endsWith("TextView") -> "text_value"
            else -> "captured_value"
        }
        val base = sanitizeOutputIdentifier(raw)
        if (base !in existingOutputs) return base
        var n = 2
        while ("${base}_$n" in existingOutputs) n++
        return "${base}_$n"
    }

    private fun sanitizeOutputIdentifier(raw: String): String {
        val cleaned = raw.lowercase()
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(28)
        return when {
            cleaned.isEmpty() -> "captured_value"
            cleaned[0] in 'a'..'z' -> cleaned
            else -> "field_$cleaned".take(32)
        }
    }

    private fun humanizeIdentifier(id: String): String =
        id.split('_', '-', '.')
            .filter { it.isNotBlank() }
            .joinToString(" ") { part -> part.replaceFirstChar { it.uppercaseChar() } }
            .ifEmpty { id }

    private fun formatSelectorShort(sel: JSONObject): String {
        val parts = ArrayList<String>()
        if (sel.has("resourceId")) parts.add("id:${sel.getString("resourceId").substringAfterLast('/')}")
        if (sel.optBoolean("heading", false)) parts.add("heading")
        if (sel.has("className")) parts.add(sel.getString("className").substringAfterLast('.'))
        if (sel.has("contentDescription")) parts.add("desc:\"${sel.getString("contentDescription").take(24)}\"")
        if (sel.has("text")) parts.add("\"${sel.getString("text").take(24)}\"")
        sel.optJSONObject("ancestor")?.let { anc -> parts.add("in ${formatSelectorShort(anc)}") }
        return parts.joinToString(" · ").ifEmpty { "Control" }
    }

    private fun populatePickerCard(
        card: LinearLayout,
        forOutput: Boolean,
        choices: List<PickerChoice>,
        existingOutputs: Set<String>,
        errorBanner: String? = null,
    ) {
        setMenuFocusable(false)
        card.removeAllViews()
        val head = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(
            style.text(if (forOutput) "Capture output" else "Add page check", TakuText.LABEL_14, style.colors.labelsPrimary),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        head.addView(
            overlaySlot(
                overlayIconBtn(RecorderGlyph.CLOSE, "Close", size = TakuButtonSize.COMPACT) {
                    closePicker()
                },
                HEADER_SLOT_DP,
            ),
        )
        card.addView(head)

        if (!errorBanner.isNullOrBlank()) {
            card.addView(
                style.text(errorBanner, TakuText.CAPTION_12_COMPACT, style.colors.labelsDestructive).apply {
                    setPadding(dp(TakuSpace.TIGHT), dp(TakuSpace.TIGHT), dp(TakuSpace.TIGHT), dp(TakuSpace.COMPACT))
                },
            )
        }

        val listBox = LinearLayout(overlayContext).apply { orientation = LinearLayout.VERTICAL }
        for (choice in choices.take(24)) {
            val roleTitle = describeChoiceRole(choice)
            val kindTag = describeChoiceKindTag(choice)
            val sample = choice.previewValue.trim().take(42)

            // A two-line menu row (role and kind); the library's menu item holds one label.
            val item = PressableLayout(overlayContext).apply {
                orientation = LinearLayout.VERTICAL
                val p = dp(TakuSpace.SMALL)
                setPadding(p, p, p, p)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (forOutput) {
                        showOutputNameEditor(card, choice, choices, existingOutputs)
                    } else {
                        val stepLabel = "Wait for ${sample.ifEmpty { roleTitle }}".take(60)
                        recordPickedStep(
                            card = card,
                            forOutput = false,
                            choice = choice,
                            allChoices = choices,
                            existingOutputs = existingOutputs,
                            outputName = null,
                            stepLabel = stepLabel,
                            explicitSelector = null,
                        )
                    }
                }
            }
            item.addView(
                style.text(if (forOutput) roleTitle else sample.ifBlank { roleTitle }, TakuText.LABEL_14, style.colors.labelsPrimary).apply {
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val subText = if (forOutput) {
                if (sample.isNotEmpty()) "$kindTag · Now: $sample" else kindTag
            } else {
                kindTag
            }
            item.addView(
                style.text(subText, TakuText.CAPTION_12_COMPACT, style.colors.labelsSecondary).apply {
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(TakuSpace.EXTRA_TIGHT), 0, 0)
                },
            )
            listBox.addView(item, LinearLayout.LayoutParams(-1, -2))
        }
        val scroll = ScrollView(overlayContext).apply {
            isVerticalScrollBarEnabled = false
            addView(listBox, LinearLayout.LayoutParams(-1, -2))
        }
        card.addView(scroll, LinearLayout.LayoutParams(-1, dp(236)))
    }

    private fun showOutputNameEditor(
        card: LinearLayout,
        choice: PickerChoice,
        allChoices: List<PickerChoice>,
        existingOutputs: Set<String>,
        errorMessage: String? = null,
        initialName: String? = null,
    ) {
        setMenuFocusable(true)
        card.removeAllViews()
        val head = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(
            overlaySlot(
                overlayIconBtn(RecorderGlyph.BACK, "Back to controls", size = TakuButtonSize.COMPACT) {
                    populatePickerCard(card, forOutput = true, allChoices, existingOutputs)
                },
                HEADER_SLOT_DP,
            ),
        )
        head.addView(
            style.text("Name output", TakuText.LABEL_14, style.colors.labelsPrimary).apply {
                setPadding(dp(TakuSpace.TIGHT), 0, 0, 0)
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        head.addView(
            overlaySlot(
                overlayIconBtn(RecorderGlyph.CLOSE, "Close", size = TakuButtonSize.COMPACT) {
                    closePicker()
                },
                HEADER_SLOT_DP,
            ),
        )
        card.addView(head)

        val role = describeChoiceRole(choice)
        val kindTag = describeChoiceKindTag(choice)
        val preview = choice.previewValue.trim().take(60)
        card.addView(
            style.text("$role ($kindTag)", TakuText.LABEL_12, style.colors.labelsSecondary).apply {
                setPadding(dp(TakuSpace.TIGHT), dp(TakuSpace.COMPACT), dp(TakuSpace.TIGHT), dp(TakuSpace.EXTRA_TIGHT))
            },
        )
        if (preview.isNotEmpty()) {
            card.addView(
                style.text("Current value: $preview (not saved)", TakuText.CAPTION_12_COMPACT, style.colors.labelsTertiary).apply {
                    setPadding(dp(TakuSpace.TIGHT), 0, dp(TakuSpace.TIGHT), dp(TakuSpace.SMALL))
                },
            )
        }

        val suggested = initialName ?: suggestOutputName(choice, existingOutputs)
        // The library's text field; its error text shows the naming problems.
        val field = TakuTextField(overlayContext).apply {
            setError(errorMessage?.takeIf { it.isNotBlank() })
        }
        val input = field.editText.apply {
            setText(suggested)
            hint = "e.g. balance"
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
        }
        card.addView(field, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(TakuSpace.SMALL) })

        val saveAction = {
            val typed = input.text.toString().trim().lowercase()
            val valid = Regex("^[a-z][a-z0-9_]{0,31}$").matches(typed)
            if (!valid) {
                field.setError("Use lowercase letters, digits, or _ (starting with a letter).")
            } else if (typed in existingOutputs) {
                field.setError("\"$typed\" is already used by another output.")
            } else {
                val imm = getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(input.windowToken, 0)
                val stepLabel = "Read ${humanizeIdentifier(typed)}".take(60)
                recordPickedStep(
                    card = card,
                    forOutput = true,
                    choice = choice,
                    allChoices = allChoices,
                    existingOutputs = existingOutputs,
                    outputName = typed,
                    stepLabel = stepLabel,
                    explicitSelector = null,
                )
            }
        }

        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                saveAction()
                true
            } else false
        }

        val saveBtn = style.button("Save output", TakuButtonHierarchy.ATTENTION, TakuButtonSize.DEFAULT) { saveAction() }
        card.addView(saveBtn, LinearLayout.LayoutParams(-1, -2))
        input.requestFocus()
        input.setSelection(input.text.length)
    }

    private fun showDisambiguationCard(
        card: LinearLayout,
        forOutput: Boolean,
        choice: PickerChoice,
        allChoices: List<PickerChoice>,
        existingOutputs: Set<String>,
        outputName: String?,
        stepLabel: String,
        candidates: JSONArray,
    ) {
        setMenuFocusable(false)
        card.removeAllViews()
        val head = LinearLayout(overlayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(
            overlaySlot(
                overlayIconBtn(RecorderGlyph.BACK, "Back", size = TakuButtonSize.COMPACT) {
                    populatePickerCard(card, forOutput, allChoices, existingOutputs)
                },
                HEADER_SLOT_DP,
            ),
        )
        head.addView(
            style.text("Choose specific match", TakuText.LABEL_14, style.colors.labelsPrimary).apply {
                setPadding(dp(TakuSpace.TIGHT), 0, 0, 0)
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        head.addView(
            overlaySlot(
                overlayIconBtn(RecorderGlyph.CLOSE, "Close", size = TakuButtonSize.COMPACT) {
                    closePicker()
                },
                HEADER_SLOT_DP,
            ),
        )
        card.addView(head)

        card.addView(
            style.text(
                "Multiple controls matched. Pick a discriminator or go back to pick another element.",
                TakuText.CAPTION_12_COMPACT,
                style.colors.labelsDestructive,
            ).apply {
                setPadding(dp(TakuSpace.TIGHT), dp(TakuSpace.TIGHT), dp(TakuSpace.TIGHT), dp(TakuSpace.COMPACT))
            },
        )

        val listBox = LinearLayout(overlayContext).apply { orientation = LinearLayout.VERTICAL }
        for (i in 0 until candidates.length()) {
            val sel = candidates.getJSONObject(i)
            val row = TakuMenuItem(overlayContext).apply {
                setText(formatSelectorShort(sel))
                setOnClickListener {
                    recordPickedStep(
                        card = card,
                        forOutput = forOutput,
                        choice = choice,
                        allChoices = allChoices,
                        existingOutputs = existingOutputs,
                        outputName = outputName,
                        stepLabel = stepLabel,
                        explicitSelector = sel,
                    )
                }
            }
            listBox.addView(row, LinearLayout.LayoutParams(-1, -2))
        }
        val scroll = ScrollView(overlayContext).apply {
            isVerticalScrollBarEnabled = false
            addView(listBox, LinearLayout.LayoutParams(-1, -2))
        }
        card.addView(scroll, LinearLayout.LayoutParams(-1, dp(190)))
    }

    private fun recordPickedStep(
        card: LinearLayout,
        forOutput: Boolean,
        choice: PickerChoice,
        allChoices: List<PickerChoice>,
        existingOutputs: Set<String>,
        outputName: String?,
        stepLabel: String,
        explicitSelector: JSONObject?,
    ) {
        val recId = recordingId ?: return
        val dId = draftId ?: return
        val field = choice.readField ?: "text"
        io.execute {
            val draftRes = client.getDraft(dId)
            val rev = if (draftRes is ShortcutClient.Result.Ok) draftRes.data.getInt("draftRevision") else draftRevision
            val stepId = "${if (forOutput) "read" else "wait"}_${(System.currentTimeMillis() % 10000)}"
            val step = if (forOutput) {
                JSONObject()
                    .put("op", "read")
                    .put("id", stepId)
                    .put("label", stepLabel.take(60))
                    .put("field", field)
                    .put("output", outputName ?: suggestOutputName(choice, existingOutputs))
                    .put("timeoutMs", 5000)
            } else {
                JSONObject()
                    .put("op", "waitFor")
                    .put("id", stepId)
                    .put("label", stepLabel.take(60))
                    .put("timeoutMs", 10000)
            }
            if (explicitSelector != null) {
                step.put("selector", explicitSelector)
            } else {
                step.put("targetToken", choice.token)
            }
            val res = client.recordStep(recId, rev, UUID.randomUUID().toString(), step)
            main.post {
                if (res is ShortcutClient.Result.Ok) {
                    closePicker()
                    glowView?.pulseCapture()
                    val toastText = if (forOutput) "Captured output: ${outputName ?: stepLabel}" else "Added page check"
                    showNotice(toastText, isWarning = false, tone = TakuToastTone.SUCCESS)
                    pollStatus()
                } else if (res is ShortcutClient.Result.Error) {
                    if (res.code == "TARGET_AMBIGUOUS") {
                        val cands = res.candidates
                        if (cands != null && cands.length() > 0) {
                            showDisambiguationCard(
                                card, forOutput, choice, allChoices, existingOutputs, outputName, stepLabel, cands,
                            )
                        } else {
                            populatePickerCard(
                                card,
                                forOutput,
                                allChoices,
                                existingOutputs,
                                errorBanner = "Multiple controls matched this element. Pick a more specific control.",
                            )
                        }
                    } else if (res.code == "TARGET_STALE") {
                        populatePickerCard(
                            card,
                            forOutput,
                            allChoices,
                            existingOutputs,
                            errorBanner = "Screen changed before selection completed. Reopen to refresh controls.",
                        )
                    } else if (forOutput) {
                        showOutputNameEditor(
                            card,
                            choice,
                            allChoices,
                            existingOutputs,
                            errorMessage = "Could not add step: ${res.code}",
                            initialName = outputName,
                        )
                    } else {
                        populatePickerCard(
                            card,
                            forOutput,
                            allChoices,
                            existingOutputs,
                            errorBanner = "Could not add step: ${res.code}",
                        )
                    }
                }
            }
        }
    }

    private fun pollStatus() {
        val recId = recordingId ?: return
        if (stopping) return
        io.execute {
            val res = client.getRecordingStatus(recId)
            main.post {
                if (stopping) return@post
                when (res) {
                    is ShortcutClient.Result.Ok -> {
                        draftRevision = res.data.optInt("draftRevision", draftRevision)
                        val steps = res.data.optInt("stepCount", 0)
                        val recordedActions = (steps - 1).coerceAtLeast(0)
                        stepCount = recordedActions
                        statusIndicator?.setText("$recordedActions")
                        if (lastObservedSteps >= 0 && steps > lastObservedSteps) {
                            glowView?.pulseCapture()
                        }
                        lastObservedSteps = steps
                        val skipped = res.data.optInt("skippedCount", 0)
                        if (skipped > lastObservedSkipped) {
                            lastObservedSkipped = skipped
                            val reason = res.data.optString("lastSkippedReason").ifBlank {
                                "Tap was skipped — control could not be identified"
                            }
                            showNotice("Skipped tap: $reason", isWarning = true)
                        }
                    }
                    is ShortcutClient.Result.Error -> {
                        if (res.code == "RECORDING_NOT_FOUND") {
                            stopAndCleanup(openReview = false)
                        }
                    }
                }
            }
        }
    }

    private fun stopAndCleanup(openReview: Boolean) {
        if (stopping) return
        stopping = true
        main.removeCallbacks(pollRunnable)
        val recId = recordingId
        val dId = draftId
        removeOverlays()
        if (recId == null) {
            stopSelf()
            return
        }
        io.execute {
            val res = client.endRecording(recId)
            val discarded = (res as? ShortcutClient.Result.Ok)?.data?.optBoolean("discarded", false) == true
            main.post {
                activeRecordingId = null
                activeDraftId = null
                if (openReview) {
                    val returnIntent = Intent(this, ActionRecorderActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        if (!discarded && !dId.isNullOrBlank()) {
                            setClassName(packageName, ActionRecorderActivity.REVIEW_ENTRY)
                            action = ActionRecorderActivity.ACTION_REVIEW_DRAFT
                            putExtra(EXTRA_DRAFT_ID, dId)
                        }
                    }
                    startActivity(returnIntent)
                }
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    /** A tertiary (or [hierarchy]) design-system icon button for the overlay. */
    private fun overlayIconBtn(
        glyph: RecorderGlyph,
        label: CharSequence,
        hierarchy: TakuButtonHierarchy = TakuButtonHierarchy.TERTIARY,
        size: TakuButtonSize = TakuButtonSize.DEFAULT,
        onClick: () -> Unit,
    ): ImageButton = style.iconButton(glyph, label, hierarchy, size = size, onClick = onClick)

    /**
     * Gives an overlay control its own [sizeDp] parent, the touch area the overlay's buttons always
     * had: the library would otherwise widen it through the shared parent, over the draggable pill.
     */
    private fun overlaySlot(button: View, sizeDp: Float): FrameLayout = style.slot(button, sizeDp)

    private fun markSystemOverlay(params: WindowManager.LayoutParams) {
        try {
            WindowManager.LayoutParams::class.java
                .getMethod("setSystemApplicationOverlay", Boolean::class.javaPrimitiveType)
                .invoke(params, true)
        } catch (_: Throwable) {
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun dp(value: Float): Int = style.dp(value)
}
