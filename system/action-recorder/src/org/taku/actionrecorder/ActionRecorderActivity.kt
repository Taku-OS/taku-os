package org.taku.actionrecorder

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors
import org.agentos.design.TakuBottomSheet
import org.agentos.design.TakuButtonHierarchy
import org.agentos.design.TakuButtonSize
import org.agentos.design.TakuColor
import org.agentos.design.TakuDialog
import org.agentos.design.TakuHeader
import org.agentos.design.TakuIcon
import org.agentos.design.TakuListGroup
import org.agentos.design.TakuListRow
import org.agentos.design.TakuListRowType
import org.agentos.design.TakuMenuAction
import org.agentos.design.TakuMenuItem
import org.agentos.design.TakuPopupMenu
import org.agentos.design.TakuRadius
import org.agentos.design.TakuShapes
import org.agentos.design.TakuSize
import org.agentos.design.TakuSpace
import org.agentos.design.TakuText
import org.agentos.design.TakuTextField
import org.agentos.design.TakuToast
import org.agentos.design.TakuToastTone
import org.agentos.design.TakuToggle
import org.json.JSONArray
import org.json.JSONObject

/**
 * Action Recorder: preinstalled launcher app for recording, editing, testing, running, and
 * repairing Taku Shortcuts, built on the Taku design system (`org.agentos.design`, see
 * [RecorderStyle]): its semantic colors in light and dark, type, spacing, radii, icon buttons,
 * toggles, list groups, fields, dialogs, sheets, popup menus and toasts.
 */
class ActionRecorderActivity : Activity() {
    companion object {
        const val ACTION_REVIEW_DRAFT = "org.taku.actionrecorder.ACTION_REVIEW_DRAFT"
        /** Permission-guarded alias; the launcher activity itself is open to every app. */
        const val REVIEW_ENTRY = "org.taku.actionrecorder.ReviewEntry"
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
    private lateinit var statusBannerDot: View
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
    private var triggers: List<JSONObject> = emptyList()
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
            setPadding(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.STANDARD))
        }
        outerContainer.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(
                style.dp(TakuSpace.STANDARD) + bars.left,
                style.dp(TakuSpace.STANDARD) + bars.top,
                style.dp(TakuSpace.STANDARD) + bars.right,
                style.dp(TakuSpace.STANDARD) + bars.bottom,
            )
            insets
        }

        statusBannerText = style.bodyText("", TakuText.BODY_14_COMPACT, style.colors.labelsPrimary).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        statusBannerDot = style.dot(style.colors.accentsBrand)
        // A persistent, dismissible notice: the library's toast is a single-line timed pill, so the
        // banner takes the toast's tone dot and surface (control fill under the popup surface).
        statusBannerBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.TIGHT), style.dp(TakuSpace.TIGHT), style.dp(TakuSpace.TIGHT))
            visibility = View.GONE
            addView(statusBannerDot, style.dotParams(TakuSpace.SMALL))
            addView(statusBannerText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.TIGHT) })
            addView(
                style.action(RecorderGlyph.CLOSE, "Dismiss notice", TakuButtonHierarchy.TERTIARY) {
                    showBanner(null)
                },
            )
        }
        outerContainer.addView(statusBannerBox, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.REGULAR) })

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
        applyAppearance()

        handleIncomingIntent(intent)
        if (screen == Screen.LIBRARY) render()
        refreshLibrary()
    }

    /**
     * The activity handles uiMode itself (manifest configChanges), so a light/dark switch rebuilds
     * the style and redraws the current screen in the new appearance; library components restyle
     * themselves.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val next = RecorderStyle(this)
        if (next.dark == style.dark) return
        style = next
        applyAppearance()
        if (statusBannerBox.visibility == View.VISIBLE) styleBanner(bannerIsError)
        render()
    }

    private fun applyAppearance() {
        outerContainer.setBackgroundColor(style.colors.backgroundsPrimary)
        val light = if (style.dark) 0 else
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(
            light,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
        )
    }

    private fun styleBanner(isError: Boolean) {
        statusBannerText.setTextColor(if (isError) style.colors.labelsDestructive else style.colors.labelsPrimary)
        statusBannerDot.background = TakuShapes.fill(this, if (isError) style.colors.accentsRed else style.colors.accentsBrand, TakuRadius.FULL)
        statusBannerBox.background = android.graphics.drawable.LayerDrawable(
            arrayOf(
                TakuShapes.fill(this, style.colors.fillsControlBackground, TakuRadius.CARDS_AND_MENUS),
                TakuShapes.fill(this, style.colors.overlaysPopupSurface, TakuRadius.CARDS_AND_MENUS),
            ),
        )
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
        // Any app can start the exported launcher activity with these actions and its own IDs;
        // honour them only through the alias, which only the Assistant and this app can open.
        if (intent == null || intent.component?.className != REVIEW_ENTRY) return
        when (intent.action) {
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
                styleBanner(isError)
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
        titleCol.addView(style.pageTitle(getString(R.string.app_name)))
        titleCol.addView(
            style.metaText("Multi-app flows, AI steps & autonomous triggers")
                .apply { setPadding(0, style.dp(TakuSpace.TIGHT), 0, 0) },
        )
        header.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.REGULAR) })
        header.addView(
            style.action(
                RecorderGlyph.ADD,
                getString(R.string.new_shortcut),
                TakuButtonHierarchy.PRIMARY,
            ) {
                openNewShortcutChooser()
            },
        )
        rootContainer.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.RELAXED) })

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
                emptyCard.addView(style.titleText("No shortcuts yet"))
                emptyCard.addView(
                    style.metaText("Tap + to open an installed app on a background screen and record its steps.")
                        .apply { setPadding(0, style.dp(TakuSpace.TIGHT), 0, 0) },
                )
                rootContainer.addView(emptyCard, cardParams())
            } else {
                for (item in shortcuts) {
                    rootContainer.addView(buildShortcutCard(item), cardParams())
                }
            }
        }

        // Autonomous Triggers section (settings group of rows)
        if (triggers.isNotEmpty()) {
            val trigHeader = row().apply { gravity = Gravity.CENTER_VERTICAL }
            trigHeader.addView(
                style.sectionLabel("Automations · ${triggers.size}"),
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            trigHeader.addView(
                style.action(
                    RecorderGlyph.REFRESH,
                    "Evaluate triggers now",
                    TakuButtonHierarchy.TERTIARY,
                ) { evaluateTriggersNow() },
            )
            rootContainer.addView(trigHeader, groupHeaderParams())
            val trigGroup = TakuListGroup(this)
            for (trig in triggers) trigGroup.addRow(buildTriggerRow(trig))
            rootContainer.addView(trigGroup, cardParams())
        }

        // Drafts grouped in one settings group (matches Recent runs)
        if (drafts.isNotEmpty()) {
            val draftsHeader = row().apply { gravity = Gravity.CENTER_VERTICAL }
            draftsHeader.addView(
                style.sectionLabel("Drafts · ${drafts.size}"),
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            draftsHeader.addView(
                style.action(
                    RecorderGlyph.TRASH,
                    "Clear all drafts",
                    TakuButtonHierarchy.TERTIARY,
                    destructiveGlyph = true,
                ) {
                    confirmClearAllDrafts()
                },
            )
            rootContainer.addView(draftsHeader, groupHeaderParams())
            val draftsGroup = TakuListGroup(this)
            for (draft in drafts) draftsGroup.addRow(buildDraftRow(draft))
            rootContainer.addView(draftsGroup, cardParams())
        }

        // Recent runs grouped in one settings group (title, rows, dividers)
        if (recentRuns.isNotEmpty()) {
            val runsGroup = TakuListGroup(this).apply { setTitle("Recent runs") }
            for (run in recentRuns.take(8)) runsGroup.addRow(buildRecentRunRow(run))
            rootContainer.addView(
                runsGroup,
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = style.dp(TakuSpace.INTERMEDIATE)
                    bottomMargin = style.dp(TakuSpace.REGULAR)
                },
            )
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
            "succeeded" -> style.colors.accentsGreen
            "failed" -> style.colors.accentsRed
            "cancelled" -> style.colors.labelsTertiary
            else -> style.colors.accentsBrand
        }
        headRow.addView(style.dot(dotColor), style.dotParams(TakuSpace.SMALL))
        headRow.addView(style.titleText(title, TakuText.LABEL_16), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) })
        val (badgeTone, badgeLabel) = when (status) {
            "succeeded" -> RecorderStyle.Tone.POSITIVE to "Done"
            "failed" -> RecorderStyle.Tone.CRITICAL to "Needs attention"
            "cancelled" -> RecorderStyle.Tone.MUTED to "Cancelled"
            "stopping" -> RecorderStyle.Tone.BRAND to "Stopping"
            else -> RecorderStyle.Tone.BRAND to "Running"
        }
        headRow.addView(style.tag(badgeLabel, badgeTone))
        if (!terminal) {
            headRow.addView(
                style.action(
                    RecorderGlyph.STOP,
                    getString(R.string.cancel_run),
                    TakuButtonHierarchy.DESTRUCTIVE,
                ) { cancelRun(runId) },
                touchSlotParams(marginStart = TakuSpace.TIGHT),
            )
        } else {
            if (status == "failed" && scId.isNotEmpty() && scRev > 0) {
                headRow.addView(
                    style.action(
                        RecorderGlyph.TUNE,
                        getString(R.string.repair_shortcut),
                        TakuButtonHierarchy.ATTENTION,
                    ) { startRepairFromRun(scId, scRev, failedStep) },
                    touchSlotParams(marginStart = TakuSpace.TIGHT),
                )
            }
            headRow.addView(
                style.action(
                    RecorderGlyph.CLOSE,
                    "Dismiss result",
                    TakuButtonHierarchy.TERTIARY,
                ) {
                    activeRunId = null
                    activeRunReceipt = null
                    render()
                },
                touchSlotParams(marginStart = TakuSpace.EXTRA_TIGHT),
            )
        }
        card.addView(headRow)

        val cleanupSummary = humanCleanup(receipt.optString("cleanupState"))
        if (!terminal) {
            activeRunRenderedId = runId
            val stepText = formatRunningStepSummary(receipt)
            val stepLabel = style.metaText(stepText, style.colors.labelsSecondary).apply {
                setPadding(0, style.dp(TakuSpace.COMPACT), 0, style.dp(TakuSpace.INTERMEDIATE))
            }
            activeRunStepView = stepLabel
            card.addView(stepLabel)

            // Embedded live background-screen viewer so the user can watch the shortcut run in real time.
            val stage = FrameLayout(this).apply {
                background = TakuShapes.fill(this@ActionRecorderActivity, style.stage.backgroundsCanvas, TakuRadius.MEDIUM_ELEMENTS)
                clipToOutline = true
            }
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                contentDescription = "Live background screen preview for $title"
            }
            activeRunPreviewImage = img
            stage.addView(img, FrameLayout.LayoutParams(-1, -1))

            val placeholder = style.metaText("Starting background screen…", style.stage.labelsTertiary).apply {
                gravity = Gravity.CENTER
            }
            activeRunPreviewPlaceholder = placeholder
            stage.addView(placeholder, FrameLayout.LayoutParams(-1, -1))

            val livePill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = TakuShapes.fill(this@ActionRecorderActivity, style.stage.backgroundsTranslucentPrimary, TakuRadius.FULL)
                setPadding(style.dp(TakuSpace.SMALL), style.dp(TakuSpace.TIGHT), style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.TIGHT))
            }
            livePill.addView(
                style.dot(style.colors.accentsBrand), style.dotParams(TakuSpace.COMPACT),
            )
            livePill.addView(style.text("LIVE · Background screen", TakuText.LABEL_12, style.stage.labelsPrimary))
            stage.addView(
                livePill,
                FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                    topMargin = style.dp(TakuSpace.INTERMEDIATE)
                    marginStart = style.dp(TakuSpace.INTERMEDIATE)
                },
            )
            card.addView(stage, LinearLayout.LayoutParams(-1, style.dp(340)))
            startRunPreviewStream(runId)
            return card
        }
        stopRunPreviewStream()

        if (status == "succeeded") {
            val healedArr = receipt.optJSONArray("healedSteps")
            if (healedArr != null && healedArr.length() > 0) {
                val healBanner = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = TakuShapes.fill(
                        this@ActionRecorderActivity,
                        style.colors.fillsInsetContentBackground,
                        TakuRadius.MEDIUM_ELEMENTS,
                        style.colors.accentsBrand,
                        TakuSize.DIVIDER,
                    )
                    setPadding(style.dp(TakuSpace.REGULAR), style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.INTERMEDIATE))
                }
                val healCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                healCol.addView(
                    style.titleText(
                        "Self-healed ${healedArr.length()} selector${if (healedArr.length() > 1) "s" else ""}",
                        TakuText.LABEL_14,
                    ),
                )
                val firstHeal = healedArr.optJSONObject(0)
                val healDesc = if (firstHeal != null) {
                    "Step ${firstHeal.optString("stepId")} · ${Math.round(firstHeal.optDouble("confidence", 0.0) * 100)}% match"
                } else "Drifted UI control matched automatically"
                healCol.addView(style.metaText(healDesc, style.colors.labelsPrimary))
                healBanner.addView(healCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) })
                if (scId.isNotEmpty() && scRev > 0) {
                    val applyBtn = style.button("Update", TakuButtonHierarchy.PRIMARY) {
                        applyHealedSelectors(scId, scRev, runId)
                    }
                    healBanner.addView(applyBtn)
                }
                card.addView(
                    healBanner,
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(TakuSpace.INTERMEDIATE) },
                )
            }
            val outputs = receipt.optJSONObject("outputs")
            if (outputs != null && outputs.length() > 0) {
                card.addView(style.divider(), style.dividerParams(top = TakuSpace.INTERMEDIATE, bottom = TakuSpace.COMPACT))
                val outKeys = ArrayList<String>()
                val keysIt = outputs.keys()
                while (keysIt.hasNext()) outKeys.add(keysIt.next())
                var latestTs = 0L
                for ((idx, key) in outKeys.withIndex()) {
                    val entry = outputs.getJSONObject(key)
                    val rawVal = entry.opt("value")
                    val isStructured = rawVal is JSONObject || rawVal is JSONArray
                    val value = when (rawVal) {
                        is JSONObject -> rawVal.toString(2)
                        is JSONArray -> rawVal.toString(2)
                        else -> rawVal?.toString() ?: ""
                    }
                    val ts = entry.optLong("capturedAtMs", 0L)
                    if (ts > latestTs) latestTs = ts
                    val outRow = row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, style.dp(TakuSpace.COMPACT), 0, style.dp(TakuSpace.COMPACT))
                    }
                    val valCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    valCol.addView(style.metaText(humanIdentifier(key), style.colors.labelsTertiary))
                    val valueView = if (isStructured) {
                        style.monoText(value).apply {
                            background = style.insetBackground()
                            setTextIsSelectable(true)
                            setPadding(style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.SMALL))
                        }
                    } else {
                        style.bodyText(value.ifEmpty { "(empty)" }, TakuText.LABEL_14, style.colors.labelsPrimary).apply {
                            setTextIsSelectable(true)
                            setPadding(0, style.dp(TakuSpace.EXTRA_TIGHT), 0, 0)
                        }
                    }
                    valCol.addView(
                        valueView,
                        LinearLayout.LayoutParams(-1, -2).apply {
                            if (isStructured) topMargin = style.dp(TakuSpace.TIGHT)
                        },
                    )
                    outRow.addView(valCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) })
                    outRow.addView(
                        style.action(
                            RecorderGlyph.COPY,
                            "Copy ${humanIdentifier(key)}",
                            TakuButtonHierarchy.SECONDARY,
                        ) {
                            val cm = getSystemService(ClipboardManager::class.java)
                            cm?.setPrimaryClip(ClipData.newPlainText(humanIdentifier(key), value))
                            TakuToast.show(outerContainer, TakuToastTone.SUCCESS, "Copied ${humanIdentifier(key)}")
                        },
                    )
                    card.addView(outRow)
                    if (idx < outKeys.lastIndex) {
                        card.addView(style.divider(), style.dividerParams())
                    }
                }
                val formattedTime = if (latestTs > 0) DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(latestTs)) else ""
                val footer = listOfNotNull(
                    formattedTime.takeIf { it.isNotEmpty() }?.let { "Read at $it" },
                    cleanupSummary,
                ).joinToString(" · ")
                if (footer.isNotEmpty()) {
                    card.addView(
                        style.metaText(footer, style.colors.labelsTertiary)
                            .apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) },
                    )
                }
            } else {
                val msg = when (receipt.optString("outputState")) {
                    "expired" -> "Captured value expired (kept in memory for 5 minutes)."
                    else -> "Completed with no captured values."
                }
                card.addView(
                    style.metaText(listOfNotNull(msg, cleanupSummary).joinToString(" · "))
                        .apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) },
                )
            }
            renderTraceSection(card, receipt.optJSONArray("trace"))
        } else if (status == "failed") {
            val code = optClean(receipt, "errorCode")
            val reason = humanError(code)
            val stepSuffix = if (failedStep.isNotEmpty()) " at step \"${humanIdentifier(failedStep)}\"" else ""
            card.addView(
                style.bodyText("$reason$stepSuffix.", TakuText.BODY_14_COMPACT, style.colors.labelsDestructive)
                    .apply { setPadding(0, style.dp(TakuSpace.SMALL), 0, style.dp(TakuSpace.TIGHT)) },
            )
            if (receipt.optString("interactionStatus") == "unknown") {
                card.addView(
                    style.metaText("An action was sent without confirmation. Check the app before running again.")
                        .apply { setPadding(0, 0, 0, style.dp(TakuSpace.TIGHT)) },
                )
            }
            if (cleanupSummary != null) {
                card.addView(style.metaText(cleanupSummary, style.colors.labelsTertiary))
            }
            renderTraceSection(card, receipt.optJSONArray("trace"))
        } else if (status == "cancelled") {
            card.addView(
                style.metaText(listOfNotNull("Stopped before completion", cleanupSummary).joinToString(" · "))
                    .apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) },
            )
        }
        return card
    }

    private fun buildShortcutCard(item: JSONObject): View {
        val card = style.card()
        val id = item.getString("shortcutId")
        val rev = item.getInt("revision")
        val title = item.getString("title")
        val appId = item.optString("appId")
        val effect = item.getString("effect")
        val modelAllowed = item.optBoolean("modelAllowed", false)

        val head = row().apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(style.titleText(title, TakuText.LABEL_18), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) })
        head.addView(
            if (effect == "read") style.tag("Read only", RecorderStyle.Tone.POSITIVE)
            else style.tag("App input", RecorderStyle.Tone.BRAND),
        )
        card.addView(head)

        val appDisplay = appId.ifBlank { "System & AI flow" }
        card.addView(
            style.metaText("$appDisplay · rev $rev").apply {
                setPadding(0, style.dp(TakuSpace.TIGHT), 0, style.dp(TakuSpace.REGULAR))
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.MIDDLE
            },
        )
        card.addView(style.divider(), style.dividerParams())

        // Settings toggle row: the whole row flips the switch, as in the settings lists.
        val modelRow = TakuListRow(this).apply {
            type = TakuListRowType.TOGGLE
            setLabel(getString(R.string.use_in_conversations))
            setNote("Allow assistant turns to discover and run this shortcut")
            checked = modelAllowed
            contentDescription = "${getString(R.string.use_in_conversations)} for $title"
        }
        modelRow.toggle.onCheckedChangeListener = TakuToggle.OnCheckedChangeListener { _, isChecked ->
            if (isChecked == modelAllowed) return@OnCheckedChangeListener
            if (isChecked) {
                showConfirm(
                    title = getString(R.string.use_in_conversations),
                    message = getString(R.string.use_in_conversations_disclosure),
                    confirm = "Enable",
                    onCancel = { modelRow.checked = false },
                ) { toggleModelAllowed(id, rev, true) }
            } else {
                toggleModelAllowed(id, rev, false)
            }
        }
        card.addView(modelRow, LinearLayout.LayoutParams(-1, -2))
        card.addView(style.divider(), style.dividerParams())

        val actionBar = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(TakuSpace.TIGHT), 0, 0)
        }
        actionBar.addView(
            style.action(RecorderGlyph.EDIT, "Edit $title") {
                startRepairFromRun(id, rev, null)
            },
        )
        actionBar.addView(
            style.action(RecorderGlyph.PAGE_CHECK, "Automate $title") {
                promptAddTrigger(id, title, effect == "appInput")
            },
        )
        actionBar.addView(
            style.action(RecorderGlyph.COPY, "Export $title JSON") {
                exportShortcutToClipboard(id, title)
            },
        )
        actionBar.addView(
            style.action(RecorderGlyph.TRASH, "Delete $title", destructiveGlyph = true) {
                confirmDeleteShortcut(id, rev, title)
            },
        )
        actionBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val hasDeclaredInputs = (item.optJSONArray("inputs")?.length() ?: 0) > 0
        if (hasDeclaredInputs) {
            actionBar.addView(
                style.action(
                    RecorderGlyph.TUNE,
                    "Run $title with inputs",
                    TakuButtonHierarchy.SECONDARY,
                ) {
                    promptAndRunShortcut(id, forcePromptInputs = true)
                },
                touchSlotParams(marginEnd = TakuSpace.COMPACT),
            )
        }
        val playBtn = style.iconButton(
            RecorderGlyph.PLAY,
            "${getString(R.string.run_shortcut)} $title",
            TakuButtonHierarchy.PRIMARY,
        ) {
            promptAndRunShortcut(id, forcePromptInputs = false)
        }
        if (hasDeclaredInputs) {
            playBtn.setOnLongClickListener {
                promptAndRunShortcut(id, forcePromptInputs = true)
                true
            }
        }
        actionBar.addView(style.slot(playBtn))
        card.addView(actionBar)
        return card
    }

    /** A row inside a [TakuListGroup]: the group supplies the side padding and dividers. */
    private fun groupRow(clickable: Boolean = false): LinearLayout =
        (if (clickable) PressableLayout(this) else LinearLayout(this)).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = style.dp(TakuSize.LIST_ROW_MIN_HEIGHT)
            setPadding(0, style.dp(TakuSpace.SMALL), 0, style.dp(TakuSpace.SMALL))
        }

    private fun buildDraftRow(draft: JSONObject): View {
        val rowBox = groupRow(clickable = true)
        val draftId = draft.getString("draftId")
        val draftRev = draft.getInt("draftRevision")
        val title = draft.optString("title", "Draft")
        val appId = draft.optString("appId")
        val activeRec = optClean(draft, "recordingId")
        val tested = draft.optBoolean("tested", false)

        if (activeRec.isNotEmpty()) {
            rowBox.addView(style.dot(style.colors.accentsBrand), style.dotParams(TakuSpace.REGULAR))
        }

        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(style.titleText(title))
        info.addView(
            style.metaText(
                "$appId · rev $draftRev · ${if (tested) "Tested" else "Untested"}" +
                    if (activeRec.isNotEmpty()) " · Live" else "",
            ).apply {
                setPadding(0, style.dp(TakuSpace.EXTRA_TIGHT), 0, 0)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.MIDDLE
            },
        )
        rowBox.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.COMPACT) })

        if (activeRec.isNotEmpty()) {
            rowBox.addView(
                style.action(RecorderGlyph.STOP, getString(R.string.stop_recording), TakuButtonHierarchy.DESTRUCTIVE) {
                    endRecordingAndRefresh(activeRec)
                },
            )
        }

        val moreBtn = style.iconButton(RecorderGlyph.MORE_VERT, "More options for $title")
        moreBtn.setOnClickListener { anchor ->
            val actions = ArrayList<TakuMenuAction>()
            actions.add(TakuMenuAction("Review steps", TakuIcon.EDIT, false, Runnable { loadDraftAndOpenReview(draftId) }))
            if (activeRec.isEmpty()) {
                actions.add(TakuMenuAction("Continue recording", TakuIcon.VIDEO, false, Runnable { beginLiveRecordingFlow(draftId, draftRev) }))
            } else {
                actions.add(TakuMenuAction(getString(R.string.stop_recording), TakuIcon.CLOSE, false, Runnable { endRecordingAndRefresh(activeRec) }))
            }
            actions.add(TakuMenuAction("Discard draft", TakuIcon.TRASH, true, Runnable { discardDraft(draftId, draftRev) }))
            TakuPopupMenu.show(anchor, actions)
        }
        rowBox.addView(style.slot(moreBtn))
        rowBox.setOnClickListener { loadDraftAndOpenReview(draftId) }
        return rowBox
    }

    private fun buildRecentRunRow(run: JSONObject): View {
        val rowBox = groupRow()
        val runId = run.getString("runId")
        val title = run.optString("title")
        val status = run.optString("status")
        val failedStep = optClean(run, "failedStepId")
        val code = optClean(run, "errorCode")

        val dotColor = when (status) {
            "succeeded" -> style.colors.accentsGreen
            "failed" -> style.colors.accentsRed
            else -> style.colors.labelsTertiary
        }
        rowBox.addView(style.dot(dotColor), style.dotParams(TakuSpace.REGULAR))

        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(style.titleText(title))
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
        info.addView(style.metaText(detail, if (code.isNotEmpty()) style.colors.labelsDestructive else style.colors.labelsSecondary))
        rowBox.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.COMPACT) })

        if (status == "failed" && optClean(run, "shortcutId").isNotEmpty()) {
            rowBox.addView(
                style.action(
                    RecorderGlyph.TUNE,
                    getString(R.string.repair_shortcut),
                    TakuButtonHierarchy.ATTENTION,
                ) {
                    startRepairFromRun(run.getString("shortcutId"), run.getInt("revision"), failedStep)
                },
            )
        } else {
            rowBox.addView(
                style.action(
                    RecorderGlyph.CHEVRON_RIGHT,
                    "View run $title",
                    TakuButtonHierarchy.TERTIARY,
                ) {
                    activeRunId = runId
                    pollActiveRun()
                },
            )
        }
        return rowBox
    }

    private fun openNewShortcutChooser() {
        val sheet = TakuBottomSheet(this, true)
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun optionRow(
            glyph: RecorderGlyph,
            hierarchy: TakuButtonHierarchy,
            title: String,
            subtitle: String,
            onChoose: () -> Unit,
        ): View {
            val rowBox = PressableLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(style.dp(TakuSpace.SMALL), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.SMALL))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    sheet.dismiss()
                    onChoose()
                }
            }
            rowBox.addView(
                style.iconBadge(glyph, title, hierarchy),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(TakuSpace.REGULAR) },
            )
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(style.titleText(title))
            col.addView(style.metaText(subtitle).apply { setPadding(0, style.dp(TakuSpace.EXTRA_TIGHT), 0, 0) })
            rowBox.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            return rowBox
        }

        container.addView(
            optionRow(
                RecorderGlyph.HAND,
                TakuButtonHierarchy.PRIMARY,
                "Record manually",
                "3-2-1 countdown, return to Home, and record your taps automatically.",
            ) {
                beginLiveRecordingFlow(draftId = null, draftRevision = null)
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.TIGHT) },
        )
        container.addView(
            optionRow(
                RecorderGlyph.AI,
                TakuButtonHierarchy.ATTENTION,
                "AI Flow Studio",
                "Describe a multi-app, AI, or system automation and compile it instantly.",
            ) {
                promptCompileGoalStudio()
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.TIGHT) },
        )
        container.addView(
            optionRow(
                RecorderGlyph.STEPS,
                TakuButtonHierarchy.SECONDARY,
                "Start from template",
                "Battery Guard, Memory AI Briefing, Focus Mode, Wallet Alert, Surf Digest.",
            ) {
                openTemplateGallery()
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.TIGHT) },
        )
        container.addView(
            optionRow(
                RecorderGlyph.COPY,
                TakuButtonHierarchy.SECONDARY,
                "Import JSON",
                "Paste a portable taku.shortcut/1 workflow or bundle.",
            ) {
                promptImportJson()
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.TIGHT) },
        )
        container.addView(
            optionRow(
                RecorderGlyph.SEND,
                TakuButtonHierarchy.TERTIARY,
                "Delegate to Taku Agent",
                "Send a complex multi-step task for Taku Agent to inspect and test.",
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

        sheet.setContent("Create new shortcut", boundedScroll(container), "Cancel")
        sheet.show()
    }

    /** The library's top bar: glass Back control and centered title; the outer page supplies the side padding. */
    private fun headerBar(title: String, onBack: () -> Unit): TakuHeader = TakuHeader(this).apply {
        setTitle(title)
        setAction(false, TakuIcon.ARROW_LEFT, "Back") { onBack() }
        leading.tooltipText = "Back"
        setPadding(0, 0, 0, style.dp(TakuSpace.SMALL))
    }

    private fun renderDelegate() {
        stopPreviewStream()
        stopRunPreviewStream()

        val topBar = headerBar("Delegate to Taku Agent") {
            screen = Screen.LIBRARY
            refreshLibrary()
        }
        rootContainer.addView(topBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.SMALL) })

        val sent = delegateSentPrompt
        if (sent != null) {
            val statusCard = style.card()
            val head = row().apply { gravity = Gravity.CENTER_VERTICAL }
            head.addView(style.dot(style.colors.accentsBrand), style.dotParams(TakuSpace.SMALL))
            head.addView(style.titleText("Sent to Taku Agent", TakuText.LABEL_18), LinearLayout.LayoutParams(0, -2, 1f))
            head.addView(style.tag("Delegated", RecorderStyle.Tone.BRAND))
            statusCard.addView(head)

            statusCard.addView(
                style.bodyText("\"$sent\"")
                    .apply { setPadding(0, style.dp(TakuSpace.INTERMEDIATE), 0, style.dp(TakuSpace.COMPACT)) },
            )
            statusCard.addView(
                style.metaText("Taku Agent is building and testing your shortcut on a background screen. It will appear in your Shortcuts library once saved.")
                    .apply { setPadding(0, 0, 0, style.dp(TakuSpace.REGULAR)) },
            )
            statusCard.addView(style.divider(), style.dividerParams())

            val actions = row().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0)
            }
            actions.addView(
                style.action(RecorderGlyph.REFRESH, "Check library", TakuButtonHierarchy.SECONDARY) {
                    refreshLibrary()
                    showBanner("Checked library (${shortcuts.size} shortcuts, ${drafts.size} drafts).")
                },
            )
            actions.addView(
                style.action(RecorderGlyph.ADD, "New agent request") {
                    delegateSentPrompt = null
                    delegateSubmitting = false
                    render()
                },
            )
            actions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
            actions.addView(
                style.action(RecorderGlyph.EXTERNAL, "Open Taku Agent", TakuButtonHierarchy.PRIMARY) {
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
            style.iconBadge(RecorderGlyph.AI, "Taku Agent", TakuButtonHierarchy.ATTENTION),
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(TakuSpace.REGULAR) },
        )
        val headCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        headCol.addView(style.titleText("Describe your shortcut", TakuText.LABEL_18))
        headCol.addView(style.metaText("Taku Agent will handle opening the app, recording, testing, and saving."))
        head.addView(headCol, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(head)

        val promptInput = style.multilineField(
            "e.g., Search weather in WebView Browser, or check Storage usage in Settings",
            minLines = 3,
            maxLines = 6,
        )
        card.addView(
            promptInput,
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = style.dp(TakuSpace.STANDARD)
                bottomMargin = style.dp(TakuSpace.REGULAR)
            },
        )

        card.addView(style.metaText("Try an example", style.colors.labelsTertiary).apply { setPadding(0, 0, 0, style.dp(TakuSpace.COMPACT)) })
        val examples = listOf(
            "Search weather in WebView Browser",
            "Check Storage usage in Settings",
            "Check Battery percentage in Settings",
        )
        for (ex in examples) {
            val chip = style.button(ex, TakuButtonHierarchy.SECONDARY) {
                promptInput.setText(ex)
                promptInput.setSelection(ex.length)
            }
            card.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = style.dp(TakuSpace.COMPACT) })
        }

        card.addView(style.divider(), style.dividerParams(top = TakuSpace.SMALL))
        val submitRow = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0)
        }
        submitRow.addView(
            style.metaText(if (delegateSubmitting) "Sending to Taku Agent…" else "Runs via Taku Agent"),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        submitRow.addView(
            style.action(
                RecorderGlyph.SEND,
                "Send to Taku Agent",
                TakuButtonHierarchy.PRIMARY,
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
            showConfirm(
                title = "Allow recording overlay",
                message = "Allow Action Recorder to display over other apps so the blue edge glow and floating menu stay visible while you record.",
                confirm = "Open settings",
            ) {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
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
            setPadding(style.dp(TakuSpace.SECTION), style.dp(TakuSize.TOUCH_TARGET), style.dp(TakuSpace.SECTION), style.dp(TakuSize.TOUCH_TARGET))
        }

        val ringSize = style.dp(180)
        val ring = TakuShapes.fill(this, style.colors.fillsControlBackground, TakuRadius.FULL, style.colors.accentsBrand, 2 * TakuSize.DIVIDER)
        val digit = style.text("$countdownValue", TakuText.EMPHASIS_48, style.colors.accentsBrand).apply {
            gravity = Gravity.CENTER
            background = ring
        }
        countdownDigitView = digit
        wrapper.addView(digit, LinearLayout.LayoutParams(ringSize, ringSize).apply { bottomMargin = style.dp(TakuSpace.SECTION) })
        animateCountdownDigit(digit)

        wrapper.addView(
            style.displayTitle("Recording starts in…").apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = style.dp(TakuSpace.SMALL) },
        )
        wrapper.addView(
            style.metaText("Returning to Home screen. Use any app as usual — every action is recorded automatically.").apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.LARGE) },
        )
        wrapper.addView(
            style.action(RecorderGlyph.CLOSE, "Cancel recording", TakuButtonHierarchy.SECONDARY) {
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
        val statusDotColor = if (recordMode == RecordMode.RECORD) style.colors.accentsBrand else style.colors.labelsPrimary
        header.addView(style.dot(statusDotColor), style.dotParams(TakuSpace.INTERMEDIATE))
        val statusTitle = if (reselectTargetStepId != null) {
            "Reselect · $reselectTargetStepId"
        } else if (recordMode == RecordMode.RECORD) {
            "Recording · $recordingAppName"
        } else {
            "Explore · $recordingAppName"
        }
        header.addView(
            style.displayTitle(statusTitle, TakuText.TITLE_20_COMPACT).apply {
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) },
        )
        header.addView(
            style.action(
                RecorderGlyph.STOP,
                getString(R.string.stop_recording),
                TakuButtonHierarchy.DESTRUCTIVE,
            ) {
                stopRecordingToReview()
            },
        )
        rootContainer.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.INTERMEDIATE) })

        // Segmented Record / Explore pill + refined Refresh icon
        val modeBar = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val segmentTrack = style.segmentTrack()
        segmentTrack.addView(
            style.segment(getString(R.string.mode_record), recordMode == RecordMode.RECORD) {
                recordMode = RecordMode.RECORD
                render()
                inspectNow()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        segmentTrack.addView(
            style.segment(getString(R.string.mode_explore), recordMode == RecordMode.EXPLORE) {
                recordMode = RecordMode.EXPLORE
                render()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        modeBar.addView(segmentTrack, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) })
        modeBar.addView(
            style.action(RecorderGlyph.REFRESH, "Refresh preview controls", TakuButtonHierarchy.SECONDARY) {
                inspectNow()
            },
        )
        rootContainer.addView(modeBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.REGULAR) })

        if (recordMode == RecordMode.EXPLORE) {
            val exploreCard = style.card(TakuSpace.REGULAR).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            exploreCard.addView(
                style.metaText(getString(R.string.explore_notice)),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) },
            )
            exploreCard.addView(
                style.action(
                    RecorderGlyph.EXTERNAL,
                    getString(R.string.open_main_display),
                    TakuButtonHierarchy.SECONDARY,
                ) {
                    openCurrentAppOnMainDisplay()
                },
            )
            rootContainer.addView(exploreCard, cardParams())
        }

        val noticeView = style.bodyText(inspectSurfaceMessage ?: "", TakuText.BODY_14_COMPACT, style.colors.labelsDestructive).apply {
            setPadding(style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.STANDARD), style.dp(TakuSpace.INTERMEDIATE))
            background = style.cardBackground(highlighted = true)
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
        rootContainer.addView(preview, LinearLayout.LayoutParams(-1, style.dp(460)).apply { bottomMargin = style.dp(TakuSpace.REGULAR) })
        startPreviewStream()

        // Sleek single-row Taku icon toolbar dock
        val dock = style.card(TakuSpace.INTERMEDIATE)
        val toolRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        toolRow.addView(
            style.dockTool(RecorderGlyph.EYE, "Output", getString(R.string.capture_output), TakuButtonHierarchy.PRIMARY) {
                openOutputPicker()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        toolRow.addView(
            style.dockTool(RecorderGlyph.HAND, "Pick", getString(R.string.pick_control), TakuButtonHierarchy.SECONDARY) {
                openControlPicker()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        toolRow.addView(
            style.dockTool(RecorderGlyph.PAGE_CHECK, "Check", getString(R.string.add_page_check), TakuButtonHierarchy.SECONDARY) {
                openPageCheckPicker(isStopIf = false)
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        toolRow.addView(
            style.dockTool(RecorderGlyph.GUARD, "Guard", getString(R.string.stop_if_visible), TakuButtonHierarchy.SECONDARY) {
                openPageCheckPicker(isStopIf = true)
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        toolRow.addView(
            style.dockTool(RecorderGlyph.UNDO, "Undo", getString(R.string.undo_step), TakuButtonHierarchy.SECONDARY) {
                undoLastStep()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        toolRow.addView(
            style.dockTool(RecorderGlyph.CHECK, "Review", getString(R.string.review_steps), TakuButtonHierarchy.ATTENTION) {
                screen = Screen.REVIEW
                render()
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        dock.addView(toolRow)

        val stepCount = currentDraftDefinition?.optJSONArray("steps")?.length() ?: 0
        val countLabel = style.metaText("Recorded steps: $stepCount · Selectable controls: ${inspectedTokens.size}").apply {
            gravity = Gravity.CENTER
            setPadding(0, style.dp(TakuSpace.COMPACT), 0, style.dp(TakuSpace.EXTRA_TIGHT))
        }
        recordCountView = countLabel
        dock.addView(countLabel)
        rootContainer.addView(dock, cardParams())
    }

    private fun renderReview() {
        val def = currentDraftDefinition ?: return
        val steps = def.optJSONArray("steps") ?: JSONArray()
        val inputs = def.optJSONObject("inputs") ?: JSONObject()
        val outputs = LinkedHashSet<String>()
        var isAppInput = false
        fun scanStepMeta(arr: JSONArray?) {
            if (arr == null) return
            for (idx in 0 until arr.length()) {
                val s = arr.optJSONObject(idx) ?: continue
                val op = s.optString("op")
                if (op in setOf("read", "setVar", "kvGet", "deviceEnv", "settingGet", "clipboardGet", "httpFetch", "memorySearch", "aiTransform")) {
                    val out = s.optString("output")
                    if (out.isNotEmpty()) outputs.add(out)
                }
                if (op == "return") {
                    val ro = s.optJSONObject("outputs")
                    if (ro != null) {
                        val ks = ro.keys()
                        while (ks.hasNext()) outputs.add(ks.next())
                    }
                }
                if (op in setOf("click", "scroll", "setText", "settingSet", "clipboardSet", "mediaControl") ||
                    (op == "httpFetch" && s.optString("method", "GET").uppercase() != "GET")
                ) {
                    isAppInput = true
                }
                when (op) {
                    "if" -> {
                        scanStepMeta(s.optJSONArray("then"))
                        scanStepMeta(s.optJSONArray("else"))
                    }
                    "repeat" -> scanStepMeta(s.optJSONArray("steps"))
                    "tryCatch" -> {
                        scanStepMeta(s.optJSONArray("try"))
                        scanStepMeta(s.optJSONArray("catch"))
                    }
                    "parallel" -> {
                        val br = s.optJSONArray("branches")
                        if (br != null) {
                            for (b in 0 until br.length()) scanStepMeta(br.optJSONArray(b))
                        }
                    }
                }
            }
        }
        scanStepMeta(steps)

        val topBar = headerBar("Flow Studio") {
            screen = if (recordingId != null) Screen.RECORD else Screen.LIBRARY
            render()
        }
        topBar.setAction(true, TakuIcon.CHECK, getString(R.string.save_shortcut)) { saveCurrentDraft() }
        topBar.trailing.tooltipText = getString(R.string.save_shortcut)
        // The header holds one control per side: Test run (an app glyph, so the library's icon
        // button style) sits before Save, balanced by an empty slot after Back to keep the title centered.
        val sideGap = style.dp(TakuSpace.SMALL)
        topBar.addView(View(this), 1, LinearLayout.LayoutParams(style.dp(TakuSize.HEADER_CONTROL) + sideGap, 1))
        topBar.addView(
            style.iconButton(RecorderGlyph.PLAY, getString(R.string.test_run), TakuButtonHierarchy.SECONDARY) {
                startTestRun(isAppInput)
            },
            topBar.childCount - 1,
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = sideGap },
        )
        rootContainer.addView(topBar, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.SMALL) })

        val metaCard = style.card()
        val titleRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(style.titleText(def.optString("title"), TakuText.LABEL_18), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) })
        titleRow.addView(
            if (isAppInput) style.tag("App input", RecorderStyle.Tone.BRAND)
            else style.tag("Read only", RecorderStyle.Tone.POSITIVE),
        )
        titleRow.addView(
            style.action(RecorderGlyph.EDIT, "Rename shortcut", TakuButtonHierarchy.TERTIARY) {
                promptRenameTitle()
            },
        )
        metaCard.addView(titleRow)
        val appIdStr = def.optString("appId")
        metaCard.addView(
            style.metaText(if (appIdStr.isBlank()) "System, AI & State flow · taku.shortcut/1" else "App: $appIdStr · taku.shortcut/1")
                .apply { setPadding(0, style.dp(TakuSpace.TIGHT), 0, style.dp(TakuSpace.EXTRA_TIGHT)) },
        )

        val inputRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        inputRow.addView(
            style.metaText("Inputs: ${if (inputs.length() == 0) "None" else inputs.keys().asSequence().joinToString(", ")}"),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        inputRow.addView(
            style.action(RecorderGlyph.ADD, "Add input", TakuButtonHierarchy.TERTIARY) {
                promptAddInput()
            },
        )
        metaCard.addView(inputRow)
        metaCard.addView(style.metaText("Outputs: ${if (outputs.isEmpty()) "None" else outputs.joinToString(", ")}"))
        metaCard.addView(
            style.metaText("Draft revision $currentDraftRevision · ${if (currentDraftTested) "Tested" else "Untested"}")
                .apply { setPadding(0, style.dp(TakuSpace.EXTRA_TIGHT), 0, 0) },
        )
        rootContainer.addView(metaCard, cardParams())

        val stepCountHeader = row().apply { gravity = Gravity.CENTER_VERTICAL }
        stepCountHeader.addView(style.sectionLabel("Flow steps · ${steps.length()}"), LinearLayout.LayoutParams(0, -2, 1f))
        val addSmartBtn = style.button("+ Smart step", TakuButtonHierarchy.ATTENTION) { promptAddSmartStep() }
        stepCountHeader.addView(addSmartBtn)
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
                if (highlighted) background = style.cardBackground(highlighted = true)
            }
            val headRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
            val numBadge = style.text(
                "${i + 1}",
                TakuText.LABEL_12,
                if (highlighted) style.colors.labelsOnDestructive else style.colors.labelsPrimary,
            ).apply {
                gravity = Gravity.CENTER
                background = TakuShapes.fill(
                    this@ActionRecorderActivity,
                    if (highlighted) style.colors.accentsRed else style.colors.fillsControlBackground,
                    TakuRadius.FULL,
                )
            }
            headRow.addView(numBadge, LinearLayout.LayoutParams(style.dp(TakuSize.ICON), style.dp(TakuSize.ICON)).apply { marginEnd = style.dp(TakuSpace.INTERMEDIATE) })
            headRow.addView(
                style.titleText(displayName, TakuText.LABEL_16),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.SMALL) },
            )
            headRow.addView(style.tag(op, opTone(op)))
            if (step.optBoolean("heal", false)) {
                headRow.addView(
                    style.tag("Heal", RecorderStyle.Tone.POSITIVE),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(TakuSpace.TIGHT) },
                )
            }
            if (step.has("retry")) {
                val att = step.optJSONObject("retry")?.optInt("maxAttempts", 2) ?: 2
                headRow.addView(
                    style.tag("${att}×"),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(TakuSpace.TIGHT) },
                )
            }
            if (step.optString("onError") == "continue") {
                headRow.addView(
                    style.tag("soft", RecorderStyle.Tone.MUTED),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(TakuSpace.TIGHT) },
                )
            }

            if (i > 0 && canReorder) {
                val dragHandle = style.iconButton(
                    RecorderGlyph.DRAG_HANDLE,
                    "Reorder step ${i + 1}: $displayName. Drag or tap to move.",
                    TakuButtonHierarchy.TERTIARY,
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
                headRow.addView(style.slot(dragHandle), touchSlotParams(marginStart = TakuSpace.EXTRA_TIGHT))
            }
            stepCard.addView(headRow)

            step.optJSONObject("selector")?.let { sel ->
                stepCard.addView(
                    style.metaText("Target: ${formatSelector(sel)}")
                        .apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, style.dp(TakuSpace.EXTRA_TIGHT)) },
                )
                if (sel.has("text") || sel.has("contentDescription")) {
                    stepCard.addView(style.metaText("Stores visible text or description in definition", style.colors.accentsBrand))
                }
            }
            if (op == "setText") {
                val inputKey = step.optString("input")
                val tmpl = step.optString("template")
                val submits = step.optBoolean("submit", false)
                val valDesc = if (tmpl.isNotEmpty()) "Template: $tmpl" else "Input: $inputKey"
                val detail = if (submits) "$valDesc · Presses Enter" else valDesc
                stepCard.addView(style.metaText(detail, style.colors.labelsTertiary))
            }
            renderFlowStepDetails(stepCard, step)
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
                    style.bodyText("Failing step — reselect its control to repair.", TakuText.BODY_14_COMPACT, style.colors.labelsDestructive)
                        .apply { setPadding(0, style.dp(TakuSpace.TIGHT), 0, 0) },
                )
            }

            val isUiStep = op in setOf("waitFor", "read", "click", "scroll", "setText")
            if (op != "launch") {
                stepCard.addView(style.divider(), style.dividerParams(top = TakuSpace.INTERMEDIATE))
                val stepActions = row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, style.dp(TakuSpace.TIGHT), 0, 0)
                }
                stepActions.addView(
                    style.action(RecorderGlyph.EDIT, "Rename step", TakuButtonHierarchy.TERTIARY) {
                        promptRenameStep(i)
                    },
                )
                if (steps.length() > 1) {
                    stepActions.addView(
                        style.action(RecorderGlyph.TRASH, "Remove step", TakuButtonHierarchy.TERTIARY, destructiveGlyph = true) {
                            removeStep(i)
                        },
                    )
                }
                stepActions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                if (isUiStep) {
                    val healOn = step.optBoolean("heal", false)
                    val healBtn = style.button(
                        if (healOn) "Self-heal ON" else "Self-heal",
                        if (healOn) TakuButtonHierarchy.PRIMARY else TakuButtonHierarchy.SECONDARY,
                    ) { toggleStepHeal(i) }
                    stepActions.addView(healBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(TakuSpace.COMPACT) })
                    stepActions.addView(
                        style.action(
                            RecorderGlyph.TUNE,
                            getString(R.string.reselect_control),
                            if (highlighted) TakuButtonHierarchy.ATTENTION else TakuButtonHierarchy.SECONDARY,
                        ) {
                            startReselectForStep(stepId)
                        },
                    )
                }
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
            stepCard.background = style.cardBackground(highlighted)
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
                    dragShift = (stepCard.height + style.dp(TakuSpace.REGULAR)).toFloat()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val rawDy = event.rawY - dragStartRawY
                    if (!dragging && kotlin.math.abs(rawDy) > touchSlop) {
                        dragging = true
                        stepCard.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        stepCard.translationZ = style.dp(TakuSpace.REGULAR).toFloat()
                        stepCard.elevation = style.dp(TakuSpace.INTERMEDIATE).toFloat()
                        stepCard.background = style.liftedCardBackground(highlighted)
                        stepCard.animate().scaleX(1.02f).scaleY(1.02f).alpha(0.96f).setDuration(100).start()
                    }
                    if (!dragging) return@setOnTouchListener true

                    val minDy = (restTops[1] - restTops[fromIndex] - style.dp(TakuSpace.REGULAR)).toFloat()
                    val last = stepCards.lastIndex
                    val maxDy = (restTops[last] + stepCards[last].height - (restTops[fromIndex] + stepCard.height) + style.dp(TakuSpace.REGULAR)).toFloat()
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
        showChoices("Reorder \"$label\"", options.toTypedArray()) { which ->
            moveStep(index, targets[which])
        }
    }

    // ---- Broker operations ----

    private fun refreshLibrary() {
        val shortcutsFuture = io.submit<ShortcutClient.Result> { client.listShortcuts() }
        val triggersFuture = io.submit<ShortcutClient.Result> { client.listTriggers() }
        val draftsFuture = io.submit<ShortcutClient.Result> { client.listDrafts() }
        val runsFuture = io.submit<ShortcutClient.Result> { client.listRuns() }
        io.execute {
            val sRes = shortcutsFuture.get()
            val tRes = triggersFuture.get()
            val dRes = draftsFuture.get()
            val rRes = runsFuture.get()
            main.post {
                if (sRes is ShortcutClient.Result.Ok) shortcuts = jsonArrayToList(sRes.data.optJSONArray("shortcuts"))
                if (tRes is ShortcutClient.Result.Ok) triggers = jsonArrayToList(tRes.data.optJSONArray("triggers"))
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
                showChoices("Select an app", labels.toTypedArray()) { which ->
                    startNewRecording(appIds[which], labels[which])
                }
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
            showChoices("Choose control", labels) { idx -> onControlChosen(innermost[idx]) }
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
            showChoices("Choose scroll container", labels) { idx ->
                submitRecordedStep(
                    JSONObject()
                        .put("op", "scroll")
                        .put("id", nextStepId("scroll"))
                        .put("targetToken", matches[idx].token)
                        .put("direction", direction)
                        .put("timeoutMs", 5000),
                )
            }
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
            showChoices(getString(R.string.pick_control), labels) { idx -> onControlChosen(inspectedTokens[idx]) }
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
            showChoices(getString(R.string.capture_output), labels) { idx -> openOutputNameDialog(readable[idx]) }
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
        val input = style.textField("Output name (e.g. balance)", suggested)
        showConfirm(title = "Capture output (${token.roleTag()})", message = "Current value: $preview (not saved in shortcut)\nChoose a lowercase identifier:", confirm = "Capture", body = input) {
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
    }

    private fun openPageCheckPicker(isStopIf: Boolean) {
        ensureControlsLoaded {
            val labels = inspectedTokens.map { it.displayLabel() }.toTypedArray()
            showChoices(if (isStopIf) getString(R.string.stop_if_visible) else getString(R.string.add_page_check), labels) { idx ->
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
                    val steps = currentDraftDefinition?.optJSONArray("steps") ?: return@showChoices
                    if (steps.length() < 2) {
                        showBanner("Add at least one step after launch before adding a stop condition.", true)
                        return@showChoices
                    }
                    val targetStepId = steps.getJSONObject(steps.length() - 1).getString("id")
                    val codes = arrayOf("SIGN_IN_REQUIRED", "UNEXPECTED_PAGE")
                    showChoices("Stop reason", codes) { codeIdx ->
                        submitRecordedStep(
                            JSONObject()
                                .put("op", "addStopIf")
                                .put("id", targetStepId)
                                .put("targetToken", tok.token)
                                .put("code", codes[codeIdx]),
                        )
                    }
                }
            }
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
        val sampleField = style.textField("Sample text for preview (not saved)")
        showConfirm(title = "Set text using input '${inputNames[0]}'", message = "Sample text is sent once to the live preview and never saved in the Shortcut.", confirm = "Send", body = sampleField) {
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
        showChoices("Confirm exact selector", labels) { idx ->
            val confirmed = JSONObject(step.toString())
            confirmed.remove("targetToken")
            confirmed.put("selector", candidates.getJSONObject(idx))
            submitRecordedStep(confirmed, onDone)
        }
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
        val input = style.textField("", def.optString("title"))
        showConfirm(title = "Shortcut title", confirm = "Save", body = input) {
            val next = JSONObject(def.toString()).put("title", input.text.toString().trim())
            updateCurrentDraft(next)
        }
    }

    private fun promptAddInput() {
        val def = currentDraftDefinition ?: return
        val layout = fieldBox()
        val nameField = style.textField("Identifier (e.g. threshold)")
        val labelField = style.textField("Display label (e.g. Battery threshold %)")
        val typeField = style.textField("Type: string, number, boolean, choice", "string")
        val defaultField = style.textField("Optional default value (for 1-tap runs)")
        val choicesField = style.textField("Choices (comma-separated, only for type=choice)")
        layout.addView(nameField); layout.addView(labelField); layout.addView(typeField)
        layout.addView(defaultField); layout.addView(choicesField)
        showConfirm(title = "Declare typed input", confirm = "Add", body = layout) {
            val next = JSONObject(def.toString())
            val inputs = next.optJSONObject("inputs") ?: JSONObject().also { next.put("inputs", it) }
            val type = typeField.text.toString().trim().lowercase().ifEmpty { "string" }
            val spec = JSONObject().put("type", type).put("label", labelField.text.toString().trim())
            val defVal = defaultField.text.toString().trim()
            if (defVal.isNotEmpty()) spec.put("default", defVal)
            if (type == "choice") {
                val arr = JSONArray()
                choicesField.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { arr.put(it) }
                spec.put("choices", arr)
            }
            inputs.put(nameField.text.toString().trim(), spec)
            updateCurrentDraft(next)
        }
    }

    private fun promptRenameStep(index: Int) {
        val def = currentDraftDefinition ?: return
        val step = def.getJSONArray("steps").getJSONObject(index)
        val input = style.textField("", step.optString("label"))
        showConfirm(title = "Step display label", confirm = "Save", body = input) {
            val next = JSONObject(def.toString())
            val target = next.getJSONArray("steps").getJSONObject(index)
            val value = input.text.toString().trim()
            if (value.isEmpty()) target.remove("label") else target.put("label", value)
            updateCurrentDraft(next)
        }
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
        val hasInputs = (def.optJSONObject("inputs")?.length() ?: 0) > 0
        promptInputsAndConfirm(def, isAppInput, forcePromptInputs = hasInputs) { suppliedInputs, confirmed ->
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

    private fun promptAndRunShortcut(shortcutId: String, forcePromptInputs: Boolean = false) {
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
                promptInputsAndConfirm(def, isAppInput, forcePromptInputs = forcePromptInputs) { suppliedInputs, confirmed ->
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

    private fun buildTypedInputForm(
        inputs: JSONObject,
        container: LinearLayout,
    ): () -> Pair<JSONObject?, String?> {
        val readers = LinkedHashMap<String, () -> Pair<String?, String?>>()
        val keys = inputs.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val spec = inputs.getJSONObject(k)
            val type = spec.optString("type", "string")
            val label = spec.optString("label", k)
            val defVal = optClean(spec, "default")
            val required = if (spec.has("required")) spec.optBoolean("required", true) else defVal.isEmpty()

            val fieldBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, style.dp(TakuSpace.COMPACT), 0, style.dp(TakuSpace.COMPACT))
            }
            val headerSuffix = when {
                defVal.isNotEmpty() -> " · default: $defVal"
                required -> " · required"
                else -> " · optional"
            }
            // The text field's caption style (Caption/12, Labels/Secondary), above every input type.
            fieldBox.addView(
                style.text("$label$headerSuffix", TakuText.CAPTION_12_COMPACT, style.colors.labelsSecondary),
                LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = style.dp(TakuSpace.SMALL) },
            )

            when (type) {
                "choice" -> {
                    val choicesArr = spec.optJSONArray("choices") ?: JSONArray()
                    // A selection list: one select row per choice, the picked one checked.
                    val group = TakuListGroup(this)
                    val rows = ArrayList<TakuListRow>()
                    var selectedChoice: String? = defVal.takeIf { it.isNotEmpty() }
                    for (i in 0 until choicesArr.length()) {
                        val choice = choicesArr.getString(i)
                        val rowView = TakuListRow(this).apply {
                            this.type = TakuListRowType.SELECT
                            setLabel(choice)
                            checked = (choice == selectedChoice)
                        }
                        rowView.setOnClickListener {
                            selectedChoice = choice
                            for (r in rows) r.checked = r === rowView
                        }
                        rows.add(rowView)
                        group.addRow(rowView)
                    }
                    fieldBox.addView(group)
                    readers[k] = {
                        val picked = selectedChoice?.takeIf { it.isNotEmpty() }
                        if (picked == null && required && defVal.isEmpty()) {
                            null to "Select a value for $label"
                        } else {
                            (picked ?: defVal.takeIf { it.isNotEmpty() }) to null
                        }
                    }
                }
                "boolean" -> {
                    val sw = TakuListRow(this).apply {
                        this.type = TakuListRowType.TOGGLE
                        setLabel(label)
                        checked = defVal.equals("true", ignoreCase = true)
                    }
                    fieldBox.addView(sw)
                    readers[k] = { sw.checked.toString() to null }
                }
                else -> {
                    val edit = style.textField(
                        label,
                        defVal.takeIf { it.isNotEmpty() },
                        if (type == "number") {
                            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                        } else InputType.TYPE_CLASS_TEXT,
                    )
                    fieldBox.addView(edit)
                    readers[k] = {
                        val raw = edit.text.toString().trim()
                        when {
                            raw.isEmpty() && required && defVal.isEmpty() -> null to "Enter a value for $label"
                            raw.isNotEmpty() && type == "number" && raw.toDoubleOrNull() == null -> null to "$label must be a valid number"
                            raw.isNotEmpty() -> raw to null
                            else -> defVal.takeIf { it.isNotEmpty() } to null
                        }
                    }
                }
            }
            container.addView(fieldBox)
        }
        return {
            val out = JSONObject()
            var error: String? = null
            for ((k, reader) in readers) {
                val (value, err) = reader()
                if (err != null) {
                    error = err
                    break
                }
                if (value != null) out.put(k, value)
            }
            if (error != null) null to error else out to null
        }
    }

    private fun promptInputsAndConfirm(
        definition: JSONObject,
        isAppInput: Boolean,
        forcePromptInputs: Boolean = false,
        onProceed: (JSONObject, Boolean) -> Unit,
    ) {
        val inputs = definition.optJSONObject("inputs") ?: JSONObject()
        val hasRequiredWithoutDefault = run {
            val ks = inputs.keys()
            var needed = false
            while (ks.hasNext()) {
                val spec = inputs.optJSONObject(ks.next()) ?: continue
                if (!spec.has("default") && spec.optBoolean("required", true)) needed = true
            }
            needed
        }
        if (!isAppInput && !hasRequiredWithoutDefault && (!forcePromptInputs || inputs.length() == 0)) {
            onProceed(JSONObject(), false)
            return
        }
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (isAppInput) {
            val steps = definition.optJSONArray("steps") ?: JSONArray()
            val inputSteps = (0 until steps.length())
                .map { steps.getJSONObject(it) }
                .filter { it.optString("op") in setOf("click", "scroll", "setText", "settingSet", "clipboardSet", "mediaControl", "httpFetch") }
                .joinToString("\n") { "• ${it.optString("op")} (${it.optString("label").ifEmpty { it.optString("id") }})" }
            container.addView(style.bodyText("${getString(R.string.app_input_warning)}\n\n$inputSteps", TakuText.BODY_14_COMPACT, style.colors.labelsSecondary).apply {
                setPadding(0, 0, 0, style.dp(TakuSpace.INTERMEDIATE))
            })
        }
        val errorView = style.metaText("", style.colors.labelsDestructive).apply {
            visibility = View.GONE
            setPadding(0, style.dp(TakuSpace.TIGHT), 0, 0)
        }
        val collect = buildTypedInputForm(inputs, container)
        container.addView(errorView)

        lateinit var dialog: TakuDialog
        dialog = showConfirm(
            title = if (isAppInput) "Confirm shortcut action" else "Run with inputs",
            confirm = "Run",
            body = container,
            dismissOnConfirm = false,
        ) {
            val (values, err) = collect()
            if (err != null || values == null) {
                errorView.text = err ?: "Invalid input"
                errorView.visibility = View.VISIBLE
            } else {
                dialog.dismiss()
                onProceed(values, isAppInput)
            }
        }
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
        showConfirm(title = "Delete '$title'?", message = "Active model runs will be cancelled and their cached outputs cleared.", confirm = "Delete", destructive = true) {
            io.execute {
                val res = client.deleteShortcut(shortcutId, revision)
                main.post {
                    if (res is ShortcutClient.Result.Error) showBanner("Delete failed: ${res.code}", true)
                    refreshLibrary()
                }
            }
        }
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
        showConfirm(title = "Clear all drafts?", message = "This permanently discards $countWord. Saved shortcuts are not affected.$activeSuffix", confirm = "Clear all", destructive = true) { clearAllDrafts(snapshot) }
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
        "AI_UNAVAILABLE" -> "System AI is not configured or unavailable"
        "TRIGGER_NOT_FOUND" -> "Automation trigger not found"
        "CYCLE_DETECTED" -> "Circular shortcut call detected"
        "SETTING_NOT_ALLOWED" -> "System setting is not in the safe writable allowlist"
        "HTTP_FAILED" -> "Network request failed or timed out"
        "CLIPBOARD_UNAVAILABLE" -> "Clipboard access unavailable"
        else -> code.lowercase().replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
    }

    // ---- Visual Flow Studio, Execution Trace, Templates, Triggers, Self-Heal & Import/Export ----

    private fun renderTraceSection(card: LinearLayout, trace: JSONArray?) {
        if (trace == null || trace.length() == 0) return
        card.addView(style.divider(), style.dividerParams(top = TakuSpace.INTERMEDIATE, bottom = TakuSpace.SMALL))
        card.addView(style.metaText("Execution trace · ${trace.length()} step(s)", style.colors.labelsTertiary).apply {
            setPadding(0, 0, 0, style.dp(TakuSpace.TIGHT))
        })
        val traceBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.insetBackground()
            setPadding(style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.COMPACT), style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.COMPACT))
        }
        val limit = minOf(trace.length(), 10)
        for (i in 0 until limit) {
            val t = trace.optJSONObject(i) ?: continue
            val st = t.optString("status", "ok")
            val dur = t.optLong("durationMs", 0L)
            val det = optClean(t, "detail")
            val err = optClean(t, "errorCode")
            val line = row().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, style.dp(TakuSpace.TIGHT), 0, style.dp(TakuSpace.TIGHT))
            }
            val dotColor = when (st) {
                "ok", "returned" -> style.colors.accentsGreen
                "healed", "continued" -> style.colors.accentsBrand
                "failed" -> style.colors.accentsRed
                else -> style.colors.labelsTertiary
            }
            line.addView(style.dot(dotColor), style.dotParams(TakuSpace.SMALL))
            val summary = buildString {
                append(t.optString("stepId"))
                append(" · ")
                append(t.optString("op"))
                if (det.isNotEmpty()) append(" ($det)")
                if (err.isNotEmpty()) append(" [$err]")
            }
            line.addView(
                style.metaText(summary, style.colors.labelsPrimary).apply {
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.COMPACT) },
            )
            line.addView(style.metaText("${dur}ms", style.colors.labelsTertiary))
            traceBox.addView(line)
        }
        if (trace.length() > limit) {
            traceBox.addView(style.metaText("+ ${trace.length() - limit} more steps", style.colors.labelsTertiary))
        }
        card.addView(traceBox)
    }

    /** Tag tone per step kind: control flow brand, AI and data green, app chaining yellow, the rest plain. */
    private fun opTone(op: String): RecorderStyle.Tone = when (op) {
        "if", "repeat", "tryCatch", "parallel" -> RecorderStyle.Tone.BRAND
        "aiTransform", "memorySearch", "httpFetch" -> RecorderStyle.Tone.POSITIVE
        "switchApp", "callShortcut", "return" -> RecorderStyle.Tone.WARNING
        "notify", "deviceEnv", "settingGet", "settingSet", "setVar", "kvGet", "kvSet", "clipboardGet", "clipboardSet", "mediaControl", "delay" -> RecorderStyle.Tone.NEUTRAL
        else -> RecorderStyle.Tone.MUTED
    }

    private fun renderFlowStepDetails(stepCard: LinearLayout, step: JSONObject) {
        when (step.optString("op")) {
            "switchApp" -> {
                stepCard.addView(style.metaText("Switch to ${step.optString("appId")}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "setVar" -> {
                val tx = step.optString("transform", "template")
                val expr = step.optString("template").ifBlank { step.optString("source") }
                stepCard.addView(style.metaText("$tx -> ${step.optString("output")}: $expr").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "kvGet" -> {
                val sc = step.optString("scope", "shortcut")
                val def = optClean(step, "default")
                val defPart = if (def.isNotEmpty()) " (default $def)" else ""
                stepCard.addView(style.metaText("Load $sc:${step.optString("key")}$defPart -> ${step.optString("output")}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "kvSet" -> {
                val sc = step.optString("scope", "shortcut")
                stepCard.addView(style.metaText("Save $sc:${step.optString("key")} = ${step.optString("value")}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "httpFetch" -> {
                stepCard.addView(style.metaText("${step.optString("method", "GET")} ${step.optString("url")} -> ${step.optString("output")}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "clipboardGet" -> {
                stepCard.addView(style.metaText("Read system clipboard -> ${step.optString("output", "clipboard")}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "clipboardSet" -> {
                stepCard.addView(style.metaText("Copy to clipboard: ${step.optString("value").take(100)}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "mediaControl" -> {
                stepCard.addView(style.metaText("Media action: ${step.optString("action")}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "delay" -> {
                stepCard.addView(style.metaText("Wait ${step.optInt("ms")}ms").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "return" -> {
                val outs = step.optJSONObject("outputs")
                val summary = if (outs != null && outs.length() > 0) "Return outputs: ${outs.keys().asSequence().joinToString(", ")}" else "Return immediately"
                stepCard.addView(style.metaText(summary).apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "deviceEnv" -> {
                stepCard.addView(style.metaText("Reads battery, charging, Wi-Fi & clock -> ${step.optString("output", "env")}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "settingGet" -> {
                stepCard.addView(style.metaText("Read ${step.optString("namespace")}/${step.optString("key")} -> ${step.optString("output")}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "settingSet" -> {
                stepCard.addView(style.metaText("Set ${step.optString("namespace")}/${step.optString("key")} = ${step.optString("value")}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "memorySearch" -> {
                stepCard.addView(style.metaText("Query \"${step.optString("query")}\" (top ${step.optInt("limit", 5)}) -> ${step.optString("output")}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "aiTransform" -> {
                val mode = step.optString("mode")
                val out = step.optString("output")
                stepCard.addView(style.metaText("System AI ($mode) -> $out").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 2) })
                stepCard.addView(style.metaText(step.optString("prompt").take(110), style.colors.labelsTertiary))
            }
            "notify" -> {
                stepCard.addView(style.metaText("Title: ${step.optString("title")}").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 2) })
                stepCard.addView(style.metaText(step.optString("body").take(120), style.colors.labelsTertiary))
            }
            "callShortcut" -> {
                stepCard.addView(style.metaText("Calls shortcut ${step.optString("shortcutId").take(8)}…").apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, 0) })
            }
            "if" -> {
                val cond = step.optJSONObject("condition")
                val condDesc = if (cond != null) {
                    val cop = cond.optString("op")
                    if (cop == "uiExists") "UI exists (${formatSelector(cond.optJSONObject("selector") ?: JSONObject())})"
                    else "${cond.optString("left")} $cop ${cond.optString("right")}".trim()
                } else ""
                stepCard.addView(style.metaText("Condition: $condDesc", style.colors.labelsPrimary).apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, style.dp(TakuSpace.COMPACT)) })
                renderNestedFlowBlock(stepCard, "THEN", step.optJSONArray("then"), RecorderStyle.Tone.POSITIVE)
                val elseArr = step.optJSONArray("else")
                if (elseArr != null && elseArr.length() > 0) {
                    renderNestedFlowBlock(stepCard, "ELSE", elseArr, RecorderStyle.Tone.MUTED)
                }
            }
            "repeat" -> {
                val loopDesc = if (step.has("count")) "Repeat ${step.optInt("count")}×" else "For each ${step.optString("itemVar", "item")} in ${step.optString("over")}"
                stepCard.addView(style.metaText(loopDesc, style.colors.labelsPrimary).apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, style.dp(TakuSpace.COMPACT)) })
                renderNestedFlowBlock(stepCard, "DO", step.optJSONArray("steps"), RecorderStyle.Tone.NEUTRAL)
            }
            "tryCatch" -> {
                stepCard.addView(style.metaText("Error recovery (var: ${step.optString("errorVar", "error")})", style.colors.labelsPrimary).apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, style.dp(TakuSpace.COMPACT)) })
                renderNestedFlowBlock(stepCard, "TRY", step.optJSONArray("try"), RecorderStyle.Tone.POSITIVE)
                renderNestedFlowBlock(stepCard, "CATCH", step.optJSONArray("catch"), RecorderStyle.Tone.CRITICAL)
            }
            "parallel" -> {
                val branches = step.optJSONArray("branches")
                stepCard.addView(style.metaText("Runs ${branches?.length() ?: 0} branches concurrently", style.colors.labelsPrimary).apply { setPadding(0, style.dp(TakuSpace.COMPACT), 0, style.dp(TakuSpace.COMPACT)) })
                if (branches != null) {
                    for (b in 0 until branches.length()) {
                        renderNestedFlowBlock(stepCard, "BRANCH ${b + 1}", branches.optJSONArray(b), RecorderStyle.Tone.POSITIVE)
                    }
                }
            }
        }
    }

    private fun renderNestedFlowBlock(
        parent: LinearLayout,
        tag: String,
        subSteps: JSONArray?,
        tone: RecorderStyle.Tone,
    ) {
        if (subSteps == null || subSteps.length() == 0) return
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.insetBackground()
            setPadding(style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.SMALL), style.dp(TakuSpace.INTERMEDIATE), style.dp(TakuSpace.SMALL))
        }
        block.addView(style.tag(tag, tone), LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = style.dp(TakuSpace.COMPACT) })
        for (j in 0 until subSteps.length()) {
            val sub = subSteps.optJSONObject(j) ?: continue
            val subOp = sub.optString("op")
            val subLabel = sub.optString("label").ifBlank { sub.optString("id") }
            val line = row().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, style.dp(TakuSpace.TIGHT), 0, style.dp(TakuSpace.TIGHT))
            }
            line.addView(style.metaText("• $subLabel", style.colors.labelsPrimary), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.COMPACT) })
            line.addView(style.tag(subOp, RecorderStyle.Tone.MUTED))
            block.addView(line)
        }
        parent.addView(block, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.COMPACT) })
    }

    private fun toggleStepHeal(index: Int) {
        val def = currentDraftDefinition ?: return
        val next = JSONObject(def.toString())
        next.put("schema", "taku.shortcut/1")
        val steps = next.getJSONArray("steps")
        val step = steps.getJSONObject(index)
        val nowOn = !step.optBoolean("heal", false)
        if (nowOn) step.put("heal", true) else step.remove("heal")
        updateCurrentDraft(next, if (nowOn) "Self-healing enabled for step" else "Self-healing disabled")
    }

    private fun promptAddSmartStep() {
        val kinds = arrayOf(
            "Device Signals (battery, Wi-Fi, clock)",
            "Variable / Math / Extract Number",
            "If / Else Branch",
            "Repeat Loop",
            "Try / Catch Error Recovery",
            "Parallel Fan-Out (concurrent)",
            "Persistent State (KV Load / Save)",
            "HTTP JSON Fetch (HTTPS / localhost)",
            "Clipboard (Read / Write)",
            "Media Control (Play/Pause/Next/Volume)",
            "On-Device AI Transform",
            "Search Taku Memory",
            "System Setting (brightness / Focus)",
            "Send Notification / Island Card",
            "Delay (wait ms)",
            "Early Return",
            "Switch App (multi-app chain)",
            "Call Another Shortcut",
        )
        showChoices("Add smart step", kinds) { which ->
            when (which) {
                0 -> appendFlowStep(JSONObject().put("id", nextStepId("env")).put("op", "deviceEnv").put("label", "Read device signals").put("output", "env"))
                1 -> promptAddSetVarStep()
                2 -> promptAddIfStep()
                3 -> promptAddRepeatStep()
                4 -> promptAddTryCatchStep()
                5 -> appendFlowStep(
                    JSONObject()
                        .put("id", nextStepId("par"))
                        .put("op", "parallel")
                        .put("label", "Fetch signals in parallel")
                        .put(
                            "branches",
                            JSONArray()
                                .put(JSONArray().put(JSONObject().put("id", nextStepId("env")).put("op", "deviceEnv").put("output", "env")))
                                .put(JSONArray().put(JSONObject().put("id", nextStepId("clip")).put("op", "clipboardGet").put("output", "clip").put("onError", "continue"))),
                        ),
                )
                6 -> promptAddKvStep()
                7 -> promptAddHttpStep()
                8 -> promptAddClipboardStep()
                9 -> promptAddMediaStep()
                10 -> promptAddAiStep()
                11 -> promptAddMemoryStep()
                12 -> promptAddSettingSetStep()
                13 -> promptAddNotifyStep()
                14 -> appendFlowStep(JSONObject().put("id", nextStepId("wait")).put("op", "delay").put("label", "Pause 500ms").put("ms", 500))
                15 -> appendFlowStep(JSONObject().put("id", nextStepId("ret")).put("op", "return").put("label", "Return early"))
                16 -> promptAddSwitchAppStep()
                17 -> promptAddCallShortcutStep()
            }
        }
    }

    private fun promptAddTryCatchStep() {
        val step = JSONObject()
            .put("id", nextStepId("safe"))
            .put("op", "tryCatch")
            .put("label", "Try with fallback")
            .put(
                "try",
                JSONArray().put(
                    JSONObject().put("id", nextStepId("try_mem")).put("op", "memorySearch")
                        .put("label", "Search Memory").put("query", "recent").put("limit", 3).put("output", "memories"),
                ),
            )
            .put(
                "catch",
                JSONArray().put(
                    JSONObject().put("id", nextStepId("catch_notify")).put("op", "notify")
                        .put("label", "Fallback notice").put("title", "Recovered from {{error.code}}").put("body", "Step {{error.stepId}} handled cleanly"),
                ),
            )
        appendFlowStep(step)
    }

    private fun promptAddKvStep() {
        val modes = arrayOf("Load saved value (kvGet)", "Save persistent value (kvSet)")
        showChoices("Persistent State (KV)", modes) { which ->
            val box = fieldBox()
            val keyField = style.textField("Key (e.g. last_balance)", "last_value")
            val valField = style.textField(if (which == 0) "Default if unset (e.g. 0)" else "Value template (e.g. {{balance}})")
            box.addView(keyField); box.addView(valField)
            showConfirm(title = if (which == 0) "Load persistent state" else "Save persistent state", confirm = "Add", body = box) {
                val key = keyField.text.toString().trim().ifEmpty { "last_value" }
                if (which == 0) {
                    appendFlowStep(
                        JSONObject().put("id", nextStepId("kv_get")).put("op", "kvGet")
                            .put("label", "Load $key").put("key", key)
                            .put("default", valField.text.toString().ifBlank { "0" })
                            .put("output", "prev_$key".replace(Regex("[^a-z0-9_]"), "_").take(28)),
                    )
                } else {
                    appendFlowStep(
                        JSONObject().put("id", nextStepId("kv_set")).put("op", "kvSet")
                            .put("label", "Save $key").put("key", key)
                            .put("value", valField.text.toString()),
                    )
                }
            }
        }
    }

    private fun promptAddHttpStep() {
        val box = fieldBox()
        val urlField = style.textField("HTTPS or localhost URL", "https://api.github.com/zen")
        val outField = style.textField("Output variable", "http_resp")
        box.addView(urlField); box.addView(outField)
        showConfirm(title = "HTTP JSON Fetch", confirm = "Add", body = box) {
            appendFlowStep(
                JSONObject().put("id", nextStepId("http")).put("op", "httpFetch")
                    .put("label", "Fetch URL")
                    .put("method", "GET")
                    .put("url", urlField.text.toString().trim())
                    .put("timeoutMs", 8000)
                    .put("output", outField.text.toString().trim().lowercase().ifEmpty { "http_resp" }),
            )
        }
    }

    private fun promptAddClipboardStep() {
        val modes = arrayOf("Read clipboard (clipboardGet)", "Write to clipboard (clipboardSet)")
        showChoices("Clipboard", modes) { which ->
            if (which == 0) {
                appendFlowStep(JSONObject().put("id", nextStepId("clip_in")).put("op", "clipboardGet").put("label", "Read clipboard").put("output", "clip"))
            } else {
                val input = style.textField("Text or {{template}} to copy")
                showConfirm(title = "Copy to clipboard", confirm = "Add", body = input) {
                    appendFlowStep(JSONObject().put("id", nextStepId("clip_out")).put("op", "clipboardSet").put("label", "Copy to clipboard").put("value", input.text.toString()))
                }
            }
        }
    }

    private fun promptAddMediaStep() {
        val actions = arrayOf("playPause", "next", "previous", "volumeUp", "volumeDown", "mute")
        showChoices("Media Control", actions) { which ->
            val act = actions[which]
            appendFlowStep(JSONObject().put("id", nextStepId("media")).put("op", "mediaControl").put("label", "Media: $act").put("action", act))
        }
    }

    private fun appendFlowStep(stepObj: JSONObject) {
        val def = currentDraftDefinition ?: return
        val next = JSONObject(def.toString())
        next.put("schema", "taku.shortcut/1")
        val steps = next.optJSONArray("steps") ?: JSONArray().also { next.put("steps", it) }
        steps.put(stepObj)
        updateCurrentDraft(next, "Added ${stepObj.optString("op")} step")
    }

    private fun promptAddSetVarStep() {
        val box = fieldBox()
        val outField = style.textField("Output variable name (e.g. summary)", "summary")
        val txField = style.textField("Transform (template, extractNumber, uppercase, math)", "template")
        val exprField = style.textField("Template or source (e.g. Battery: {{env.batteryLevel}}%)")
        box.addView(outField); box.addView(txField); box.addView(exprField)
        showConfirm(title = "Variable / Transform", confirm = "Add", body = box) {
            val out = outField.text.toString().trim().lowercase().ifEmpty { "result" }
            val tx = txField.text.toString().trim().ifEmpty { "template" }
            val expr = exprField.text.toString()
            val step = JSONObject().put("id", nextStepId(out)).put("op", "setVar").put("label", "Set $out").put("output", out)
            if (tx == "template") {
                step.put("template", expr)
            } else {
                step.put("transform", tx).put("source", expr)
            }
            appendFlowStep(step)
        }
    }

    private fun promptAddIfStep() {
        val box = fieldBox()
        val leftField = style.textField("Left value (e.g. {{env.batteryLevel}})", "{{env.batteryLevel}}")
        val opField = style.textField("Operator (eq, neq, contains, lt, lte, gt, gte)", "lt")
        val rightField = style.textField("Right value (e.g. 25)", "25")
        val msgField = style.textField("Then notification message", "Condition matched!")
        box.addView(leftField); box.addView(opField); box.addView(rightField); box.addView(msgField)
        showConfirm(title = "If / Else Branch", confirm = "Add", body = box) {
            val step = JSONObject()
                .put("id", nextStepId("branch"))
                .put("op", "if")
                .put("label", "If ${leftField.text} ${opField.text} ${rightField.text}".take(58))
                .put(
                    "condition",
                    JSONObject()
                        .put("op", opField.text.toString().trim().ifEmpty { "eq" })
                        .put("left", leftField.text.toString().trim())
                        .put("right", rightField.text.toString().trim()),
                )
                .put(
                    "then",
                    JSONArray().put(
                        JSONObject()
                            .put("id", nextStepId("then_notify"))
                            .put("op", "notify")
                            .put("label", "Notify match")
                            .put("title", "Shortcut Branch")
                            .put("body", msgField.text.toString().ifBlank { "Branch triggered" })
                            .put("channel", "island"),
                    ),
                )
            appendFlowStep(step)
        }
    }

    private fun promptAddRepeatStep() {
        val box = fieldBox()
        val countField = style.textField("Repeat count (1-20)", "3", InputType.TYPE_CLASS_NUMBER)
        val bodyField = style.textField("Step template inside loop", "Iteration {{loop_index}}")
        box.addView(countField); box.addView(bodyField)
        showConfirm(title = "Repeat Loop", confirm = "Add", body = box) {
            val count = (countField.text.toString().trim().toIntOrNull() ?: 3).coerceIn(1, 20)
            val step = JSONObject()
                .put("id", nextStepId("loop"))
                .put("op", "repeat")
                .put("label", "Repeat ${count}x")
                .put("count", count)
                .put(
                    "steps",
                    JSONArray().put(
                        JSONObject()
                            .put("id", nextStepId("loop_var"))
                            .put("op", "setVar")
                            .put("label", "Record iteration")
                            .put("output", "last_iter")
                            .put("template", bodyField.text.toString().ifBlank { "Step {{loop_index}}" }),
                    ),
                )
            appendFlowStep(step)
        }
    }

    private fun promptAddAiStep() {
        val box = fieldBox()
        val modeField = style.textField("Mode (summarize, extract, classify, decide, generate)", "summarize")
        val promptField = style.textField("Prompt (can use {{vars}})", "Summarize this concisely: {{env}}")
        val outField = style.textField("Output variable name", "ai_result")
        box.addView(modeField); box.addView(promptField); box.addView(outField)
        showConfirm(title = "On-Device System AI Step", confirm = "Add", body = box) {
            val mode = modeField.text.toString().trim().ifEmpty { "summarize" }
            val out = outField.text.toString().trim().lowercase().ifEmpty { "ai_result" }
            val step = JSONObject()
                .put("id", nextStepId("ai"))
                .put("op", "aiTransform")
                .put("label", "AI $mode")
                .put("mode", mode)
                .put("prompt", promptField.text.toString().ifBlank { "Summarize." })
                .put("fallbackTemplate", "AI unavailable (offline fallback)")
                .put("output", out)
                .put("timeoutMs", 15000)
            appendFlowStep(step)
        }
    }

    private fun promptAddMemoryStep() {
        val box = fieldBox()
        val qField = style.textField("Memory search query (can use {{vars}})", "tasks")
        val outField = style.textField("Output variable name", "memories")
        box.addView(qField); box.addView(outField)
        showConfirm(title = "Search Taku Memory", confirm = "Add", body = box) {
            val out = outField.text.toString().trim().lowercase().ifEmpty { "memories" }
            appendFlowStep(
                JSONObject()
                    .put("id", nextStepId("mem"))
                    .put("op", "memorySearch")
                    .put("label", "Search Memory")
                    .put("query", qField.text.toString().trim().ifEmpty { "recent" })
                    .put("limit", 5)
                    .put("output", out),
            )
        }
    }

    private fun promptAddSettingSetStep() {
        val presets = arrayOf(
            "Dim brightness (system/screen_brightness = 64)",
            "Bright screen (system/screen_brightness = 220)",
            "Enable Focus / DND (global/zen_mode = 1)",
            "Disable Focus / DND (global/zen_mode = 0)",
            "Enable Battery Saver (global/low_power = 1)",
        )
        showChoices("Choose system setting", presets) { which ->
            val (ns, key, value, label) = when (which) {
                0 -> listOf("system", "screen_brightness", "64", "Dim screen brightness")
                1 -> listOf("system", "screen_brightness", "220", "Raise screen brightness")
                2 -> listOf("global", "zen_mode", "1", "Enable Focus Mode")
                3 -> listOf("global", "zen_mode", "0", "Disable Focus Mode")
                else -> listOf("global", "low_power", "1", "Enable Battery Saver")
            }
            appendFlowStep(
                JSONObject()
                    .put("id", nextStepId("set"))
                    .put("op", "settingSet")
                    .put("label", label)
                    .put("namespace", ns)
                    .put("key", key)
                    .put("value", value),
            )
        }
    }

    private fun promptAddNotifyStep() {
        val box = fieldBox()
        val titleField = style.textField("Notification title", "Taku Shortcut")
        val bodyField = style.textField("Body (supports {{vars}})", "Completed successfully!")
        box.addView(titleField); box.addView(bodyField)
        showConfirm(title = "Send Notification / Island Card", confirm = "Add", body = box) {
            appendFlowStep(
                JSONObject()
                    .put("id", nextStepId("notify"))
                    .put("op", "notify")
                    .put("label", "Notify user")
                    .put("title", titleField.text.toString().trim().ifEmpty { "Taku Shortcut" })
                    .put("body", bodyField.text.toString().trim().ifEmpty { "Done" })
                    .put("channel", "island"),
            )
        }
    }

    private fun promptAddSwitchAppStep() {
        io.execute {
            val res = client.listApps()
            main.post {
                if (res !is ShortcutClient.Result.Ok) {
                    showBanner("Failed to list apps", true)
                    return@post
                }
                val apps = jsonArrayToList(res.data.optJSONArray("apps"))
                val labels = ArrayList<String>()
                val appIds = ArrayList<String>()
                for (app in apps) {
                    if (!app.optBoolean("installed", false)) continue
                    val ids = app.optJSONArray("appIds") ?: continue
                    if (ids.length() == 0) continue
                    labels.add(app.optString("label", app.optString("packageName")))
                    appIds.add(ids.getString(0))
                }
                if (labels.isEmpty()) return@post
                showChoices("Switch to app", labels.toTypedArray()) { which ->
                    appendFlowStep(
                        JSONObject()
                            .put("id", nextStepId("switch"))
                            .put("op", "switchApp")
                            .put("label", "Switch to ${labels[which]}".take(58))
                            .put("appId", appIds[which])
                            .put("timeoutMs", 5000),
                    )
                }
            }
        }
    }

    private fun promptAddCallShortcutStep() {
        if (shortcuts.isEmpty()) {
            showBanner("Save another shortcut first to call it as a subroutine.", true)
            return
        }
        val labels = shortcuts.map { it.optString("title") }.toTypedArray()
        showChoices("Call saved shortcut", labels) { which ->
            val target = shortcuts[which]
            appendFlowStep(
                JSONObject()
                    .put("id", nextStepId("call"))
                    .put("op", "callShortcut")
                    .put("label", "Call ${target.optString("title")}".take(58))
                    .put("shortcutId", target.getString("shortcutId")),
            )
        }
    }

    private fun promptCompileGoalStudio() {
        val input = style.multilineField("e.g. If battery drops below 25%, dim brightness and alert me", minLines = 2, maxLines = 6)
        val box = input
        showConfirm(title = "AI Flow Studio", message = "Describe the workflow you want. It will compile into an editable taku.shortcut/1 flow.", confirm = "Compile", body = box) {
            val goal = input.text.toString().trim()
            if (goal.isEmpty()) return@showConfirm
            showBanner("Compiling workflow…", autoDismiss = false)
            io.execute {
                val res = client.compileGoal(goal, createDraft = true)
                main.post {
                    when (res) {
                        // No draft is created on failure; the service's message says what to fix.
                        is ShortcutClient.Result.Error -> showBanner(
                            if (res.reason != null) "Couldn't compile: ${res.message}" else "Compile failed: ${res.code}",
                            true,
                        )
                        is ShortcutClient.Result.Ok -> {
                            val draft = res.data.optJSONObject("draft")
                            val by = res.data.optString("compiledBy", "studio")
                            if (draft != null) {
                                showBanner("Compiled flow ($by)")
                                loadDraftAndOpenReview(draft.getString("draftId"))
                            }
                        }
                    }
                }
            }
        }
    }

    private fun openTemplateGallery() {
        showBanner("Loading templates…", autoDismiss = false)
        io.execute {
            val res = client.listTemplates()
            main.post {
                showBanner(null)
                if (res !is ShortcutClient.Result.Ok) {
                    showBanner("Failed to load templates", true)
                    return@post
                }
                val list = jsonArrayToList(res.data.optJSONArray("templates"))
                if (list.isEmpty()) return@post
                val labels = list.map { "${it.optString("title")} — ${it.optString("category")}" }.toTypedArray()
                showChoices("Starter templates", labels) { which ->
                    val tpl = list[which]
                    val def = tpl.getJSONObject("definition")
                    io.execute {
                        val imp = client.importShortcut(definition = def, save = false)
                        main.post {
                            when (imp) {
                                is ShortcutClient.Result.Error -> showBanner("Import failed: ${imp.code}", true)
                                is ShortcutClient.Result.Ok -> {
                                    val draft = imp.data.getJSONObject("draft")
                                    showBanner("Loaded template: ${tpl.optString("title")}")
                                    loadDraftAndOpenReview(draft.getString("draftId"))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun promptImportJson() {
        val input = style.multilineField("Paste taku.shortcut/1 JSON here", minLines = 4, maxLines = 10)
        val box = input
        showConfirm(title = "Import Shortcut JSON", confirm = "Import", body = box) {
            val raw = input.text.toString().trim()
            if (raw.isEmpty()) return@showConfirm
            io.execute {
                val res = try {
                    val parsed = JSONObject(raw)
                    if (parsed.has("definition")) {
                        client.importShortcut(bundle = parsed, save = false)
                    } else {
                        client.importShortcut(definition = parsed, save = false)
                    }
                } catch (e: Exception) {
                    ShortcutClient.Result.Error("INVALID_ARGUMENT", e.message ?: "Invalid JSON")
                }
                main.post {
                    when (res) {
                        is ShortcutClient.Result.Error -> showBanner("Import failed: ${res.code}", true)
                        is ShortcutClient.Result.Ok -> {
                            val draft = res.data.getJSONObject("draft")
                            showBanner("Imported shortcut into Flow Studio")
                            loadDraftAndOpenReview(draft.getString("draftId"))
                        }
                    }
                }
            }
        }
    }

    private fun exportShortcutToClipboard(shortcutId: String, title: String) {
        io.execute {
            val res = client.exportShortcut(shortcutId)
            main.post {
                when (res) {
                    is ShortcutClient.Result.Error -> showBanner("Export failed: ${res.code}", true)
                    is ShortcutClient.Result.Ok -> {
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm?.setPrimaryClip(ClipData.newPlainText(title, res.data.toString(2)))
                        showBanner("Copied portable JSON for \"$title\" to clipboard")
                    }
                }
            }
        }
    }

    private fun applyHealedSelectors(shortcutId: String, ifRevision: Int, runId: String) {
        io.execute {
            val res = client.applyHeal(shortcutId, ifRevision, runId)
            main.post {
                when (res) {
                    is ShortcutClient.Result.Error -> showBanner("Could not apply heal: ${res.code}", true)
                    is ShortcutClient.Result.Ok -> {
                        val count = res.data.optInt("healedCount", 1)
                        showBanner("Updated shortcut with $count healed selector(s)!")
                        refreshLibrary()
                    }
                }
            }
        }
    }

    private fun buildTriggerRow(trig: JSONObject): View {
        val rowBox = groupRow()
        val trigId = trig.getString("triggerId")
        val title = trig.optString("shortcutTitle").ifBlank { "Shortcut" }
        val enabled = trig.optBoolean("enabled", true)

        rowBox.addView(
            style.dot(if (enabled) style.colors.accentsGreen else style.colors.labelsPlaceholder), style.dotParams(TakuSpace.REGULAR),
        )
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(style.titleText(title))
        info.addView(style.metaText(humanTriggerSummary(trig)))
        rowBox.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(TakuSpace.COMPACT) })

        val sw = TakuToggle(this).apply {
            isChecked = enabled
            onCheckedChangeListener = TakuToggle.OnCheckedChangeListener { _, checked ->
                if (checked == enabled) return@OnCheckedChangeListener
                io.execute {
                    client.toggleTrigger(trigId, checked)
                    main.post { refreshLibrary() }
                }
            }
        }
        rowBox.addView(style.slot(sw))
        rowBox.addView(
            style.action(RecorderGlyph.TRASH, "Delete trigger", TakuButtonHierarchy.TERTIARY, destructiveGlyph = true) {
                io.execute {
                    client.deleteTrigger(trigId)
                    main.post { refreshLibrary() }
                }
            },
        )
        return rowBox
    }

    private fun humanTriggerSummary(trig: JSONObject): String {
        val base = when (trig.optString("kind")) {
            "interval" -> "Every ${trig.optInt("everyMinutes", 60)} min"
            "daily" -> String.format(java.util.Locale.US, "Daily at %02d:%02d", trig.optInt("hour", 8), trig.optInt("minute", 0))
            "environment" -> when (trig.optString("signal")) {
                "battery_below" -> "When battery < ${trig.optInt("threshold", 25)}%"
                "battery_above" -> "When battery > ${trig.optInt("threshold", 80)}%"
                "charging_started" -> "When charging starts"
                "charging_stopped" -> "When unplugged"
                "wifi_connected" -> "When Wi-Fi connects"
                "wifi_disconnected" -> "When Wi-Fi disconnects"
                else -> "Environment signal"
            }
            else -> "Automation"
        }
        val inp = trig.optJSONObject("inputs")
        if (inp == null || inp.length() == 0) return base
        val summary = inp.keys().asSequence().map { k -> "$k=${inp.optString(k)}" }.joinToString(", ")
        return "$base · $summary"
    }

    private fun promptAddTrigger(shortcutId: String, title: String, isAppInput: Boolean) {
        io.execute {
            val scRes = client.getShortcut(shortcutId)
            main.post {
                if (scRes !is ShortcutClient.Result.Ok) {
                    showBanner("Could not load Shortcut: ${(scRes as ShortcutClient.Result.Error).code}", true)
                    return@post
                }
                val def = scRes.data.getJSONObject("definition")
                val inputs = def.optJSONObject("inputs") ?: JSONObject()
                val presets = arrayOf(
                    "Every 30 minutes",
                    "Every 60 minutes",
                    "Daily at 08:30",
                    "When battery drops below 25%",
                    "When charging starts",
                    "When Wi-Fi connects",
                )
                showChoices("Automate \"$title\"", presets) { which ->
                    val args = JSONObject()
                        .put("shortcutId", shortcutId)
                        .put("enabled", true)
                        .put("allowAutonomousAppInput", isAppInput)
                    when (which) {
                        0 -> args.put("kind", "interval").put("everyMinutes", 30)
                        1 -> args.put("kind", "interval").put("everyMinutes", 60)
                        2 -> args.put("kind", "daily").put("hour", 8).put("minute", 30)
                        3 -> args.put("kind", "environment").put("signal", "battery_below").put("threshold", 25)
                        4 -> args.put("kind", "environment").put("signal", "charging_started")
                        else -> args.put("kind", "environment").put("signal", "wifi_connected")
                    }
                    if (inputs.length() > 0) {
                        promptTriggerInputsAndSave(title, inputs, args)
                    } else {
                        submitTriggerSave(title, args)
                    }
                }
            }
        }
    }

    private fun promptTriggerInputsAndSave(title: String, inputs: JSONObject, args: JSONObject) {
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val errorView = style.metaText("", style.colors.labelsDestructive).apply {
            visibility = View.GONE
            setPadding(0, style.dp(TakuSpace.TIGHT), 0, 0)
        }
        val collect = buildTypedInputForm(inputs, container)
        container.addView(errorView)

        lateinit var dialog: TakuDialog
        dialog = showConfirm(
            title = "Inputs for \"$title\"",
            confirm = "Save automation",
            body = container,
            dismissOnConfirm = false,
        ) {
            val (values, err) = collect()
            if (err != null || values == null) {
                errorView.text = err ?: "Invalid input"
                errorView.visibility = View.VISIBLE
            } else {
                dialog.dismiss()
                args.put("inputs", values)
                submitTriggerSave(title, args)
            }
        }
    }

    private fun submitTriggerSave(title: String, args: JSONObject) {
        io.execute {
            val res = client.saveTrigger(args)
            main.post {
                when (res) {
                    is ShortcutClient.Result.Error -> showBanner("Could not save trigger: ${res.code}", true)
                    is ShortcutClient.Result.Ok -> {
                        showBanner("Automation saved for \"$title\"")
                        refreshLibrary()
                    }
                }
            }
        }
    }

    private fun evaluateTriggersNow() {
        io.execute {
            val res = client.evaluateTriggers()
            main.post {
                when (res) {
                    is ShortcutClient.Result.Error -> showBanner("Trigger check failed: ${res.code}", true)
                    is ShortcutClient.Result.Ok -> {
                        val fired = res.data.optJSONArray("fired")?.length() ?: 0
                        val total = res.data.optInt("evaluated", 0)
                        showBanner("Checked $total trigger(s) · $fired fired")
                        refreshLibrary()
                    }
                }
            }
        }
    }

    // ---- Design-system dialogs and sheets ----

    /**
     * A list chooser (the item lists of the former alert dialogs): an action bottom sheet of menu
     * items with a Cancel button. Picking an item runs [onPick] with its index and closes the sheet.
     */
    private fun showChoices(title: String, items: Array<out CharSequence>, onPick: (Int) -> Unit) {
        val sheet = TakuBottomSheet(this, true)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        items.forEachIndexed { index, label ->
            list.addView(
                TakuMenuItem(this).apply {
                    setText(label)
                    setOnClickListener {
                        onPick(index)
                        sheet.dismiss()
                    }
                },
                LinearLayout.LayoutParams(-1, -2),
            )
        }
        sheet.setContent(title, boundedScroll(list), "Cancel")
        sheet.show()
    }

    /**
     * A confirmation or input dialog ([TakuDialog]): [title], optional [message] and [body], Cancel
     * and [confirm]. Confirm closes the dialog and runs [onConfirm], unless [dismissOnConfirm] is
     * false (forms that validate first close it themselves). Cancel, Back and a tap outside run [onCancel].
     */
    private fun showConfirm(
        title: String,
        message: String? = null,
        confirm: String,
        destructive: Boolean = false,
        body: View? = null,
        onCancel: (() -> Unit)? = null,
        dismissOnConfirm: Boolean = true,
        onConfirm: () -> Unit,
    ): TakuDialog {
        val dialog = TakuDialog(this)
        dialog.setContent(
            title,
            message,
            "Cancel",
            confirm,
            Runnable {
                if (dismissOnConfirm) dialog.dismiss()
                onConfirm()
            },
            destructive,
            body?.let { boundedScroll(it) },
        )
        if (onCancel != null) dialog.setOnCancelListener { onCancel() }
        dialog.show()
        return dialog
    }

    /** Scrolls [content] once it is taller than about half the screen, so dialog buttons stay visible. */
    private fun boundedScroll(content: View): ScrollView = object : ScrollView(this) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val max = (resources.displayMetrics.heightPixels * 0.5f).toInt()
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST))
        }
    }.apply {
        isVerticalScrollBarEnabled = false
        addView(content, android.widget.FrameLayout.LayoutParams(-1, -2))
    }

    /** A column of dialog fields separated by the field gap (Spacing/8). */
    private fun fieldBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        dividerDrawable = android.graphics.drawable.ShapeDrawable().apply {
            intrinsicHeight = style.dp(TakuSpace.SMALL)
            paint.color = 0
        }
        showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
    }

    private fun optClean(obj: JSONObject, key: String): String =
        if (!obj.has(key) || obj.isNull(key)) "" else obj.optString(key, "")

    private fun jsonArrayToList(arr: JSONArray?): List<JSONObject> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    private fun row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    private fun cardParams() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(TakuSpace.REGULAR) }
    private fun touchSlotParams(marginStart: Float = 0f, marginEnd: Float = 0f) =
        LinearLayout.LayoutParams(style.dp(TakuSize.TOUCH_TARGET), style.dp(TakuSize.TOUCH_TARGET)).apply {
            this.marginStart = style.dp(marginStart)
            this.marginEnd = style.dp(marginEnd)
        }
    private fun groupHeaderParams() = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = style.dp(TakuSpace.TIGHT)
        bottomMargin = style.dp(TakuSpace.TIGHT)
    }
    private fun sectionParams() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(TakuSpace.INTERMEDIATE); bottomMargin = style.dp(TakuSpace.SMALL) }
}
