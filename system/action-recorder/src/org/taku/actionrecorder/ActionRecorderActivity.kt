package org.taku.actionrecorder

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.SpannableString
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * Action Recorder: preinstalled launcher app for recording, editing, testing, running, and
 * repairing Taku Shortcuts, styled strictly with Taku OS design foundations (`taku_colors.xml`,
 * Space Grotesk / Hanken Grotesk, `#F1F1F3` wall, `#FFFFFF` hairline-bordered cards, `#1B1B1B`
 * primary ink, and `#FF5A1F` Taku Orange recording accent).
 */
class ActionRecorderActivity : Activity() {
    companion object {
        const val ACTION_REVIEW_DRAFT = "org.taku.actionrecorder.ACTION_REVIEW_DRAFT"
    }

    private enum class Screen { LIBRARY, COUNTDOWN, DELEGATE, RECORD, REVIEW }
    private enum class RecordMode { RECORD, EXPLORE }

    private data class InspectedToken(
        val token: String,
        val nodeId: Int,
        val parentId: Int?,
        val resourceId: String?,
        val className: String?,
        val text: String?,
        val contentDescription: String?,
        val heading: Boolean,
        val bounds: Rect,
        val eligibleOps: Set<String>,
        val readFields: List<String>,
        val previewValues: JSONObject,
    ) {
        fun roleTag(): String = when {
            className == "android.webkit.WebView" -> "Document title (WebView)"
            heading -> "Page heading (${className?.substringAfterLast('.') ?: "Text"})"
            !resourceId.isNullOrBlank() -> resourceId.substringAfterLast('/')
            !className.isNullOrBlank() -> className.substringAfterLast('.')
            else -> "Control #$nodeId"
        }

        fun displayLabel(): String {
            val parts = ArrayList<String>()
            parts.add(roleTag())
            if (!text.isNullOrBlank()) parts.add("\"$text\"")
            else if (!contentDescription.isNullOrBlank()) parts.add("desc: \"$contentDescription\"")
            return parts.joinToString(" · ")
        }
    }

    private lateinit var client: ShortcutClient
    private lateinit var style: RecorderStyle
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()

    private lateinit var outerContainer: LinearLayout
    private lateinit var rootContainer: LinearLayout
    private lateinit var statusBannerBox: LinearLayout
    private lateinit var statusBannerText: TextView
    private var lastRenderedScreen: Screen? = null
    private var bannerIsError: Boolean = false
    private val dismissBannerRunnable = Runnable {
        statusBannerBox.visibility = View.GONE
        bannerIsError = false
    }

    private var screen = Screen.LIBRARY
    private var recordMode = RecordMode.RECORD

    // Library state (authoritative data comes from Broker; display selection stays in memory)
    private var initialLibraryLoaded: Boolean = false
    private var shortcuts: List<JSONObject> = emptyList()
    private var drafts: List<JSONObject> = emptyList()
    private var recentRuns: List<JSONObject> = emptyList()
    private var activeRunId: String? = null
    private var activeRunReceipt: JSONObject? = null
    private var activeRunRenderedId: String? = null
    private var activeRunStepView: TextView? = null
    private var activeRunPreviewImage: ImageView? = null
    private var activeRunPreviewPlaceholder: TextView? = null
    @Volatile private var runStreamGeneration = 0
    private val pollRunRunnable = Runnable { pollActiveRun() }

    // Delegate-to-Taku-Agent state
    private var delegateSubmitting: Boolean = false
    private var delegateSentPrompt: String? = null
    private var delegateThreadId: String? = null
    private var delegateBaselineShortcutCount: Int = 0

    // Recording state
    private var recordingId: String? = null
    private var recordingLease: JSONObject? = null
    private var recordingAppName: String = ""
    private var currentDraftId: String? = null
    private var currentDraftRevision: Int = 1
    private var currentDraftDefinition: JSONObject? = null
    private var currentDraftSourceShortcutId: String? = null
    private var currentDraftSourceRevision: Int? = null
    private var currentDraftTested: Boolean = false
    private var repairHighlightStepId: String? = null
    private var reselectTargetStepId: String? = null
    private var inspectedTokens: List<InspectedToken> = emptyList()
    private var selectedNodeId: Int? = null
    private var inspectSurfaceMessage: String? = null

    private var previewView: PreviewSurfaceView? = null
    private var recordCountView: TextView? = null
    private var inspectNoticeView: TextView? = null
    @Volatile private var streamGeneration = 0

    // Live countdown state
    private var countdownValue: Int = 3
    private var countdownCancelled: Boolean = false
    private var pendingLiveRecordingId: String? = null
    private var pendingLiveDraftId: String? = null
    private var pendingLiveError: String? = null
    private var countdownFinished: Boolean = false
    private var countdownDigitView: TextView? = null
    private var countdownTickRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        splashScreen.setOnExitAnimationListener { it.remove() }
        client = ShortcutClient(this)
        style = RecorderStyle(this)

        outerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(style.wall)
            setPadding(style.dp(16), style.dp(16), style.dp(16), style.dp(16))
        }
        outerContainer.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(
                style.dp(16) + bars.left,
                style.dp(16) + bars.top,
                style.dp(16) + bars.right,
                style.dp(16) + bars.bottom,
            )
            insets
        }

        statusBannerText = style.bodyText("", 14f, style.ink).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        statusBannerBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(14), style.dp(4), style.dp(4), style.dp(4))
            background = style.shape(style.surface, 12, style.border)
            visibility = View.GONE
            addView(statusBannerText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(4) })
            addView(
                style.iconButton(RecorderGlyph.CLOSE, "Dismiss notice", RecorderStyle.IconTone.GHOST) {
                    showBanner(null)
                },
            )
        }
        outerContainer.addView(statusBannerBox, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(12) })

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipChildren = false
            addView(rootContainer, LinearLayout.LayoutParams(-1, -2))
        }
        outerContainer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(outerContainer)

        handleIncomingIntent(intent)
        if (screen == Screen.LIBRARY) render()
        refreshLibrary()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        stopPreviewStream()
        stopRunPreviewStream()
        main.removeCallbacks(pollRunRunnable)
    }

    override fun onResume() {
        super.onResume()
        if (screen == Screen.RECORD && recordingId != null) {
            startPreviewStream()
            inspectNow()
        } else if (activeRunId != null) {
            val status = activeRunReceipt?.optString("status") ?: ""
            if (status !in setOf("succeeded", "failed", "cancelled")) {
                startRunPreviewStream(activeRunId!!)
            }
            pollActiveRun()
        }
    }

    override fun onDestroy() {
        stopPreviewStream()
        stopRunPreviewStream()
        countdownTickRunnable?.let { main.removeCallbacks(it) }
        main.removeCallbacks(pollRunRunnable)
        main.removeCallbacks(dismissBannerRunnable)
        io.shutdownNow()
        super.onDestroy()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_REVIEW_DRAFT -> {
                val dId = intent.getStringExtra(RecordingOverlayService.EXTRA_DRAFT_ID) ?: return
                recordingId = null
                recordingLease = null
                currentDraftId = dId
                screen = Screen.REVIEW
                loadDraftAndRender(dId)
                refreshLibrary()
            }
            "org.taku.actionrecorder.ACTION_PREVIEW" -> {
                val recId = intent.getStringExtra("recordingId") ?: return
                val draftId = intent.getStringExtra("draftId") ?: return
                val lease = JSONObject()
                    .put("screenKey", intent.getStringExtra("screenKey") ?: "")
                    .put("generation", intent.getStringExtra("generation") ?: "")
                    .put("allocationId", intent.getStringExtra("allocationId") ?: "")
                    .put("displayId", intent.getIntExtra("displayId", -1))
                    .put("mirrorSocket", intent.getStringExtra("mirrorSocket") ?: "")
                recordingId = recId
                recordingLease = lease
                currentDraftId = draftId
                screen = Screen.RECORD
                loadDraftAndRender(draftId)
            }
        }
    }

    // ---- Rendering ----

    private fun showBanner(message: String?, isError: Boolean = false, autoDismiss: Boolean = true) {
        main.post {
            main.removeCallbacks(dismissBannerRunnable)
            if (message.isNullOrBlank()) {
                statusBannerBox.visibility = View.GONE
                bannerIsError = false
            } else {
                bannerIsError = isError
                statusBannerText.text = message
                statusBannerText.setTextColor(if (isError) style.error else style.ink)
                statusBannerBox.background = if (isError) {
                    style.shape(style.errorSurface, 12, style.error)
                } else {
                    style.shape(style.surface, 12, style.border)
                }
                statusBannerBox.visibility = View.VISIBLE
                if (autoDismiss) {
                    main.postDelayed(dismissBannerRunnable, 4500L)
                }
            }
        }
    }

    private fun render() {
        if (lastRenderedScreen != null && lastRenderedScreen != screen && bannerIsError) {
            showBanner(null)
        }
        lastRenderedScreen = screen
        rootContainer.removeAllViews()
        when (screen) {
            Screen.LIBRARY -> renderLibrary()
            Screen.COUNTDOWN -> renderCountdown()
            Screen.DELEGATE -> renderDelegate()
            Screen.RECORD -> renderRecord()
            Screen.REVIEW -> renderReview()
        }
    }

    private fun renderLibrary() {
        stopPreviewStream()
        activeRunRenderedId = null
        activeRunStepView = null
        activeRunPreviewImage = null
        activeRunPreviewPlaceholder = null
        val header = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(style.displayTitle(getString(R.string.app_name), 28f))
        titleCol.addView(
            style.metaText("Repeatable app shortcuts on a background screen")
                .apply { setPadding(0, style.dp(4), 0, 0) },
        )
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
        header.addView(
            style.iconButton(
                RecorderGlyph.ADD,
                getString(R.string.new_shortcut),
                RecorderStyle.IconTone.PRIMARY_INK,
            ) {
                openNewShortcutChooser()
            },
        )
        rootContainer.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(20) })

        // Active / latest run receipt card with explicit section context
        activeRunReceipt?.let { receipt ->
            val st = receipt.optString("status")
            val isRunning = st !in setOf("succeeded", "failed", "cancelled")
            rootContainer.addView(
                style.sectionLabel(if (isRunning) "Running now" else "Latest result"),
                sectionParams(),
            )
            rootContainer.addView(buildRunStatusCard(receipt), cardParams())
        }

        // Saved Shortcuts
        if (initialLibraryLoaded) {
            rootContainer.addView(style.sectionLabel("Shortcuts · ${shortcuts.size}"), sectionParams())
            if (shortcuts.isEmpty()) {
                val emptyCard = style.card()
                emptyCard.addView(style.titleText("No shortcuts yet", 16f))
                emptyCard.addView(
                    style.metaText("Tap + to open an installed app on a background screen and record its steps.")
                        .apply { setPadding(0, style.dp(4), 0, 0) },
                )
                rootContainer.addView(emptyCard, cardParams())
            } else {
                for (item in shortcuts) {
                    rootContainer.addView(buildShortcutCard(item), cardParams())
                }
            }
        }

        // Drafts grouped in a single hairline-divided white card (matches Recent runs)
        if (drafts.isNotEmpty()) {
            val draftsHeader = row().apply { gravity = Gravity.CENTER_VERTICAL }
            draftsHeader.addView(
                style.sectionLabel("Drafts · ${drafts.size}"),
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            draftsHeader.addView(
                style.iconButton(
                    RecorderGlyph.TRASH,
                    "Clear all drafts",
                    RecorderStyle.IconTone.DANGER_GHOST,
                ) {
                    confirmClearAllDrafts()
                },
            )
            rootContainer.addView(
                draftsHeader,
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = style.dp(4)
                    bottomMargin = style.dp(2)
                },
            )
            val draftsCard = style.card(paddingDp = 0)
            for ((idx, draft) in drafts.withIndex()) {
                draftsCard.addView(buildDraftRow(draft))
                if (idx < drafts.lastIndex) {
                    draftsCard.addView(
                        style.hairline(),
                        LinearLayout.LayoutParams(-1, style.dp(1)).apply {
                            marginStart = style.dp(16)
                            marginEnd = style.dp(16)
                        },
                    )
                }
            }
            rootContainer.addView(draftsCard, cardParams())
        }

        // Recent runs grouped in a single white card with hairline dividers (Taku settings style)
        if (recentRuns.isNotEmpty()) {
            rootContainer.addView(style.sectionLabel("Recent runs"), sectionParams())
            val groupCard = style.card(paddingDp = 0)
            val shown = recentRuns.take(8)
            for ((idx, run) in shown.withIndex()) {
                groupCard.addView(buildRecentRunRow(run))
                if (idx < shown.lastIndex) {
                    groupCard.addView(
                        style.hairline(),
                        LinearLayout.LayoutParams(-1, style.dp(1)).apply {
                            marginStart = style.dp(16)
                            marginEnd = style.dp(16)
                        },
                    )
                }
            }
            rootContainer.addView(groupCard, cardParams())
        }
    }

    private fun buildRunStatusCard(receipt: JSONObject): View {
        val card = style.card()
        val status = receipt.optString("status")
        val title = receipt.optString("title", "Shortcut")
        val runId = receipt.optString("runId")
        val terminal = status in setOf("succeeded", "failed", "cancelled")
        val scId = optClean(receipt, "shortcutId")
        val scRev = receipt.optInt("revision", 0)
        val failedStep = optClean(receipt, "failedStepId")

        val headRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val dotColor = when (status) {
            "succeeded" -> style.successStrong
            "failed" -> style.error
            "cancelled" -> style.subtle
            else -> style.brand
        }
        headRow.addView(style.dot(dotColor, 8), LinearLayout.LayoutParams(style.dp(8), style.dp(8)).apply { marginEnd = style.dp(8) })
        headRow.addView(style.titleText(title, 16f), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        val (badgeBg, badgeFg, badgeLabel) = when (status) {
            "succeeded" -> Triple(style.successSurface, style.successStrong, "Done")
            "failed" -> Triple(style.errorSurface, style.error, "Needs attention")
            "cancelled" -> Triple(style.control, style.muted, "Cancelled")
            "stopping" -> Triple(style.peach, style.ink, "Stopping")
            else -> Triple(style.peach, style.ink, "Running")
        }
        headRow.addView(style.pillBadge(badgeLabel, badgeBg, badgeFg))
        if (!terminal) {
            headRow.addView(
                style.iconButton(
                    RecorderGlyph.STOP,
                    getString(R.string.cancel_run),
                    RecorderStyle.IconTone.DANGER,
                ) { cancelRun(runId) },
                LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginStart = style.dp(4) },
            )
        } else {
            if (status == "failed" && scId.isNotEmpty() && scRev > 0) {
                headRow.addView(
                    style.iconButton(
                        RecorderGlyph.TUNE,
                        getString(R.string.repair_shortcut),
                        RecorderStyle.IconTone.BRAND,
                    ) { startRepairFromRun(scId, scRev, failedStep) },
                    LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginStart = style.dp(4) },
                )
            }
            headRow.addView(
                style.iconButton(
                    RecorderGlyph.CLOSE,
                    "Dismiss result",
                    RecorderStyle.IconTone.GHOST,
                ) {
                    activeRunId = null
                    activeRunReceipt = null
                    render()
                },
                LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginStart = style.dp(2) },
            )
        }
        card.addView(headRow)

        val cleanupSummary = humanCleanup(receipt.optString("cleanupState"))
        if (!terminal) {
            activeRunRenderedId = runId
            val stepText = formatRunningStepSummary(receipt)
            val stepLabel = style.metaText(stepText, style.muted).apply {
                setPadding(0, style.dp(6), 0, style.dp(10))
            }
            activeRunStepView = stepLabel
            card.addView(stepLabel)

            // Embedded live background-screen viewer so the user can watch the shortcut run in real time.
            val stage = FrameLayout(this).apply {
                background = style.shape(0xFF141416.toInt(), 14)
                clipToOutline = true
            }
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "Live background screen preview for $title"
            }
            activeRunPreviewImage = img
            stage.addView(img, FrameLayout.LayoutParams(-1, -1))

            val placeholder = style.metaText("Starting background screen…", 0xAAFFFFFF.toInt()).apply {
                gravity = Gravity.CENTER
            }
            activeRunPreviewPlaceholder = placeholder
            stage.addView(placeholder, FrameLayout.LayoutParams(-1, -1))

            val livePill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = style.shape(0xB81B1B1B.toInt(), 999)
                setPadding(style.dp(9), style.dp(4), style.dp(10), style.dp(4))
            }
            livePill.addView(
                style.dot(style.brand, 7),
                LinearLayout.LayoutParams(style.dp(7), style.dp(7)).apply { marginEnd = style.dp(6) },
            )
            livePill.addView(
                TextView(this).apply {
                    text = "LIVE · Background screen"
                    textSize = 11f
                    typeface = style.medium
                    setTextColor(0xFFFFFFFF.toInt())
                },
            )
            stage.addView(
                livePill,
                FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                    topMargin = style.dp(10)
                    marginStart = style.dp(10)
                },
            )
            card.addView(stage, LinearLayout.LayoutParams(-1, style.dp(340)))
            startRunPreviewStream(runId)
            return card
        }
        stopRunPreviewStream()

        if (status == "succeeded") {
            val outputs = receipt.optJSONObject("outputs")
            if (outputs != null && outputs.length() > 0) {
                card.addView(
                    style.hairline(),
                    LinearLayout.LayoutParams(-1, style.dp(1)).apply {
                        topMargin = style.dp(10)
                        bottomMargin = style.dp(10)
                    },
                )
                val keys = outputs.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val entry = outputs.getJSONObject(key)
                    val value = entry.opt("value")?.toString() ?: ""
                    val ts = entry.optLong("capturedAtMs", 0L)
                    val formattedTime = if (ts > 0) DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(ts)) else ""
                    val outRow = row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, style.dp(2), 0, style.dp(2))
                    }
                    val valCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    valCol.addView(style.metaText(humanIdentifier(key)))
                    valCol.addView(
                        style.displayTitle(value, 21f).apply {
                            setTextIsSelectable(true)
                            setPadding(0, style.dp(2), 0, style.dp(2))
                        },
                    )
                    val timeAndCleanup = listOfNotNull(
                        formattedTime.takeIf { it.isNotEmpty() }?.let { "Read at $it" },
                        cleanupSummary,
                    ).joinToString(" · ")
                    if (timeAndCleanup.isNotEmpty()) {
                        valCol.addView(style.metaText(timeAndCleanup, style.subtle))
                    }
                    outRow.addView(valCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
                    outRow.addView(
                        style.iconButton(
                            RecorderGlyph.COPY,
                            "Copy ${humanIdentifier(key)}",
                            RecorderStyle.IconTone.SUBTLE,
                        ) {
                            val cm = getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText(humanIdentifier(key), value))
                            Toast.makeText(this, "Copied ${humanIdentifier(key)}", Toast.LENGTH_SHORT).show()
                        },
                    )
                    card.addView(outRow)
                }
            } else {
                val msg = when (receipt.optString("outputState")) {
                    "expired" -> "Captured value expired (kept in memory for 5 minutes)."
                    else -> "Completed with no captured values."
                }
                card.addView(
                    style.metaText(listOfNotNull(msg, cleanupSummary).joinToString(" · "))
                        .apply { setPadding(0, style.dp(6), 0, 0) },
                )
            }
        } else if (status == "failed") {
            val code = optClean(receipt, "errorCode")
            val reason = humanError(code)
            val stepSuffix = if (failedStep.isNotEmpty()) " at step \"${humanIdentifier(failedStep)}\"" else ""
            card.addView(
                style.bodyText("$reason$stepSuffix.", 14f, style.error)
                    .apply { setPadding(0, style.dp(8), 0, style.dp(4)) },
            )
            if (receipt.optString("interactionStatus") == "unknown") {
                card.addView(
                    style.metaText("An action was sent without confirmation. Check the app before running again.")
                        .apply { setPadding(0, 0, 0, style.dp(4)) },
                )
            }
            if (cleanupSummary != null) {
                card.addView(style.metaText(cleanupSummary, style.subtle))
            }
        } else if (status == "cancelled") {
            card.addView(
                style.metaText(listOfNotNull("Stopped before completion", cleanupSummary).joinToString(" · "))
                    .apply { setPadding(0, style.dp(6), 0, 0) },
            )
        }
        return card
    }

    private fun buildShortcutCard(item: JSONObject): View {
        val card = style.card()
        val id = item.getString("shortcutId")
        val rev = item.getInt("revision")
        val title = item.getString("title")
        val appId = item.getString("appId")
        val effect = item.getString("effect")
        val modelAllowed = item.optBoolean("modelAllowed", false)

        val head = row().apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(style.titleText(title, 18f), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        val (effectBg, effectFg, effectLabel) = if (effect == "read") {
            Triple(style.sage, style.ink, "Read only")
        } else {
            Triple(style.peach, style.ink, "App input")
        }
        head.addView(style.pillBadge(effectLabel, effectBg, effectFg))
        card.addView(head)

        card.addView(
            style.metaText("$appId · rev $rev").apply {
                setPadding(0, style.dp(4), 0, style.dp(12))
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.MIDDLE
            },
        )
        card.addView(style.hairline(), LinearLayout.LayoutParams(-1, style.dp(1)))

        val toggleRow = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(8), 0, style.dp(8))
        }
        val toggleLabel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        toggleLabel.addView(style.bodyText(getString(R.string.use_in_conversations), 15f))
        toggleLabel.addView(style.metaText("Allow assistant turns to discover and run this shortcut"))
        toggleRow.addView(toggleLabel, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(12) })
        val modelSwitch = Switch(this).apply {
            isChecked = modelAllowed
            contentDescription = "${getString(R.string.use_in_conversations)} for $title"
            minHeight = style.dp(48)
            minWidth = style.dp(48)
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(style.surface, style.surface),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(style.ink, getColor(R.color.taku_content_300)),
            )
            setOnCheckedChangeListener { buttonView, isChecked ->
                if (isChecked == modelAllowed) return@setOnCheckedChangeListener
                if (isChecked) {
                    AlertDialog.Builder(this@ActionRecorderActivity)
                        .setTitle(getString(R.string.use_in_conversations))
                        .setMessage(getString(R.string.use_in_conversations_disclosure))
                        .setPositiveButton("Enable") { _, _ -> toggleModelAllowed(id, rev, true) }
                        .setNegativeButton("Cancel") { _, _ -> buttonView.isChecked = false }
                        .setOnCancelListener { buttonView.isChecked = false }
                        .show()
                } else {
                    toggleModelAllowed(id, rev, false)
                }
            }
        }
        toggleRow.addView(modelSwitch)
        card.addView(toggleRow)
        card.addView(style.hairline(), LinearLayout.LayoutParams(-1, style.dp(1)))

        val actionBar = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(4), 0, 0)
        }
        actionBar.addView(
            style.iconButton(RecorderGlyph.EDIT, "Edit $title", RecorderStyle.IconTone.GHOST) {
                startRepairFromRun(id, rev, null)
            },
        )
        actionBar.addView(
            style.iconButton(RecorderGlyph.TRASH, "Delete $title", RecorderStyle.IconTone.DANGER_GHOST) {
                confirmDeleteShortcut(id, rev, title)
            },
        )
        actionBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        actionBar.addView(
            style.iconButton(
                RecorderGlyph.PLAY,
                "${getString(R.string.run_shortcut)} $title",
                RecorderStyle.IconTone.PRIMARY_INK,
            ) {
                promptAndRunShortcut(id)
            },
        )
        card.addView(actionBar)
        return card
    }

    private fun buildDraftRow(draft: JSONObject): View {
        val rowBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(16), style.dp(12), style.dp(8), style.dp(12))
            background = style.ripple(android.graphics.Color.TRANSPARENT, 12)
        }
        val draftId = draft.getString("draftId")
        val draftRev = draft.getInt("draftRevision")
        val title = draft.optString("title", "Draft")
        val appId = draft.optString("appId")
        val activeRec = optClean(draft, "recordingId")
        val tested = draft.optBoolean("tested", false)

        if (activeRec.isNotEmpty()) {
            rowBox.addView(
                style.dot(style.brand, 8),
                LinearLayout.LayoutParams(style.dp(8), style.dp(8)).apply { marginEnd = style.dp(12) },
            )
        }

        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(style.titleText(title, 15f))
        info.addView(
            style.metaText(
                "$appId · rev $draftRev · ${if (tested) "Tested" else "Untested"}" +
                    if (activeRec.isNotEmpty()) " · Live" else "",
            ).apply {
                setPadding(0, style.dp(2), 0, 0)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.MIDDLE
            },
        )
        rowBox.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })

        if (activeRec.isNotEmpty()) {
            rowBox.addView(
                style.iconButton(RecorderGlyph.STOP, getString(R.string.stop_recording), RecorderStyle.IconTone.DANGER) {
                    endRecordingAndRefresh(activeRec)
                },
            )
        }

        val moreBtn = style.iconButton(
            RecorderGlyph.MORE_VERT,
            "More options for $title",
            RecorderStyle.IconTone.GHOST,
        ) {}
        moreBtn.setOnClickListener { anchor ->
            val menu = PopupMenu(this, anchor)
            menu.menu.add(0, 1, 0, "Review steps")
            if (activeRec.isEmpty()) {
                menu.menu.add(0, 2, 1, "Continue recording")
            } else {
                menu.menu.add(0, 3, 1, getString(R.string.stop_recording))
            }
            val discardLabel = SpannableString("Discard draft").apply {
                setSpan(ForegroundColorSpan(style.error), 0, length, 0)
            }
            menu.menu.add(0, 4, 2, discardLabel)
            menu.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> loadDraftAndOpenReview(draftId)
                    2 -> beginLiveRecordingFlow(draftId, draftRev)
                    3 -> endRecordingAndRefresh(activeRec)
                    4 -> discardDraft(draftId, draftRev)
                }
                true
            }
            menu.show()
        }
        rowBox.addView(moreBtn)
        rowBox.setOnClickListener { loadDraftAndOpenReview(draftId) }
        return rowBox
    }

    private fun buildRecentRunRow(run: JSONObject): View {
        val rowBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(16), style.dp(10), style.dp(8), style.dp(10))
        }
        val runId = run.getString("runId")
        val title = run.optString("title")
        val status = run.optString("status")
        val failedStep = optClean(run, "failedStepId")
        val code = optClean(run, "errorCode")

        val dotColor = when (status) {
            "succeeded" -> style.successStrong
            "failed" -> style.error
            else -> style.subtle
        }
        rowBox.addView(style.dot(dotColor, 8), LinearLayout.LayoutParams(style.dp(8), style.dp(8)).apply { marginEnd = style.dp(12) })

        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(style.titleText(title, 15f))
        val finishedAt = run.optLong("finishedAtMs", run.optLong("createdAtMs", 0L))
        val whenStr = if (finishedAt > 0) DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(finishedAt)) else ""
        val detail = if (code.isNotEmpty()) {
            "${humanError(code)}" + if (whenStr.isNotEmpty()) " · $whenStr" else ""
        } else {
            val statusWord = when (status) {
                "succeeded" -> "Done"
                "cancelled" -> "Cancelled"
                else -> "Running"
            }
            val outputHint = when (run.optString("outputState")) {
                "available" -> "Result ready"
                "expired" -> "Result expired"
                else -> null
            }
            listOfNotNull(statusWord, whenStr.takeIf { it.isNotEmpty() }, outputHint).joinToString(" · ")
        }
        info.addView(style.metaText(detail, if (code.isNotEmpty()) style.error else style.muted))
        rowBox.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })

        if (status == "failed" && optClean(run, "shortcutId").isNotEmpty()) {
            rowBox.addView(
                style.iconButton(
                    RecorderGlyph.TUNE,
                    getString(R.string.repair_shortcut),
                    RecorderStyle.IconTone.BRAND,
                ) {
                    startRepairFromRun(run.getString("shortcutId"), run.getInt("revision"), failedStep)
                },
            )
        } else {
            rowBox.addView(
                style.iconButton(
                    RecorderGlyph.CHEVRON_RIGHT,
                    "View run $title",
                    RecorderStyle.IconTone.GHOST,
                ) {
                    activeRunId = runId
                    pollActiveRun()
                },
            )
        }
        return rowBox
    }

    private fun openNewShortcutChooser() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(18), style.dp(12), style.dp(18), style.dp(14))
        }
        lateinit var dialog: AlertDialog

        fun optionRow(
            glyph: RecorderGlyph,
            tone: RecorderStyle.IconTone,
            title: String,
            subtitle: String,
            onChoose: () -> Unit,
        ): View {
            val rowBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = style.ripple(style.control, 14)
                setPadding(style.dp(12), style.dp(12), style.dp(14), style.dp(12))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dialog.dismiss()
                    onChoose()
                }
            }
            val icon = style.iconButton(glyph, title, tone) {
                dialog.dismiss()
                onChoose()
            }.apply {
                isClickable = false
                isFocusable = false
            }
            rowBox.addView(icon, LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginEnd = style.dp(10) })
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(style.titleText(title, 16f))
            col.addView(style.metaText(subtitle).apply { setPadding(0, style.dp(2), 0, 0) })
            rowBox.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            return rowBox
        }

        container.addView(
            optionRow(
                RecorderGlyph.HAND,
                RecorderStyle.IconTone.PRIMARY_INK,
                "Record manually",
                "3-2-1 countdown, return to Home, and record your actions automatically.",
            ) {
                beginLiveRecordingFlow(draftId = null, draftRevision = null)
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) },
        )
        container.addView(
            optionRow(
                RecorderGlyph.AI,
                RecorderStyle.IconTone.BRAND,
                "Delegate to Taku Agent",
                "Describe what you want and Taku Agent will create and save the shortcut.",
            ) {
                delegateSubmitting = false
                delegateSentPrompt = null
                delegateThreadId = null
                delegateBaselineShortcutCount = shortcuts.size
                screen = Screen.DELEGATE
                render()
            },
            LinearLayout.LayoutParams(-1, -2),
        )

        dialog = AlertDialog.Builder(this)
            .setTitle("Create new shortcut")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
    }

    private fun renderDelegate() {
        stopPreviewStream()
        stopRunPreviewStream()

        val topBar = row().apply { gravity = Gravity.CENTER_VERTICAL }
        topBar.addView(
            style.iconButton(RecorderGlyph.BACK, "Back", RecorderStyle.IconTone.GHOST) {
                screen = Screen.LIBRARY
                refreshLibrary()
            },
            LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginEnd = style.dp(4) },
        )
        topBar.addView(
            style.displayTitle("Delegate to Taku Agent", 22f).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        rootContainer.addView(topBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(16) })

        val sent = delegateSentPrompt
        if (sent != null) {
            val statusCard = style.card()
            val head = row().apply { gravity = Gravity.CENTER_VERTICAL }
            head.addView(style.dot(style.brand, 8), LinearLayout.LayoutParams(style.dp(8), style.dp(8)).apply { marginEnd = style.dp(8) })
            head.addView(style.titleText("Sent to Taku Agent", 17f), LinearLayout.LayoutParams(0, -2, 1f))
            head.addView(style.pillBadge("Delegated", style.peach, style.ink))
            statusCard.addView(head)

            statusCard.addView(
                style.bodyText("\"$sent\"", 15f, style.ink)
                    .apply { setPadding(0, style.dp(10), 0, style.dp(6)) },
            )
            statusCard.addView(
                style.metaText("Taku Agent is building and testing your shortcut on a background screen. It will appear in your Shortcuts library once saved.")
                    .apply { setPadding(0, 0, 0, style.dp(12)) },
            )
            statusCard.addView(style.hairline(), LinearLayout.LayoutParams(-1, style.dp(1)))

            val actions = row().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, style.dp(6), 0, 0)
            }
            actions.addView(
                style.iconButton(RecorderGlyph.REFRESH, "Check library", RecorderStyle.IconTone.SUBTLE) {
                    refreshLibrary()
                    showBanner("Checked library (${shortcuts.size} shortcuts, ${drafts.size} drafts).")
                },
            )
            actions.addView(
                style.iconButton(RecorderGlyph.ADD, "New agent request", RecorderStyle.IconTone.GHOST) {
                    delegateSentPrompt = null
                    delegateSubmitting = false
                    render()
                },
            )
            actions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            actions.addView(
                style.iconButton(RecorderGlyph.EXTERNAL, "Open Taku Agent", RecorderStyle.IconTone.PRIMARY_INK) {
                    openTakuAgentConversation()
                },
            )
            statusCard.addView(actions)
            rootContainer.addView(statusCard, cardParams())
            return
        }

        val card = style.card()
        val head = row().apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(
            style.iconButton(RecorderGlyph.AI, "Taku Agent", RecorderStyle.IconTone.BRAND) {}.apply {
                isClickable = false
                isFocusable = false
            },
            LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginEnd = style.dp(8) },
        )
        val headCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        headCol.addView(style.titleText("Describe your shortcut", 17f))
        headCol.addView(style.metaText("Taku Agent will handle opening the app, recording, testing, and saving."))
        head.addView(headCol, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(head)

        val promptInput = EditText(this).apply {
            hint = "e.g., Search weather in WebView Browser, or check Storage usage in Settings"
            textSize = 15f
            typeface = style.body
            setTextColor(style.ink)
            setHintTextColor(style.subtle)
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            background = style.shape(style.wall, 12, style.border)
            val p = style.dp(12)
            setPadding(p, p, p, p)
        }
        card.addView(
            promptInput,
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = style.dp(14)
                bottomMargin = style.dp(12)
            },
        )

        card.addView(style.metaText("Try an example", style.subtle).apply { setPadding(0, 0, 0, style.dp(6)) })
        val examples = listOf(
            "Search weather in WebView Browser",
            "Check Storage usage in Settings",
            "Check Battery percentage in Settings",
        )
        for (ex in examples) {
            val chip = TextView(this).apply {
                text = ex
                textSize = 13f
                typeface = style.medium
                setTextColor(style.ink)
                background = style.ripple(style.control, 999)
                setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
                setOnClickListener {
                    promptInput.setText(ex)
                    promptInput.setSelection(ex.length)
                }
            }
            card.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = style.dp(6) })
        }

        card.addView(
            style.hairline(),
            LinearLayout.LayoutParams(-1, style.dp(1)).apply { topMargin = style.dp(8) },
        )
        val submitRow = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(6), 0, 0)
        }
        submitRow.addView(
            style.metaText(if (delegateSubmitting) "Sending to Taku Agent…" else "Runs via Taku Agent"),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        submitRow.addView(
            style.iconButton(
                RecorderGlyph.SEND,
                "Send to Taku Agent",
                RecorderStyle.IconTone.PRIMARY_INK,
            ) {
                val goal = promptInput.text.toString().trim()
                if (goal.isEmpty()) {
                    showBanner("Describe what you want the shortcut to do first.", true)
                } else if (!delegateSubmitting) {
                    submitDelegateToAgent(goal)
                }
            },
        )
        card.addView(submitRow)
        rootContainer.addView(card, cardParams())
    }

    private fun submitDelegateToAgent(userGoal: String) {
        delegateSubmitting = true
        render()
        io.execute {
            val res = client.delegateShortcut(userGoal, openChat = false)
            main.post {
                delegateSubmitting = false
                when (res) {
                    is ShortcutClient.Result.Ok -> {
                        delegateSentPrompt = userGoal
                        delegateThreadId = optClean(res.data, "threadId").takeIf { it.isNotEmpty() }
                        showBanner("Delegated to Taku Agent.")
                        render()
                    }
                    is ShortcutClient.Result.Error -> {
                        render()
                        showBanner("Could not delegate to Taku Agent: ${res.message}", true)
                    }
                }
            }
        }
    }

    private fun openTakuAgentConversation() {
        io.execute {
            val res = client.openAgentThread(delegateThreadId)
            if (res !is ShortcutClient.Result.Ok || !res.data.optBoolean("opened", false)) {
                main.post {
                    try {
                        val launch = packageManager.getLaunchIntentForPackage("org.agentos.agent")
                        if (launch != null) startActivity(launch)
                        else showBanner("Taku Agent is not available.", true)
                    } catch (_: Exception) {
                        showBanner("Could not open Taku Agent.", true)
                    }
                }
            }
        }
    }

    private fun beginLiveRecordingFlow(draftId: String?, draftRevision: Int?) {
        if (!Settings.canDrawOverlays(this)) {
            AlertDialog.Builder(this)
                .setTitle("Allow recording overlay")
                .setMessage("Allow Action Recorder to display over other apps so the blue edge glow and floating menu stay visible while you record.")
                .setPositiveButton("Open settings") { _, _ ->
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName"),
                        ),
                    )
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }

        countdownTickRunnable?.let { main.removeCallbacks(it) }
        countdownCancelled = false
        countdownFinished = false
        countdownValue = 3
        pendingLiveRecordingId = null
        pendingLiveDraftId = null
        pendingLiveError = null

        screen = Screen.COUNTDOWN
        render()

        // Start Broker live watcher concurrently during the 3-2-1 countdown.
        io.execute {
            val res = client.startLiveRecording(draftId, draftRevision)
            main.post {
                if (countdownCancelled) {
                    if (res is ShortcutClient.Result.Ok) {
                        val recId = res.data.optString("recordingId")
                        if (recId.isNotEmpty()) io.execute { client.endRecording(recId) }
                    }
                    return@post
                }
                when (res) {
                    is ShortcutClient.Result.Ok -> {
                        pendingLiveRecordingId = res.data.getString("recordingId")
                        pendingLiveDraftId = res.data.getString("draftId")
                        if (countdownFinished) enterLiveRecordingOnHome()
                    }
                    is ShortcutClient.Result.Error -> {
                        pendingLiveError = res.code
                        if (countdownFinished) {
                            screen = Screen.LIBRARY
                            render()
                            showBanner("Cannot start live recording: ${res.code}", true)
                        }
                    }
                }
            }
        }

        val tick = object : Runnable {
            override fun run() {
                if (countdownCancelled) return
                if (countdownValue > 1) {
                    countdownValue--
                    updateCountdownDigit(countdownValue)
                    main.postDelayed(this, 1000L)
                } else {
                    countdownFinished = true
                    when {
                        pendingLiveRecordingId != null && pendingLiveDraftId != null -> enterLiveRecordingOnHome()
                        pendingLiveError != null -> {
                            val code = pendingLiveError!!
                            screen = Screen.LIBRARY
                            render()
                            showBanner("Cannot start live recording: $code", true)
                        }
                    }
                }
            }
        }
        countdownTickRunnable = tick
        main.postDelayed(tick, 1000L)
    }

    private fun cancelLiveCountdown() {
        countdownCancelled = true
        countdownTickRunnable?.let { main.removeCallbacks(it) }
        countdownTickRunnable = null
        val recId = pendingLiveRecordingId
        pendingLiveRecordingId = null
        pendingLiveDraftId = null
        if (recId != null) {
            io.execute { client.endRecording(recId) }
        }
        screen = Screen.LIBRARY
        render()
    }

    private fun enterLiveRecordingOnHome() {
        val recId = pendingLiveRecordingId ?: return
        val dId = pendingLiveDraftId ?: return
        pendingLiveRecordingId = null
        pendingLiveDraftId = null

        val svc = Intent(this, RecordingOverlayService::class.java).apply {
            action = RecordingOverlayService.ACTION_START
            putExtra(RecordingOverlayService.EXTRA_RECORDING_ID, recId)
            putExtra(RecordingOverlayService.EXTRA_DRAFT_ID, dId)
        }
        startForegroundService(svc)

        screen = Screen.LIBRARY
        render()

        // Return to the Home screen so the user can open and use any app as usual.
        val home = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(home)
    }

    private fun renderCountdown() {
        stopPreviewStream()
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(style.dp(24), style.dp(48), style.dp(24), style.dp(48))
        }

        val ringSize = style.dp(180)
        val blueRing = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(0x143B82F6)
            setStroke(style.dp(3), 0xCC3B82F6.toInt())
        }
        val digit = TextView(this).apply {
            text = "$countdownValue"
            textSize = 72f
            typeface = style.heading
            setTextColor(0xFF2563EB.toInt())
            gravity = Gravity.CENTER
            background = blueRing
        }
        countdownDigitView = digit
        wrapper.addView(digit, LinearLayout.LayoutParams(ringSize, ringSize).apply { bottomMargin = style.dp(28) })
        animateCountdownDigit(digit)

        wrapper.addView(
            style.displayTitle("Recording starts in…", 22f).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = style.dp(8) },
        )
        wrapper.addView(
            style.metaText("Returning to Home screen. Use any app as usual — every action is recorded automatically.").apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(36) },
        )
        wrapper.addView(
            style.iconButton(RecorderGlyph.CLOSE, "Cancel recording", RecorderStyle.IconTone.SUBTLE) {
                cancelLiveCountdown()
            },
        )
        rootContainer.addView(wrapper, LinearLayout.LayoutParams(-1, style.dp(620)))
    }

    private fun updateCountdownDigit(value: Int) {
        val v = countdownDigitView ?: return
        v.text = "$value"
        animateCountdownDigit(v)
    }

    private fun animateCountdownDigit(v: TextView) {
        v.scaleX = 0.72f
        v.scaleY = 0.72f
        v.alpha = 0.25f
        v.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(280L).start()
    }

    private fun renderRecord() {
        val header = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val statusDotColor = if (recordMode == RecordMode.RECORD) style.brand else style.ink
        header.addView(style.dot(statusDotColor, 10), LinearLayout.LayoutParams(style.dp(10), style.dp(10)).apply { marginEnd = style.dp(10) })
        val statusTitle = if (reselectTargetStepId != null) {
            "Reselect · $reselectTargetStepId"
        } else if (recordMode == RecordMode.RECORD) {
            "Recording · $recordingAppName"
        } else {
            "Explore · $recordingAppName"
        }
        header.addView(
            style.displayTitle(statusTitle, 20f).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
        )
        header.addView(
            style.iconButton(
                RecorderGlyph.STOP,
                getString(R.string.stop_recording),
                RecorderStyle.IconTone.DANGER,
            ) {
                stopRecordingToReview()
            },
        )
        rootContainer.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) })

        // Segmented Record / Explore pill + refined Refresh icon
        val modeBar = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val segmentTrack = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = style.shape(style.control, 24)
            setPadding(style.dp(4), style.dp(4), style.dp(4), style.dp(4))
        }
        segmentTrack.addView(
            segmentButton(getString(R.string.mode_record), recordMode == RecordMode.RECORD) {
                recordMode = RecordMode.RECORD
                render()
                inspectNow()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        segmentTrack.addView(
            segmentButton(getString(R.string.mode_explore), recordMode == RecordMode.EXPLORE) {
                recordMode = RecordMode.EXPLORE
                render()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        modeBar.addView(segmentTrack, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        modeBar.addView(
            style.iconButton(RecorderGlyph.REFRESH, "Refresh preview controls", RecorderStyle.IconTone.SUBTLE) {
                inspectNow()
            },
        )
        rootContainer.addView(modeBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(12) })

        if (recordMode == RecordMode.EXPLORE) {
            val exploreCard = style.card(paddingDp = 12).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            exploreCard.addView(
                style.metaText(getString(R.string.explore_notice)),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
            )
            exploreCard.addView(
                style.iconButton(
                    RecorderGlyph.EXTERNAL,
                    getString(R.string.open_main_display),
                    RecorderStyle.IconTone.SUBTLE,
                ) {
                    openCurrentAppOnMainDisplay()
                },
            )
            rootContainer.addView(exploreCard, cardParams())
        }

        val noticeView = style.bodyText(inspectSurfaceMessage ?: "", 14f, style.error).apply {
            setPadding(style.dp(14), style.dp(10), style.dp(14), style.dp(10))
            background = style.shape(style.errorSurface, 12, style.error)
            visibility = if (inspectSurfaceMessage != null) View.VISIBLE else View.GONE
        }
        inspectNoticeView = noticeView
        rootContainer.addView(noticeView, cardParams())

        // Embedded BScreen Preview (generous stage enabled by compact icon toolbar)
        val preview = PreviewSurfaceView(this).apply {
            contentDescription = "Live preview of $recordingAppName. Use Pick or Output below for full TalkBack navigation."
            gestureListener = object : PreviewSurfaceView.GestureListener {
                override fun onTap(screenX: Int, screenY: Int) {
                    if (recordMode == RecordMode.EXPLORE) {
                        sendExploreGesture(JSONObject().put("type", "tap").put("x", screenX).put("y", screenY))
                    } else {
                        handleRecordTap(screenX, screenY)
                    }
                }

                override fun onSwipe(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Long) {
                    if (recordMode == RecordMode.EXPLORE) {
                        sendExploreGesture(
                            JSONObject()
                                .put("type", "swipe")
                                .put("fromX", fromX)
                                .put("fromY", fromY)
                                .put("toX", toX)
                                .put("toY", toY)
                                .put("durationMs", durationMs.toInt()),
                        )
                    } else {
                        val direction = if (toY < fromY || toX < fromX) "forward" else "backward"
                        handleRecordScroll(fromX, fromY, direction)
                    }
                }
            }
        }
        previewView = preview
        updatePreviewHighlights()
        rootContainer.addView(preview, LinearLayout.LayoutParams(-1, style.dp(460)).apply { bottomMargin = style.dp(12) })
        startPreviewStream()

        // Sleek single-row Taku icon toolbar dock
        val dock = style.card(paddingDp = 10)
        val toolRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        toolRow.addView(
            style.dockTool(RecorderGlyph.EYE, "Output", getString(R.string.capture_output), RecorderStyle.IconTone.PRIMARY_INK) {
                openOutputPicker()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        toolRow.addView(
            style.dockTool(RecorderGlyph.HAND, "Pick", getString(R.string.pick_control), RecorderStyle.IconTone.SUBTLE) {
                openControlPicker()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        toolRow.addView(
            style.dockTool(RecorderGlyph.PAGE_CHECK, "Check", getString(R.string.add_page_check), RecorderStyle.IconTone.SUBTLE) {
                openPageCheckPicker(isStopIf = false)
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        toolRow.addView(
            style.dockTool(RecorderGlyph.GUARD, "Guard", getString(R.string.stop_if_visible), RecorderStyle.IconTone.SUBTLE) {
                openPageCheckPicker(isStopIf = true)
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        toolRow.addView(
            style.dockTool(RecorderGlyph.UNDO, "Undo", getString(R.string.undo_step), RecorderStyle.IconTone.SUBTLE) {
                undoLastStep()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        toolRow.addView(
            style.dockTool(RecorderGlyph.CHECK, "Review", getString(R.string.review_steps), RecorderStyle.IconTone.BRAND) {
                screen = Screen.REVIEW
                render()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        dock.addView(toolRow)

        val stepCount = currentDraftDefinition?.optJSONArray("steps")?.length() ?: 0
        val countLabel = style.metaText("Recorded steps: $stepCount · Selectable controls: ${inspectedTokens.size}").apply {
            gravity = Gravity.CENTER
            setPadding(0, style.dp(6), 0, style.dp(2))
        }
        recordCountView = countLabel
        dock.addView(countLabel)
        rootContainer.addView(dock, cardParams())
    }

    private fun segmentButton(label: String, active: Boolean, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 14f
        typeface = style.medium
        isAllCaps = false
        letterSpacing = 0f
        stateListAnimator = null
        minHeight = style.dp(40)
        minimumHeight = style.dp(40)
        setTextColor(if (active) style.ink else style.muted)
        background = if (active) style.shape(style.surface, 20, style.border) else null
        setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
        setOnClickListener { onClick() }
    }

    private fun renderReview() {
        val def = currentDraftDefinition ?: return
        val steps = def.optJSONArray("steps") ?: JSONArray()
        val inputs = def.optJSONObject("inputs") ?: JSONObject()
        val outputs = ArrayList<String>()
        var isAppInput = false
        for (i in 0 until steps.length()) {
            val s = steps.getJSONObject(i)
            val op = s.optString("op")
            if (op == "read") outputs.add(s.optString("output"))
            if (op in setOf("click", "scroll", "setText")) isAppInput = true
        }

        val topBar = row().apply { gravity = Gravity.CENTER_VERTICAL }
        topBar.addView(
            style.iconButton(RecorderGlyph.BACK, "Back", RecorderStyle.IconTone.GHOST) {
                screen = if (recordingId != null) Screen.RECORD else Screen.LIBRARY
                render()
            },
            LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginEnd = style.dp(4) },
        )
        topBar.addView(
            style.displayTitle("Review shortcut", 22f).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
        )
        topBar.addView(
            style.iconButton(RecorderGlyph.PLAY, getString(R.string.test_run), RecorderStyle.IconTone.SUBTLE) {
                startTestRun(isAppInput)
            },
            LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginEnd = style.dp(2) },
        )
        topBar.addView(
            style.iconButton(RecorderGlyph.CHECK, getString(R.string.save_shortcut), RecorderStyle.IconTone.PRIMARY_INK) {
                saveCurrentDraft()
            },
        )
        rootContainer.addView(topBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(16) })

        val metaCard = style.card()
        val titleRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(style.titleText(def.optString("title"), 19f), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
        titleRow.addView(
            style.pillBadge(
                if (isAppInput) "App input" else "Read only",
                if (isAppInput) style.peach else style.sage,
                style.ink,
            ),
        )
        titleRow.addView(
            style.iconButton(RecorderGlyph.EDIT, "Rename shortcut", RecorderStyle.IconTone.GHOST) {
                promptRenameTitle()
            },
        )
        metaCard.addView(titleRow)
        metaCard.addView(style.metaText("App: ${def.optString("appId")}").apply { setPadding(0, style.dp(4), 0, style.dp(2)) })

        val inputRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        inputRow.addView(
            style.metaText("Inputs: ${if (inputs.length() == 0) "None" else inputs.keys().asSequence().joinToString(", ")}"),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        inputRow.addView(
            style.iconButton(RecorderGlyph.ADD, "Add input", RecorderStyle.IconTone.GHOST) {
                promptAddInput()
            },
        )
        metaCard.addView(inputRow)
        metaCard.addView(style.metaText("Outputs: ${if (outputs.isEmpty()) "None" else outputs.joinToString(", ")}"))
        metaCard.addView(
            style.metaText("Draft revision $currentDraftRevision · ${if (currentDraftTested) "Tested" else "Untested"}")
                .apply { setPadding(0, style.dp(2), 0, 0) },
        )
        rootContainer.addView(metaCard, cardParams())

        val stepCountHeader = row().apply { gravity = Gravity.CENTER_VERTICAL }
        stepCountHeader.addView(style.sectionLabel("Steps · ${steps.length()}"), LinearLayout.LayoutParams(0, -2, 1f))
        if (steps.length() > 2) {
            stepCountHeader.addView(style.metaText("Drag handle to reorder", style.subtle))
        }
        rootContainer.addView(stepCountHeader, sectionParams())

        val stepsListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        val stepCards = ArrayList<LinearLayout>(steps.length())
        val canReorder = steps.length() > 2
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        for (i in 0 until steps.length()) {
            val step = steps.getJSONObject(i)
            val stepId = step.getString("id")
            val op = step.getString("op")
            val label = step.optString("label")
            val highlighted = stepId == repairHighlightStepId
            val displayName = if (label.isNotEmpty()) label else stepId

            val stepCard = style.card().apply {
                if (highlighted) background = style.shape(style.errorSurface, 16, style.error)
            }
            val headRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
            val numBadge = TextView(this).apply {
                text = "${i + 1}"
                textSize = 12f
                typeface = style.medium
                gravity = Gravity.CENTER
                setTextColor(if (highlighted) style.surface else style.ink)
                background = style.shape(if (highlighted) style.error else style.control, 999)
            }
            headRow.addView(numBadge, LinearLayout.LayoutParams(style.dp(26), style.dp(26)).apply { marginEnd = style.dp(10) })
            headRow.addView(
                style.titleText(displayName, 16f),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
            )
            headRow.addView(style.pillBadge(op, style.wall, style.muted))

            if (i > 0 && canReorder) {
                val dragHandle = style.iconButton(
                    RecorderGlyph.DRAG_HANDLE,
                    "Reorder step ${i + 1}: $displayName. Drag or tap to move.",
                    RecorderStyle.IconTone.GHOST,
                ) {
                    promptReorderStep(i, steps.length(), displayName)
                }
                attachStepDragHandler(
                    handle = dragHandle,
                    stepCard = stepCard,
                    fromIndex = i,
                    stepCount = steps.length(),
                    displayName = displayName,
                    highlighted = highlighted,
                    stepCards = stepCards,
                    touchSlop = touchSlop,
                )
                headRow.addView(
                    dragHandle,
                    LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginStart = style.dp(2) },
                )
            }
            stepCard.addView(headRow)

            step.optJSONObject("selector")?.let { sel ->
                stepCard.addView(
                    style.metaText("Target: ${formatSelector(sel)}")
                        .apply { setPadding(0, style.dp(6), 0, style.dp(2)) },
                )
                if (sel.has("text") || sel.has("contentDescription")) {
                    stepCard.addView(style.metaText("Stores visible text or description in definition", style.brand))
                }
            }
            if (op == "setText") {
                val inputKey = step.optString("input")
                val submits = step.optBoolean("submit", false)
                val detail = if (submits) "Input: $inputKey · Presses Enter after typing" else "Input: $inputKey"
                stepCard.addView(style.metaText(detail, style.subtle))
            }
            step.optJSONArray("stopIf")?.let { guards ->
                if (guards.length() > 0) {
                    val summary = (0 until guards.length()).joinToString("; ") { idx ->
                        val g = guards.getJSONObject(idx)
                        "${g.optString("code")} if ${formatSelector(g.getJSONObject("selector"))}"
                    }
                    stepCard.addView(style.metaText("Stop if: $summary"))
                }
            }
            if (highlighted) {
                stepCard.addView(
                    style.bodyText("Failing step — reselect its control to repair.", 14f, style.error)
                        .apply { setPadding(0, style.dp(4), 0, 0) },
                )
            }

            if (i > 0) {
                stepCard.addView(
                    style.hairline(),
                    LinearLayout.LayoutParams(-1, style.dp(1)).apply { topMargin = style.dp(10) },
                )
                val stepActions = row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, style.dp(4), 0, 0)
                }
                stepActions.addView(
                    style.iconButton(RecorderGlyph.EDIT, "Rename step", RecorderStyle.IconTone.GHOST) {
                        promptRenameStep(i)
                    },
                )
                stepActions.addView(
                    style.iconButton(RecorderGlyph.TRASH, "Remove step", RecorderStyle.IconTone.DANGER_GHOST) {
                        removeStep(i)
                    },
                )
                stepActions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                stepActions.addView(
                    style.iconButton(
                        RecorderGlyph.TUNE,
                        getString(R.string.reselect_control),
                        if (highlighted) RecorderStyle.IconTone.BRAND else RecorderStyle.IconTone.SUBTLE,
                    ) {
                        startReselectForStep(stepId)
                    },
                )
                stepCard.addView(stepActions)
            }
            stepCards.add(stepCard)
            stepsListContainer.addView(stepCard, cardParams())
        }
        rootContainer.addView(stepsListContainer, LinearLayout.LayoutParams(-1, -2))
    }

    private fun attachStepDragHandler(
        handle: View,
        stepCard: LinearLayout,
        fromIndex: Int,
        stepCount: Int,
        displayName: String,
        highlighted: Boolean,
        stepCards: List<LinearLayout>,
        touchSlop: Int,
    ) {
        var dragStartRawY = 0f
        var currentTarget = fromIndex
        var dragging = false
        var restTops = IntArray(0)
        var restMidY = FloatArray(0)
        var dragShift = 0f

        fun resetVisuals(animate: Boolean) {
            stepCard.translationZ = 0f
            stepCard.elevation = 0f
            stepCard.background = if (highlighted) {
                style.shape(style.errorSurface, 16, style.error)
            } else {
                style.shape(style.surface, 16, style.border)
            }
            if (animate) {
                stepCard.animate().translationY(0f).scaleX(1f).scaleY(1f).alpha(1f).setDuration(140).start()
                for (j in 1 until stepCards.size) {
                    if (j != fromIndex) stepCards[j].animate().translationY(0f).setDuration(140).start()
                }
            } else {
                stepCard.animate().cancel()
                stepCard.translationY = 0f
                stepCard.scaleX = 1f
                stepCard.scaleY = 1f
                stepCard.alpha = 1f
                for (j in 1 until stepCards.size) {
                    if (j != fromIndex) {
                        stepCards[j].animate().cancel()
                        stepCards[j].translationY = 0f
                    }
                }
            }
        }

        handle.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    dragStartRawY = event.rawY
                    currentTarget = fromIndex
                    dragging = false
                    restTops = IntArray(stepCards.size) { idx -> stepCards[idx].top }
                    restMidY = FloatArray(stepCards.size) { idx -> stepCards[idx].top + stepCards[idx].height / 2f }
                    dragShift = (stepCard.height + style.dp(12)).toFloat()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val rawDy = event.rawY - dragStartRawY
                    if (!dragging && kotlin.math.abs(rawDy) > touchSlop) {
                        dragging = true
                        stepCard.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        stepCard.translationZ = style.dp(12).toFloat()
                        stepCard.elevation = style.dp(10).toFloat()
                        stepCard.background = style.shape(
                            if (highlighted) style.errorSurface else style.surface,
                            16,
                            if (highlighted) style.error else style.ink,
                            strokeDp = 2,
                        )
                        stepCard.animate().scaleX(1.02f).scaleY(1.02f).alpha(0.96f).setDuration(100).start()
                    }
                    if (!dragging) return@setOnTouchListener true

                    val minDy = (restTops[1] - restTops[fromIndex] - style.dp(12)).toFloat()
                    val last = stepCards.lastIndex
                    val maxDy = (restTops[last] + stepCards[last].height - (restTops[fromIndex] + stepCard.height) + style.dp(12)).toFloat()
                    val dy = rawDy.coerceIn(minDy, maxDy)
                    stepCard.translationY = dy

                    val dragCenterY = restMidY[fromIndex] + dy
                    var candidate = fromIndex
                    if (dy < 0f) {
                        for (j in fromIndex - 1 downTo 1) {
                            if (dragCenterY < restMidY[j]) candidate = j
                        }
                    } else if (dy > 0f) {
                        for (j in fromIndex + 1 until stepCards.size) {
                            if (dragCenterY > restMidY[j]) candidate = j
                        }
                    }
                    if (candidate != currentTarget) {
                        currentTarget = candidate
                        stepCard.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        for (j in 1 until stepCards.size) {
                            if (j == fromIndex) continue
                            val offset = when {
                                fromIndex < currentTarget && j in (fromIndex + 1)..currentTarget -> -dragShift
                                fromIndex > currentTarget && j in currentTarget until fromIndex -> dragShift
                                else -> 0f
                            }
                            stepCards[j].animate().translationY(offset).setDuration(140).start()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    if (!dragging) {
                        view.performClick()
                    } else if (currentTarget != fromIndex) {
                        resetVisuals(animate = false)
                        moveStep(fromIndex, currentTarget)
                    } else {
                        resetVisuals(animate = true)
                    }
                    dragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    resetVisuals(animate = true)
                    dragging = false
                    true
                }
                else -> false
            }
        }
    }

    private fun promptReorderStep(index: Int, totalSteps: Int, label: String) {
        val options = ArrayList<String>()
        val targets = ArrayList<Int>()
        if (index > 1) {
            options.add("Move up (to step $index)")
            targets.add(index - 1)
        }
        if (index < totalSteps - 1) {
            options.add("Move down (to step ${index + 2})")
            targets.add(index + 1)
        }
        if (options.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Reorder \"$label\"")
            .setItems(options.toTypedArray()) { _, which ->
                moveStep(index, targets[which])
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- Broker operations ----

    private fun refreshLibrary() {
        val shortcutsFuture = io.submit<ShortcutClient.Result> { client.listShortcuts() }
        val draftsFuture = io.submit<ShortcutClient.Result> { client.listDrafts() }
        val runsFuture = io.submit<ShortcutClient.Result> { client.listRuns() }
        io.execute {
            val sRes = shortcutsFuture.get()
            val dRes = draftsFuture.get()
            val rRes = runsFuture.get()
            main.post {
                if (sRes is ShortcutClient.Result.Ok) shortcuts = jsonArrayToList(sRes.data.optJSONArray("shortcuts"))
                if (dRes is ShortcutClient.Result.Ok) drafts = jsonArrayToList(dRes.data.optJSONArray("drafts"))
                if (rRes is ShortcutClient.Result.Ok) recentRuns = jsonArrayToList(rRes.data.optJSONArray("runs"))
                if (sRes is ShortcutClient.Result.Error) showBanner("Could not load library: ${sRes.code}", true)
                initialLibraryLoaded = true
                render()
            }
        }
    }

    private fun openAppPickerForNewShortcut() {
        io.execute {
            val res = client.listApps()
            main.post {
                if (res !is ShortcutClient.Result.Ok) {
                    showBanner("Failed to list apps: ${(res as ShortcutClient.Result.Error).code}", true)
                    return@post
                }
                val apps = jsonArrayToList(res.data.optJSONArray("apps"))
                val labels = ArrayList<String>()
                val appIds = ArrayList<String>()
                for (app in apps) {
                    if (!app.optBoolean("installed", false)) continue
                    val ids = app.optJSONArray("appIds") ?: continue
                    if (ids.length() == 0) continue
                    val allowed = app.optBoolean("allowed", true)
                    val label = app.optString("label", app.optString("packageName"))
                    val suffix = if (allowed) "" else " (Blocked by policy)"
                    labels.add("$label$suffix")
                    appIds.add(ids.getString(0))
                }
                if (labels.isEmpty()) {
                    showBanner("No launchable apps available.", true)
                    return@post
                }
                AlertDialog.Builder(this)
                    .setTitle("Select an app")
                    .setItems(labels.toTypedArray()) { _, which ->
                        startNewRecording(appIds[which], labels[which])
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun startNewRecording(appId: String, appLabel: String) {
        showBanner("Opening $appLabel on background screen...", autoDismiss = false)
        io.execute {
            val res = client.startRecordingApp(appId)
            main.post {
                when (res) {
                    is ShortcutClient.Result.Error -> showBanner("Cannot start recording: ${res.code}", true)
                    is ShortcutClient.Result.Ok -> {
                        recordingId = res.data.getString("recordingId")
                        recordingLease = res.data.getJSONObject("lease")
                        recordingAppName = appLabel
                        currentDraftId = res.data.getString("draftId")
                        currentDraftRevision = res.data.getInt("draftRevision")
                        currentDraftSourceShortcutId = null
                        currentDraftSourceRevision = null
                        reselectTargetStepId = null
                        repairHighlightStepId = null
                        recordMode = RecordMode.RECORD
                        showBanner(null)
                        screen = Screen.RECORD
                        loadDraftAndRender(currentDraftId!!)
                    }
                }
            }
        }
    }

    private fun reopenDraftRecording(draftId: String, draftRevision: Int, reselectStepId: String? = null) {
        showBanner("Starting recording preview...", autoDismiss = false)
        io.execute {
            val res = client.startRecordingDraft(draftId, draftRevision)
            main.post {
                when (res) {
                    is ShortcutClient.Result.Error -> showBanner("Cannot reopen recording: ${res.code}", true)
                    is ShortcutClient.Result.Ok -> {
                        recordingId = res.data.getString("recordingId")
                        recordingLease = res.data.getJSONObject("lease")
                        currentDraftId = res.data.getString("draftId")
                        currentDraftRevision = res.data.getInt("draftRevision")
                        recordingAppName = res.data.optString("appId")
                        reselectTargetStepId = reselectStepId
                        recordMode = RecordMode.RECORD
                        showBanner(null)
                        screen = Screen.RECORD
                        loadDraftAndRender(currentDraftId!!)
                    }
                }
            }
        }
    }

    private fun loadDraftAndRender(draftId: String) {
        io.execute {
            val res = client.getDraft(draftId)
            main.post {
                if (res is ShortcutClient.Result.Ok) {
                    currentDraftId = res.data.getString("draftId")
                    currentDraftRevision = res.data.getInt("draftRevision")
                    currentDraftDefinition = res.data.getJSONObject("definition")
                    currentDraftSourceShortcutId = if (res.data.isNull("sourceShortcutId")) null else res.data.optString("sourceShortcutId")
                    currentDraftSourceRevision = if (res.data.isNull("sourceRevision")) null else res.data.optInt("sourceRevision")
                    currentDraftTested = res.data.optBoolean("tested", false)
                    if (recordingAppName.isEmpty()) recordingAppName = currentDraftDefinition!!.optString("title")
                    render()
                    if (screen == Screen.RECORD) inspectNow()
                }
            }
        }
    }

    private fun loadDraftAndOpenReview(draftId: String) {
        screen = Screen.REVIEW
        loadDraftAndRender(draftId)
    }

    private fun inspectNow(onLoaded: (() -> Unit)? = null) {
        val recId = recordingId ?: return
        io.execute {
            val res = client.inspectRecording(recId)
            main.post {
                when (res) {
                    is ShortcutClient.Result.Error -> {
                        inspectedTokens = emptyList()
                        inspectSurfaceMessage = if (res.code == "UI_INSPECT_PROTECTED") {
                            getString(R.string.protected_surface_notice)
                        } else {
                            "Inspection unavailable: ${res.code}"
                        }
                        updatePreviewHighlights()
                        refreshRecordFooterInPlace()
                        onLoaded?.invoke()
                    }
                    is ShortcutClient.Result.Ok -> {
                        val snap = res.data.getJSONObject("snapshot")
                        val nodesById = HashMap<Int, JSONObject>()
                        val nodesArr = snap.getJSONArray("nodes")
                        for (i in 0 until nodesArr.length()) {
                            val n = nodesArr.getJSONObject(i)
                            nodesById[n.getInt("id")] = n
                        }
                        val tokensArr = res.data.getJSONArray("tokens")
                        val parsed = ArrayList<InspectedToken>(tokensArr.length())
                        for (i in 0 until tokensArr.length()) {
                            val t = tokensArr.getJSONObject(i)
                            val nodeId = t.getInt("nodeId")
                            val n = nodesById[nodeId] ?: continue
                            val b = n.getJSONObject("bounds")
                            val opsArr = t.getJSONArray("eligibleOps")
                            val ops = HashSet<String>()
                            for (j in 0 until opsArr.length()) ops.add(opsArr.getString(j))
                            val rfArr = t.getJSONArray("readFields")
                            val rfs = ArrayList<String>()
                            for (j in 0 until rfArr.length()) rfs.add(rfArr.getString(j))
                            parsed.add(
                                InspectedToken(
                                    token = t.getString("token"),
                                    nodeId = nodeId,
                                    parentId = if (n.isNull("parentId")) null else n.getInt("parentId"),
                                    resourceId = if (n.isNull("resourceId")) null else n.getString("resourceId"),
                                    className = if (n.isNull("className")) null else n.getString("className"),
                                    text = if (n.isNull("text")) null else n.getString("text"),
                                    contentDescription = if (n.isNull("contentDescription")) null else n.getString("contentDescription"),
                                    heading = n.optJSONObject("state")?.optBoolean("heading", false) == true,
                                    bounds = Rect(b.getInt("left"), b.getInt("top"), b.getInt("right"), b.getInt("bottom")),
                                    eligibleOps = ops,
                                    readFields = rfs,
                                    previewValues = t.optJSONObject("previewValues") ?: JSONObject(),
                                ),
                            )
                        }
                        inspectedTokens = parsed
                        inspectSurfaceMessage = if (parsed.isEmpty()) {
                            getString(R.string.protected_surface_notice)
                        } else null
                        if (parsed.isNotEmpty() && bannerIsError) {
                            showBanner(null)
                        }
                        updatePreviewHighlights()
                        refreshRecordFooterInPlace()
                        onLoaded?.invoke()
                    }
                }
            }
        }
    }

    private fun ensureControlsLoaded(onReady: () -> Unit) {
        if (inspectedTokens.isNotEmpty()) {
            onReady()
            return
        }
        showBanner("Loading controls on screen...", autoDismiss = false)
        inspectNow {
            if (inspectedTokens.isNotEmpty()) {
                showBanner(null)
                onReady()
            } else {
                showBanner("No controls detected on this screen yet. Wait for the app to load, then tap Refresh.", true)
            }
        }
    }

    private fun refreshRecordFooterInPlace() {
        val stepCount = currentDraftDefinition?.optJSONArray("steps")?.length() ?: 0
        recordCountView?.text = "Recorded steps: $stepCount · Selectable controls: ${inspectedTokens.size}"
        inspectNoticeView?.let { v ->
            val msg = inspectSurfaceMessage
            if (msg.isNullOrBlank()) {
                v.visibility = View.GONE
            } else {
                v.text = msg
                v.visibility = View.VISIBLE
            }
        }
    }

    private fun handleRecordTap(x: Int, y: Int) {
        val matches = inspectedTokens.filter {
            it.bounds.contains(x, y) && ("click" in it.eligibleOps || "setText" in it.eligibleOps || reselectTargetStepId != null)
        }
        if (matches.isEmpty()) {
            showBanner("No selectable semantic control at tap point. Try Refresh or Pick control.", true)
            return
        }
        val innermost = matches.filter { cand ->
            matches.none { other -> other.nodeId != cand.nodeId && other.parentId == cand.nodeId }
        }
        if (innermost.size == 1) {
            onControlChosen(innermost[0])
        } else {
            val labels = innermost.map { it.displayLabel() }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Choose control")
                .setItems(labels) { _, idx -> onControlChosen(innermost[idx]) }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun handleRecordScroll(x: Int, y: Int, direction: String) {
        val matches = inspectedTokens.filter { it.bounds.contains(x, y) && "scroll" in it.eligibleOps }
        if (matches.isEmpty()) {
            showBanner("No scrollable container found under gesture.", true)
            return
        }
        if (matches.size == 1) {
            submitRecordedStep(
                JSONObject()
                    .put("op", "scroll")
                    .put("id", nextStepId("scroll"))
                    .put("targetToken", matches[0].token)
                    .put("direction", direction)
                    .put("timeoutMs", 5000),
            )
        } else {
            val labels = matches.map { it.displayLabel() }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Choose scroll container")
                .setItems(labels) { _, idx ->
                    submitRecordedStep(
                        JSONObject()
                            .put("op", "scroll")
                            .put("id", nextStepId("scroll"))
                            .put("targetToken", matches[idx].token)
                            .put("direction", direction)
                            .put("timeoutMs", 5000),
                    )
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun onControlChosen(token: InspectedToken) {
        selectedNodeId = token.nodeId
        updatePreviewHighlights()
        val reselectId = reselectTargetStepId
        if (reselectId != null) {
            submitRecordedStep(
                JSONObject()
                    .put("op", "replaceTarget")
                    .put("id", reselectId)
                    .put("targetToken", token.token),
            ) {
                reselectTargetStepId = null
                screen = Screen.REVIEW
                render()
            }
            return
        }
        if ("setText" in token.eligibleOps) {
            promptSetTextStep(token)
        } else if ("click" in token.eligibleOps) {
            submitRecordedStep(
                JSONObject()
                    .put("op", "click")
                    .put("id", nextStepId("click"))
                    .put("targetToken", token.token)
                    .put("timeoutMs", 5000),
            )
        } else {
            openOutputNameDialog(token)
        }
    }

    private fun openControlPicker() {
        ensureControlsLoaded {
            val labels = inspectedTokens.map { "${it.displayLabel()} [${it.eligibleOps.joinToString(",")}]" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.pick_control))
                .setItems(labels) { _, idx -> onControlChosen(inspectedTokens[idx]) }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun openOutputPicker() {
        ensureControlsLoaded {
            val readable = inspectedTokens.filter { it.readFields.isNotEmpty() }
            if (readable.isEmpty()) {
                showBanner("No readable text or values found on this screen.", true)
                return@ensureControlsLoaded
            }
            val labels = readable.map { tok ->
                val field = tok.readFields[0]
                val preview = tok.previewValues.opt(field)?.toString() ?: ""
                "${tok.displayLabel()} -> $field: $preview"
            }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.capture_output))
                .setItems(labels) { _, idx -> openOutputNameDialog(readable[idx]) }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun suggestOutputName(token: InspectedToken, field: String): String {
        val resTail = token.resourceId?.substringAfterLast('/')?.trim().orEmpty()
        val raw = when {
            resTail.isNotEmpty() -> resTail
            token.className == "android.webkit.WebView" -> "page_title"
            token.heading -> "page_heading"
            field == "text" && !token.contentDescription.isNullOrBlank() && token.contentDescription != token.text ->
                token.contentDescription
            field == "contentDescription" && !token.text.isNullOrBlank() && token.text != token.contentDescription ->
                token.text
            field == "checked" && (!token.contentDescription.isNullOrBlank() || !token.text.isNullOrBlank()) ->
                token.contentDescription?.takeIf { it.isNotBlank() } ?: token.text.orEmpty()
            token.className?.endsWith("CheckBox") == true || token.className?.endsWith("Switch") == true -> "toggle_state"
            token.className?.endsWith("Button") == true -> "button_label"
            token.className?.endsWith("TextView") == true -> "text_value"
            else -> "captured_value"
        }
        val cleaned = raw.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(28)
        val base = when {
            cleaned.isEmpty() -> "captured_value"
            cleaned[0] in 'a'..'z' -> cleaned
            else -> "field_$cleaned".take(32)
        }
        val existing = HashSet<String>()
        val steps = currentDraftDefinition?.optJSONArray("steps")
        if (steps != null) {
            for (i in 0 until steps.length()) {
                val s = steps.getJSONObject(i)
                if (s.optString("op") == "read") existing.add(s.optString("output"))
            }
        }
        if (base !in existing) return base
        var n = 2
        while ("${base}_$n" in existing) n++
        return "${base}_$n"
    }

    private fun openOutputNameDialog(token: InspectedToken) {
        val field = token.readFields.firstOrNull() ?: return
        val preview = token.previewValues.opt(field)?.toString() ?: ""
        val suggested = suggestOutputName(token, field)
        val input = EditText(this).apply {
            hint = "Output name (e.g. balance)"
            setText(suggested)
        }
        AlertDialog.Builder(this)
            .setTitle("Capture output (${token.roleTag()})")
            .setMessage("Current value: $preview (not saved in shortcut)\nChoose a lowercase identifier:")
            .setView(input)
            .setPositiveButton("Capture") { _, _ ->
                val outName = input.text.toString().trim().lowercase()
                val label = "Read ${humanIdentifier(outName.ifEmpty { suggested })}".take(60)
                submitRecordedStep(
                    JSONObject()
                        .put("op", "read")
                        .put("id", nextStepId(outName.ifEmpty { "read" }))
                        .put("label", label)
                        .put("targetToken", token.token)
                        .put("field", field)
                        .put("output", outName)
                        .put("timeoutMs", 5000),
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openPageCheckPicker(isStopIf: Boolean) {
        ensureControlsLoaded {
            val labels = inspectedTokens.map { it.displayLabel() }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle(if (isStopIf) getString(R.string.stop_if_visible) else getString(R.string.add_page_check))
                .setItems(labels) { _, idx ->
                    val tok = inspectedTokens[idx]
                    if (!isStopIf) {
                        submitRecordedStep(
                            JSONObject()
                                .put("op", "waitFor")
                                .put("id", nextStepId("wait"))
                                .put("targetToken", tok.token)
                                .put("timeoutMs", 10000),
                        )
                    } else {
                        val steps = currentDraftDefinition?.optJSONArray("steps") ?: return@setItems
                        if (steps.length() < 2) {
                            showBanner("Add at least one step after launch before adding a stop condition.", true)
                            return@setItems
                        }
                        val targetStepId = steps.getJSONObject(steps.length() - 1).getString("id")
                        val codes = arrayOf("SIGN_IN_REQUIRED", "UNEXPECTED_PAGE")
                        AlertDialog.Builder(this)
                            .setTitle("Stop reason")
                            .setItems(codes) { _, codeIdx ->
                                submitRecordedStep(
                                    JSONObject()
                                        .put("op", "addStopIf")
                                        .put("id", targetStepId)
                                        .put("targetToken", tok.token)
                                        .put("code", codes[codeIdx]),
                                )
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun promptSetTextStep(token: InspectedToken) {
        val def = currentDraftDefinition ?: return
        val inputs = def.optJSONObject("inputs") ?: JSONObject()
        val inputNames = inputs.keys().asSequence().toList()
        if (inputNames.isEmpty()) {
            showBanner("Declare a string input in Review -> Add input before recording setText.", true)
            return
        }
        val sampleField = EditText(this).apply { hint = "Sample text for preview (not saved)" }
        AlertDialog.Builder(this)
            .setTitle("Set text using input '${inputNames[0]}'")
            .setMessage("Sample text is sent once to the live preview and never saved in the Shortcut.")
            .setView(sampleField)
            .setPositiveButton("Send") { _, _ ->
                submitRecordedStep(
                    JSONObject()
                        .put("op", "setText")
                        .put("id", nextStepId("input"))
                        .put("targetToken", token.token)
                        .put("input", inputNames[0])
                        .put("sampleInput", sampleField.text.toString())
                        .put("timeoutMs", 5000),
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun submitRecordedStep(step: JSONObject, onDone: (() -> Unit)? = null) {
        val recId = recordingId ?: return
        val reqId = UUID.randomUUID().toString()
        io.execute {
            val res = client.recordStep(recId, currentDraftRevision, reqId, step)
            main.post {
                when (res) {
                    is ShortcutClient.Result.Ok -> {
                        currentDraftRevision = res.data.getInt("draftRevision")
                        currentDraftDefinition = res.data.getJSONObject("definition")
                        currentDraftTested = false
                        val storesText = res.data.optBoolean("storesTextOrDescription", false)
                        showBanner(
                            if (storesText) "Step recorded (selector stores visible text or description)."
                            else "Step recorded.",
                        )
                        if (onDone != null) onDone()
                        else inspectNow()
                    }
                    is ShortcutClient.Result.Error -> {
                        when (res.code) {
                            "TARGET_STALE" -> {
                                showBanner("Selection expired or page changed. Refreshing controls...", true)
                                inspectNow()
                            }
                            "TARGET_AMBIGUOUS" -> {
                                val candidates = res.candidates
                                if (candidates != null && candidates.length() > 0) {
                                    promptSelectorDisambiguation(step, candidates, onDone)
                                } else {
                                    showBanner("Multiple matching controls found; pick a more specific control.", true)
                                }
                            }
                            "ACTION_OUTCOME_UNKNOWN" -> {
                                showBanner(getString(R.string.uncertain_outcome_notice), true)
                                inspectNow()
                            }
                            else -> showBanner("Could not record step: ${res.code}", true)
                        }
                    }
                }
            }
        }
    }

    private fun promptSelectorDisambiguation(step: JSONObject, candidates: JSONArray, onDone: (() -> Unit)?) {
        val labels = (0 until candidates.length()).map { formatSelector(candidates.getJSONObject(it)) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Confirm exact selector")
            .setItems(labels) { _, idx ->
                val confirmed = JSONObject(step.toString())
                confirmed.remove("targetToken")
                confirmed.put("selector", candidates.getJSONObject(idx))
                submitRecordedStep(confirmed, onDone)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun sendExploreGesture(gesture: JSONObject) {
        val recId = recordingId ?: return
        io.execute {
            val res = client.explore(recId, gesture)
            main.post {
                if (res is ShortcutClient.Result.Error) {
                    showBanner("Explore gesture failed: ${res.code}", true)
                } else {
                    currentDraftTested = false
                }
            }
        }
    }

    private fun openCurrentAppOnMainDisplay() {
        val appId = currentDraftDefinition?.optString("appId") ?: return
        val pkg = appId.substringBefore('/')
        val launch = packageManager.getLaunchIntentForPackage(pkg)
        if (launch != null) {
            startActivity(launch)
        } else {
            showBanner("Cannot open $pkg on main display.", true)
        }
    }

    private fun undoLastStep() {
        val def = currentDraftDefinition ?: return
        val steps = def.optJSONArray("steps") ?: return
        if (steps.length() <= 1) {
            showBanner("Cannot remove the initial launch step.", true)
            return
        }
        val nextDef = JSONObject(def.toString())
        val nextSteps = JSONArray()
        for (i in 0 until steps.length() - 1) nextSteps.put(steps.getJSONObject(i))
        nextDef.put("steps", nextSteps)
        updateCurrentDraft(nextDef, getString(R.string.undo_notice))
    }

    private fun stopRecordingToReview() {
        val recId = recordingId ?: return
        io.execute {
            val res = client.endRecording(recId)
            main.post {
                stopPreviewStream()
                recordingId = null
                recordingLease = null
                if (res is ShortcutClient.Result.Ok) {
                    currentDraftRevision = res.data.optInt("draftRevision", currentDraftRevision)
                }
                screen = if (currentDraftId != null) Screen.REVIEW else Screen.LIBRARY
                render()
            }
        }
    }

    private fun endRecordingAndRefresh(recId: String) {
        io.execute {
            client.endRecording(recId)
            main.post { refreshLibrary() }
        }
    }

    private fun updateCurrentDraft(nextDef: JSONObject, notice: String? = null) {
        val draftId = currentDraftId ?: return
        io.execute {
            val res = client.updateDraft(draftId, currentDraftRevision, nextDef)
            main.post {
                when (res) {
                    is ShortcutClient.Result.Ok -> {
                        currentDraftRevision = res.data.getInt("draftRevision")
                        currentDraftDefinition = res.data.getJSONObject("definition")
                        currentDraftTested = false
                        if (notice != null) showBanner(notice)
                        render()
                    }
                    is ShortcutClient.Result.Error -> showBanner("Draft update failed: ${res.code}", true)
                }
            }
        }
    }

    private fun promptRenameTitle() {
        val def = currentDraftDefinition ?: return
        val input = EditText(this).apply { setText(def.optString("title")) }
        AlertDialog.Builder(this)
            .setTitle("Shortcut title")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val next = JSONObject(def.toString()).put("title", input.text.toString().trim())
                updateCurrentDraft(next)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptAddInput() {
        val def = currentDraftDefinition ?: return
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
        }
        val nameField = EditText(this).apply { hint = "Identifier (e.g. query)" }
        val labelField = EditText(this).apply { hint = "Display label (e.g. Search query)" }
        layout.addView(nameField)
        layout.addView(labelField)
        AlertDialog.Builder(this)
            .setTitle("Declare string input")
            .setView(layout)
            .setPositiveButton("Add") { _, _ ->
                val next = JSONObject(def.toString())
                val inputs = next.optJSONObject("inputs") ?: JSONObject().also { next.put("inputs", it) }
                inputs.put(
                    nameField.text.toString().trim(),
                    JSONObject().put("type", "string").put("label", labelField.text.toString().trim()),
                )
                updateCurrentDraft(next)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptRenameStep(index: Int) {
        val def = currentDraftDefinition ?: return
        val step = def.getJSONArray("steps").getJSONObject(index)
        val input = EditText(this).apply { setText(step.optString("label")) }
        AlertDialog.Builder(this)
            .setTitle("Step display label")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val next = JSONObject(def.toString())
                val target = next.getJSONArray("steps").getJSONObject(index)
                val value = input.text.toString().trim()
                if (value.isEmpty()) target.remove("label") else target.put("label", value)
                updateCurrentDraft(next)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun moveStep(from: Int, to: Int) {
        val def = currentDraftDefinition ?: return
        val steps = def.getJSONArray("steps")
        if (from == to || from < 1 || to < 1 || from >= steps.length() || to >= steps.length()) return
        val list = (0 until steps.length()).map { steps.getJSONObject(it) }.toMutableList()
        val item = list.removeAt(from)
        list.add(to, item)
        val arr = JSONArray()
        for (s in list) arr.put(s)
        updateCurrentDraft(JSONObject(def.toString()).put("steps", arr))
    }

    private fun removeStep(index: Int) {
        val def = currentDraftDefinition ?: return
        val steps = def.getJSONArray("steps")
        val arr = JSONArray()
        for (i in 0 until steps.length()) if (i != index) arr.put(steps.getJSONObject(i))
        updateCurrentDraft(JSONObject(def.toString()).put("steps", arr))
    }

    private fun startReselectForStep(stepId: String) {
        val draftId = currentDraftId ?: return
        if (recordingId != null) {
            reselectTargetStepId = stepId
            screen = Screen.RECORD
            render()
            inspectNow()
        } else {
            reopenDraftRecording(draftId, currentDraftRevision, stepId)
        }
    }

    private fun startTestRun(isAppInput: Boolean) {
        val def = currentDraftDefinition ?: return
        val draftId = currentDraftId ?: return
        promptInputsAndConfirm(def, isAppInput) { suppliedInputs, confirmed ->
            io.execute {
                recordingId?.let { recId ->
                    client.endRecording(recId)
                    recordingId = null
                    recordingLease = null
                }
                val res = client.testDraft(draftId, currentDraftRevision, UUID.randomUUID().toString(), suppliedInputs, confirmed)
                main.post {
                    when (res) {
                        is ShortcutClient.Result.Error -> showBanner("Test failed to start: ${res.code}", true)
                        is ShortcutClient.Result.Ok -> {
                            activeRunId = res.data.getString("runId")
                            screen = Screen.LIBRARY
                            refreshLibrary()
                            pollActiveRun()
                        }
                    }
                }
            }
        }
    }

    private fun saveCurrentDraft() {
        val draftId = currentDraftId ?: return
        io.execute {
            val res = client.saveShortcut(
                draftId = draftId,
                draftRevision = currentDraftRevision,
                shortcutId = currentDraftSourceShortcutId,
                ifRevision = currentDraftSourceRevision,
            )
            main.post {
                when (res) {
                    is ShortcutClient.Result.Error -> showBanner("Save failed: ${res.code}", true)
                    is ShortcutClient.Result.Ok -> {
                        showBanner("Saved '${res.data.optString("title")}' (rev ${res.data.optInt("revision")}).")
                        screen = Screen.LIBRARY
                        refreshLibrary()
                    }
                }
            }
        }
    }

    private fun promptAndRunShortcut(shortcutId: String) {
        io.execute {
            val res = client.getShortcut(shortcutId)
            main.post {
                if (res !is ShortcutClient.Result.Ok) {
                    showBanner("Could not load Shortcut: ${(res as ShortcutClient.Result.Error).code}", true)
                    return@post
                }
                val rev = res.data.getInt("revision")
                val def = res.data.getJSONObject("definition")
                val isAppInput = res.data.optString("effect") == "appInput"
                promptInputsAndConfirm(def, isAppInput) { suppliedInputs, confirmed ->
                    io.execute {
                        val runRes = client.runShortcut(shortcutId, rev, UUID.randomUUID().toString(), suppliedInputs, confirmed)
                        main.post {
                            when (runRes) {
                                is ShortcutClient.Result.Error -> showBanner("Run refused: ${runRes.code}", true)
                                is ShortcutClient.Result.Ok -> {
                                    activeRunId = runRes.data.getString("runId")
                                    pollActiveRun()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun promptInputsAndConfirm(
        definition: JSONObject,
        isAppInput: Boolean,
        onProceed: (JSONObject, Boolean) -> Unit,
    ) {
        val inputs = definition.optJSONObject("inputs") ?: JSONObject()
        if (!isAppInput && inputs.length() == 0) {
            onProceed(JSONObject(), false)
            return
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8))
        }
        if (isAppInput) {
            val steps = definition.optJSONArray("steps") ?: JSONArray()
            val inputSteps = (0 until steps.length())
                .map { steps.getJSONObject(it) }
                .filter { it.optString("op") in setOf("click", "scroll", "setText") }
                .joinToString("\n") { "• ${it.optString("op")} (${it.optString("label").ifEmpty { it.optString("id") }})" }
            container.addView(style.bodyText("${getString(R.string.app_input_warning)}\n\n$inputSteps", 14f).apply {
                setPadding(0, 0, 0, style.dp(10))
            })
        }
        val fields = LinkedHashMap<String, EditText>()
        val keys = inputs.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val spec = inputs.getJSONObject(k)
            val edit = EditText(this).apply {
                hint = spec.optString("label", k)
                inputType = InputType.TYPE_CLASS_TEXT
            }
            fields[k] = edit
            container.addView(edit)
        }
        AlertDialog.Builder(this)
            .setTitle(if (isAppInput) "Confirm app input" else "Supply inputs")
            .setView(container)
            .setPositiveButton("Run") { _, _ ->
                val out = JSONObject()
                for ((k, edit) in fields) out.put(k, edit.text.toString())
                onProceed(out, isAppInput)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun formatRunningStepSummary(receipt: JSONObject): String {
        val stepLabel = optClean(receipt, "currentStepLabel")
        val idx = receipt.optInt("currentStepIndex", 0)
        val total = receipt.optInt("totalSteps", 0)
        return when {
            stepLabel.isNotEmpty() && idx > 0 && total > 0 -> "Step $idx of $total · $stepLabel"
            stepLabel.isNotEmpty() -> stepLabel
            else -> "Running in a background screen…"
        }
    }

    private fun startRunPreviewStream(runId: String) {
        val gen = ++runStreamGeneration
        val frameUri = Uri.parse("content://org.agentos.assistant.open-access/run-frame/$runId")
        io.execute {
            while (runStreamGeneration == gen && !Thread.currentThread().isInterrupted) {
                try {
                    val jpeg = contentResolver.openInputStream(frameUri)?.use { input ->
                        input.readBytes()
                    }
                    if (jpeg != null && jpeg.isNotEmpty()) {
                        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
                        if (bmp != null) {
                            main.post {
                                if (runStreamGeneration == gen) {
                                    activeRunPreviewImage?.setImageBitmap(bmp)
                                    activeRunPreviewPlaceholder?.visibility = View.GONE
                                }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // Lease may still be starting or already closed; retry until stream is stopped.
                }
                try {
                    Thread.sleep(160L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun stopRunPreviewStream() {
        runStreamGeneration++
    }

    private fun pollActiveRun() {
        val runId = activeRunId ?: return
        io.execute {
            val res = client.runStatus(runId, includeOutputs = true)
            main.post {
                if (res is ShortcutClient.Result.Ok) {
                    activeRunReceipt = res.data
                    val status = res.data.optString("status")
                    val terminal = status in setOf("succeeded", "failed", "cancelled")
                    if (!terminal && screen == Screen.LIBRARY && activeRunRenderedId == runId && activeRunStepView != null) {
                        // Update step text in place so the live background-screen preview stays smooth.
                        activeRunStepView?.text = formatRunningStepSummary(res.data)
                    } else {
                        if (terminal) stopRunPreviewStream()
                        render()
                    }
                    if (!terminal) {
                        main.postDelayed(pollRunRunnable, 450L)
                    } else {
                        refreshLibrary()
                    }
                }
            }
        }
    }

    private fun cancelRun(runId: String) {
        io.execute {
            val res = client.cancelRun(runId)
            main.post {
                if (res is ShortcutClient.Result.Ok) {
                    activeRunReceipt = res.data
                    render()
                }
            }
        }
    }

    private fun toggleModelAllowed(shortcutId: String, revision: Int, allowed: Boolean) {
        io.execute {
            val getRes = client.getShortcut(shortcutId)
            if (getRes !is ShortcutClient.Result.Ok) return@execute
            val def = getRes.data.getJSONObject("definition")
            val saveRes = client.saveShortcut(
                definition = def,
                shortcutId = shortcutId,
                ifRevision = revision,
                modelAllowed = allowed,
            )
            main.post {
                if (saveRes is ShortcutClient.Result.Error) showBanner("Update failed: ${saveRes.code}", true)
                refreshLibrary()
            }
        }
    }

    private fun confirmDeleteShortcut(shortcutId: String, revision: Int, title: String) {
        AlertDialog.Builder(this)
            .setTitle("Delete '$title'?")
            .setMessage("Active model runs will be cancelled and their cached outputs cleared.")
            .setPositiveButton("Delete") { _, _ ->
                io.execute {
                    val res = client.deleteShortcut(shortcutId, revision)
                    main.post {
                        if (res is ShortcutClient.Result.Error) showBanner("Delete failed: ${res.code}", true)
                        refreshLibrary()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startRepairFromRun(shortcutId: String, revision: Int, failedStepId: String?) {
        io.execute {
            val res = client.createDraft(shortcutId, revision)
            main.post {
                when (res) {
                    is ShortcutClient.Result.Error -> showBanner("Cannot open repair draft: ${res.code}", true)
                    is ShortcutClient.Result.Ok -> {
                        currentDraftId = res.data.getString("draftId")
                        currentDraftRevision = res.data.getInt("draftRevision")
                        currentDraftDefinition = res.data.getJSONObject("definition")
                        currentDraftSourceShortcutId = shortcutId
                        currentDraftSourceRevision = revision
                        currentDraftTested = false
                        repairHighlightStepId = failedStepId
                        screen = Screen.REVIEW
                        render()
                    }
                }
            }
        }
    }

    private fun discardDraft(draftId: String, revision: Int) {
        io.execute {
            val res = client.discardDraft(draftId, revision)
            main.post {
                if (res is ShortcutClient.Result.Error) showBanner("Cannot discard: ${res.code}", true)
                refreshLibrary()
            }
        }
    }

    private fun confirmClearAllDrafts() {
        val snapshot = drafts.toList()
        if (snapshot.isEmpty()) return
        val hasActive = snapshot.any { optClean(it, "recordingId").isNotEmpty() }
        val countWord = if (snapshot.size == 1) "1 draft" else "all ${snapshot.size} drafts"
        val activeSuffix = if (hasActive) " Any active recording will also be stopped." else ""
        AlertDialog.Builder(this)
            .setTitle("Clear all drafts?")
            .setMessage("This permanently discards $countWord. Saved shortcuts are not affected.$activeSuffix")
            .setPositiveButton("Clear all") { _, _ -> clearAllDrafts(snapshot) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun clearAllDrafts(snapshot: List<JSONObject>) {
        showBanner("Clearing drafts...", autoDismiss = false)
        io.execute {
            var cleared = 0
            var failed = 0
            for (draft in snapshot) {
                val draftId = draft.optString("draftId")
                val draftRev = draft.optInt("draftRevision", 0)
                val activeRec = optClean(draft, "recordingId")
                if (activeRec.isNotEmpty()) {
                    client.endRecording(activeRec)
                }
                val res = client.discardDraft(draftId, draftRev)
                if (res is ShortcutClient.Result.Ok) {
                    cleared++
                } else {
                    failed++
                }
            }
            main.post {
                if (failed == 0) {
                    val label = if (cleared == 1) "1 draft" else "$cleared drafts"
                    showBanner("Cleared $label.")
                } else {
                    showBanner("Cleared $cleared drafts; $failed could not be discarded.", true)
                }
                refreshLibrary()
            }
        }
    }

    // ---- Live BScreen mirror frame stream via authenticated Assistant content provider ----

    private fun startPreviewStream() {
        val recId = recordingId ?: return
        val frameUri = Uri.parse("content://org.agentos.assistant.open-access/recording-frame/$recId")
        val gen = ++streamGeneration
        io.execute {
            while (gen == streamGeneration) {
                try {
                    val bmp = contentResolver.openInputStream(frameUri)?.use { input ->
                        BitmapFactory.decodeStream(input)
                    }
                    if (bmp != null) {
                        val w = bmp.width
                        val h = bmp.height
                        main.post {
                            if (gen == streamGeneration) previewView?.updateFrame(bmp, w, h)
                            else bmp.recycle()
                        }
                    }
                    Thread.sleep(300)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    try { Thread.sleep(800) } catch (_: InterruptedException) { break }
                }
            }
        }
    }

    private fun stopPreviewStream() {
        streamGeneration++
    }

    private fun updatePreviewHighlights() {
        val view = previewView ?: return
        view.updateBoxes(
            inspectedTokens.map {
                PreviewSurfaceView.HighlightBox(it.nodeId, it.bounds, it.nodeId == selectedNodeId)
            },
        )
    }

    // ---- Helpers ----

    private fun nextStepId(prefix: String): String {
        val clean = prefix.lowercase().replace(Regex("[^a-z0-9_]"), "_").trimStart('_')
            .let { if (it.isEmpty() || it[0] !in 'a'..'z') "step_$it" else it }
            .take(24)
        val existing = HashSet<String>()
        val steps = currentDraftDefinition?.optJSONArray("steps")
        if (steps != null) {
            for (i in 0 until steps.length()) existing.add(steps.getJSONObject(i).optString("id"))
        }
        if (clean !in existing) return clean
        var n = 2
        while ("${clean}_$n" in existing) n++
        return "${clean}_$n"
    }

    private fun formatSelector(sel: JSONObject): String {
        val parts = ArrayList<String>()
        if (sel.has("resourceId")) parts.add("id=${sel.getString("resourceId").substringAfterLast('/')}")
        if (sel.optBoolean("heading", false)) parts.add("heading")
        if (sel.has("text")) parts.add("text=\"${sel.getString("text")}\"")
        if (sel.has("contentDescription")) parts.add("desc=\"${sel.getString("contentDescription")}\"")
        if (sel.has("className")) parts.add("class=${sel.getString("className").substringAfterLast('.')}")
        sel.optJSONObject("ancestor")?.let { anc -> parts.add("in(${formatSelector(anc)})") }
        return parts.joinToString(", ")
    }

    private fun humanIdentifier(id: String): String =
        id.split('_')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { part -> part.replaceFirstChar { it.uppercaseChar() } }
            .ifEmpty { id }

    private fun humanCleanup(state: String): String? = when (state) {
        "released" -> "Background screen closed"
        "pending" -> "Closing background screen…"
        "failed" -> "Background screen cleanup failed"
        "parentOwned" -> "Ran in conversation workspace"
        else -> null
    }

    private fun humanError(code: String): String = when (code) {
        "SIGN_IN_REQUIRED" -> "App asked to sign in"
        "UNEXPECTED_PAGE" -> "App opened an unexpected page"
        "TARGET_NOT_FOUND" -> "Control not found before timeout"
        "TARGET_AMBIGUOUS" -> "Multiple matching controls found"
        "TARGET_STALE" -> "Control changed before it could be used"
        "SNAPSHOT_INCOMPLETE" -> "Screen tree was too large to verify uniquely"
        "VALUE_UNAVAILABLE" -> "Control had no readable value"
        "UI_INSPECT_PROTECTED" -> "Protected window cannot be read"
        "ACTION_OUTCOME_UNKNOWN" -> "Action outcome could not be confirmed"
        "ACTION_NOT_SUPPORTED" -> "Control does not support this action"
        "ACTION_REJECTED" -> "App did not accept the action"
        "RUN_TIMEOUT" -> "Run timed out"
        "BROKER_RESTARTED" -> "Background service restarted during run"
        "APP_NOT_ALLOWED" -> "App is blocked by workspace policy"
        "APP_IN_USE" -> "App is currently open on another background screen"
        "SCREEN_LIMIT_REACHED" -> "Background screen limit reached"
        else -> code.lowercase().replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
    }

    private fun optClean(obj: JSONObject, key: String): String =
        if (!obj.has(key) || obj.isNull(key)) "" else obj.optString(key, "")

    private fun jsonArrayToList(arr: JSONArray?): List<JSONObject> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    private fun cardParams() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(12) }
    private fun sectionParams() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10); bottomMargin = style.dp(8) }
}
