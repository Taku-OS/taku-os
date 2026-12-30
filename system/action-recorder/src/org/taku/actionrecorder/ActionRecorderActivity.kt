package org.taku.actionrecorder

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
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
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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
 * Taku Shortcuts: preinstalled launcher app for AI Sidekick, multi-app shortcuts, Flow Studio,
 * and autonomous triggers, styled with Taku OS design foundations (`taku_colors.xml`,
 * Space Grotesk / Hanken Grotesk, `#F1F1F3` wall, `#FFFFFF` hairline-bordered cards, `#161618`
 * obsidian stage cards, and `#FF5A1F` Taku Orange Sidekick accent).
 */
class ActionRecorderActivity : Activity() {
    companion object {
        const val ACTION_REVIEW_DRAFT = "org.taku.actionrecorder.ACTION_REVIEW_DRAFT"
        /** Permission-guarded alias; the launcher activity itself is open to every app. */
        const val REVIEW_ENTRY = "org.taku.actionrecorder.ReviewEntry"
        private const val REQ_IMPORT_JSON_FILE = 4109
    }

    private enum class Screen { LIBRARY, COUNTDOWN, DELEGATE, RECORD, REVIEW }
    private enum class LibraryTab { ALL, SIDEKICK, AUTO, ACTIVITY }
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
    private var libraryTab = LibraryTab.ALL
    private var recordMode = RecordMode.RECORD

    // Library state (authoritative data comes from Broker; display selection stays in memory)
    private var initialLibraryLoaded: Boolean = false
    private var sidekickState: JSONObject? = null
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
        titleCol.addView(style.displayTitle(getString(R.string.app_name), 30f))
        titleCol.addView(
            style.metaText("AI Sidekick · Automations · Multi-app flows")
                .apply { setPadding(0, style.dp(3), 0, 0) },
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
        rootContainer.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(14) })

        // Hero Dark Obsidian AI Sidekick Stage Card
        rootContainer.addView(buildSidekickModeCard(), cardParams())

        // Clean 4-tab segmented pill navigation
        rootContainer.addView(buildLibraryTabStrip(), LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = style.dp(2)
            bottomMargin = style.dp(12)
        })

        // Active / latest run receipt card always surfaces cleanly on All & Activity tabs
        if (libraryTab == LibraryTab.ALL || libraryTab == LibraryTab.ACTIVITY) {
            activeRunReceipt?.let { receipt ->
                val st = receipt.optString("status")
                val isRunning = st !in setOf("succeeded", "failed", "cancelled")
                rootContainer.addView(
                    style.sectionLabel(if (isRunning) "Running now" else "Latest result"),
                    sectionParams(),
                )
                rootContainer.addView(buildRunStatusCard(receipt), cardParams())
            }
        }

        when (libraryTab) {
            LibraryTab.ALL -> renderLibraryAllTab()
            LibraryTab.SIDEKICK -> renderLibrarySidekickTab()
            LibraryTab.AUTO -> renderLibraryAutoTab()
            LibraryTab.ACTIVITY -> renderLibraryActivityTab()
        }
    }

    private fun buildLibraryTabStrip(): LinearLayout {
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = style.shape(android.graphics.Color.parseColor("#E8E6E0"), 14)
            val p = style.dp(4)
            setPadding(p, p, p, p)
        }
        val sidekickCount = shortcuts.count { it.optJSONObject("sidekick")?.optBoolean("enabled", false) == true }
        val autoCount = triggers.size + drafts.size
        val tabs = listOf(
            LibraryTab.ALL to "All",
            LibraryTab.SIDEKICK to if (sidekickCount > 0) "Sidekick · $sidekickCount" else "Sidekick",
            LibraryTab.AUTO to if (autoCount > 0) "Auto · $autoCount" else "Auto",
            LibraryTab.ACTIVITY to "Activity",
        )
        for ((tab, label) in tabs) {
            val active = libraryTab == tab
            strip.addView(
                TextView(this).apply {
                    text = label
                    textSize = 12.5f
                    typeface = if (active) style.medium else style.body
                    setTextColor(if (active) style.ink else style.muted)
                    gravity = Gravity.CENTER
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                    background = if (active) style.shape(style.surface, 10) else null
                    setPadding(style.dp(6), style.dp(8), style.dp(6), style.dp(8))
                    setOnClickListener {
                        if (libraryTab != tab) {
                            libraryTab = tab
                            render()
                        }
                    }
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
        }
        return strip
    }

    private fun renderLibraryAllTab() {
        if (!initialLibraryLoaded) return
        val sidekickList = shortcuts.filter { it.optJSONObject("sidekick")?.optBoolean("enabled", false) == true }
        val regularList = shortcuts.filter { it.optJSONObject("sidekick")?.optBoolean("enabled", false) != true }

        if (shortcuts.isEmpty()) {
            val emptyCard = style.card()
            emptyCard.addView(style.titleText("No shortcuts yet", 17f))
            emptyCard.addView(
                style.metaText("Import a Sidekick JSON file, browse starter templates, or tap + to record a new shortcut.")
                    .apply { setPadding(0, style.dp(4), 0, style.dp(12)) },
            )
            val btnRow = row()
            btnRow.addView(buildSecondaryChipButton("Import JSON file") { openImportJsonFilePicker() })
            btnRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(style.dp(8), 1) })
            btnRow.addView(buildSecondaryChipButton("Browse templates") { openTemplateGallery() })
            emptyCard.addView(btnRow)
            rootContainer.addView(emptyCard, cardParams())
            return
        }

        if (sidekickList.isNotEmpty()) {
            rootContainer.addView(style.sectionLabel("AI Sidekick · ${sidekickList.size}"), sectionParams())
            for (item in sidekickList) {
                rootContainer.addView(buildShortcutCard(item), cardParams())
            }
        }
        if (regularList.isNotEmpty()) {
            rootContainer.addView(style.sectionLabel("Shortcuts · ${regularList.size}"), sectionParams())
            for (item in regularList) {
                rootContainer.addView(buildShortcutCard(item), cardParams())
            }
        }
        if (drafts.isNotEmpty()) {
            val draftHint = style.card(paddingDp = 14)
            val dRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(style.titleText("${drafts.size} draft${if (drafts.size == 1) "" else "s"} in progress", 15f))
            col.addView(style.metaText("Open Auto tab to review or continue editing"))
            dRow.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            dRow.addView(buildSecondaryChipButton("Review") {
                libraryTab = LibraryTab.AUTO
                render()
            })
            draftHint.addView(dRow)
            rootContainer.addView(draftHint, cardParams())
        }
    }

    private fun renderLibrarySidekickTab() {
        val sk = sidekickState
        val enabled = sk?.optBoolean("enabled", false) == true
        val watching = sk?.optBoolean("watching", false) == true
        val activeApp = sk?.optString("activeAppLabel").orEmpty().ifBlank { sk?.optString("activePackage").orEmpty() }
        val activeScreen = sk?.optString("activeScreen").orEmpty()
        val lastSelection = sk?.optString("lastSelection").orEmpty()

        // Live Context Status Card
        val liveCard = style.card()
        val liveHead = row().apply { gravity = Gravity.CENTER_VERTICAL }
        liveHead.addView(
            style.dot(if (enabled && watching) style.brand else style.subtle, 8),
            LinearLayout.LayoutParams(style.dp(8), style.dp(8)).apply { marginEnd = style.dp(8) },
        )
        liveHead.addView(style.titleText("Live Context", 16f), LinearLayout.LayoutParams(0, -2, 1f))
        liveHead.addView(
            style.pillBadge(
                if (enabled && watching) "Watching" else if (enabled) "Standby" else "Off",
                if (enabled) android.graphics.Color.parseColor("#FFF0EA") else style.control,
                if (enabled) style.brand else style.muted,
            ),
        )
        liveCard.addView(liveHead)
        val liveDetail = when {
            !enabled -> "Turn on AI Sidekick above to show the right-edge Quick Action Bar as you use apps."
            activeApp.isNotEmpty() -> buildString {
                append("Last observed: ").append(activeApp)
                if (activeScreen.isNotEmpty() && activeScreen != activeApp) append(" · ").append(activeScreen)
            }
            else -> "Open any supported app (such as Moon+ Reader) to see its quick actions on the right edge."
        }
        liveCard.addView(style.metaText(liveDetail).apply { setPadding(0, style.dp(6), 0, 0) })
        if (lastSelection.isNotEmpty()) {
            val quoteBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = style.shape(style.wall, 12, style.border)
                setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
                layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) }
            }
            quoteBox.addView(View(this).apply {
                background = style.shape(style.brand, 4)
                layoutParams = LinearLayout.LayoutParams(style.dp(3), -1).apply { marginEnd = style.dp(8) }
            })
            quoteBox.addView(
                style.bodyText("“$lastSelection”", 13.5f, style.ink).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            liveCard.addView(quoteBox)
        }
        rootContainer.addView(liveCard, cardParams())

        val sidekickShortcuts = shortcuts.filter { it.optJSONObject("sidekick")?.optBoolean("enabled", false) == true }
        rootContainer.addView(style.sectionLabel("Sidekick Capabilities · ${sidekickShortcuts.size}"), sectionParams())
        if (sidekickShortcuts.isEmpty()) {
            val starterCard = style.card()
            starterCard.addView(style.titleText("Add your first Sidekick capability", 16.5f))
            starterCard.addView(
                style.metaText("Import a Shortcut JSON file or load the Moon+ Reader → Taku Notebook template to get started.")
                    .apply { setPadding(0, style.dp(4), 0, style.dp(12)) },
            )
            val actions = row()
            actions.addView(buildSecondaryChipButton("Import .json file") { openImportJsonFilePicker() })
            actions.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(style.dp(8), 1) })
            actions.addView(buildSecondaryChipButton("Templates") { openTemplateGallery() })
            starterCard.addView(actions)
            rootContainer.addView(starterCard, cardParams())
        } else {
            for (item in sidekickShortcuts) {
                rootContainer.addView(buildShortcutCard(item), cardParams())
            }
        }
    }

    private fun renderLibraryAutoTab() {
        var anyContent = false
        if (triggers.isNotEmpty()) {
            anyContent = true
            val trigHeader = row().apply { gravity = Gravity.CENTER_VERTICAL }
            trigHeader.addView(
                style.sectionLabel("Autonomous Triggers · ${triggers.size}"),
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            trigHeader.addView(
                style.iconButton(
                    RecorderGlyph.REFRESH,
                    "Evaluate triggers now",
                    RecorderStyle.IconTone.GHOST,
                ) { evaluateTriggersNow() },
            )
            rootContainer.addView(
                trigHeader,
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = style.dp(2)
                    bottomMargin = style.dp(2)
                },
            )
            val trigCard = style.card(paddingDp = 0)
            for ((idx, trig) in triggers.withIndex()) {
                trigCard.addView(buildTriggerRow(trig))
                if (idx < triggers.lastIndex) {
                    trigCard.addView(
                        style.hairline(),
                        LinearLayout.LayoutParams(-1, style.dp(1)).apply {
                            marginStart = style.dp(16)
                            marginEnd = style.dp(16)
                        },
                    )
                }
            }
            rootContainer.addView(trigCard, cardParams())
        }

        if (drafts.isNotEmpty()) {
            anyContent = true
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
                ) { confirmClearAllDrafts() },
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

        if (!anyContent) {
            val emptyCard = style.card()
            emptyCard.addView(style.titleText("No schedules or drafts", 16.5f))
            emptyCard.addView(
                style.metaText("Add an interval, daily, or battery/Wi-Fi automation from any shortcut card, or start a new draft.")
                    .apply { setPadding(0, style.dp(4), 0, 0) },
            )
            rootContainer.addView(emptyCard, cardParams())
        }
    }

    private fun renderLibraryActivityTab() {
        var anyContent = false
        if (recentRuns.isNotEmpty()) {
            anyContent = true
            rootContainer.addView(style.sectionLabel("Recent runs"), sectionParams())
            val groupCard = style.card(paddingDp = 0)
            val shown = recentRuns.take(10)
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

        val recentEvents = jsonArrayToList(sidekickState?.optJSONArray("recentInteractions")).reversed().take(6)
        if (recentEvents.isNotEmpty()) {
            anyContent = true
            rootContainer.addView(style.sectionLabel("Live Sidekick Feed"), sectionParams())
            val feedCard = style.card(paddingDp = 0)
            for ((idx, ev) in recentEvents.withIndex()) {
                val r = row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(style.dp(16), style.dp(10), style.dp(16), style.dp(10))
                }
                val evType = ev.optString("type", "event")
                val pkg = ev.optString("packageName").substringAfterLast('.')
                val detail = ev.optString("selection").ifBlank { ev.optString("elementText") }.ifBlank { ev.optString("screenName") }
                r.addView(
                    style.pillBadge(evType, style.wall, style.ink),
                    LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(10) },
                )
                val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                col.addView(style.bodyText(pkg.ifBlank { "App" }, 14f, style.ink))
                if (detail.isNotEmpty()) {
                    col.addView(style.metaText(detail).apply {
                        setSingleLine(true)
                        ellipsize = TextUtils.TruncateAt.END
                    })
                }
                r.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
                feedCard.addView(r)
                if (idx < recentEvents.lastIndex) {
                    feedCard.addView(
                        style.hairline(),
                        LinearLayout.LayoutParams(-1, style.dp(1)).apply {
                            marginStart = style.dp(16)
                            marginEnd = style.dp(16)
                        },
                    )
                }
            }
            rootContainer.addView(feedCard, cardParams())
        }

        if (!anyContent) {
            val emptyCard = style.card()
            emptyCard.addView(style.titleText("No recent activity", 16.5f))
            emptyCard.addView(
                style.metaText("Shortcut runs and live AI Sidekick observations will appear here.")
                    .apply { setPadding(0, style.dp(4), 0, 0) },
            )
            rootContainer.addView(emptyCard, cardParams())
        }
    }

    private fun buildSecondaryChipButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        typeface = style.medium
        setTextColor(style.ink)
        background = style.ripple(style.wall, 12, style.border)
        setPadding(style.dp(12), style.dp(8), style.dp(12), style.dp(8))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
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
            val healedArr = receipt.optJSONArray("healedSteps")
            if (healedArr != null && healedArr.length() > 0) {
                val healBanner = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = style.shape(style.peach, 12, style.brand)
                    setPadding(style.dp(12), style.dp(10), style.dp(10), style.dp(10))
                }
                val healCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                healCol.addView(
                    style.titleText(
                        "Self-healed ${healedArr.length()} selector${if (healedArr.length() > 1) "s" else ""}",
                        14f,
                    ),
                )
                val firstHeal = healedArr.optJSONObject(0)
                val healDesc = if (firstHeal != null) {
                    "Step ${firstHeal.optString("stepId")} · ${Math.round(firstHeal.optDouble("confidence", 0.0) * 100)}% match"
                } else "Drifted UI control matched automatically"
                healCol.addView(style.metaText(healDesc, style.ink))
                healBanner.addView(healCol, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })
                if (scId.isNotEmpty() && scRev > 0) {
                    val applyBtn = TextView(this).apply {
                        text = "Update"
                        textSize = 13f
                        typeface = style.medium
                        setTextColor(style.surface)
                        background = style.ripple(style.ink, 999)
                        setPadding(style.dp(12), style.dp(7), style.dp(12), style.dp(7))
                        setOnClickListener { applyHealedSelectors(scId, scRev, runId) }
                    }
                    healBanner.addView(applyBtn)
                }
                card.addView(
                    healBanner,
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) },
                )
            }
            val outputs = receipt.optJSONObject("outputs")
            if (outputs != null && outputs.length() > 0) {
                card.addView(
                    style.hairline(),
                    LinearLayout.LayoutParams(-1, style.dp(1)).apply {
                        topMargin = style.dp(10)
                        bottomMargin = style.dp(6)
                    },
                )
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
                        setPadding(0, style.dp(6), 0, style.dp(6))
                    }
                    val valCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    valCol.addView(style.metaText(humanIdentifier(key), style.subtle))
                    val valueView = if (isStructured) {
                        style.bodyText(value, 12f, style.ink).apply {
                            typeface = android.graphics.Typeface.MONOSPACE
                            background = style.shape(style.wall, 10, style.border)
                            setTextIsSelectable(true)
                            setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
                        }
                    } else {
                        style.bodyText(value.ifEmpty { "(empty)" }, 14.5f, style.ink).apply {
                            typeface = style.medium
                            setLineSpacing(style.dp(2).toFloat(), 1f)
                            setTextIsSelectable(true)
                            setPadding(0, style.dp(2), 0, 0)
                        }
                    }
                    valCol.addView(
                        valueView,
                        LinearLayout.LayoutParams(-1, -2).apply {
                            if (isStructured) topMargin = style.dp(4)
                        },
                    )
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
                    if (idx < outKeys.lastIndex) {
                        card.addView(style.hairline(), LinearLayout.LayoutParams(-1, style.dp(1)))
                    }
                }
                val formattedTime = if (latestTs > 0) DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(latestTs)) else ""
                val footer = listOfNotNull(
                    formattedTime.takeIf { it.isNotEmpty() }?.let { "Read at $it" },
                    cleanupSummary,
                ).joinToString(" · ")
                if (footer.isNotEmpty()) {
                    card.addView(
                        style.metaText(footer, style.subtle)
                            .apply { setPadding(0, style.dp(6), 0, 0) },
                    )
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
            renderTraceSection(card, receipt.optJSONArray("trace"))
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
            renderTraceSection(card, receipt.optJSONArray("trace"))
        } else if (status == "cancelled") {
            card.addView(
                style.metaText(listOfNotNull("Stopped before completion", cleanupSummary).joinToString(" · "))
                    .apply { setPadding(0, style.dp(6), 0, 0) },
            )
        }
        return card
    }

    private fun buildShortcutCard(item: JSONObject): View {
        val card = style.card(paddingDp = 16)
        val id = item.getString("shortcutId")
        val rev = item.getInt("revision")
        val title = item.getString("title")
        val appId = item.optString("appId")
        val effect = item.getString("effect")
        val modelAllowed = item.optBoolean("modelAllowed", false)
        val sidekick = item.optJSONObject("sidekick")
        val isSidekick = sidekick?.optBoolean("enabled", false) == true

        // Top row: Real target app icon (with Sidekick corner badge) + Title/subtitle + Primary Play button
        val head = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val targetApp = resolveTargetAppInfo(item)

        val headClickable = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = style.ripple(android.graphics.Color.TRANSPARENT, 12)
            setOnClickListener { openShortcutJsonViewer(id, title) }
        }
        headClickable.addView(
            buildShortcutIconBadge(targetApp.icon, isSidekick),
            LinearLayout.LayoutParams(style.dp(44), style.dp(44)).apply { marginEnd = style.dp(12) },
        )

        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(style.titleText(title, 16.5f))
        val subtitle = if (isSidekick) {
            val trigCount = sidekick.optJSONArray("triggers")?.length() ?: 0
            val trigSuffix = if (trigCount > 0) " · $trigCount trigger${if (trigCount == 1) "" else "s"}" else ""
            "${targetApp.label}$trigSuffix"
        } else {
            "${targetApp.label.ifBlank { appId.ifBlank { "System & AI flow" } }} · rev $rev"
        }
        titleCol.addView(
            style.metaText(subtitle).apply {
                setPadding(0, style.dp(2), 0, 0)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        headClickable.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(headClickable, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) })

        val hasDeclaredInputs = (item.optJSONArray("inputs")?.length() ?: 0) > 0
        if (isSidekick) {
            val launchIntent = targetApp.packageName.takeIf { it.isNotEmpty() }
                ?.let { runCatching { packageManager.getLaunchIntentForPackage(it) }.getOrNull() }
            if (launchIntent != null) {
                head.addView(
                    style.iconButton(
                        RecorderGlyph.EXTERNAL,
                        "Open ${targetApp.label}",
                        RecorderStyle.IconTone.SUBTLE,
                    ) {
                        runCatching { startActivity(launchIntent) }
                            .onFailure { showBanner("Could not open ${targetApp.label}", true) }
                    },
                )
            }
        } else {
            val playBtn = style.iconButton(
                RecorderGlyph.PLAY,
                "${getString(R.string.run_shortcut)} $title",
                RecorderStyle.IconTone.PRIMARY_INK,
            ) {
                promptAndRunShortcut(id, forcePromptInputs = false)
            }
            if (hasDeclaredInputs) {
                playBtn.setOnLongClickListener {
                    promptAndRunShortcut(id, forcePromptInputs = true)
                    true
                }
            }
            head.addView(playBtn)
        }
        card.addView(head)

        // Readable inline trigger preview for Sidekick shortcuts
        if (isSidekick) {
            val previewText = summarizeSidekickTriggers(sidekick)
            if (previewText.isNotEmpty()) {
                val previewBox = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = style.ripple(style.wall, 10, style.border)
                    setPadding(style.dp(10), style.dp(7), style.dp(10), style.dp(7))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { openShortcutJsonViewer(id, title) }
                    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = style.dp(10) }
                }
                previewBox.addView(
                    style.metaText(previewText, style.ink).apply {
                        textSize = 12.5f
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
                )
                previewBox.addView(
                    TextView(this).apply {
                        text = "JSON →"
                        textSize = 11.5f
                        typeface = style.medium
                        setTextColor(style.brand)
                    },
                )
                card.addView(previewBox)
            }
        }

        // Compact scannable pill strip (Sidekick / Effect / Chat toggle)
        val badgeRow = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(10), 0, style.dp(12))
        }
        if (isSidekick) {
            badgeRow.addView(
                style.pillBadge("● Sidekick", android.graphics.Color.parseColor("#FFF0EA"), style.brand),
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(6) },
            )
        }
        val (effectBg, effectFg, effectLabel) = if (effect == "read") {
            Triple(style.sage, style.ink, "Read only")
        } else {
            Triple(style.peach, style.ink, "App input")
        }
        badgeRow.addView(
            style.pillBadge(effectLabel, effectBg, effectFg),
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(6) },
        )
        val chatPill = style.pillBadge(
            if (modelAllowed) "In Chat · On" else "In Chat · Off",
            if (modelAllowed) style.ink else style.wall,
            if (modelAllowed) style.surface else style.muted,
        ).apply {
            contentDescription = "${getString(R.string.use_in_conversations)} for $title"
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (!modelAllowed) {
                    AlertDialog.Builder(this@ActionRecorderActivity)
                        .setTitle(getString(R.string.use_in_conversations))
                        .setMessage(getString(R.string.use_in_conversations_disclosure))
                        .setPositiveButton("Enable") { _, _ -> toggleModelAllowed(id, rev, true) }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    toggleModelAllowed(id, rev, false)
                }
            }
        }
        badgeRow.addView(chatPill)
        card.addView(badgeRow)
        card.addView(style.hairline(), LinearLayout.LayoutParams(-1, style.dp(1)))

        val actionBar = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, style.dp(2), 0, 0)
        }
        actionBar.addView(
            style.iconButton(RecorderGlyph.EYE, "View $title JSON", RecorderStyle.IconTone.GHOST) {
                openShortcutJsonViewer(id, title)
            },
        )
        actionBar.addView(
            style.iconButton(RecorderGlyph.EDIT, "Edit $title", RecorderStyle.IconTone.GHOST) {
                startRepairFromRun(id, rev, null)
            },
        )
        if (!isSidekick) {
            actionBar.addView(
                style.iconButton(RecorderGlyph.PAGE_CHECK, "Automate $title", RecorderStyle.IconTone.GHOST) {
                    promptAddTrigger(id, title, effect == "appInput")
                },
            )
        }
        actionBar.addView(
            style.iconButton(RecorderGlyph.COPY, "Export $title JSON", RecorderStyle.IconTone.GHOST) {
                exportShortcutToClipboard(id, title)
            },
        )
        if (!isSidekick && hasDeclaredInputs) {
            actionBar.addView(
                style.iconButton(RecorderGlyph.TUNE, "Run $title with inputs", RecorderStyle.IconTone.GHOST) {
                    promptAndRunShortcut(id, forcePromptInputs = true)
                },
            )
        }
        actionBar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        actionBar.addView(
            style.iconButton(RecorderGlyph.TRASH, "Delete $title", RecorderStyle.IconTone.DANGER_GHOST) {
                confirmDeleteShortcut(id, rev, title)
            },
        )
        card.addView(actionBar)
        return card
    }

    private data class TargetAppInfo(val packageName: String, val label: String, val icon: Drawable?)

    private fun resolveTargetAppInfo(item: JSONObject): TargetAppInfo {
        val candidates = ArrayList<String>()
        val sk = item.optJSONObject("sidekick")
        val pkgs = sk?.optJSONArray("packages")
        if (pkgs != null) {
            for (i in 0 until pkgs.length()) {
                val p = pkgs.optString(i).trim()
                if (p.isNotEmpty() && p !in candidates) candidates.add(p)
            }
        }
        val appPkg = item.optString("appId").substringBefore('/').trim()
        if (appPkg.isNotEmpty() && appPkg !in candidates) candidates.add(appPkg)

        for (pkg in candidates) {
            try {
                val info = packageManager.getApplicationInfo(pkg, 0)
                val label = packageManager.getApplicationLabel(info)?.toString()?.trim().orEmpty()
                    .ifEmpty { fallbackAppLabel(pkg) }
                val icon = runCatching { packageManager.getApplicationIcon(info) }.getOrNull()
                return TargetAppInfo(pkg, label, icon)
            } catch (_: Exception) {
            }
        }
        val firstPkg = candidates.firstOrNull().orEmpty()
        return TargetAppInfo(
            packageName = firstPkg,
            label = if (firstPkg.isNotEmpty()) fallbackAppLabel(firstPkg) else "Any app",
            icon = null,
        )
    }

    private fun fallbackAppLabel(pkg: String): String = when {
        pkg.contains("moonreader", ignoreCase = true) -> "Moon+ Reader"
        pkg == "org.taku.surf" -> "Taku Surf"
        else -> pkg.substringAfterLast('.').replaceFirstChar { it.uppercaseChar() }
    }

    private fun buildShortcutIconBadge(appIcon: Drawable?, isSidekick: Boolean): FrameLayout {
        val wrap = FrameLayout(this)
        if (appIcon != null) {
            val iconSize = style.dp(42)
            val radius = style.dp(12).toFloat()
            val iv = ImageView(this).apply {
                setImageDrawable(appIcon)
                scaleType = ImageView.ScaleType.CENTER_CROP
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, radius)
                    }
                }
                clipToOutline = true
            }
            wrap.addView(iv, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
            if (isSidekick) {
                val dot = View(this).apply {
                    background = style.shape(style.brand, 999, style.surface, 2)
                }
                wrap.addView(dot, FrameLayout.LayoutParams(style.dp(14), style.dp(14), Gravity.BOTTOM or Gravity.END))
            }
        } else {
            val emblemGlyph = if (isSidekick) RecorderGlyph.AI else RecorderGlyph.STEPS
            val emblemBg = if (isSidekick) android.graphics.Color.parseColor("#FFF0EA") else style.wall
            val emblemTint = if (isSidekick) style.brand else style.ink
            val emblem = ImageView(this).apply {
                setImageResource(emblemGlyph.resource)
                imageTintList = ColorStateList.valueOf(emblemTint)
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = style.shape(emblemBg, 14)
                val p = style.dp(10)
                setPadding(p, p, p, p)
            }
            wrap.addView(emblem, FrameLayout.LayoutParams(style.dp(42), style.dp(42), Gravity.CENTER))
        }
        return wrap
    }

    private fun summarizeSidekickTriggers(sidekick: JSONObject?): String {
        val trigs = sidekick?.optJSONArray("triggers") ?: return ""
        if (trigs.length() == 0) return ""
        val firstPrompt = trigs.optJSONObject(0)?.optString("prompt").orEmpty().trim()
        val parts = ArrayList<String>()
        for (i in 0 until trigs.length()) {
            val t = trigs.optJSONObject(i) ?: continue
            val ev = t.optString("event")
            val sel = t.optJSONObject("selector")
            val desc = when (ev) {
                "text_selected" -> "On text select"
                "click" -> {
                    val rid = sel?.optString("resourceId").orEmpty().substringAfterLast('/')
                    val txt = sel?.optString("text").orEmpty()
                    when {
                        rid == "colorTemplate" -> "Highlight color"
                        rid == "okB" -> "Highlight OK"
                        rid == "hb0" -> "Copy"
                        txt.isNotEmpty() -> "Tap \"$txt\""
                        rid.isNotEmpty() -> "Tap $rid"
                        else -> "Tap"
                    }
                }
                "screen_enter" -> "On screen open"
                else -> ev
            }
            if (desc.isNotEmpty() && desc !in parts) parts.add(desc)
        }
        val trigStr = parts.joinToString(" · ")
        return if (firstPrompt.isNotEmpty()) "$trigStr — $firstPrompt" else trigStr
    }

    private fun openShortcutJsonViewer(shortcutId: String, fallbackTitle: String) {
        io.execute {
            val res = client.getShortcut(shortcutId)
            main.post {
                if (res !is ShortcutClient.Result.Ok) {
                    showBanner("Could not load shortcut JSON: ${(res as ShortcutClient.Result.Error).code}", true)
                    return@post
                }
                val record = res.data
                val def = record.optJSONObject("definition") ?: record
                val title = def.optString("title", fallbackTitle)
                val rev = record.optInt("revision", 1)
                val sidekick = def.optJSONObject("sidekick")
                val isSidekick = sidekick?.optBoolean("enabled", false) == true
                val prettyJson = def.toString(2)
                val targetApp = resolveTargetAppInfo(record)

                val root = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(style.dp(18), style.dp(14), style.dp(18), style.dp(12))
                }

                // Header with real app icon + title + schema
                val hdr = row().apply { gravity = Gravity.CENTER_VERTICAL }
                hdr.addView(
                    buildShortcutIconBadge(targetApp.icon, isSidekick),
                    LinearLayout.LayoutParams(style.dp(44), style.dp(44)).apply { marginEnd = style.dp(12) },
                )
                val hdrCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                hdrCol.addView(style.titleText(title, 17f))
                hdrCol.addView(
                    style.metaText("${targetApp.label} · rev $rev · ${def.optString("schema", "taku.shortcut/1")}")
                        .apply { setPadding(0, style.dp(2), 0, 0) },
                )
                hdr.addView(hdrCol, LinearLayout.LayoutParams(0, -2, 1f))
                root.addView(hdr, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(12) })

                // Human-readable Sidekick & Steps summary
                val summaryCard = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = style.shape(style.wall, 12, style.border)
                    setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
                }
                if (isSidekick && sidekick != null) {
                    val pkgs = sidekick.optJSONArray("packages")
                    val pkgList = if (pkgs != null && pkgs.length() > 0) {
                        (0 until pkgs.length()).joinToString(", ") { pkgs.optString(it) }
                    } else targetApp.packageName.ifEmpty { "Any app" }
                    summaryCard.addView(style.metaText("Target apps: $pkgList", style.ink))

                    val trigDesc = summarizeSidekickTriggers(sidekick)
                    if (trigDesc.isNotEmpty()) {
                        summaryCard.addView(
                            style.metaText("Triggers: $trigDesc", style.ink)
                                .apply { setPadding(0, style.dp(4), 0, 0) },
                        )
                    }

                    val ctx = sidekick.optJSONObject("contextInputs")
                    if (ctx != null && ctx.length() > 0) {
                        val bindings = ctx.keys().asSequence().map { k -> "$k ← ${ctx.optString(k)}" }.joinToString(", ")
                        summaryCard.addView(
                            style.metaText("Context: $bindings", style.muted)
                                .apply { setPadding(0, style.dp(4), 0, 0) },
                        )
                    }
                }
                val stepsArr = def.optJSONArray("steps")
                if (stepsArr != null && stepsArr.length() > 0) {
                    val stepSummary = (0 until stepsArr.length()).mapNotNull { i ->
                        val st = stepsArr.optJSONObject(i) ?: return@mapNotNull null
                        val lbl = st.optString("label").ifBlank { st.optString("op") }
                        "${i + 1}. ${st.optString("op")} ($lbl)"
                    }.joinToString("  →  ")
                    summaryCard.addView(
                        style.metaText("Steps: $stepSummary", style.muted)
                            .apply { setPadding(0, style.dp(4), 0, 0) },
                    )
                }
                root.addView(summaryCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(12) })

                // Section label for full JSON
                val jsonHeader = row().apply { gravity = Gravity.CENTER_VERTICAL }
                jsonHeader.addView(
                    TextView(this).apply {
                        text = "FULL SHORTCUT JSON"
                        textSize = 11f
                        letterSpacing = 0.08f
                        typeface = style.medium
                        setTextColor(style.subtle)
                    },
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                jsonHeader.addView(
                    style.metaText("${prettyJson.toByteArray(Charsets.UTF_8).size} B"),
                )
                root.addView(jsonHeader, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(6) })

                // Scrollable, selectable dark obsidian monospace code block
                val codeView = TextView(this).apply {
                    text = prettyJson
                    typeface = Typeface.MONOSPACE
                    textSize = 11.5f
                    setTextColor(android.graphics.Color.parseColor("#F4F2EC"))
                    setTextIsSelectable(true)
                    setLineSpacing(style.dp(2).toFloat(), 1f)
                    val p = style.dp(14)
                    setPadding(p, p, p, p)
                }
                val hScroll = HorizontalScrollView(this).apply {
                    background = style.shape(
                        android.graphics.Color.parseColor("#161618"),
                        14,
                        android.graphics.Color.parseColor("#2E2E36"),
                    )
                    addView(codeView)
                }
                val vScroll = ScrollView(this).apply {
                    addView(hScroll)
                }
                root.addView(vScroll, LinearLayout.LayoutParams(-1, style.dp(340)))

                AlertDialog.Builder(this)
                    .setView(root)
                    .setPositiveButton("Copy JSON") { _, _ ->
                        val cm = getSystemService(ClipboardManager::class.java)
                        cm.setPrimaryClip(ClipData.newPlainText("Taku Shortcut JSON", prettyJson))
                        showBanner("Copied full JSON for \"$title\"")
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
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
                "3-2-1 countdown, return to Home, and record your taps automatically.",
            ) {
                beginLiveRecordingFlow(draftId = null, draftRevision = null)
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) },
        )
        container.addView(
            optionRow(
                RecorderGlyph.AI,
                RecorderStyle.IconTone.BRAND,
                "AI Flow Studio",
                "Describe a multi-app, AI, or system automation and compile it instantly.",
            ) {
                promptCompileGoalStudio()
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) },
        )
        container.addView(
            optionRow(
                RecorderGlyph.STEPS,
                RecorderStyle.IconTone.SUBTLE,
                "Starter templates",
                "Moon+ Reader Sidekick, Battery Guard, Memory AI Briefing, Focus Mode.",
            ) {
                openTemplateGallery()
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) },
        )
        container.addView(
            optionRow(
                RecorderGlyph.COPY,
                RecorderStyle.IconTone.SUBTLE,
                "Import JSON file",
                "Pick a .json file to add AI Sidekick capabilities or workflows.",
            ) {
                openImportJsonFilePicker()
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) },
        )
        container.addView(
            optionRow(
                RecorderGlyph.COPY,
                RecorderStyle.IconTone.GHOST,
                "Paste JSON",
                "Paste a portable taku.shortcut/1 workflow or Sidekick bundle.",
            ) {
                promptImportJson()
            },
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(10) },
        )
        container.addView(
            optionRow(
                RecorderGlyph.SEND,
                RecorderStyle.IconTone.GHOST,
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
                .setMessage("Allow Shortcuts to display over other apps so the edge glow and floating menu stay visible while you record.")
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

        val topBar = row().apply { gravity = Gravity.CENTER_VERTICAL }
        topBar.addView(
            style.iconButton(RecorderGlyph.BACK, "Back", RecorderStyle.IconTone.GHOST) {
                screen = if (recordingId != null) Screen.RECORD else Screen.LIBRARY
                render()
            },
            LinearLayout.LayoutParams(style.dp(48), style.dp(48)).apply { marginEnd = style.dp(4) },
        )
        topBar.addView(
            style.displayTitle("Flow Studio", 22f).apply {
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
        val appIdStr = def.optString("appId")
        metaCard.addView(
            style.metaText(if (appIdStr.isBlank()) "System, AI & State flow · taku.shortcut/1" else "App: $appIdStr · taku.shortcut/1")
                .apply { setPadding(0, style.dp(4), 0, style.dp(2)) },
        )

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
        stepCountHeader.addView(style.sectionLabel("Flow steps · ${steps.length()}"), LinearLayout.LayoutParams(0, -2, 1f))
        val addSmartBtn = TextView(this).apply {
            text = "+ Smart step"
            textSize = 13f
            typeface = style.medium
            setTextColor(style.surface)
            background = style.ripple(style.brand, 999)
            setPadding(style.dp(12), style.dp(6), style.dp(12), style.dp(6))
            setOnClickListener { promptAddSmartStep() }
        }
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
            val (opBg, opFg) = opBadgeColors(op)
            headRow.addView(style.pillBadge(op, opBg, opFg))
            if (step.optBoolean("heal", false)) {
                headRow.addView(
                    style.pillBadge("Heal", style.successSurface, style.successStrong),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(4) },
                )
            }
            if (step.has("retry")) {
                val att = step.optJSONObject("retry")?.optInt("maxAttempts", 2) ?: 2
                headRow.addView(
                    style.pillBadge("${att}×", style.control, style.ink),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(4) },
                )
            }
            if (step.optString("onError") == "continue") {
                headRow.addView(
                    style.pillBadge("soft", style.control, style.subtle),
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = style.dp(4) },
                )
            }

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
                val tmpl = step.optString("template")
                val submits = step.optBoolean("submit", false)
                val valDesc = if (tmpl.isNotEmpty()) "Template: $tmpl" else "Input: $inputKey"
                val detail = if (submits) "$valDesc · Presses Enter" else valDesc
                stepCard.addView(style.metaText(detail, style.subtle))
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
                    style.bodyText("Failing step — reselect its control to repair.", 14f, style.error)
                        .apply { setPadding(0, style.dp(4), 0, 0) },
                )
            }

            val isUiStep = op in setOf("waitFor", "read", "click", "scroll", "setText")
            if (op != "launch") {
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
                if (steps.length() > 1) {
                    stepActions.addView(
                        style.iconButton(RecorderGlyph.TRASH, "Remove step", RecorderStyle.IconTone.DANGER_GHOST) {
                            removeStep(i)
                        },
                    )
                }
                stepActions.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                if (isUiStep) {
                    val healOn = step.optBoolean("heal", false)
                    val healBtn = TextView(this).apply {
                        text = if (healOn) "Self-heal ON" else "Self-heal"
                        textSize = 12f
                        typeface = style.medium
                        setTextColor(if (healOn) style.successStrong else style.muted)
                        background = style.ripple(if (healOn) style.successSurface else style.control, 999)
                        setPadding(style.dp(10), style.dp(6), style.dp(10), style.dp(6))
                        setOnClickListener { toggleStepHeal(i) }
                    }
                    stepActions.addView(healBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = style.dp(6) })
                    stepActions.addView(
                        style.iconButton(
                            RecorderGlyph.TUNE,
                            getString(R.string.reselect_control),
                            if (highlighted) RecorderStyle.IconTone.BRAND else RecorderStyle.IconTone.SUBTLE,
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
        val triggersFuture = io.submit<ShortcutClient.Result> { client.listTriggers() }
        val draftsFuture = io.submit<ShortcutClient.Result> { client.listDrafts() }
        val runsFuture = io.submit<ShortcutClient.Result> { client.listRuns() }
        val sidekickFuture = io.submit<ShortcutClient.Result> { client.sidekickStatus() }
        io.execute {
            val sRes = shortcutsFuture.get()
            val tRes = triggersFuture.get()
            val dRes = draftsFuture.get()
            val rRes = runsFuture.get()
            val skRes = sidekickFuture.get()
            main.post {
                if (sRes is ShortcutClient.Result.Ok) shortcuts = jsonArrayToList(sRes.data.optJSONArray("shortcuts"))
                if (tRes is ShortcutClient.Result.Ok) triggers = jsonArrayToList(tRes.data.optJSONArray("triggers"))
                if (dRes is ShortcutClient.Result.Ok) drafts = jsonArrayToList(dRes.data.optJSONArray("drafts"))
                if (rRes is ShortcutClient.Result.Ok) recentRuns = jsonArrayToList(rRes.data.optJSONArray("runs"))
                if (skRes is ShortcutClient.Result.Ok) sidekickState = skRes.data
                if (sRes is ShortcutClient.Result.Error) showBanner("Could not load library: ${sRes.code}", true)
                initialLibraryLoaded = true
                render()
            }
        }
    }

    private fun buildSidekickModeCard(): LinearLayout {
        val sk = sidekickState
        val enabled = sk?.optBoolean("enabled", false) == true
        val watching = sk?.optBoolean("watching", false) == true
        val skCount = sk?.optInt("sidekickShortcutCount", 0) ?: 0
        val activeApp = sk?.optString("activeAppLabel").orEmpty()

        val darkBg = android.graphics.Color.parseColor("#161618")
        val darkBorder = if (enabled) android.graphics.Color.parseColor("#4A2B1F") else android.graphics.Color.parseColor("#2B2B33")
        val tileBg = android.graphics.Color.parseColor("#212127")
        val tileBorder = android.graphics.Color.parseColor("#2F2F38")
        val mutedLight = android.graphics.Color.parseColor("#A4A29C")
        val warmOrange = android.graphics.Color.parseColor("#FF5A1F")

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.shape(darkBg, 22, darkBorder)
            val p = style.dp(18)
            setPadding(p, p, p, p)
        }

        // Top row: Active status pill + Switch
        val topRow = row().apply { gravity = Gravity.CENTER_VERTICAL }
        val statusPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = style.shape(
                if (enabled) android.graphics.Color.parseColor("#2C1D17") else tileBg,
                999,
                if (enabled) android.graphics.Color.parseColor("#592B1B") else tileBorder,
            )
            setPadding(style.dp(10), style.dp(5), style.dp(10), style.dp(5))
        }
        statusPill.addView(
            style.dot(if (enabled) warmOrange else mutedLight, 7),
            LinearLayout.LayoutParams(style.dp(7), style.dp(7)).apply { marginEnd = style.dp(6) },
        )
        statusPill.addView(
            TextView(this).apply {
                text = if (enabled && watching) "AI SIDEKICK · LIVE" else if (enabled) "AI SIDEKICK · ACTIVE" else "AI SIDEKICK · OFF"
                textSize = 10.5f
                letterSpacing = 0.08f
                typeface = style.medium
                setTextColor(if (enabled) android.graphics.Color.parseColor("#FF8A5C") else mutedLight)
            },
        )
        topRow.addView(statusPill)
        topRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        val sw = Switch(this).apply {
            isChecked = enabled
            contentDescription = "Toggle AI Sidekick"
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(android.graphics.Color.WHITE, android.graphics.Color.parseColor("#D4D2CC")),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(warmOrange, android.graphics.Color.parseColor("#35353F")),
            )
            setOnCheckedChangeListener { _, checked -> toggleSidekickMode(checked) }
        }
        topRow.addView(sw)
        card.addView(topRow)

        // Title & dynamic context subtitle
        card.addView(
            TextView(this).apply {
                text = if (enabled) "Following along as you use apps" else "Context-aware quick actions"
                textSize = 20f
                typeface = style.heading
                letterSpacing = -0.01f
                setTextColor(android.graphics.Color.WHITE)
                setPadding(0, style.dp(12), 0, style.dp(4))
            },
        )
        val desc = when {
            enabled && watching && activeApp.isNotEmpty() ->
                "Right-edge Quick Action Bar active · Last seen: $activeApp"
            enabled && watching ->
                "Right-edge Quick Action Bar active · Watching foreground apps in real time"
            enabled ->
                "Sidekick enabled · Open a supported app to see quick actions"
            else ->
                "Reads foreground screen & highlights in real time to suggest shortcut actions"
        }
        card.addView(
            TextView(this).apply {
                text = desc
                textSize = 13f
                typeface = style.body
                setTextColor(mutedLight)
                setPadding(0, 0, 0, style.dp(14))
            },
        )

        // 3 dark telemetry tiles (Taku AI visual language)
        fun metricTile(label: String, value: String, accent: Boolean = false): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.shape(tileBg, 14, tileBorder)
            setPadding(style.dp(12), style.dp(10), style.dp(12), style.dp(10))
            addView(
                TextView(this@ActionRecorderActivity).apply {
                    text = label
                    textSize = 9.5f
                    letterSpacing = 0.08f
                    typeface = style.medium
                    setTextColor(mutedLight)
                },
            )
            addView(
                TextView(this@ActionRecorderActivity).apply {
                    text = value
                    textSize = 15f
                    typeface = style.medium
                    setTextColor(if (accent) android.graphics.Color.parseColor("#FF8A5C") else android.graphics.Color.WHITE)
                    setPadding(0, style.dp(3), 0, 0)
                },
            )
        }

        val metricsRow = row()
        metricsRow.addView(
            metricTile("SIDEKICK", "$skCount ready", accent = enabled && skCount > 0),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
        )
        metricsRow.addView(
            metricTile("SHORTCUTS", "${shortcuts.size}"),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
        )
        metricsRow.addView(
            metricTile("AUTO", "${triggers.size}"),
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        card.addView(metricsRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(12) })

        // Dark action pill row: Import file / Paste JSON / Templates
        fun darkActionPill(label: String, primary: Boolean = false, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 12.5f
            typeface = style.medium
            gravity = Gravity.CENTER
            setSingleLine(true)
            setTextColor(if (primary) android.graphics.Color.WHITE else android.graphics.Color.parseColor("#E6E4DE"))
            background = style.ripple(
                if (primary) warmOrange else android.graphics.Color.parseColor("#282830"),
                12,
                if (primary) null else android.graphics.Color.parseColor("#3B3B47"),
            )
            setPadding(style.dp(10), style.dp(9), style.dp(10), style.dp(9))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

        val actionsRow = row()
        actionsRow.addView(
            darkActionPill("Import .json", primary = true) { openImportJsonFilePicker() },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
        )
        actionsRow.addView(
            darkActionPill("Paste JSON") { promptImportJson() },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(8) },
        )
        actionsRow.addView(
            darkActionPill("Templates") { openTemplateGallery() },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        card.addView(actionsRow)
        return card
    }

    private fun toggleSidekickMode(enable: Boolean) {
        if (enable && !Settings.canDrawOverlays(this)) {
            showBanner("Allow overlay permission for Shortcuts to show the Sidekick Quick Action Bar.", true)
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
            refreshLibrary()
            return
        }
        io.execute {
            val res = client.setSidekickEnabled(enable)
            main.post {
                when (res) {
                    is ShortcutClient.Result.Ok -> {
                        sidekickState = res.data
                        val intent = Intent(this, SidekickOverlayService::class.java).apply {
                            action = if (enable) SidekickOverlayService.ACTION_START else SidekickOverlayService.ACTION_STOP
                        }
                        if (enable) startForegroundService(intent) else stopService(intent)
                        showBanner(if (enable) "AI Sidekick active on right edge" else "AI Sidekick turned off")
                        render()
                    }
                    is ShortcutClient.Result.Error -> {
                        showBanner("Sidekick update failed: ${res.code}", true)
                        refreshLibrary()
                    }
                }
            }
        }
    }

    private fun openImportJsonFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain"))
        }
        runCatching { startActivityForResult(intent, REQ_IMPORT_JSON_FILE) }
            .onFailure { promptImportJson() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_IMPORT_JSON_FILE && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            io.execute {
                val raw = try {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }?.trim().orEmpty()
                } catch (_: Exception) {
                    ""
                }
                if (raw.isEmpty()) {
                    main.post { showBanner("Selected JSON file was empty", true) }
                    return@execute
                }
                main.post { importRawShortcutJson(raw) }
            }
        }
    }

    private fun jsonContainsAppInputOrAutoRun(defObj: JSONObject): Pair<Boolean, Boolean> {
        val sidekick = defObj.optJSONObject("sidekick")
        var hasAutoRun = false
        val trigs = sidekick?.optJSONArray("triggers")
        if (trigs != null) {
            for (i in 0 until trigs.length()) {
                if (trigs.optJSONObject(i)?.optBoolean("autoRun", false) == true) {
                    hasAutoRun = true
                    break
                }
            }
        }
        fun stepsHaveAppInput(arr: JSONArray?): Boolean {
            if (arr == null) return false
            for (i in 0 until arr.length()) {
                val st = arr.optJSONObject(i) ?: continue
                val op = st.optString("op")
                if (op in setOf("click", "scroll", "setText", "settingSet", "clipboardSet", "mediaControl")) return true
                if (op == "httpFetch" && st.optString("method", "GET").uppercase() != "GET") return true
                if (stepsHaveAppInput(st.optJSONArray("then")) ||
                    stepsHaveAppInput(st.optJSONArray("else")) ||
                    stepsHaveAppInput(st.optJSONArray("steps")) ||
                    stepsHaveAppInput(st.optJSONArray("try")) ||
                    stepsHaveAppInput(st.optJSONArray("catch"))
                ) return true
                val branches = st.optJSONArray("branches")
                if (branches != null) {
                    for (b in 0 until branches.length()) {
                        if (stepsHaveAppInput(branches.optJSONArray(b))) return true
                    }
                }
            }
            return false
        }
        return stepsHaveAppInput(defObj.optJSONArray("steps")) to hasAutoRun
    }

    private fun importRawShortcutJson(raw: String) {
        val parsed = try {
            JSONObject(raw)
        } catch (e: Exception) {
            showBanner("Import failed: INVALID_ARGUMENT", true)
            return
        }
        val defObj = parsed.optJSONObject("definition") ?: parsed
        val hasSidekick = defObj.optJSONObject("sidekick")?.optBoolean("enabled", false) == true
        val (hasAppInput, hasAutoRun) = jsonContainsAppInputOrAutoRun(defObj)

        // Never silently save an imported JSON that performs app input or autoRun triggers:
        // always open it as a draft in Flow Studio so the user reviews every step first.
        if (!hasSidekick || hasAppInput || hasAutoRun) {
            performShortcutImport(parsed, saveDirectly = false, reviewReason = if (hasAppInput || hasAutoRun) "Review imported steps and permissions before saving" else null)
            return
        }

        val title = defObj.optString("title", "Imported Sidekick Shortcut")
        val pkgs = defObj.optJSONObject("sidekick")?.optJSONArray("packages")
        val appSummary = if (pkgs != null && pkgs.length() > 0) {
            (0 until pkgs.length()).joinToString(", ") { pkgs.optString(it) }
        } else {
            defObj.optString("appId", "Matched apps")
        }
        AlertDialog.Builder(this)
            .setTitle("Import Sidekick Shortcut?")
            .setMessage("\"$title\"\nTarget apps: $appSummary\nRead-only interactive suggestion shortcut. Save directly or review its steps first?")
            .setPositiveButton("Import & Save") { _, _ ->
                performShortcutImport(parsed, saveDirectly = true, reviewReason = null)
            }
            .setNeutralButton("Review steps") { _, _ ->
                performShortcutImport(parsed, saveDirectly = false, reviewReason = null)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun performShortcutImport(parsed: JSONObject, saveDirectly: Boolean, reviewReason: String?) {
        io.execute {
            val res = try {
                if (parsed.has("definition")) {
                    client.importShortcut(bundle = parsed, save = saveDirectly)
                } else {
                    client.importShortcut(definition = parsed, save = saveDirectly)
                }
            } catch (e: Exception) {
                ShortcutClient.Result.Error("INVALID_ARGUMENT", e.message ?: "Invalid JSON")
            }
            main.post {
                when (res) {
                    is ShortcutClient.Result.Error -> showBanner("Import failed: ${res.code}", true)
                    is ShortcutClient.Result.Ok -> {
                        if (res.data.optString("importedAs") == "shortcut") {
                            val title = res.data.optJSONObject("shortcut")?.optString("title").orEmpty()
                            showBanner("Imported Sidekick shortcut: $title")
                            refreshLibrary()
                        } else {
                            val draft = res.data.getJSONObject("draft")
                            showBanner(reviewReason ?: "Imported shortcut into Flow Studio")
                            loadDraftAndOpenReview(draft.getString("draftId"))
                        }
                    }
                }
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
        val nameField = EditText(this).apply { hint = "Identifier (e.g. threshold)" }
        val labelField = EditText(this).apply { hint = "Display label (e.g. Battery threshold %)" }
        val typeField = EditText(this).apply { hint = "Type: string, number, boolean, choice"; setText("string") }
        val defaultField = EditText(this).apply { hint = "Optional default value (for 1-tap runs)" }
        val choicesField = EditText(this).apply { hint = "Choices (comma-separated, only for type=choice)" }
        layout.addView(nameField); layout.addView(labelField); layout.addView(typeField)
        layout.addView(defaultField); layout.addView(choicesField)
        AlertDialog.Builder(this)
            .setTitle("Declare typed input")
            .setView(layout)
            .setPositiveButton("Add") { _, _ ->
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
                setPadding(0, style.dp(6), 0, style.dp(6))
            }
            val headerSuffix = when {
                defVal.isNotEmpty() -> " · default: $defVal"
                required -> " · required"
                else -> " · optional"
            }
            fieldBox.addView(style.metaText("$label$headerSuffix", style.subtle))

            when (type) {
                "choice" -> {
                    val choicesArr = spec.optJSONArray("choices") ?: JSONArray()
                    val group = android.widget.RadioGroup(this).apply {
                        orientation = android.widget.RadioGroup.VERTICAL
                        setPadding(0, style.dp(4), 0, 0)
                    }
                    var selectedChoice: String? = defVal.takeIf { it.isNotEmpty() }
                    for (i in 0 until choicesArr.length()) {
                        val choice = choicesArr.getString(i)
                        val rb = android.widget.RadioButton(this).apply {
                            id = View.generateViewId()
                            text = choice
                            textSize = 15f
                            typeface = style.body
                            setTextColor(style.ink)
                            isChecked = (choice == selectedChoice)
                        }
                        group.addView(rb)
                    }
                    group.setOnCheckedChangeListener { g, checkedId ->
                        val btn = g.findViewById<android.widget.RadioButton>(checkedId)
                        selectedChoice = btn?.text?.toString()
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
                    val swRow = row().apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, style.dp(4), 0, 0)
                    }
                    val sw = Switch(this).apply {
                        text = label
                        textSize = 15f
                        typeface = style.body
                        setTextColor(style.ink)
                        isChecked = defVal.equals("true", ignoreCase = true)
                    }
                    swRow.addView(sw)
                    fieldBox.addView(swRow)
                    readers[k] = { sw.isChecked.toString() to null }
                }
                else -> {
                    val edit = EditText(this).apply {
                        hint = label
                        inputType = if (type == "number") {
                            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                        } else InputType.TYPE_CLASS_TEXT
                        if (defVal.isNotEmpty()) setText(defVal)
                    }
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
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(18), style.dp(8), style.dp(18), style.dp(8))
        }
        if (isAppInput) {
            val steps = definition.optJSONArray("steps") ?: JSONArray()
            val inputSteps = (0 until steps.length())
                .map { steps.getJSONObject(it) }
                .filter { it.optString("op") in setOf("click", "scroll", "setText", "settingSet", "clipboardSet", "mediaControl", "httpFetch") }
                .joinToString("\n") { "• ${it.optString("op")} (${it.optString("label").ifEmpty { it.optString("id") }})" }
            container.addView(style.bodyText("${getString(R.string.app_input_warning)}\n\n$inputSteps", 14f).apply {
                setPadding(0, 0, 0, style.dp(10))
            })
        }
        val errorView = style.metaText("", style.error).apply {
            visibility = View.GONE
            setPadding(0, style.dp(4), 0, 0)
        }
        val collect = buildTypedInputForm(inputs, container)
        container.addView(errorView)

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isAppInput) "Confirm shortcut action" else "Run with inputs")
            .setView(container)
            .setPositiveButton("Run", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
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
        dialog.show()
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
        card.addView(
            style.hairline(),
            LinearLayout.LayoutParams(-1, style.dp(1)).apply {
                topMargin = style.dp(10)
                bottomMargin = style.dp(8)
            },
        )
        card.addView(style.metaText("Execution trace · ${trace.length()} step(s)", style.subtle).apply {
            setPadding(0, 0, 0, style.dp(4))
        })
        val traceBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.shape(style.wall, 12, style.border)
            setPadding(style.dp(10), style.dp(6), style.dp(10), style.dp(6))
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
                setPadding(0, style.dp(3), 0, style.dp(3))
            }
            val dotColor = when (st) {
                "ok", "returned" -> style.successStrong
                "healed", "continued" -> style.brand
                "failed" -> style.error
                else -> style.subtle
            }
            line.addView(style.dot(dotColor, 6), LinearLayout.LayoutParams(style.dp(6), style.dp(6)).apply { marginEnd = style.dp(8) })
            val summary = buildString {
                append(t.optString("stepId"))
                append(" · ")
                append(t.optString("op"))
                if (det.isNotEmpty()) append(" ($det)")
                if (err.isNotEmpty()) append(" [$err]")
            }
            line.addView(
                style.metaText(summary, style.ink).apply {
                    setSingleLine(true)
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) },
            )
            line.addView(style.metaText("${dur}ms", style.subtle))
            traceBox.addView(line)
        }
        if (trace.length() > limit) {
            traceBox.addView(style.metaText("+ ${trace.length() - limit} more steps", style.subtle))
        }
        card.addView(traceBox)
    }

    private fun opBadgeColors(op: String): Pair<Int, Int> = when (op) {
        "if", "repeat", "tryCatch", "parallel" -> style.peach to style.ink
        "aiTransform", "memorySearch", "httpFetch" -> style.sage to style.ink
        "switchApp", "callShortcut", "return" -> style.ink to style.surface
        "notify", "deviceEnv", "settingGet", "settingSet", "setVar", "kvGet", "kvSet", "clipboardGet", "clipboardSet", "mediaControl", "delay" -> style.control to style.ink
        else -> style.wall to style.muted
    }

    private fun renderFlowStepDetails(stepCard: LinearLayout, step: JSONObject) {
        when (step.optString("op")) {
            "switchApp" -> {
                stepCard.addView(style.metaText("Switch to ${step.optString("appId")}").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "setVar" -> {
                val tx = step.optString("transform", "template")
                val expr = step.optString("template").ifBlank { step.optString("source") }
                stepCard.addView(style.metaText("$tx -> ${step.optString("output")}: $expr").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "kvGet" -> {
                val sc = step.optString("scope", "shortcut")
                val def = optClean(step, "default")
                val defPart = if (def.isNotEmpty()) " (default $def)" else ""
                stepCard.addView(style.metaText("Load $sc:${step.optString("key")}$defPart -> ${step.optString("output")}").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "kvSet" -> {
                val sc = step.optString("scope", "shortcut")
                stepCard.addView(style.metaText("Save $sc:${step.optString("key")} = ${step.optString("value")}").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "httpFetch" -> {
                stepCard.addView(style.metaText("${step.optString("method", "GET")} ${step.optString("url")} -> ${step.optString("output")}").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "clipboardGet" -> {
                stepCard.addView(style.metaText("Read system clipboard -> ${step.optString("output", "clipboard")}").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "clipboardSet" -> {
                stepCard.addView(style.metaText("Copy to clipboard: ${step.optString("value").take(100)}").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "mediaControl" -> {
                stepCard.addView(style.metaText("Media action: ${step.optString("action")}").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "delay" -> {
                stepCard.addView(style.metaText("Wait ${step.optInt("ms")}ms").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "return" -> {
                val outs = step.optJSONObject("outputs")
                val summary = if (outs != null && outs.length() > 0) "Return outputs: ${outs.keys().asSequence().joinToString(", ")}" else "Return immediately"
                stepCard.addView(style.metaText(summary).apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "deviceEnv" -> {
                stepCard.addView(style.metaText("Reads battery, charging, Wi-Fi & clock -> ${step.optString("output", "env")}").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "settingGet" -> {
                stepCard.addView(style.metaText("Read ${step.optString("namespace")}/${step.optString("key")} -> ${step.optString("output")}").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "settingSet" -> {
                stepCard.addView(style.metaText("Set ${step.optString("namespace")}/${step.optString("key")} = ${step.optString("value")}").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "memorySearch" -> {
                stepCard.addView(style.metaText("Query \"${step.optString("query")}\" (top ${step.optInt("limit", 5)}) -> ${step.optString("output")}").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "aiTransform" -> {
                val mode = step.optString("mode")
                val out = step.optString("output")
                stepCard.addView(style.metaText("System AI ($mode) -> $out").apply { setPadding(0, style.dp(6), 0, 2) })
                stepCard.addView(style.metaText(step.optString("prompt").take(110), style.subtle))
            }
            "notify" -> {
                stepCard.addView(style.metaText("Title: ${step.optString("title")}").apply { setPadding(0, style.dp(6), 0, 2) })
                stepCard.addView(style.metaText(step.optString("body").take(120), style.subtle))
            }
            "callShortcut" -> {
                stepCard.addView(style.metaText("Calls shortcut ${step.optString("shortcutId").take(8)}…").apply { setPadding(0, style.dp(6), 0, 0) })
            }
            "if" -> {
                val cond = step.optJSONObject("condition")
                val condDesc = if (cond != null) {
                    val cop = cond.optString("op")
                    if (cop == "uiExists") "UI exists (${formatSelector(cond.optJSONObject("selector") ?: JSONObject())})"
                    else "${cond.optString("left")} $cop ${cond.optString("right")}".trim()
                } else ""
                stepCard.addView(style.metaText("Condition: $condDesc", style.ink).apply { setPadding(0, style.dp(6), 0, style.dp(6)) })
                renderNestedFlowBlock(stepCard, "THEN", step.optJSONArray("then"), style.successSurface, style.successStrong)
                val elseArr = step.optJSONArray("else")
                if (elseArr != null && elseArr.length() > 0) {
                    renderNestedFlowBlock(stepCard, "ELSE", elseArr, style.control, style.muted)
                }
            }
            "repeat" -> {
                val loopDesc = if (step.has("count")) "Repeat ${step.optInt("count")}×" else "For each ${step.optString("itemVar", "item")} in ${step.optString("over")}"
                stepCard.addView(style.metaText(loopDesc, style.ink).apply { setPadding(0, style.dp(6), 0, style.dp(6)) })
                renderNestedFlowBlock(stepCard, "DO", step.optJSONArray("steps"), style.control, style.ink)
            }
            "tryCatch" -> {
                stepCard.addView(style.metaText("Error recovery (var: ${step.optString("errorVar", "error")})", style.ink).apply { setPadding(0, style.dp(6), 0, style.dp(6)) })
                renderNestedFlowBlock(stepCard, "TRY", step.optJSONArray("try"), style.successSurface, style.successStrong)
                renderNestedFlowBlock(stepCard, "CATCH", step.optJSONArray("catch"), style.errorSurface, style.error)
            }
            "parallel" -> {
                val branches = step.optJSONArray("branches")
                stepCard.addView(style.metaText("Runs ${branches?.length() ?: 0} branches concurrently", style.ink).apply { setPadding(0, style.dp(6), 0, style.dp(6)) })
                if (branches != null) {
                    for (b in 0 until branches.length()) {
                        renderNestedFlowBlock(stepCard, "BRANCH ${b + 1}", branches.optJSONArray(b), style.sage, style.ink)
                    }
                }
            }
        }
    }

    private fun renderNestedFlowBlock(
        parent: LinearLayout,
        tag: String,
        subSteps: JSONArray?,
        badgeBg: Int,
        badgeFg: Int,
    ) {
        if (subSteps == null || subSteps.length() == 0) return
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = style.shape(style.wall, 12, style.border)
            setPadding(style.dp(10), style.dp(8), style.dp(10), style.dp(8))
        }
        block.addView(style.pillBadge(tag, badgeBg, badgeFg), LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = style.dp(6) })
        for (j in 0 until subSteps.length()) {
            val sub = subSteps.optJSONObject(j) ?: continue
            val subOp = sub.optString("op")
            val subLabel = sub.optString("label").ifBlank { sub.optString("id") }
            val line = row().apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, style.dp(3), 0, style.dp(3))
            }
            line.addView(style.metaText("• $subLabel", style.ink), LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })
            line.addView(style.pillBadge(subOp, style.surface, style.muted))
            block.addView(line)
        }
        parent.addView(block, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = style.dp(6) })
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
        AlertDialog.Builder(this)
            .setTitle("Add smart step")
            .setItems(kinds) { _, which ->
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
            .setNegativeButton("Cancel", null)
            .show()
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
        AlertDialog.Builder(this)
            .setTitle("Persistent State (KV)")
            .setItems(modes) { _, which ->
                val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8)) }
                val keyField = EditText(this).apply { hint = "Key (e.g. last_balance)"; setText("last_value") }
                val valField = EditText(this).apply { hint = if (which == 0) "Default if unset (e.g. 0)" else "Value template (e.g. {{balance}})" }
                box.addView(keyField); box.addView(valField)
                AlertDialog.Builder(this)
                    .setTitle(if (which == 0) "Load persistent state" else "Save persistent state")
                    .setView(box)
                    .setPositiveButton("Add") { _, _ ->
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
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptAddHttpStep() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8)) }
        val urlField = EditText(this).apply { hint = "HTTPS or localhost URL"; setText("https://api.github.com/zen") }
        val outField = EditText(this).apply { hint = "Output variable"; setText("http_resp") }
        box.addView(urlField); box.addView(outField)
        AlertDialog.Builder(this)
            .setTitle("HTTP JSON Fetch")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
                appendFlowStep(
                    JSONObject().put("id", nextStepId("http")).put("op", "httpFetch")
                        .put("label", "Fetch URL")
                        .put("method", "GET")
                        .put("url", urlField.text.toString().trim())
                        .put("timeoutMs", 8000)
                        .put("output", outField.text.toString().trim().lowercase().ifEmpty { "http_resp" }),
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptAddClipboardStep() {
        val modes = arrayOf("Read clipboard (clipboardGet)", "Write to clipboard (clipboardSet)")
        AlertDialog.Builder(this)
            .setTitle("Clipboard")
            .setItems(modes) { _, which ->
                if (which == 0) {
                    appendFlowStep(JSONObject().put("id", nextStepId("clip_in")).put("op", "clipboardGet").put("label", "Read clipboard").put("output", "clip"))
                } else {
                    val input = EditText(this).apply { hint = "Text or {{template}} to copy" }
                    AlertDialog.Builder(this)
                        .setTitle("Copy to clipboard")
                        .setView(input)
                        .setPositiveButton("Add") { _, _ ->
                            appendFlowStep(JSONObject().put("id", nextStepId("clip_out")).put("op", "clipboardSet").put("label", "Copy to clipboard").put("value", input.text.toString()))
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptAddMediaStep() {
        val actions = arrayOf("playPause", "next", "previous", "volumeUp", "volumeDown", "mute")
        AlertDialog.Builder(this)
            .setTitle("Media Control")
            .setItems(actions) { _, which ->
                val act = actions[which]
                appendFlowStep(JSONObject().put("id", nextStepId("media")).put("op", "mediaControl").put("label", "Media: $act").put("action", act))
            }
            .setNegativeButton("Cancel", null)
            .show()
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
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8)) }
        val outField = EditText(this).apply { hint = "Output variable name (e.g. summary)"; setText("summary") }
        val txField = EditText(this).apply { hint = "Transform (template, extractNumber, uppercase, math)"; setText("template") }
        val exprField = EditText(this).apply { hint = "Template or source (e.g. Battery: {{env.batteryLevel}}%)" }
        box.addView(outField); box.addView(txField); box.addView(exprField)
        AlertDialog.Builder(this)
            .setTitle("Variable / Transform")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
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
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptAddIfStep() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8)) }
        val leftField = EditText(this).apply { hint = "Left value (e.g. {{env.batteryLevel}})"; setText("{{env.batteryLevel}}") }
        val opField = EditText(this).apply { hint = "Operator (eq, neq, contains, lt, lte, gt, gte)"; setText("lt") }
        val rightField = EditText(this).apply { hint = "Right value (e.g. 25)"; setText("25") }
        val msgField = EditText(this).apply { hint = "Then notification message"; setText("Condition matched!") }
        box.addView(leftField); box.addView(opField); box.addView(rightField); box.addView(msgField)
        AlertDialog.Builder(this)
            .setTitle("If / Else Branch")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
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
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptAddRepeatStep() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8)) }
        val countField = EditText(this).apply { hint = "Repeat count (1-20)"; inputType = InputType.TYPE_CLASS_NUMBER; setText("3") }
        val bodyField = EditText(this).apply { hint = "Step template inside loop"; setText("Iteration {{loop_index}}") }
        box.addView(countField); box.addView(bodyField)
        AlertDialog.Builder(this)
            .setTitle("Repeat Loop")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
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
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptAddAiStep() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8)) }
        val modeField = EditText(this).apply { hint = "Mode (summarize, extract, classify, decide, generate)"; setText("summarize") }
        val promptField = EditText(this).apply { hint = "Prompt (can use {{vars}})"; setText("Summarize this concisely: {{env}}") }
        val outField = EditText(this).apply { hint = "Output variable name"; setText("ai_result") }
        box.addView(modeField); box.addView(promptField); box.addView(outField)
        AlertDialog.Builder(this)
            .setTitle("On-Device System AI Step")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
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
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptAddMemoryStep() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8)) }
        val qField = EditText(this).apply { hint = "Memory search query (can use {{vars}})"; setText("tasks") }
        val outField = EditText(this).apply { hint = "Output variable name"; setText("memories") }
        box.addView(qField); box.addView(outField)
        AlertDialog.Builder(this)
            .setTitle("Search Taku Memory")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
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
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptAddSettingSetStep() {
        val presets = arrayOf(
            "Dim brightness (system/screen_brightness = 64)",
            "Bright screen (system/screen_brightness = 220)",
            "Enable Focus / DND (global/zen_mode = 1)",
            "Disable Focus / DND (global/zen_mode = 0)",
            "Enable Battery Saver (global/low_power = 1)",
        )
        AlertDialog.Builder(this)
            .setTitle("Choose system setting")
            .setItems(presets) { _, which ->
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
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptAddNotifyStep() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(style.dp(16), style.dp(8), style.dp(16), style.dp(8)) }
        val titleField = EditText(this).apply { hint = "Notification title"; setText("Taku Shortcut") }
        val bodyField = EditText(this).apply { hint = "Body (supports {{vars}})"; setText("Completed successfully!") }
        box.addView(titleField); box.addView(bodyField)
        AlertDialog.Builder(this)
            .setTitle("Send Notification / Island Card")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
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
            .setNegativeButton("Cancel", null)
            .show()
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
                AlertDialog.Builder(this)
                    .setTitle("Switch to app")
                    .setItems(labels.toTypedArray()) { _, which ->
                        appendFlowStep(
                            JSONObject()
                                .put("id", nextStepId("switch"))
                                .put("op", "switchApp")
                                .put("label", "Switch to ${labels[which]}".take(58))
                                .put("appId", appIds[which])
                                .put("timeoutMs", 5000),
                        )
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun promptAddCallShortcutStep() {
        if (shortcuts.isEmpty()) {
            showBanner("Save another shortcut first to call it as a subroutine.", true)
            return
        }
        val labels = shortcuts.map { it.optString("title") }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Call saved shortcut")
            .setItems(labels) { _, which ->
                val target = shortcuts[which]
                appendFlowStep(
                    JSONObject()
                        .put("id", nextStepId("call"))
                        .put("op", "callShortcut")
                        .put("label", "Call ${target.optString("title")}".take(58))
                        .put("shortcutId", target.getString("shortcutId")),
                )
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptCompileGoalStudio() {
        val input = EditText(this).apply {
            hint = "e.g. If battery drops below 25%, dim brightness and alert me"
            minLines = 2
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(18), style.dp(10), style.dp(18), style.dp(6))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("AI Flow Studio")
            .setMessage("Describe the workflow you want. It will compile into an editable taku.shortcut/1 flow.")
            .setView(box)
            .setPositiveButton("Compile") { _, _ ->
                val goal = input.text.toString().trim()
                if (goal.isEmpty()) return@setPositiveButton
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
            .setNegativeButton("Cancel", null)
            .show()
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
                AlertDialog.Builder(this)
                    .setTitle("Starter templates")
                    .setItems(labels) { _, which ->
                        val tpl = list[which]
                        val def = tpl.getJSONObject("definition")
                        val isSidekickTpl = def.optJSONObject("sidekick")?.optBoolean("enabled", false) == true
                        io.execute {
                            val imp = client.importShortcut(definition = def, save = isSidekickTpl)
                            main.post {
                                when (imp) {
                                    is ShortcutClient.Result.Error -> showBanner("Import failed: ${imp.code}", true)
                                    is ShortcutClient.Result.Ok -> {
                                        if (imp.data.optString("importedAs") == "shortcut") {
                                            showBanner("Added Sidekick shortcut: ${tpl.optString("title")}")
                                            refreshLibrary()
                                        } else {
                                            val draft = imp.data.getJSONObject("draft")
                                            showBanner("Loaded template: ${tpl.optString("title")}")
                                            loadDraftAndOpenReview(draft.getString("draftId"))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun promptImportJson() {
        val input = EditText(this).apply {
            hint = "Paste taku.shortcut/1 JSON here"
            minLines = 4
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(18), style.dp(10), style.dp(18), style.dp(6))
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Import Shortcut JSON")
            .setView(box)
            .setPositiveButton("Import") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) return@setPositiveButton
                importRawShortcutJson(raw)
            }
            .setNegativeButton("Cancel", null)
            .show()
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
        val rowBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(style.dp(16), style.dp(10), style.dp(8), style.dp(10))
        }
        val trigId = trig.getString("triggerId")
        val title = trig.optString("shortcutTitle").ifBlank { "Shortcut" }
        val enabled = trig.optBoolean("enabled", true)

        rowBox.addView(
            style.dot(if (enabled) style.successStrong else style.disabled, 8),
            LinearLayout.LayoutParams(style.dp(8), style.dp(8)).apply { marginEnd = style.dp(12) },
        )
        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        info.addView(style.titleText(title, 15f))
        info.addView(style.metaText(humanTriggerSummary(trig)))
        rowBox.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = style.dp(6) })

        val sw = Switch(this).apply {
            isChecked = enabled
            setOnCheckedChangeListener { _, checked ->
                if (checked == enabled) return@setOnCheckedChangeListener
                io.execute {
                    client.toggleTrigger(trigId, checked)
                    main.post { refreshLibrary() }
                }
            }
        }
        rowBox.addView(sw)
        rowBox.addView(
            style.iconButton(RecorderGlyph.TRASH, "Delete trigger", RecorderStyle.IconTone.DANGER_GHOST) {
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
                AlertDialog.Builder(this)
                    .setTitle("Automate \"$title\"")
                    .setItems(presets) { _, which ->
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
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun promptTriggerInputsAndSave(title: String, inputs: JSONObject, args: JSONObject) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(style.dp(18), style.dp(8), style.dp(18), style.dp(8))
        }
        val errorView = style.metaText("", style.error).apply {
            visibility = View.GONE
            setPadding(0, style.dp(4), 0, 0)
        }
        val collect = buildTypedInputForm(inputs, container)
        container.addView(errorView)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Inputs for \"$title\"")
            .setView(container)
            .setPositiveButton("Save automation", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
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
        dialog.show()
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
