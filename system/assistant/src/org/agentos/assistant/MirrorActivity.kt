package org.agentos.assistant

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import org.json.JSONObject

/** Read-only by default. Managed input is mediated by the broker's exact screen lease. */
class MirrorActivity : Activity() {
    private enum class Connection { CONNECTING, WAITING_FOR_FRAME, CONNECTED, INTERRUPTED, LEASE_GONE }
    private class LeaseGone : IOException()

    private companion object {
        const val OWNER_FRESHNESS_MS = 3000L
        const val FRAME_POLL_MIN_MS = 200L
        const val FRAME_POLL_MAX_MS = 1600L
        const val STAGE_BG = 0xFF131316.toInt()
        const val STAGE_SURFACE = 0xFF1A1A1F.toInt()
        const val STAGE_RIM_IDLE = 0x26FFFFFF
        const val CARD_SURFACE = 0xFF1F1F25.toInt()
        const val CARD_BORDER = 0x22FFFFFF
        const val PILL_BG = 0x1AFFFFFF
        const val PILL_BORDER = 0x24FFFFFF
        const val STOP_BG = 0x28CC2A4A
        const val STOP_BORDER = 0x45CC2A4A
        const val STOP_FG = 0xFFFF7A91.toInt()
    }

    private lateinit var workspace: WorkspaceUi
    private val main = Handler(Looper.getMainLooper())
    private val commands = Executors.newSingleThreadExecutor()
    private lateinit var preview: ImageView
    private lateinit var stageFrame: FrameLayout
    private lateinit var stageOverlay: LinearLayout
    private lateinit var stageOverlayIcon: ImageView
    private lateinit var stageOverlayTitle: TextView
    private lateinit var stageOverlaySubtitle: TextView
    private lateinit var controlBadge: LinearLayout
    private lateinit var touchRing: View
    private lateinit var appIconWrap: FrameLayout
    private lateinit var statePill: LinearLayout
    private lateinit var resolutionBadge: TextView
    private lateinit var backHeaderBtn: ImageButton
    private lateinit var state: TextView
    private lateinit var details: TextView
    private lateinit var noteCard: LinearLayout
    private lateinit var noteDot: View
    private lateinit var note: TextView
    private var control: ActionPill? = null
    private var stop: ActionPill? = null
    private lateinit var appIcon: ImageView
    private lateinit var edit: ImageButton
    private lateinit var minimize: ImageButton
    private lateinit var exitPreview: ActionPill
    private lateinit var backInApp: LinearLayout
    private lateinit var activityToggle: ImageButton
    private lateinit var statusDot: View
    private var hasFrame = false
    private var requirement: WorkspaceRequirementView? = null
    private var resumeRequest: WorkspaceExecutionRequest? = null
    private var activityRepository: AgentRepository? = null
    private lateinit var activityRows: LinearLayout
    private lateinit var stepRows: LinearLayout
    private lateinit var stepsFrame: FrameLayout
    private lateinit var activityContent: View
    private var activityOpen = false
    private var activityLoading = false
    private var editingRequirement = false
    private var minimizePending = false
    private var resumeUnknown = false
    private var resumeFailed = false
    private var currentScreen: JSONObject? = null
    private var currentPackage = ""
    private val activityPoll = Runnable { loadActivity() }
    private val expireResumeNotice = Runnable { showNote("") }
    private val expireStopLease = Runnable { controls() }
    private var activitySignature = ""
    private var expansion: ConversationExpansion? = null
    @Volatile private var resumed = false
    @Volatile private var userControl = false
    @Volatile private var connection = Connection.CONNECTING
    private var inputPending = false
    @Volatile private var frames: LocalSocket? = null
    @Volatile private var watchGeneration = 0
    @Volatile private var ownerCheckedAt = 0L
    @Volatile private var controlGeneration = 0L
    @Volatile private var controlRevision = -1L
    private var lastObservedControlRevision = -1L
    private var lease: JSONObject? = null
    @Volatile private var allocationId: String? = null
    private var admittedThread: String? = null
    private var returnedToConversation = false
    private var suppressWorkspaceReturn = false
    @Volatile private var width = 720
    @Volatile private var height = 1280
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var downControlRevision = -1L
    private var downControlGeneration = 0L
    private var tracking = false
    private var changing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        WorkspaceUi.applySystemTheme(this)
        super.onCreate(savedInstanceState)
        workspace = WorkspaceUi(this)
        WorkspaceFloatService.hide(this)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::returnToConversation
        )
        try {
            val source = intent
            if (source.hasExtra("threadId") || source.hasExtra("screenKey") || source.hasExtra("generation")) {
                lease = readLease(source)
            }
        } catch (_: Exception) {
            finish()
            return
        }
        allocationId = savedInstanceState?.getString("allocationId") ?: intent.getStringExtra("allocationId")
        if (savedInstanceState?.getBoolean("admittedPreview") == true) admittedThread = lease?.getString("threadId")
        if (savedInstanceState?.getBoolean("releasedPreview") == true) transitionConnection(Connection.LEASE_GONE)
        buildLayout()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("admittedPreview", admittedThread != null)
        outState.putBoolean("releasedPreview", connection == Connection.LEASE_GONE)
        outState.putString("allocationId", allocationId)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        try {
            val next = readLease(intent)
            minimizePending = false
            WorkspaceFloatService.hide(this)
            val nextAllocation = intent.getStringExtra("allocationId")
            if (WorkspaceUi.same(lease, next) && allocationId == nextAllocation && connection != Connection.LEASE_GONE) {
                setIntent(intent)
                minimize.contentDescription = getString(exitLabel())
                if (connection == Connection.CONNECTED) requirement?.start()
                controls()
            } else {
                // Readers and input gates stay bound to one lease for the Activity's lifetime.
                val fresh = Intent(this, MirrorActivity::class.java)
                intent.extras?.let { fresh.putExtras(it) }
                startActivity(fresh)
                suppressWorkspaceReturn = true
                finish()
            }
        } catch (_: Exception) {
            showNote(getString(R.string.workspace_interaction_changed))
        }
    }

    private fun readLease(source: Intent): JSONObject = WorkspaceCommands.request(
        "workspaces/preview",
        JSONObject().put("threadId", source.getStringExtra("threadId"))
            .put("screenKey", source.getStringExtra("screenKey"))
            .put("generation", source.getStringExtra("generation"))
    )

    @Deprecated("Uses the platform back dispatcher")
    override fun onBackPressed() = returnToConversation()

    private fun returnsHome(): Boolean = intent?.getBooleanExtra(AgentFrontendLauncher.RETURN_WORKSPACE_HOME, false) == true

    private fun exitLabel(): Int = if (returnsHome()) R.string.workspace_back else R.string.workspace_interaction_minimize

    override fun finish() {
        // Home launches restore its saved page even if the preview closes before admission.
        // Replacing a lease must not bring Home over the newly opened viewer.
        if (returnsHome() && !suppressWorkspaceReturn && !returnedToConversation) {
            returnedToConversation = true
            AgentFrontendLauncher.returnToWorkspaceHome(this)
        }
        super.finish()
    }

    private fun returnToConversation() {
        if (isFinishing || isDestroyed || returnedToConversation) return
        val thread = admittedThread
        val opened = when {
            returnsHome() -> AgentFrontendLauncher.returnToWorkspaceHome(this)
            thread != null -> AgentFrontendLauncher.openThread(this, thread)
            else -> true
        }
        if (!opened) {
            Toast.makeText(this, R.string.workspace_unavailable_copy, Toast.LENGTH_LONG).show()
            if (connection == Connection.CONNECTED) return
        }
        returnedToConversation = true
        finish()
    }

    private fun buildLayout() {
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = STAGE_BG
        window.navigationBarColor = STAGE_BG
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = 0
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        val root = column()
        root.setBackgroundColor(STAGE_BG)
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            requirement?.setAvailableHeight(bottom - top - root.paddingTop - root.paddingBottom)
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom
            val resized = root.paddingBottom != maxOf(bars.bottom, keyboard)
            root.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard))
            requirement?.setAvailableHeight(root.height - root.paddingTop - root.paddingBottom)
            if (resized && keyboard > bars.bottom) root.post {
                val focused = root.findFocus()
                if (focused is EditText) {
                    val bounds = Rect()
                    focused.getDrawingRect(bounds)
                    focused.requestRectangleOnScreen(bounds, true)
                }
            }
            insets
        }
        setContentView(root)
        root.requestApplyInsets()

        val headingFont = resources.getFont(R.font.space_grotesk_regular)
        val mediumFont = resources.getFont(R.font.hanken_grotesk_medium)
        val bodyFont = resources.getFont(R.font.hanken_grotesk_regular)

        // --- Studio Header Bar ---
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(12), dp(8), dp(12), dp(10))
        }
        backHeaderBtn = headerPillIcon(R.drawable.ic_taku_arrow_left, R.string.workspace_back, ::returnToConversation)
        header.addView(backHeaderBtn, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })

        appIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_tako_mark)
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        appIconWrap = FrameLayout(this).apply {
            background = pillDrawable(0xFF26262C.toInt(), 11, 0x26FFFFFF)
            foreground = pillDrawable(Color.TRANSPARENT, 11, 0x26FFFFFF)
            clipToOutline = true
            addView(appIcon, FrameLayout.LayoutParams(-1, -1))
        }
        header.addView(appIconWrap, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) })

        val labels = column()
        details = TextView(this).apply {
            text = getString(R.string.workspace_interaction_title)
            textSize = 16.5f
            typeface = headingFont
            setTextColor(Color.WHITE)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        state = TextView(this).apply {
            text = getString(R.string.workspace_connecting)
            textSize = 12f
            typeface = mediumFont
            setTextColor(color(R.color.workspace_viewer_secondary))
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusDot = dot(R.color.workspace_viewer_secondary)
        statePill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(statusDot, LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) })
            addView(state, LinearLayout.LayoutParams(-2, -2))
        }
        resolutionBadge = TextView(this).apply {
            text = ""
            textSize = 10.5f
            typeface = mediumFont
            setTextColor(0x99FFFFFF.toInt())
            background = pillDrawable(0x16FFFFFF, 8)
            setPaddingRelative(dp(6), dp(2), dp(6), dp(2))
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val titleLine = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(details, LinearLayout.LayoutParams(0, -2, 1f))
            addView(resolutionBadge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
        }
        labels.addView(titleLine, LinearLayout.LayoutParams(-1, -2))
        labels.addView(statePill, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        header.addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })

        edit = headerPillIcon(R.drawable.ic_taku_edit, R.string.workspace_interaction_edit) {
            setEditingRequirement(!editingRequirement)
        }
        header.addView(edit, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(6) })

        minimize = headerPillIcon(R.drawable.ic_taku_fullscreen_exit, exitLabel()) {
            if (returnsHome()) {
                returnToConversation()
                return@headerPillIcon
            }
            if (connection != Connection.CONNECTED) return@headerPillIcon
            minimizePending = WorkspaceFloatService.show(this, currentScreen) {
                if (minimizePending && connection == Connection.CONNECTED && !isFinishing && !isDestroyed) {
                    minimizePending = false
                    finish()
                }
            }
            if (!minimizePending) showNote(getString(R.string.workspace_interaction_float_unavailable))
        }
        header.addView(minimize, LinearLayout.LayoutParams(dp(40), dp(40)))
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        // --- Hardware-Crafted Live Screen Stage ---
        stageFrame = FrameLayout(this).apply {
            background = pillDrawable(STAGE_SURFACE, 22)
            foreground = pillDrawable(Color.TRANSPARENT, 22, STAGE_RIM_IDLE, strokeDp = 1)
            clipToOutline = true
        }
        preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = getString(R.string.workspace_preview_description)
            setOnTouchListener { _, event -> gesture(event) }
        }
        stageFrame.addView(preview, FrameLayout.LayoutParams(-1, -1))

        // Touch ripple indicator for interactive mode
        touchRing = View(this).apply {
            background = pillDrawable(0x44FF5A1F, 999, color(R.color.taku_brand), strokeDp = 2)
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        stageFrame.addView(touchRing, FrameLayout.LayoutParams(dp(34), dp(34)))

        // Empty / Connecting / Disconnected Stage Placeholder
        stageOverlayIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_taku_window)
            setColorFilter(0xCCFFFFFF.toInt())
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val overlayBadge = FrameLayout(this).apply {
            background = pillDrawable(0x1AFFFFFF, 16, 0x22FFFFFF)
            addView(stageOverlayIcon, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        }
        stageOverlayTitle = TextView(this).apply {
            text = getString(R.string.workspace_connecting)
            textSize = 16f
            typeface = headingFont
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        stageOverlaySubtitle = TextView(this).apply {
            text = getString(R.string.workspace_view_only)
            textSize = 13f
            typeface = bodyFont
            setTextColor(0x99FFFFFF.toInt())
            gravity = Gravity.CENTER
        }
        exitPreview = button(getString(R.string.workspace_interaction_close), R.drawable.ic_taku_arrow_left, ::returnToConversation).apply {
            view.visibility = View.GONE
        }
        stageOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(24), dp(28), dp(24))
            addView(overlayBadge, LinearLayout.LayoutParams(dp(56), dp(56)))
            addView(stageOverlayTitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14) })
            addView(stageOverlaySubtitle, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
            addView(exitPreview.view, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(18) })
        }
        stageFrame.addView(stageOverlay, FrameLayout.LayoutParams(-1, -1))

        // Floating "You have control" Pill at top of stage
        controlBadge = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable(0xE6FF5A1F.toInt(), 16)
            setPaddingRelative(dp(10), dp(5), dp(12), dp(5))
            visibility = View.GONE
            addView(View(this@MirrorActivity).apply {
                background = pillDrawable(Color.WHITE, 4)
            }, LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(6) })
            addView(TextView(this@MirrorActivity).apply {
                text = getString(R.string.workspace_status_user)
                textSize = 11.5f
                typeface = mediumFont
                setTextColor(Color.WHITE)
                includeFontPadding = false
            })
        }
        stageFrame.addView(controlBadge, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = dp(12)
        })

        // Floating Dark-Glass "Back in app" Pill at bottom-left of stage when controlling
        backInApp = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rippleDrawable(0xD91B1B1B.toInt(), 20, 0x33FFFFFF)
            setPaddingRelative(dp(12), dp(8), dp(14), dp(8))
            contentDescription = getString(R.string.workspace_screen_back)
            tooltipText = contentDescription
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener {
                try { input(JSONObject().put("type", "key").put("keyCode", 4)) }
                catch (_: Exception) { showNote(getString(R.string.workspace_input_failed)) }
            }
            val iv = ImageView(this@MirrorActivity).apply {
                setImageResource(R.drawable.ic_taku_arrow_left)
                setColorFilter(Color.WHITE)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(iv, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) })
            addView(TextView(this@MirrorActivity).apply {
                text = getString(R.string.workspace_screen_back)
                textSize = 12.5f
                typeface = mediumFont
                setTextColor(Color.WHITE)
                includeFontPadding = false
            })
        }
        stageFrame.addView(backInApp, FrameLayout.LayoutParams(-2, dp(38), Gravity.BOTTOM or Gravity.START).apply {
            setMargins(dp(12), dp(12), dp(12), dp(12))
        })

        // --- Bottom Control & Telemetry Dock ---
        val footer = column().apply { setPadding(dp(16), dp(10), dp(16), dp(14)) }
        root.addView(WorkspaceFocusScrollView(this, stageFrame, footer), LinearLayout.LayoutParams(-1, 0, 1f))

        // Expandable Agent Activity Telemetry Card
        stepsFrame = FrameLayout(this).apply {
            background = pillDrawable(CARD_SURFACE, 16, CARD_BORDER)
            setPaddingRelative(dp(14), dp(8), dp(6), dp(8))
            minimumHeight = dp(48)
            visibility = View.GONE
        }
        stepRows = column().apply { setPaddingRelative(0, 0, dp(42), 0) }
        stepsFrame.addView(stepRows, FrameLayout.LayoutParams(-1, -2))
        activityToggle = icon(R.drawable.ic_taku_chevron_down, R.string.chat_expand_activity) {
            activityOpen = !activityOpen
            expansion?.toggle("workspace/details")
            activityContent.visibility = if (activityOpen) View.VISIBLE else View.GONE
            activityToggle.rotation = if (activityOpen) 0f else -90f
            activityToggle.contentDescription = getString(if (activityOpen) R.string.chat_collapse_activity else R.string.chat_expand_activity)
        }.apply { rotation = -90f }
        stepsFrame.addView(activityToggle, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.END or Gravity.CENTER_VERTICAL))
        footer.addView(stepsFrame, LinearLayout.LayoutParams(-1, -2))

        activityRows = column().apply {
            background = pillDrawable(CARD_SURFACE, 14, CARD_BORDER)
            setPaddingRelative(dp(14), dp(6), dp(14), dp(10))
        }
        activityContent = activityRows
        activityContent.visibility = View.GONE
        footer.addView(activityContent, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // Status Note Pill
        noteDot = View(this).apply {
            background = pillDrawable(color(R.color.taku_brand), 4)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        note = TextView(this).apply {
            text = ""
            textSize = 13f
            typeface = mediumFont
            setTextColor(0xEBFFFFFF.toInt())
            includeFontPadding = false
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        noteCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable(CARD_SURFACE, 14, CARD_BORDER)
            setPaddingRelative(dp(12), dp(9), dp(12), dp(9))
            visibility = View.GONE
            addView(noteDot, LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(8) })
            addView(note, LinearLayout.LayoutParams(0, -2, 1f))
        }
        footer.addView(noteCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        val origin = lease
        if (origin == null) {
            renderConnection()
            return
        }
        activityRepository = AgentRepository(this)
        expansion = ConversationExpansion(getSharedPreferences("agent-settings", 0), origin.optString("threadId"))
        activityOpen = expansion!!.contains("workspace/details")
        activityToggle.rotation = if (activityOpen) 0f else -90f
        activityToggle.contentDescription = getString(if (activityOpen) R.string.chat_collapse_activity else R.string.chat_expand_activity)
        if (connection == Connection.LEASE_GONE) {
            renderConnection()
            return
        }
        val transport = WorkspaceExecutionRequest.Transport { request, callback ->
            if (request.optString("action") == "executionStatus" || connection == Connection.CONNECTED) {
                NativeClient.async(request, callback)
            } else {
                callback.failed("SCREEN_GENERATION_CHANGED")
            }
        }
        resumeRequest = WorkspaceExecutionRequest(this, origin, "returnAndResume", ::resumeReceipt, transport)
        val requirementView = WorkspaceRequirementView(this, origin, transport)
        requirement = requirementView
        requirementView.visibility = View.GONE
        requirementView.setOnAttentionRequired { setEditingRequirement(true, false) }
        footer.addView(requirementView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })

        val stack = resources.configuration.fontScale > 1.3f
        val actions = LinearLayout(this).apply {
            isBaselineAligned = false
            orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        control = button(getString(R.string.workspace_interaction_take_over), R.drawable.ic_taku_hand) {
            when {
                canCheckResume() -> resumeRequest?.refresh()
                connection != Connection.CONNECTED -> Unit
                returnNeeded() -> resumeRequest?.submit("")
                else -> change("takeControl")
            }
        }
        stop = button(getString(R.string.workspace_interaction_stop), R.drawable.ic_taku_stop) {
            change(if (currentScreen?.optString("controlOwner") == "user") "release" else "pause")
        }
        actions.addView(control!!.view, LinearLayout.LayoutParams(if (stack) -1 else 0, dp(48), if (stack) 0f else 1.35f))
        actions.addView(stop!!.view, LinearLayout.LayoutParams(if (stack) -1 else 0, dp(48), if (stack) 0f else 1f).apply {
            if (stack) topMargin = dp(8) else marginStart = dp(10)
        })
        footer.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        renderConnection()
    }

    private fun setEditingRequirement(value: Boolean, focusInput: Boolean = value) {
        if (value && (connection != Connection.CONNECTED || WorkspaceUi.reviewPending(currentScreen))) return
        val view = requirement ?: return
        editingRequirement = value
        view.visibility = if (value) View.VISIBLE else View.GONE
        edit.setImageResource(if (value) R.drawable.ic_taku_check else R.drawable.ic_taku_edit)
        edit.background = if (value) rippleDrawable(color(R.color.taku_brand), 20) else rippleDrawable(PILL_BG, 20, PILL_BORDER)
        edit.contentDescription = getString(if (value) R.string.workspace_interaction_done_editing else R.string.workspace_interaction_edit)
        if (value) {
            if (focusInput) { view.start(); view.focusInput() }
        } else {
            view.findFocus()?.clearFocus()
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun dp(value: Int) = Math.round(value * resources.displayMetrics.density)
    private fun color(resource: Int) = getColor(resource)
    private fun text(value: String, role: ChatDesign.Role) = TextView(this).apply {
        text = value
        setTextColor(color(R.color.workspace_viewer_foreground))
        includeFontPadding = false
        ChatDesign.text(this, role)
    }
    private fun pillDrawable(fill: Int, radius: Int, stroke: Int? = null, strokeDp: Int = 1) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(strokeDp), stroke)
    }
    private fun rippleDrawable(fill: Int, radius: Int, stroke: Int? = null, strokeDp: Int = 1): android.graphics.drawable.RippleDrawable {
        val highlight = if (fill == Color.WHITE) 0x261B1B1B else 0x33FFFFFF
        return android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(highlight),
            pillDrawable(fill, radius, stroke, strokeDp),
            pillDrawable(Color.WHITE, radius),
        )
    }
    private fun headerPillIcon(resource: Int, label: Int, action: () -> Unit) = ImageButton(this).apply {
        setImageResource(resource)
        setColorFilter(Color.WHITE)
        scaleType = ImageView.ScaleType.FIT_CENTER
        contentDescription = getString(label)
        tooltipText = contentDescription
        background = rippleDrawable(PILL_BG, 20, PILL_BORDER)
        setPadding(dp(10), dp(10), dp(10), dp(10))
        setOnClickListener { action() }
    }
    private fun icon(resource: Int, label: Int, action: () -> Unit) = ImageButton(this).apply {
        setImageResource(resource)
        setColorFilter(color(R.color.workspace_viewer_foreground))
        contentDescription = getString(label)
        setBackgroundColor(Color.TRANSPARENT)
        setPadding(dp(12), dp(12), dp(12), dp(12))
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        setOnClickListener { action() }
    }
    private fun surface(resource: Int, radius: Int) = GradientDrawable().apply {
        setColor(color(resource))
        cornerRadius = dp(radius).toFloat()
    }
    private fun dot(resource: Int) = View(this).apply {
        background = surface(resource, 999)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private inner class ActionPill(initialLabel: String, initialIcon: Int, action: () -> Unit) {
        val iconView = ImageView(this@MirrorActivity).apply {
            setImageResource(initialIcon)
            setColorFilter(Color.WHITE)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val labelView = TextView(this@MirrorActivity).apply {
            text = initialLabel
            textSize = 14.5f
            typeface = resources.getFont(R.font.hanken_grotesk_medium)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val view = LinearLayout(this@MirrorActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = rippleDrawable(PILL_BG, 16, PILL_BORDER)
            minimumHeight = dp(48)
            setPaddingRelative(dp(16), dp(10), dp(16), dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
            addView(iconView, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
            addView(labelView, LinearLayout.LayoutParams(-2, -2))
        }

        fun style(bg: Int, fg: Int, iconRes: Int, labelRes: Int? = null, stroke: Int? = null) {
            if (labelRes != null) labelView.setText(labelRes)
            iconView.setImageResource(iconRes)
            iconView.setColorFilter(fg)
            labelView.setTextColor(fg)
            view.background = rippleDrawable(bg, 16, stroke)
        }
    }

    private fun button(label: String, icon: Int, action: () -> Unit) = ActionPill(label, icon, action)

    private fun showNote(value: String) {
        if (!::note.isInitialized) return
        main.removeCallbacks(expireResumeNotice)
        note.text = value
        noteCard.visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun returnNeeded(): Boolean = WorkspaceUi.returnNeeded(currentScreen)

    private fun resumeReceipt(record: JSONObject) {
        val status = record.optString("status")
        resumeUnknown = status == "unknown" || record.optBoolean("requiresReconciliation")
        resumeFailed = status == "failed" && !record.optBoolean("requiresReconciliation")
        if (WorkspaceExecutionRequest.unresolved(record)) {
            ++controlGeneration
            userControl = false
            controlRevision = -1
            cancelGesture()
        }
        when {
            status == "pending" -> showNote(getString(R.string.workspace_interaction_resuming))
            resumeUnknown -> showNote(getString(R.string.workspace_interaction_unknown))
            status == "failed" -> showNote(WorkspaceRequirementView.error(this, record.optString("error")))
            status == "accepted" -> {
                val remaining = WorkspaceRequirementView.acceptedNoticeRemaining(record, System.currentTimeMillis())
                showNote(if (remaining > 0) getString(R.string.workspace_interaction_resume_accepted) else "")
                if (remaining > 0) main.postDelayed(expireResumeNotice, remaining)
            }
        }
        controls()
    }

    private fun loadActivity() {
        val repository = activityRepository ?: return
        val origin = lease ?: return
        if (!resumed || activityLoading) return
        activityLoading = true
        val token = watchGeneration
        repository.snapshot(origin.optString("threadId"), object : AgentRepository.Callback<JSONObject> {
            override fun ready(snapshot: JSONObject) {
                if (!resumed || token != watchGeneration || isFinishing || isDestroyed) return
                activityLoading = false
                try {
                    snapshot.optJSONObject("thread")?.let { thread ->
                        var entries = ArrayList<AgentConversation.Entry>()
                        for (entry in AgentConversation.read(thread).entries) {
                            if (entry.kind == AgentConversation.Kind.TOOL && entry.type != "contextCompaction" &&
                                entry.type != "enteredReviewMode" && entry.type != "exitedReviewMode") entries.add(entry)
                        }
                        if (entries.size > 4) {
                            val chosen = HashSet<String>()
                            for (index in entries.lastIndex downTo 0) {
                                if (chosen.size >= 4) break
                                if (stepWorking(entries[index].item)) chosen.add(entries[index].key())
                            }
                            for (index in entries.lastIndex downTo 0) {
                                if (chosen.size >= 4) break
                                chosen.add(entries[index].key())
                            }
                            val visible = ArrayList<AgentConversation.Entry>()
                            for (entry in entries) if (entry.key() in chosen) visible.add(entry)
                            entries = visible
                        }
                        bindActivity(entries, snapshot.optJSONObject("native"))
                    }
                } catch (_: Exception) {
                    // Unavailable history cannot supply progress.
                }
                main.postDelayed(activityPoll, 2000)
            }
            override fun failed(message: String) {
                if (!resumed || token != watchGeneration || isFinishing || isDestroyed) return
                activityLoading = false
                main.postDelayed(activityPoll, 2000)
            }
        })
    }

    private fun bindActivity(entries: List<AgentConversation.Entry>, nativeState: JSONObject?) {
        val outputs = nativeState?.optJSONObject("outputs")
        val signature = buildString {
            for (entry in entries) append(entry.key()).append(entry.item.toString()).append(outputs?.optString(entry.id) ?: "")
        }
        if (signature == activitySignature) return
        activitySignature = signature
        stepsFrame.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        activityContent.visibility = if (activityOpen && entries.isNotEmpty()) View.VISIBLE else View.GONE
        stepRows.removeAllViews()
        activityRows.removeAllViews()
        val labels = WorkspaceUi.toolLabels(this)
        for ((index, entry) in entries.withIndex()) {
            var title = NativeToolPresentation.title(entry.item, labels)
            if (entry.type == "commandExecution") title = getString(R.string.workspace_interaction_task_step)
            if (title == entry.item.optString("tool") || title.contains("__") || title.contains("functions."))
                title = getString(R.string.workspace_interaction_app_step)
            val stepStatus = NativeToolPresentation.status(entry.item, labels)
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(4)) }
            row.addView(dot(stepColor(entry.item)), LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) })
            val label = text(title, ChatDesign.Role.META).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(color(if (stepWorking(entry.item)) R.color.workspace_viewer_foreground else R.color.workspace_viewer_secondary))
            }
            row.addView(label, LinearLayout.LayoutParams(-1, -2))
            row.contentDescription = title + if (stepStatus.isEmpty()) "" else ". $stepStatus"
            stepRows.addView(row, LinearLayout.LayoutParams(-1, -2))
            if (index < entries.lastIndex) {
                val divider = View(this).apply { setBackgroundColor(color(R.color.workspace_viewer_border)) }
                stepRows.addView(divider, LinearLayout.LayoutParams(-1, dp(1)))
            }
            activityRows.addView(text(title + if (stepStatus.isEmpty()) "" else " · $stepStatus", ChatDesign.Role.META_MEDIUM).apply {
                setPadding(0, dp(8), 0, dp(4))
            })
            val value = NativeToolPresentation.details(entry.item, outputs?.optString(entry.id) ?: "", labels)
            if (value.isNotEmpty()) activityRows.addView(text(value, ChatDesign.Role.META).apply {
                setTextColor(color(R.color.workspace_viewer_secondary))
                setTextIsSelectable(true)
                setPadding(0, 0, 0, dp(8))
            })
        }
    }

    private fun stepWorking(item: JSONObject) = item.optString("status") == "inProgress" || item.optString("status") == "in_progress"
    private fun stepColor(item: JSONObject): Int {
        if (item.opt("success") == false || item.optString("status") == "failed" || item.optString("status") == "errored" ||
            item.optString("type") == "commandExecution" && item.has("exitCode") && !item.isNull("exitCode") && item.optInt("exitCode") != 0)
            return R.color.taku_status_error
        if (stepWorking(item)) return R.color.taku_status_attention
        if (item.optString("status") == "completed") return R.color.taku_status_success
        return R.color.taku_status_waiting
    }

    override fun onResume() {
        super.onResume()
        if (!::preview.isInitialized || isFinishing) return
        resumed = true
        val token = ++watchGeneration
        if (connection != Connection.LEASE_GONE) {
            resumeRequest?.start()
            requirement?.start()
        }
        loadActivity()
        if (connection != Connection.LEASE_GONE) Thread({ watch(token) }, "workspace-preview").start()
    }

    override fun onPause() {
        stopWatching()
        super.onPause()
    }

    private fun stopWatching() {
        resumed = false
        userControl = false
        transitionConnection(Connection.CONNECTING)
        ownerCheckedAt = 0
        changing = false
        inputPending = false
        controlRevision = -1
        cancelGesture()
        ++watchGeneration
        ++controlGeneration
        try { frames?.close() } catch (_: Exception) {}
        cancelMinimize()
        main.removeCallbacks(activityPoll)
        main.removeCallbacks(expireResumeNotice)
        main.removeCallbacks(expireStopLease)
        activityLoading = false
        resumeRequest?.stop()
        requirement?.stop()
        if (editingRequirement) setEditingRequirement(false)
        if (::preview.isInitialized && !isFinishing && !isDestroyed) {
            hasFrame = false
            preview.setImageDrawable(null)
            renderConnection()
        }
    }

    override fun onDestroy() {
        stopWatching()
        commands.shutdownNow()
        activityRepository?.close()
        super.onDestroy()
    }

    private fun cancelMinimize() {
        if (!minimizePending) return
        minimizePending = false
        WorkspaceFloatService.hide(this)
    }

    private class Channel(name: String) : Closeable {
        val socket = LocalSocket()
        private val request: PrintWriter
        private val response: DataInputStream
        init {
            try {
                socket.connect(LocalSocketAddress("/data/local/agentos/runtime/sockets/$name", LocalSocketAddress.Namespace.FILESYSTEM))
                socket.soTimeout = 8000
                val uid = socket.peerCredentials.uid
                if (uid != 0 && uid != 1000 && uid != 2000) throw IOException("SCREEN_HOST_IDENTITY")
            } catch (failure: Exception) {
                try { socket.close() } catch (_: Exception) {}
                throw failure
            }
            request = PrintWriter(OutputStreamWriter(socket.outputStream, StandardCharsets.UTF_8), true)
            response = DataInputStream(socket.inputStream)
        }
        fun call(value: String): ByteArray {
            request.println(value)
            val size = response.readInt()
            if (size < 0 || size > 4_000_000) throw IOException("INVALID_FRAME_SIZE")
            return ByteArray(size).also { response.readFully(it) }
        }
        override fun close() = socket.close()
    }

    private fun verifyLease(): JSONObject? {
        val origin = lease ?: return null
        val entries = WorkspaceCommands.call(this, "workspaces/list", JSONObject().put("threadId", origin.getString("threadId")), Process.myUid())
            .getJSONArray("screens")
        for (index in 0 until entries.length()) {
            val current = entries.getJSONObject(index)
            if (WorkspaceUi.same(origin, current)) {
                val status = current.optString("status")
                if (!current.getBoolean("admitted")) throw LeaseGone()
                if (!WorkspaceUi.sameAllocation(origin, allocationId, current)) throw LeaseGone()
                if (allocationId == null) allocationId = current.optString("allocationId").ifEmpty { null }
                if (status == "unavailable" || status == "rebind_required" || status == "stale" || status == "disconnected")
                    throw IOException("SCREEN_REBIND_REQUIRED")
                return current
            }
        }
        throw LeaseGone()
    }

    private fun validateHost(channel: Channel, meta: JSONObject, binding: JSONObject?) {
        val peer = channel.socket.peerCredentials
        if (meta.getInt("uid") != peer.uid || meta.getInt("pid") != peer.pid || meta.getInt("displayId") <= 0)
            throw IOException("SCREEN_HOST_IDENTITY")
        if (binding != null) {
            val origin = lease ?: throw IOException("INVALID_SCREEN_LEASE")
            val key = origin.getString("screenKey")
            if (key != meta.getString("screenKey") || origin.getString("generation") != meta.getString("generation") ||
                binding.getInt("displayId") != meta.getInt("displayId") || "taku-mirror-$key" != meta.getString("mirrorSocket") ||
                "Taku-Independent-Screen-$key" != meta.getString("name")) throw IOException("SCREEN_GENERATION_CHANGED")
        } else if (meta.optString("screenKey") != "default" || meta.optString("mirrorSocket") != "taku-mirror")
            throw IOException("SCREEN_HOST_IDENTITY")
        val x = meta.getInt("width")
        val y = meta.getInt("height")
        if (x < 1 || y < 1 || x > 4096 || y > 4096) throw IOException("INVALID_SCREEN_SIZE")
        width = x
        height = y
    }

    private fun watching(token: Int): Boolean = resumed && token == watchGeneration && connection != Connection.LEASE_GONE

    private fun watch(token: Int) {
        val socketName = lease?.let { "taku-mirror-${it.getString("screenKey")}" } ?: "taku-mirror"
        // Whether this viewer has reached the screen's own socket. Once it has, an error is an
        // interruption to reconnect from, not a reason to fetch every frame through the broker.
        var direct = false
        while (watching(token)) {
            try {
                var binding = verifyLease()
                var checked = SystemClock.elapsedRealtime()
                if (!watching(token)) return
                owner(binding, token, checked)
                Channel(socketName).use { channel ->
                    if (!watching(token)) return
                    frames = channel.socket
                    validateHost(channel, JSONObject(String(channel.call("status"), StandardCharsets.UTF_8)), binding)
                    direct = true
                    main.post {
                        if (watching(token) && !isFinishing && !isDestroyed) updateConnection(Connection.WAITING_FOR_FRAME)
                    }
                    owner(binding, token, checked)
                    while (watching(token)) {
                        if (SystemClock.elapsedRealtime() - checked > 1500) {
                            binding = verifyLease()
                            checked = SystemClock.elapsedRealtime()
                            validateHost(channel, JSONObject(String(channel.call("status"), StandardCharsets.UTF_8)), binding)
                            owner(binding, token, checked)
                        }
                        val jpeg = channel.call("frame")
                        if (jpeg.isNotEmpty()) {
                            val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                            if (bitmap != null) main.post {
                                if (watching(token) && !isFinishing && !isDestroyed) showFrame(bitmap)
                                else bitmap.recycle()
                            }
                        }
                        Thread.sleep(200)
                    }
                }
            } catch (_: LeaseGone) {
                if (transitionConnection(Connection.LEASE_GONE)) main.post {
                    if (!isDestroyed && !isFinishing) applyConnection()
                }
                return
            } catch (error: Exception) {
                android.util.Log.w("MirrorActivity", "watch stream interrupted: ${error.javaClass.simpleName}: ${error.message}")
                if (lease != null && error is IOException && !direct && watching(token)) {
                    try {
                        watchViaBroker(token)
                        return
                    } catch (_: LeaseGone) {
                        if (transitionConnection(Connection.LEASE_GONE)) main.post {
                            if (!isDestroyed && !isFinishing) applyConnection()
                        }
                        return
                    } catch (brokerError: Exception) {
                        android.util.Log.w("MirrorActivity", "broker frame stream interrupted: ${brokerError.javaClass.simpleName}: ${brokerError.message}")
                    }
                }
                main.post {
                    if (watching(token) && !isFinishing && !isDestroyed) updateConnection(Connection.INTERRUPTED)
                }
                try { Thread.sleep(1200) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            } finally {
                if (token == watchGeneration) frames = null
            }
        }
    }

    private fun watchViaBroker(token: Int) {
        val origin = lease ?: return
        var binding = verifyLease()
        var checked = SystemClock.elapsedRealtime()
        if (!watching(token)) return
        owner(binding, token, checked)
        main.post {
            if (watching(token) && !isFinishing && !isDestroyed && !hasFrame) {
                updateConnection(Connection.WAITING_FOR_FRAME)
            }
        }
        // Back off while identical frames arrive, without relying on a hash collision check.
        var lastFrame: String? = null
        var idleMs = FRAME_POLL_MIN_MS
        while (watching(token)) {
            if (SystemClock.elapsedRealtime() - checked > 1500) {
                binding = verifyLease()
                checked = SystemClock.elapsedRealtime()
                owner(binding, token, checked)
            }
            val request = JSONObject(origin.toString())
            allocationId?.let { request.put("allocationId", it) }
            val reply = WorkspaceCommands.call(this, "workspaces/frame", request, Process.myUid())
            val x = reply.optInt("width", width)
            val y = reply.optInt("height", height)
            if (x in 1..4096 && y in 1..4096) {
                width = x
                height = y
            }
            val encoded = reply.optString("frameBase64", "")
            if (encoded.isNotEmpty() && encoded == lastFrame) {
                idleMs = (idleMs * 2).coerceAtMost(FRAME_POLL_MAX_MS)
            } else if (encoded.isNotEmpty()) {
                lastFrame = encoded
                idleMs = FRAME_POLL_MIN_MS
                val jpeg = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
                val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                if (bitmap != null) main.post {
                    if (watching(token) && !isFinishing && !isDestroyed) showFrame(bitmap)
                    else bitmap.recycle()
                }
            }
            Thread.sleep(idleMs)
        }
    }

    @Synchronized
    private fun transitionConnection(next: Connection): Boolean {
        if (connection == next || connection == Connection.LEASE_GONE) return false
        connection = next
        return true
    }

    private fun updateConnection(next: Connection) {
        if (transitionConnection(next)) applyConnection()
    }

    private fun applyConnection() {
        val next = connection
        if (next == Connection.INTERRUPTED || next == Connection.LEASE_GONE) {
            ++controlGeneration
            userControl = false
            controlRevision = -1
            cancelGesture()
            hasFrame = false
            preview.setImageDrawable(null)
            cancelMinimize()
            if (editingRequirement) setEditingRequirement(false)
            requirement?.stop()
            resumeRequest?.stop()
            if (next == Connection.INTERRUPTED && resumed) {
                resumeRequest?.start()
                requirement?.start()
            }
            if (next == Connection.LEASE_GONE) {
                changing = false
                inputPending = false
                showNote("")
                main.removeCallbacks(expireStopLease)
                try { frames?.close() } catch (_: Exception) {}
            }
        } else if (next == Connection.CONNECTED) {
            requirement?.start()
            if (requirement?.needsAttention() == true) setEditingRequirement(true, false)
        }
        renderConnection()
    }

    private fun owner(current: JSONObject?, token: Int, checkedAt: Long = SystemClock.elapsedRealtime()) {
        val apply = Runnable {
            if (!watching(token) || isFinishing || isDestroyed) return@Runnable
            val revision = current?.optLong("controlRevision", -1) ?: -1
            if (changing || revision < lastObservedControlRevision) return@Runnable
            val owned = current != null && current.optString("controlOwner") == "user" && revision >= 0 && resumeRequest?.busy() != true
            if (revision != controlRevision || owned != userControl) { ++controlGeneration; cancelGesture() }
            lastObservedControlRevision = revision
            controlRevision = revision
            userControl = owned
            ownerCheckedAt = checkedAt
            main.removeCallbacks(expireStopLease)
            main.postDelayed(expireStopLease, (checkedAt + OWNER_FRESHNESS_MS + 1 - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            currentScreen = current
            if (current != null && current.optBoolean("admitted") && WorkspaceUi.same(lease, current)) admittedThread = current.getString("threadId")
            details.text = if (current == null) getString(R.string.workspace_interaction_title)
                else workspace.appLabel(current)
            if (current != null && current.optString("packageName") != currentPackage) {
                currentPackage = current.optString("packageName")
                try { appIcon.setImageDrawable(packageManager.getApplicationIcon(currentPackage)) }
                catch (_: Exception) { appIcon.setImageResource(R.drawable.ic_tako_mark) }
            }
            renderConnection()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run() else main.post(apply)
    }

    private fun fullStatus(screen: JSONObject): String {
        if (screen.optString("controlOwner") == "user") return workspace.status(screen)
        if (screen.optBoolean("resumeRequired") && !screen.optBoolean("canResume")) return getString(R.string.workspace_interaction_paused)
        return workspace.status(screen)
    }

    private fun renderConnection() {
        val screen = currentScreen
        val label = when (connection) {
            Connection.CONNECTING -> getString(R.string.workspace_connecting)
            Connection.WAITING_FOR_FRAME -> getString(R.string.workspace_waiting_frame)
            Connection.CONNECTED -> when {
                changing -> getString(R.string.workspace_action_pending)
                inputPending -> getString(R.string.workspace_input_pending)
                screen != null -> fullStatus(screen)
                else -> getString(R.string.workspace_view_only)
            }
            Connection.INTERRUPTED -> getString(R.string.workspace_interaction_reconnecting)
            Connection.LEASE_GONE -> getString(R.string.workspace_connection_lost)
        }
        if (state.text != label) {
            state.text = label
        }
        val dotColor = when (connection) {
            Connection.INTERRUPTED, Connection.LEASE_GONE -> R.color.taku_status_error
            Connection.CONNECTED -> screen?.let(::screenStatusColor) ?: R.color.workspace_viewer_secondary
            else -> R.color.workspace_viewer_secondary
        }
        (statusDot.background as GradientDrawable).setColor(color(dotColor))
        renderStageChrome()
        controls()
    }

    private fun showFrame(bitmap: android.graphics.Bitmap) {
        val first = !hasFrame
        hasFrame = true
        preview.setImageBitmap(bitmap)
        if (connection != Connection.CONNECTED) updateConnection(Connection.CONNECTED)
        // Most frames change only the picture. What surrounds it is redrawn for the first frame
        // and for a new size.
        else if (first || resolutionBadge.text.toString() != "${width}×${height}") renderStageChrome()
    }

    private fun renderStageChrome() {
        val connected = connection == Connection.CONNECTED
        val interactive = connected && userControl
        stageFrame.foreground = pillDrawable(
            Color.TRANSPARENT,
            22,
            if (interactive) color(R.color.taku_brand) else STAGE_RIM_IDLE,
            strokeDp = if (interactive) 2 else 1,
        )
        controlBadge.visibility = if (interactive) View.VISIBLE else View.GONE
        if (connected && width > 0 && height > 0) {
            resolutionBadge.text = "${width}×${height}"
            resolutionBadge.visibility = View.VISIBLE
        } else {
            resolutionBadge.visibility = View.GONE
        }

        val showPlaceholder = !hasFrame || !connected
        stageOverlay.visibility = if (showPlaceholder) View.VISIBLE else View.GONE
        if (showPlaceholder) {
            val isErr = connection == Connection.INTERRUPTED || connection == Connection.LEASE_GONE
            stageOverlayIcon.setImageResource(if (isErr) R.drawable.ic_taku_info else R.drawable.ic_taku_window)
            stageOverlayIcon.setColorFilter(if (isErr) STOP_FG else 0xCCFFFFFF.toInt())
            stageOverlayTitle.text = when (connection) {
                Connection.CONNECTING -> getString(R.string.workspace_connecting)
                Connection.WAITING_FOR_FRAME -> getString(R.string.workspace_waiting_frame)
                Connection.INTERRUPTED -> getString(R.string.workspace_interaction_reconnecting)
                Connection.LEASE_GONE -> getString(R.string.workspace_connection_lost)
                Connection.CONNECTED -> getString(R.string.workspace_waiting_frame)
            }
            stageOverlaySubtitle.text = when (connection) {
                Connection.LEASE_GONE -> getString(R.string.workspace_error_changed)
                Connection.INTERRUPTED -> getString(R.string.workspace_unavailable_copy)
                else -> getString(R.string.workspace_view_only)
            }
        }
    }

    private fun showTouchRipple(viewX: Float, viewY: Float) {
        if (!::touchRing.isInitialized) return
        touchRing.animate().cancel()
        val half = dp(17).toFloat()
        touchRing.translationX = (viewX - half).coerceIn(0f, (stageFrame.width - dp(34)).coerceAtLeast(0).toFloat())
        touchRing.translationY = (viewY - half).coerceIn(0f, (stageFrame.height - dp(34)).coerceAtLeast(0).toFloat())
        touchRing.scaleX = 0.55f
        touchRing.scaleY = 0.55f
        touchRing.alpha = 0.95f
        touchRing.visibility = View.VISIBLE
        touchRing.animate()
            .scaleX(1.35f)
            .scaleY(1.35f)
            .alpha(0f)
            .setDuration(260L)
            .withEndAction { touchRing.visibility = View.GONE }
            .start()
    }

    private fun screenStatusColor(screen: JSONObject): Int {
        val status = screen.optString("status")
        val owner = screen.optString("controlOwner")
        if (status == "unavailable" || status == "failed" || status == "disconnected") return R.color.taku_status_error
        if (owner == "paused" || owner == "user" || screen.optBoolean("resumeRequired")) return R.color.workspace_viewer_secondary
        return when {
            screen.optString("activeTurnId").isNotEmpty() || status == "running" || status == "working" ||
                screen.optBoolean("waitingForUser") -> R.color.taku_status_attention
            status == "ready" && owner != "stopping" -> R.color.taku_status_success
            else -> R.color.workspace_viewer_secondary
        }
    }

    private fun controls() {
        val connected = connection == Connection.CONNECTED
        val released = connection == Connection.LEASE_GONE
        val pending = resumeRequest?.busy() == true
        val review = WorkspaceUi.reviewPending(currentScreen)
        edit.setActionEnabled(connected && !changing && !review)
        if (review && editingRequirement) setEditingRequirement(false)
        edit.visibility = if (connected && lease != null) View.VISIBLE else View.GONE
        minimize.visibility = if (connected && lease != null) View.VISIBLE else View.GONE
        exitPreview.view.visibility = if (released || lease == null) View.VISIBLE else View.GONE
        exitPreview.style(
            bg = Color.WHITE,
            fg = color(R.color.taku_ink),
            iconRes = R.drawable.ic_taku_arrow_left,
            labelRes = when {
                returnsHome() -> R.string.workspace_back
                admittedThread != null -> R.string.workspace_interaction_back_to_conversation
                else -> R.string.workspace_interaction_close
            },
        )

        backInApp.visibility = if (connected && userControl) View.VISIBLE else View.GONE
        backInApp.setActionEnabled(connected && userControl && !changing && !pending && freshOwner())
        control?.apply {
            view.visibility = if (released) View.GONE else View.VISIBLE
            val returning = returnNeeded() && !canCheckResume() && !review
            val icon = when {
                canCheckResume() -> R.drawable.ic_taku_refresh
                returning -> R.drawable.ic_taku_play
                else -> R.drawable.ic_taku_hand
            }
            when {
                canCheckResume() -> style(PILL_BG, Color.WHITE, icon, controlLabel(), PILL_BORDER)
                returning -> style(color(R.color.taku_brand), Color.WHITE, icon, controlLabel())
                else -> style(Color.WHITE, color(R.color.taku_ink), icon, controlLabel())
            }
            view.setActionEnabled(!changing && (canCheckResume() || connected && (review || !pending)))
        }
        stop?.apply {
            view.visibility = if (released) View.GONE else View.VISIBLE
            style(STOP_BG, STOP_FG, R.drawable.ic_taku_stop, R.string.workspace_interaction_stop, STOP_BORDER)
            // An uncertain resume receipt cannot take away the user's exact-lease interrupt.
            view.setActionEnabled(!changing && freshStopLease())
        }
    }

    private fun View.setActionEnabled(enabled: Boolean) {
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.45f
    }

    private fun canCheckResume() = resumeUnknown && connection != Connection.LEASE_GONE &&
        !WorkspaceUi.reviewPending(currentScreen)

    private fun freshOwner(): Boolean {
        val checkedAt = ownerCheckedAt
        return checkedAt > 0 && SystemClock.elapsedRealtime() - checkedAt <= OWNER_FRESHNESS_MS
    }

    private fun freshStopLease(): Boolean {
        val screen = currentScreen ?: return false
        return connection != Connection.LEASE_GONE && freshOwner() && screen.optBoolean("admitted") &&
            !screen.optBoolean("stopping") && screen.optLong("controlRevision", -1) >= 0
    }

    private fun controlLabel() = when {
        WorkspaceUi.reviewPending(currentScreen) -> R.string.workspace_interaction_take_over
        resumeUnknown -> R.string.workspace_interaction_check_status
        returnNeeded() -> if (resumeFailed) R.string.workspace_interaction_retry_continue else R.string.workspace_interaction_return_continue
        else -> R.string.workspace_interaction_take_over
    }

    private fun change(action: String) {
        val origin = lease ?: return
        val releasing = action == "release"
        val stopping = releasing || action == "pause"
        if (changing) return
        if (if (stopping) !freshStopLease() else connection != Connection.CONNECTED) {
            controls()
            return
        }
        val request = JSONObject(origin.toString()).put("allocationId", allocationId)
        if (stopping) request.put("controlRevision", currentScreen!!.getLong("controlRevision"))
        changing = true
        ++controlGeneration
        controlRevision = -1
        cancelGesture()
        userControl = false
        renderConnection()
        val token = watchGeneration
        val controlToken = controlGeneration
        NativeClient.io.execute {
            try {
                if (!watching(token)) return@execute
                val canDispatch = if (stopping) freshOwner()
                    else connection == Connection.CONNECTED && controlToken == controlGeneration
                val result = if (canDispatch) WorkspaceCommands.call(this, "workspaces/$action", request, Process.myUid()) else null
                main.post {
                    if (token != watchGeneration || isFinishing || isDestroyed) return@post
                    changing = false
                    if (releasing && result != null) {
                        updateConnection(Connection.LEASE_GONE)
                        returnToConversation()
                        return@post
                    }
                    val screen = result?.optJSONObject("screen")?.takeIf {
                        WorkspaceUi.sameAllocation(origin, allocationId, it) && it.optBoolean("admitted")
                    }
                    if (screen != null) owner(screen, token)
                    if (stopping && screen != null && screen.optString("controlOwner") == "paused" &&
                        screen.optString("activeTurnId").isEmpty() && !screen.optBoolean("stopping")) {
                        returnToConversation()
                    } else if (result != null) {
                        showNote(if (stopping) getString(R.string.workspace_interaction_stop_unconfirmed) else "")
                    }
                    renderConnection()
                }
            } catch (error: Exception) {
                main.post {
                    if (!watching(token) || isFinishing || isDestroyed) return@post
                    changing = false
                    userControl = false
                    cancelGesture()
                    showNote(workspace.error(error.message))
                    renderConnection()
                }
            }
        }
    }

    private fun gesture(event: MotionEvent): Boolean {
        if (connection != Connection.CONNECTED || !userControl || changing || !freshOwner()) {
            cancelGesture()
            return false
        }
        val scale = minOf(preview.width.toFloat() / width, preview.height.toFloat() / height)
        if (scale <= 0) return false
        val left = (preview.width - width * scale) / 2
        val top = (preview.height - height * scale) / 2
        val x = (event.x - left) / scale
        val y = (event.y - top) / scale
        if (event.actionMasked == MotionEvent.ACTION_CANCEL || x < 0 || y < 0 || x >= width || y >= height) {
            cancelGesture()
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            preview.parent.requestDisallowInterceptTouchEvent(true)
            tracking = true
            downX = x
            downY = y
            downAt = event.eventTime
            downControlRevision = controlRevision
            downControlGeneration = controlGeneration
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_UP && tracking) {
            cancelGesture()
            if (downControlRevision != controlRevision || downControlGeneration != controlGeneration) return true
            val duration = event.eventTime - downAt
            val distance = Math.hypot((x - downX).toDouble(), (y - downY).toDouble()).toFloat()
            try {
                val command = JSONObject()
                if (distance < 18 && duration < 500) {
                    showTouchRipple(event.x, event.y)
                    command.put("type", "tap").put("x", Math.round(x)).put("y", Math.round(y))
                } else command.put("type", "swipe").put("fromX", Math.round(downX)).put("fromY", Math.round(downY))
                    .put("toX", Math.round(x)).put("toY", Math.round(y)).put("durationMs", maxOf(150L, minOf(1200L, duration)))
                input(command, downControlRevision, downControlGeneration)
                preview.performClick()
            } catch (_: Exception) { showNote(getString(R.string.workspace_input_failed)) }
        }
        return true
    }

    private fun cancelGesture() {
        tracking = false
        if (::preview.isInitialized) preview.parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun input(input: JSONObject, revision: Long = controlRevision, controlToken: Long = controlGeneration) {
        val origin = lease ?: return
        if (!resumed || !userControl || revision < 0 || revision != controlRevision || controlToken != controlGeneration ||
            connection != Connection.CONNECTED || changing || inputPending || !freshOwner()) return
        val request = JSONObject().put("threadId", origin.getString("threadId")).put("screenKey", origin.getString("screenKey"))
            .put("generation", origin.getString("generation")).put("controlRevision", revision).put("input", input)
        val token = watchGeneration
        inputPending = true
        renderConnection()
        commands.execute {
            var failed = false
            try {
                if (!watching(token) || connection != Connection.CONNECTED || !userControl || revision != controlRevision ||
                    controlToken != controlGeneration || !freshOwner()) return@execute
                WorkspaceCommands.call(this, "workspaces/input", request, Process.myUid())
            } catch (_: Exception) {
                failed = true
            } finally {
                main.post {
                    if (!watching(token) || isFinishing || isDestroyed) return@post
                    inputPending = false
                    if (failed && controlToken == controlGeneration && revision == controlRevision) {
                        userControl = false
                        cancelGesture()
                        showNote(getString(R.string.workspace_input_failed))
                    }
                    renderConnection()
                }
            }
        }
    }
}
