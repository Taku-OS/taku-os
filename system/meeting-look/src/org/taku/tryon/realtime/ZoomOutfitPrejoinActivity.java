// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.taku.tryon.BuildConfig;

import org.taku.tryon.ui.MeetingLegacyUi;
import org.agentos.surfaces.SurfaceSpec;

/** Prepares a private meeting look and opens the user’s Zoom invitation. */
public final class ZoomOutfitPrejoinActivity extends Activity {
    public static final String EXTRA_PROMPT = "org.taku.tryon.extra.MEETING_LOOK_PROMPT";
    public static final String EXTRA_MEETING_URL = "org.taku.tryon.extra.MEETING_URL";
    public static final String EXTRA_MEETING_TITLE = "org.taku.tryon.extra.MEETING_TITLE";
    public static final String EXTRA_GLOBAL_VOICE = "org.taku.tryon.extra.GLOBAL_VOICE";
    public static final String EXTRA_START_VOICE = "org.taku.tryon.extra.START_VOICE";
    public static final String EXTRA_GLOBAL_VOICE_ID = "org.taku.tryon.extra.GLOBAL_VOICE_ID";
    public static final String SCHEMA = "taku.zoom-meeting-look.v1";
    private static final String ZOOM = "us.zoom.videomeetings";
    private static final String CHANGE_OUTFIT_LABEL = "Change outfit", TRY_OUTFIT_LABEL = "Try this";
    private static final int PERMISSIONS = 7481, SPEECH_PERMISSION = 7482, CALENDAR_PERMISSION = 7483;
    // Allow the existing Broker's three-second draft readback before showing recovery.
    private static final long AGENT_SUBMIT_WAIT_MS = 5000;
    private static final int WALL = 0xff101010, WHITE = 0xffcccccc, MUTED = 0xff999999;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService comparisonWorker = Executors.newSingleThreadExecutor();
    private final ZoomMeetingLookUiState interaction = new ZoomMeetingLookUiState();
    private final MeetingLookVoiceContinuation voiceContinuation = new MeetingLookVoiceContinuation();
    private final MeetingLookPermissionGate permissionGate = new MeetingLookPermissionGate();
    private final MeetingLookProposalState proposalState = new MeetingLookProposalState();
    private final MeetingLookContextGate meetingContext = new MeetingLookContextGate();
    private AlertDialog meetingDialog;
    private MeetingLookProposalState.Accepted acceptedProposal;
    private final ExecutorService recommendationWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService garmentWorker = Executors.newSingleThreadExecutor();
    private MeetingLookGarmentImageClient garmentClient;
    private MeetingLookGarmentImageClient.Result garmentImage;
    private String garmentProposalId, garmentImagePhase = "idle", garmentImageError = "";
    private boolean garmentPreparing, garmentImageSubmitted;
    private int garmentImageHttpStatus;
    private static final java.util.concurrent.ThreadPoolExecutor RECOMMENDATION_CLEANUP = new java.util.concurrent.ThreadPoolExecutor(
            0, 1, 20, java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(16),
            task -> { Thread thread = new Thread(task, "meeting-look-cancel"); thread.setDaemon(true); return thread; },
            new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy());
    private final ExecutorService gestureWorker = Executors.newSingleThreadExecutor();
    private MeetingLookRecommendationClient recommendationClient;
    private MeetingLookGlobalVoiceClient globalVoiceClient;
    private String recommendationRequestId, lastUserRequest, recommendationQuestion;
    private boolean agentEntry, agentSubmitPending, agentSubmitDelayed;
    private final Runnable agentSubmitTimeout = () -> {
        if (!agentSubmitPending || this.destroyed) return;
        agentSubmitDelayed = true;
        render();
    };
    private boolean recommending, confirmingProposal, genericEntry, autoStartVoice, gesturePollScheduled, gesturePollBusy, gestureFinishRequested, gestureReleaseConsumed;
    private boolean retryingRecommendation;
    private volatile long generalNavigationEpoch;
    private volatile boolean generalHandoff;
    private boolean globalVoicePermission;
    private String globalVoiceId;
    private LinearLayout proposalCard;
    private ImageView proposalImage;
    private Button tryProposal, anotherProposal;
    private final Runnable recommendationPoll = this::pollRecommendation;
    private final Runnable proposalExpiry = this::render;
    private final Runnable gesturePoll = () -> { gesturePollScheduled = false; pollGlobalGesture(); };
    private final Runnable changed = this::render;
    private MeetingLegacyUi ui;
    private Typeface meetingBody, meetingMedium;
    private Bitmap expandIcon, collapseIcon;
    private LinearLayout root, messages, resultCard, compactCard, chatHeader, composerRow;
    private LinearLayout compactMarker;
    private View compactCameraGap;
    private TextView compactTitle, compactMessage, proposalTitle;
    private View compactMark, compactWorkingMark;
    private HorizontalScrollView compactSuggestions;
    private Button compactExpand, compactClose, compactRetry;
    private final ArrayList<View> historyBubbles = new ArrayList<>();
    private final ArrayList<PresentationToggle> presentationToggles = new ArrayList<>();
    private final ArrayList<Button> suggestionButtons = new ArrayList<>();
    private boolean conversationExpanded, previewExpanded;
    private Boolean styledDetailPage;
    private boolean styledIslandVisible;
    private boolean styledCompactCamera;
    private boolean styledExpanded;
    private MeetingLookSystemIsland systemIsland;
    private boolean systemIslandFailed, systemRoutingWindow;
    private String systemIslandError = "";
    private String systemIslandTitle = "", systemIslandSummary = "";
    private boolean workingHeader;
    private float previewDragX, previewDragY, previewTouchX, previewTouchY, previewTouchStartX, previewTouchStartY;
    private boolean previewDragging;
    private ScrollView conversation;
    private EditText composer;
    private TextView note, screenTitle, immersiveStatus, previewScope, previewLoadingLabel, previewNotice;
    private LinearLayout previewLoading;
    private Button send, primary, stop, settings, voiceButton;
    private Button stopPreview;
    private PresentationToggle previewToggle;
    private MeetingLookPreviewWindow previewImageContainer;
    private Intent pendingPlainZoom;
    private long plainZoomDeadline;
    private boolean awaitEffectRestoration;
    private final Runnable plainZoomPoll = this::finishPlainZoom;
    private MeetingLegacyTakuCameraPreview preview;
    private MeetingLookCameraSource meetingCameraSource;
    private ImageView original, resultImage, previewPlaceholder;
    private boolean previewServiceObserved, previewStartConsumed, previewCleanupPending;
    private long previewCleanupEpoch;
    private String previewFailureState = "", previewFailureMessage = "";
    private MeetingLegacyCallTryOnService.LocalBinder service;
    private boolean bound, visible, resumed, destroyed, receiverRegistered, previewOwned;
    private boolean userLeavingPreview;
    private boolean pendingStart, requestIssued, handoff, navigated, cameraLive, comparing, suppressDraftEvents;
    private boolean waitingForCleanup;
    private final MeetingLookCameraGate cameraGate = new MeetingLookCameraGate();
    private boolean cameraAcquiring;
    private long cameraTicket;
    private Runnable cameraTimeout;
    private long originalEpoch;
    private Bitmap originalBitmap;
    private Bitmap resultBitmap;
    private long resultEpoch, renderedGeneration, renderedSequence;
    private boolean resultDecodePending, resultPollScheduled, draftInvalidated;
    private ZoomMeetingDestination destination, calendarPermissionDestination;
    private long meetingStartTimeMs, calendarLookupEpoch;
    private Boolean calendarPermissionGranted;
    private boolean calendarLookupPending;
    private boolean invalidDestination;
    private final Runnable resultPoll = () -> {
        resultPollScheduled = false; pollResultFrame(); scheduleResultPoll();
    };
    private String pendingPrompt, lastPrompt, localMessage, pendingRequest;
    private boolean startReceiptPollScheduled;
    private final Runnable startReceiptPoll = () -> { startReceiptPollScheduled = false; render(); };
    private String lastServiceState = "stopped";
    private FrameLayout voiceOverlay;
    private MeetingLookVoiceView compactVoice;
    private LinearLayout voicePanel, voiceCenter, voiceActions;
    private View voiceGlow;
    private WindowInsets lastInsets;
    private Boolean lastVoiceExpandedPresentation;
    private boolean lastCapturingPresentation;
    private TextView voiceTitle, voicePartial;
    private VoiceWaveform waveform;
    private MeetingLookSpeech speech;
    private Button voiceCancel, voiceText;
    private long speechEpoch;
    private String speechPhase = "", partial = "", inputMode = "text";
    private boolean waitingSpeechPermission;
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                if (agentSubmitPending) { close(); return; }
                cancelPlainZoom(); cancelCalendarLookup(); cancelPermissionIntent(true);
                retireRecommendation(); closeSpeech(); stopOwnedPreview(); localMessage = "Stopped while your screen is locked."; render();
            }
        }
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = (MeetingLegacyCallTryOnService.LocalBinder) binder;
            service.addListener(changed);
            if (pendingStart) ensurePermissions(); else maybeStart();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            cancelPermissionIntent(true);
            discardStartRequest();
            service = null; previewOwned = false; pendingStart = requestIssued = false;
            releaseComparison(); preview.close(null);
            localMessage = "The preview connection closed. Send your request again when ready."; render();
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved); ui = new MeetingLegacyUi(this);
        recommendationClient = new MeetingLookRecommendationClient(this);
        globalVoiceClient = new MeetingLookGlobalVoiceClient(this);
        readGlobalVoiceIntent(getIntent());
        try { destination = ZoomMeetingDestination.from(getIntent()); }
        catch (IllegalArgumentException invalid) {
            destination = ZoomMeetingDestination.from(new Intent()); invalidDestination = true;
            localMessage = "This meeting link is not supported. Return to the meeting card and open it again.";
        }
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT); getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        root = ui.column(); root.setBackgroundColor(Color.TRANSPARENT);
        root.setClipChildren(false); root.setClipToPadding(false);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            lastInsets = insets; fitContentInsets(); return insets;
        });
        buildCompactCard(); buildHeader();
        conversation = new ScrollView(this); conversation.setFillViewport(true);
        conversation.setVerticalScrollBarEnabled(false);
        conversation.setClipChildren(false); conversation.setClipToPadding(false);
        conversation.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            if (bottom - top != oldBottom - oldTop) fitPreviewSize();
        });
        messages = ui.column();
        messages.setClipChildren(false); messages.setClipToPadding(false);
        conversation.addView(messages, new ScrollView.LayoutParams(-1, -2));
        root.addView(conversation, new LinearLayout.LayoutParams(-1, 0, 1));
        addAssistantMessage("Tell Taku what you are preparing for. Review a recommendation before opening the camera.");
        buildProposalCard(); buildResultCard(); buildComposer();
        FrameLayout surface = new FrameLayout(this);
        surface.addView(root, new FrameLayout.LayoutParams(-1, -1));
        buildVoiceOverlay(surface);
        compactVoice = new MeetingLookVoiceView(this, new MeetingLookVoiceView.Listener() {
            public void expand() { setConversationExpanded(true); }
            public void cancel() { cancelVoice(); }
            public void keepTalking() { continueSpeaking(); }
            public void finish() { if (speech != null) speech.finish(); }
            public void suggestion(String value) {
                if (!allowedActions().contains("text")) return;
                typeInstead(); composer.setText(value); composer.setSelection(composer.length());
            }
            public void text() { typeInstead(); }
        });
        compactVoice.setTextActionMode(true);
        compactVoice.setSuggestions(new String[0]);
        compactVoice.setVisibility(View.GONE);
        surface.addView(compactVoice, new FrameLayout.LayoutParams(-1, -1));
        setContentView(surface);
        applyIncomingDraft(getIntent());
        applyPresentation(); root.requestApplyInsets();
        // Navigation may prefill a request but never starts capture or a paid model.
        render();
    }

    private void buildHeader() {
        LinearLayout header = chatHeader = ui.row(); header.setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(4));
        Button home = icon("⌂", "Return to the previous page"); home.setOnClickListener(view -> { if (conversationExpanded) setConversationExpanded(false); else close(); });
        header.addView(home, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        screenTitle = text(destination.title(), 18, WHITE); screenTitle.setGravity(Gravity.CENTER);
        screenTitle.setMaxLines(1); screenTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.addView(screenTitle, new LinearLayout.LayoutParams(0, ui.dp(48), 1));
        Button collapse = new PresentationToggle(this);
        collapse.setOnClickListener(view -> setConversationExpanded(!conversationExpanded));
        header.addView(collapse, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        root.addView(header, new LinearLayout.LayoutParams(-1, ui.dp(56)));
    }

    private void buildCompactCard() {
        compactCard = ui.column();
        compactCard.setPadding(ui.dp(14), ui.dp(5), ui.dp(14), ui.dp(14));
        compactCard.setBackground(ui.rounded(0xff101112, 0, 40));
        compactCard.setClipToOutline(false);
        LinearLayout marker = compactMarker = ui.row(); marker.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout mark = new FrameLayout(this);
        compactMark = MeetingLookHeaderStyle.listeningMark(this);
        compactWorkingMark = new MeetingLegacyShoppingIslandStyle.Dots(this);
        compactWorkingMark.setVisibility(View.GONE);
        mark.addView(compactMark, new FrameLayout.LayoutParams(-1, -1));
        mark.addView(compactWorkingMark, new FrameLayout.LayoutParams(-1, -1));
        marker.addView(mark, new LinearLayout.LayoutParams(ui.dp(36), ui.dp(40)));
        compactCameraGap = new View(this);
        marker.addView(compactCameraGap, new LinearLayout.LayoutParams(0, 0));
        compactTitle = text("Taku is here, how can I help you?", 18, Color.WHITE);
        compactTitle.setGravity(Gravity.CENTER_VERTICAL);
        compactTitle.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        compactTitle.setMaxLines(2);
        compactTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        marker.addView(compactTitle, new LinearLayout.LayoutParams(0, -2, 1));
        compactExpand = new PresentationToggle(this);
        compactExpand.setOnClickListener(view -> setConversationExpanded(!conversationExpanded));
        marker.addView(compactExpand, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        compactClose = icon("×", "Close meeting look");
        compactClose.setOnClickListener(view -> close());
        marker.addView(compactClose, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        ui.add(compactCard, marker);
        compactMessage = text("", 14, WHITE);
        compactMessage.setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(4));
        compactMessage.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(compactCard, compactMessage);
        compactRetry = pill("Try again", false);
        compactRetry.setVisibility(View.GONE);
        compactRetry.setOnClickListener(view -> {
            if (agentSubmitPending && agentSubmitDelayed) submitPrompt(composer.getText().toString());
            else retryRecommendation();
        });
        compactCard.addView(compactRetry, new LinearLayout.LayoutParams(-1, ui.dp(40)));
        compactSuggestions = suggestions();
        compactCard.addView(compactSuggestions, new LinearLayout.LayoutParams(-1, ui.dp(40)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.gravity = Gravity.CENTER_HORIZONTAL;
        params.setMargins(ui.dp(8), 0, ui.dp(8), ui.dp(4));
        root.addView(compactCard, params);
    }

    private HorizontalScrollView suggestions() {
        HorizontalScrollView scroll = new HorizontalScrollView(this); scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER); scroll.setClipToPadding(false);
        LinearLayout row = ui.row();
        String[] labels = {"Prepare for a meeting", "Try a formal look", "Polish my outfit"};
        for (String label : labels) {
            Button chip = MeetingLookHeaderStyle.suggestion(this, label, bodyTypeface(true));
            chip.setOnClickListener(view -> {
                if (invalidDestination || !allowedActions().contains("text")) return;
                if (!speechPhase.isEmpty()) typeInstead();
                composer.setText(label); composer.setSelection(composer.length());
                composer.requestFocus();
            });
            suggestionButtons.add(chip);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, ui.dp(40));
            params.rightMargin = ui.dp(8); row.addView(chip, params);
        }
        scroll.addView(row, new HorizontalScrollView.LayoutParams(-2, -1)); return scroll;
    }

    /** Presentation only: keep the same camera, service, speech, draft and message Views attached. */
    private void setConversationExpanded(boolean expanded) {
        if (destroyed || conversationExpanded == expanded && !previewExpanded) return;
        releaseComparison(); conversationExpanded = expanded; previewExpanded = false; interaction.consume();
        applyPresentation(); render();
        scrollToLatest();
    }

    private void setPreviewExpanded(boolean expanded) {
        if (previewExpanded == expanded || !canTogglePreview()) return;
        releaseComparison();
        previewImageContainer.transition(expanded, () -> {
            previewExpanded = expanded;
            interaction.consume();
            applyPresentation();
            render();
            scrollToLatest();
        });
    }

    private boolean canTogglePreview() {
        return visible && resumed && !destroyed && !handoff && pendingPlainZoom == null
                && speechPhase.isEmpty() && !permissionGate.waiting() && !meetingContext.pending()
                && resultCard.getVisibility() == View.VISIBLE;
    }

    private void applyPresentation() {
        if (root == null) return;
        boolean detailPage = isDetailPage();
        boolean islandVisible = isMeetingLookIsland();
        boolean compactCamera = isCompactCamera();
        boolean expandedWorking = workingHeader;
        boolean showConversation = conversationExpanded && !previewExpanded && !compactCamera;
        boolean fullScreen = previewExpanded || showConversation;
        if (previewExpanded) root.setBackgroundColor(Color.BLACK);
        else if (showConversation) root.setBackgroundColor(WALL);
        else if (islandVisible) root.setBackgroundColor(Color.TRANSPARENT);
        else root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x52e3e3e3, 0xffe3e3e3}));
        styledDetailPage = detailPage;
        styledIslandVisible = islandVisible;
        styledCompactCamera = compactCamera;
        styledExpanded = conversationExpanded;
        screenTitle.setText(genericEntry ? "Taku" : "Meeting look");
        for (View bubble : historyBubbles) {
            bubble.setVisibility(showConversation ? View.VISIBLE : View.GONE);
        }
        messages.setPadding(previewExpanded ? 0 : ui.dp(12), previewExpanded ? 0 : ui.dp(compactCamera ? 12 : 8),
                previewExpanded ? 0 : ui.dp(12), previewExpanded ? 0 : ui.dp(16));
        compactCard.setBackground(ui.rounded(0xff101112, 0, 40));
        compactCard.setPadding(ui.dp(14), ui.dp(5), ui.dp(14), ui.dp(14));
        LinearLayout.LayoutParams islandFrame = (LinearLayout.LayoutParams) compactCard.getLayoutParams();
        int islandWidth = -1;
        int leftMargin = ui.dp(8), rightMargin = ui.dp(8);
        if (islandFrame.width != islandWidth || islandFrame.leftMargin != leftMargin
                || islandFrame.rightMargin != rightMargin) {
            islandFrame.width = islandWidth;
            islandFrame.gravity = Gravity.START;
            islandFrame.leftMargin = leftMargin; islandFrame.rightMargin = rightMargin;
            compactCard.setLayoutParams(islandFrame);
        }
        View mark = (View) compactMark.getParent();
        LinearLayout.LayoutParams markFrame = (LinearLayout.LayoutParams) mark.getLayoutParams();
        int markHeight = ui.dp(expandedWorking ? 32 : 40);
        int markWidth = ui.dp(expandedWorking ? 32 : 36);
        if (markFrame.height != markHeight || markFrame.width != markWidth) {
            markFrame.height = markHeight;
            markFrame.width = markWidth;
            mark.setLayoutParams(markFrame);
        }
        LinearLayout.LayoutParams gap = (LinearLayout.LayoutParams) compactCameraGap.getLayoutParams();
        int gapWidth = 0;
        if (gap.width != gapWidth) { gap.width = gapWidth; compactCameraGap.setLayoutParams(gap); }
        compactTitle.setTextSize(18);
        compactTitle.setTextColor(Color.WHITE);
        compactTitle.setMaxLines(expandedWorking ? 1 : 2);
        compactMessage.setTextSize(14); compactMessage.setTextColor(WHITE);
        compactMessage.setLineHeight(ui.dp(20));
        compactMessage.setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(4));
        if (expandedWorking) {
            MeetingLookHeaderStyle.workingText(compactTitle, compactMessage);
            compactMessage.setPadding(0, ui.dp(4), 0, 0);
        }
        LinearLayout.LayoutParams titleFrame = (LinearLayout.LayoutParams) compactTitle.getLayoutParams();
        int titleGap = expandedWorking ? ui.dp(4) : 0;
        if (titleFrame.leftMargin != titleGap) { titleFrame.leftMargin = titleGap; compactTitle.setLayoutParams(titleFrame); }
        for (View control : new View[]{compactExpand, compactClose}) {
            LinearLayout.LayoutParams controlFrame = (LinearLayout.LayoutParams) control.getLayoutParams();
            int size = ui.dp(expandedWorking ? 32 : 44);
            if (controlFrame.width != size || controlFrame.height != size) {
                controlFrame.width = controlFrame.height = size; control.setLayoutParams(controlFrame);
            }
        }
        compactMarker.setGravity(Gravity.CENTER_VERTICAL);
        proposalImage.setVisibility(conversationExpanded ? View.VISIBLE : View.GONE);
        resultCard.setTranslationX(previewExpanded ? 0 : previewDragX);
        resultCard.setTranslationY(previewExpanded ? 0 : previewDragY);
        resultImage.setScaleType(compactCamera ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        original.setScaleType(resultImage.getScaleType());
        primary.setMinWidth(previewExpanded ? ui.dp(200) : 0);
        fitPreviewSize();
        if (composerRow != null) {
            composerRow.setBackground(ui.rounded(conversationExpanded ? 0x14ffffff : 0xefffffff,
                    conversationExpanded ? 0x1fffffff : 0x00ffffff, 32));
            composer.setTextColor(conversationExpanded ? WHITE : 0xff1b1b1b);
            composer.setHintTextColor(conversationExpanded ? 0xff777777 : 0xff999999);
        }
        if (voiceOverlay != null) voiceOverlay.setBackgroundColor(Color.TRANSPARENT);
        if (voicePartial != null) voicePartial.setTextColor(conversationExpanded ? WHITE : 0xff1b1b1b);
        if (waveform != null) waveform.invalidate();
        if (voiceCancel != null) styleVoiceAction(voiceCancel);
        if (voiceText != null) styleVoiceAction(voiceText);
        if (stop != null) styleVoiceAction(stop);
        if (settings != null) styleVoiceAction(settings);
        getWindow().setStatusBarColor(fullScreen ? WALL : Color.TRANSPARENT);
        getWindow().setNavigationBarColor(previewExpanded ? Color.BLACK : fullScreen ? WALL : Color.TRANSPARENT);
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        int oldFlags = attributes.flags;
        float oldDim = attributes.dimAmount;
        int oldCutout = attributes.layoutInDisplayCutoutMode;
        boolean blurChanged = false;
        attributes.dimAmount = 0;
        attributes.flags &= ~WindowManager.LayoutParams.FLAG_DIM_BEHIND;
        if (fullScreen || usesSystemIsland()) attributes.flags &= ~WindowManager.LayoutParams.FLAG_FULLSCREEN;
        else attributes.flags |= WindowManager.LayoutParams.FLAG_FULLSCREEN;
        attributes.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        if (Build.VERSION.SDK_INT >= 31) {
            boolean blur = !fullScreen && !islandVisible;
            if (blur) attributes.flags |= WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
            else attributes.flags &= ~WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
            int radius = blur ? ui.dp(24) : 0;
            blurChanged = attributes.getBlurBehindRadius() != radius;
            if (blurChanged) attributes.setBlurBehindRadius(radius);
        }
        if (blurChanged || oldFlags != attributes.flags || oldDim != attributes.dimAmount
                || oldCutout != attributes.layoutInDisplayCutoutMode) getWindow().setAttributes(attributes);
        for (PresentationToggle toggle : presentationToggles) {
            toggle.refreshIcon();
        }
        applySystemBars(fullScreen);
        root.requestApplyInsets();
        if (voiceOverlay != null) voiceOverlay.requestApplyInsets();
        fitVoicePresentation();
    }

    private void applySystemBars(boolean fullScreen) {
        if (!root.isAttachedToWindow()) return;
        if (getWindow().getInsetsController() != null) {
            if (previewExpanded || usesSystemIsland()) {
                getWindow().getInsetsController().setSystemBarsBehavior(
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                getWindow().getInsetsController().show(WindowInsets.Type.systemBars());
            } else {
                getWindow().getInsetsController().show(WindowInsets.Type.navigationBars());
                if (fullScreen) getWindow().getInsetsController().show(WindowInsets.Type.statusBars());
                else getWindow().getInsetsController().hide(WindowInsets.Type.statusBars());
            }
            getWindow().getInsetsController().setSystemBarsAppearance(
                    fullScreen ? 0 : android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
    }

    private void fitContentInsets() {
        if (root == null || lastInsets == null) return;
        android.graphics.Insets safe = lastInsets.getInsets(WindowInsets.Type.systemBars()
                | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
        int cutout = lastInsets.getInsets(WindowInsets.Type.displayCutout()).top;
        int previewControlsTop = ui.dp(8) + (previewExpanded ? cutout : 0);
        setPreviewControlTop(stopPreview, previewControlsTop);
        setPreviewControlTop(previewToggle, previewControlsTop);
        View previewActions = (View) primary.getParent();
        FrameLayout.LayoutParams actions = (FrameLayout.LayoutParams) previewActions.getLayoutParams();
        int actionBottom = previewExpanded ? safe.bottom + ui.dp(24) : ui.dp(12);
        if (actions.bottomMargin != actionBottom) { actions.bottomMargin = actionBottom; previewActions.setLayoutParams(actions); }
        int top = previewExpanded ? 0 : conversationExpanded ? safe.top : isCompactCamera() ? safe.top + ui.dp(8)
                : isMeetingLookIsland() ? ui.dp((int) MeetingLookVoiceGeometry.CARD_TOP) : 0;
        int bottom = (previewExpanded ? 0 : safe.bottom)
                + (conversationExpanded && !speechPhase.isEmpty() ? ui.dp(220) : 0);
        if (root.getPaddingLeft() != safe.left || root.getPaddingTop() != top
                || root.getPaddingRight() != safe.right || root.getPaddingBottom() != bottom)
            root.setPadding(safe.left, top, safe.right, bottom);
        int cardTop = Math.max(ui.dp(8), cutout - ui.dp(52));
        if (voicePanel != null && voicePanel.getPaddingTop() != cardTop)
            voicePanel.setPadding(ui.dp(16), cardTop, 0, ui.dp(16));
    }

    private void setPreviewControlTop(View control, int top) {
        if (control == null) return;
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) control.getLayoutParams();
        if (params.topMargin == top) return;
        params.topMargin = top;
        control.setLayoutParams(params);
    }

    private void fitVoicePresentation() {
        if (voiceOverlay == null) return;
        boolean capturing = !speechPhase.isEmpty();
        boolean islandVisible = isMeetingLookIsland();
        // With no system host, collapsing the visible fallback must leave native controls.
        compactCard.setVisibility(hasMeetingLookTask() && (!systemIslandFailed || isCompactCamera())
                || previewExpanded || conversationExpanded && !islandVisible ? View.GONE
                : capturing ? View.INVISIBLE : View.VISIBLE);
        chatHeader.setVisibility(!previewExpanded && conversationExpanded ? View.VISIBLE : View.GONE);
        composerRow.setVisibility(capturing || previewExpanded || islandVisible && !conversationExpanded
                || isCompactCamera() ? View.GONE : View.VISIBLE);
        boolean proposalVisible = proposalCard.getVisibility() == View.VISIBLE;
        compactSuggestions.setVisibility(islandVisible ? View.GONE : View.VISIBLE);
        compactTitle.setVisibility(proposalVisible ? View.INVISIBLE : View.VISIBLE);
        compactExpand.setVisibility((!islandVisible || proposalVisible || agentEntry && !isCompactCamera())
                ? View.VISIBLE : View.GONE);
        compactClose.setVisibility(islandVisible && !proposalVisible && !agentEntry && !isCompactCamera()
                ? View.VISIBLE : View.GONE);
        // Only the real caller page belongs beneath compact speech. Keep this
        // Activity's existing View tree attached, without painting it twice.
        conversation.setAlpha(capturing && !conversationExpanded ? 0f : 1f);
        if (lastVoiceExpandedPresentation != null && lastVoiceExpandedPresentation == conversationExpanded
                && lastCapturingPresentation == capturing) { fitContentInsets(); return; }
        lastVoiceExpandedPresentation = conversationExpanded; lastCapturingPresentation = capturing;
        if (voicePanel != null) voicePanel.setVisibility(View.GONE);
        if (voiceGlow != null) voiceGlow.setVisibility(View.GONE);
        if (voiceCenter != null) {
            FrameLayout.LayoutParams center = (FrameLayout.LayoutParams) voiceCenter.getLayoutParams();
            center.gravity = conversationExpanded ? Gravity.BOTTOM : Gravity.CENTER;
            center.bottomMargin = conversationExpanded ? ui.dp(88) : 0; voiceCenter.setLayoutParams(center);
        }
        if (voiceActions != null) {
            FrameLayout.LayoutParams actions = (FrameLayout.LayoutParams) voiceActions.getLayoutParams();
            actions.bottomMargin = conversationExpanded ? ui.dp(24) : ui.dp(56); voiceActions.setLayoutParams(actions);
        }
        if (waveform != null) {
            LinearLayout.LayoutParams wave = (LinearLayout.LayoutParams) waveform.getLayoutParams();
            wave.height = ui.dp(conversationExpanded ? 48 : 72); waveform.setLayoutParams(wave);
        }
        if (voicePartial != null) {
            voicePartial.setMaxLines(conversationExpanded ? 2 : 5);
            voicePartial.setEllipsize(android.text.TextUtils.TruncateAt.END);
        }
        fitContentInsets();
    }

    private void styleVoiceAction(Button button) {
        boolean fullScreen = conversationExpanded || previewExpanded;
        button.setTextColor(fullScreen ? WHITE : 0xff1b1b1b);
        button.setBackground(ui.rounded(fullScreen ? 0x14ffffff : 0xbfffffff, 0, 9999));
    }

    private void buildProposalCard() {
        proposalCard = ui.column();
        proposalCard.setBackgroundColor(Color.TRANSPARENT);
        proposalCard.setPadding(0, 0, 0, 0);
        proposalTitle = text("Meeting look", 16, 0xebffffff);
        proposalTitle.setMaxLines(3);
        proposalTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        proposalTitle.setPadding(0, 0, 0, ui.dp(10));
        ui.add(proposalCard, proposalTitle);
        proposalImage = new ImageView(this);
        proposalImage.setScaleType(ImageView.ScaleType.CENTER_CROP);
        proposalImage.setContentDescription("Recommended garment image for this outfit");
        proposalImage.setBackground(ui.rounded(0xff242424, 0, 10));
        proposalImage.setClipToOutline(true);
        proposalCard.addView(proposalImage, new LinearLayout.LayoutParams(-1, ui.dp(242)));
        ui.space(proposalCard, 10);
        LinearLayout actions = ui.row();
        anotherProposal = pill(CHANGE_OUTFIT_LABEL, false);
        anotherProposal.setBackground(ui.rounded(0xff373737, 0, 9999));
        anotherProposal.setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(8));
        anotherProposal.setOnClickListener(view -> requestAnotherProposal());
        tryProposal = pill(TRY_OUTFIT_LABEL, true);
        tryProposal.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8));
        tryProposal.setOnClickListener(view -> acceptCurrentProposal());
        actions.addView(anotherProposal, new LinearLayout.LayoutParams(-2, ui.dp(40)));
        LinearLayout.LayoutParams next = new LinearLayout.LayoutParams(-2, ui.dp(40)); next.leftMargin = ui.dp(8);
        actions.addView(tryProposal, next); ui.add(proposalCard, actions);
        messages.addView(proposalCard, new LinearLayout.LayoutParams(-1, -2));
        proposalCard.setVisibility(View.GONE);
    }

    private boolean isDetailPage() {
        return proposalCard != null && proposalCard.getVisibility() == View.VISIBLE
                || resultCard != null && resultCard.getVisibility() == View.VISIBLE;
    }

    private boolean isCompactCamera() {
        return !previewExpanded && resultCard != null && resultCard.getVisibility() == View.VISIBLE;
    }

    private boolean hasMeetingLookTask() {
        return agentEntry || lastUserRequest != null || recommending || confirmingProposal || garmentPreparing
                || generalHandoff || handoff || pendingPlainZoom != null || isDetailPage();
    }

    private boolean usesSystemIsland() {
        return visible && resumed && !destroyed && !isFinishing() && !systemIslandFailed && hasMeetingLookTask()
                && !conversationExpanded && !previewExpanded && !isCompactCamera() && speechPhase.isEmpty()
                && !permissionGate.waiting() && !meetingContext.pending() && calendarPermissionDestination == null;
    }

    private void ensureSystemIsland() {
        if (systemIsland != null || destroyed) return;
        systemIsland = new MeetingLookSystemIsland(this, new MeetingLookSystemIsland.Listener() {
            @Override public void onAction(String requestId, String action) {
                respondInteraction(requestId, action, "submit".equals(action) ? composer.getText().toString() : null);
            }
            @Override public void onChanged() {
                main.post(() -> { if (!destroyed) render(); });
            }
            @Override public void onUnavailable(String reason) {
                if (destroyed) return;
                systemIslandFailed = true; systemIslandError = reason;
                conversationExpanded = true;
                localMessage = "Could not show the system controls. You can continue here or go back to cancel.";
                main.post(() -> { if (!destroyed) { applyPresentation(); render(); } });
            }
        });
    }

    private void syncSystemIsland() {
        boolean wanted = usesSystemIsland();
        if (!wanted) {
            if (systemIsland != null) systemIsland.dismiss();
            applyRoutingWindow(false);
            return;
        }
        ensureSystemIsland();
        MeetingLookProposalState.Proposal proposal = proposalState.proposal();
        ArrayList<SurfaceSpec.Action> actions = new ArrayList<>();
        List<String> allowed = availableInteractionActions();
        String phase, title, summary;
        String presentationStyle = "standard", headerActionId = "";
        boolean expanded = false;
        if (proposal != null && "proposal_ready".equals(proposalState.phase()) && !confirmingProposal) {
            phase = "proposal-" + proposal.id;
            String occasion = lastUserRequest == null ? "" : lastUserRequest.toLowerCase(java.util.Locale.ROOT);
            title = occasion.contains("interview") || occasion.contains("面试")
                    ? "Try on a professional outfit for your interview?"
                    : "Try on a professional outfit for your meeting?";
            summary = ""; expanded = true; presentationStyle = "compact-choice";
            if (allowed.contains("anotherProposal")) actions.add(new SurfaceSpec.Action("anotherProposal", CHANGE_OUTFIT_LABEL, false));
            if (allowed.contains("acceptProposal")) actions.add(new SurfaceSpec.Action("acceptProposal", TRY_OUTFIT_LABEL, true));
            if (allowed.contains("openConversation")) headerActionId = "openConversation";
        } else if (agentSubmitPending && agentSubmitDelayed) {
            phase = "entry-recovery"; title = "Continue preparation";
            summary = "Your request is ready. Continue to prepare the outfit."; expanded = true;
            if (allowed.contains("submit")) actions.add(new SurfaceSpec.Action("submit", "Continue", true));
            if (allowed.contains("cancel")) actions.add(new SurfaceSpec.Action("cancel", "Cancel", false));
        } else if (!recommending && !garmentPreparing && !confirmingProposal
                && !generalHandoff && !handoff && pendingPlainZoom == null && !agentSubmitPending) {
            phase = "outcome";
            title = recommendationQuestion != null ? "More details needed" : "Outfit preparation";
            summary = localMessage != null ? localMessage : "Preparation has ended. You can try again."; expanded = true;
            if (allowed.contains("retryRecommendation")) actions.add(new SurfaceSpec.Action("retryRecommendation", "Try again", true));
            if (allowed.contains("cancel")) actions.add(new SurfaceSpec.Action("cancel", "Cancel", false));
        } else {
            phase = handoff || pendingPlainZoom != null ? "handoff" : "working";
            title = handoff || pendingPlainZoom != null ? "Opening Zoom…" : "Preparing…";
            summary = agentSubmitPending ? "Waiting for your preparation request…"
                    : garmentPreparing ? "Creating your outfit…" : confirmingProposal ? "Preparing your private preview…"
                    : generalHandoff ? "Opening your conversation…" : "Choosing an outfit…";
            if (recommending && retryingRecommendation) {
                title = summary;
                summary = "";
                expanded = true;
            }
            if (allowed.contains("cancel")) actions.add(new SurfaceSpec.Action("cancel", "Cancel", false));
        }
        if (actions.size() < 3 && allowed.contains("openConversation"))
            actions.add(new SurfaceSpec.Action("openConversation", "Details", false));
        systemIslandTitle = title; systemIslandSummary = summary;
        systemIsland.show(interaction.requestId(), phase, title, summary, actions, expanded,
                presentationStyle, headerActionId);
        applyRoutingWindow(true);
    }

    /** Only system Surfaces draws task chrome while this routing Activity remains resumed. */
    private void applyRoutingWindow(boolean routing) {
        root.setVisibility(routing ? View.INVISIBLE : View.VISIBLE);
        if (systemRoutingWindow == routing) return;
        systemRoutingWindow = routing;
        WindowManager.LayoutParams attributes = getWindow().getAttributes();
        if (routing) {
            attributes.width = attributes.height = 1;
            attributes.gravity = Gravity.TOP | Gravity.LEFT;
            attributes.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            attributes.flags &= ~WindowManager.LayoutParams.FLAG_FULLSCREEN;
        } else {
            attributes.width = attributes.height = WindowManager.LayoutParams.MATCH_PARENT;
            attributes.gravity = Gravity.FILL;
            attributes.flags &= ~(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        }
        getWindow().setAttributes(attributes);
        applySystemBars(previewExpanded || conversationExpanded && !isCompactCamera());
    }

    private MeetingLegacyShoppingIslandGeometry.Display islandDisplay() {
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        int width = root.getWidth() > 0 ? root.getWidth() : metrics.widthPixels;
        int height = root.getHeight() > 0 ? root.getHeight() : metrics.heightPixels;
        android.graphics.Insets safe = lastInsets == null ? android.graphics.Insets.NONE
                : lastInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        android.graphics.Rect hole = new android.graphics.Rect();
        if (lastInsets != null && lastInsets.getDisplayCutout() != null) {
            for (android.graphics.Rect candidate : lastInsets.getDisplayCutout().getBoundingRects()) {
                if (candidate.top <= safe.top && candidate.centerX() >= width / 4
                        && candidate.centerX() <= width * 3 / 4) { hole.set(candidate); break; }
            }
        }
        return new MeetingLegacyShoppingIslandGeometry.Display(width, height, safe.left, safe.top, safe.right, safe.bottom,
                hole.left, hole.top, hole.right, hole.bottom);
    }

    private RectF systemCameraAnchor() {
        if (Build.VERSION.SDK_INT < 31) return null;
        android.view.DisplayCutout cutout = getWindowManager().getMaximumWindowMetrics().getWindowInsets().getDisplayCutout();
        android.graphics.Path path = cutout == null ? null : cutout.getCutoutPath();
        if (path == null || path.isEmpty()) return null;
        RectF bounds = new RectF(); path.computeBounds(bounds, true);
        // A safe status-bar rectangle is not a camera. Use the physical path only.
        android.graphics.Rect display = getWindowManager().getMaximumWindowMetrics().getBounds();
        float density = getResources().getDisplayMetrics().density;
        return !bounds.isEmpty() && bounds.height() <= 48 * density
                && bounds.centerX() >= display.width() / 4f && bounds.centerX() <= display.width() * .75f
                ? bounds : null;
    }

    private boolean isMeetingLookIsland() {
        return agentEntry || isDetailPage() || recommending || confirmingProposal || garmentPreparing || generalHandoff
                || handoff || pendingPlainZoom != null;
    }

    private boolean canRetryAgentRecommendation() {
        return agentEntry && !agentSubmitPending && !isDetailPage() && !recommending && !confirmingProposal
                && !generalHandoff && lastUserRequest != null && localMessage != null && recommendationQuestion == null;
    }

    private void buildResultCard() {
        resultCard = ui.column();
        resultCard.setClipChildren(false); resultCard.setClipToPadding(false);
        MeetingLookPreviewWindow image = previewImageContainer = new MeetingLookPreviewWindow(this);
        image.bindSystemAnchor(this::systemCameraAnchor);
        image.setOnClickListener(view -> setPreviewExpanded(!previewExpanded));
        image.setOnTouchListener(this::moveFloatingPreview);
        preview = new MeetingLegacyTakuCameraPreview(this, (detail, showingFrames) -> {
            cameraLive = showingFrames;
            if (showingFrames && pendingStart && cameraAcquiring && visible && resumed && !destroyed && !handoff) {
                if (cameraGate.ready(cameraTicket, SystemClock.elapsedRealtime())) main.post(this::maybeStart);
            } else if (!showingFrames && !detail.startsWith("Opening")) {
                localMessage = detail;
                if (cameraAcquiring) { stopOwnedPreview(); localMessage = detail; }
            }
            render();
        }, true);
        meetingCameraSource = new MeetingLookCameraSource(preview::latestDirectFrame);
        image.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        previewPlaceholder = new ImageView(this); previewPlaceholder.setScaleType(ImageView.ScaleType.FIT_CENTER);
        previewPlaceholder.setContentDescription("Confirmed garment reference only; live try-on has ended");
        image.addView(previewPlaceholder, new FrameLayout.LayoutParams(-1, -1)); previewPlaceholder.setVisibility(View.GONE);
        resultImage = new ImageView(this); resultImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        // MeetingLegacyTakuCameraPreview is front-only. Match its one UI mirror without changing any returned JPEG bytes.
        resultImage.setScaleX(-1f);
        resultImage.setBackgroundColor(0xff000000); resultImage.setVisibility(View.INVISIBLE);
        resultImage.setContentDescription("Your generated live meeting look");
        image.addView(resultImage, new FrameLayout.LayoutParams(-1, -1));
        original = new ImageView(this); original.setScaleType(ImageView.ScaleType.FIT_CENTER);
        original.setScaleX(-1f);
        original.setBackgroundColor(0xff000000); original.setVisibility(View.INVISIBLE);
        original.setContentDescription("Original live camera image while comparison is held");
        image.addView(original, new FrameLayout.LayoutParams(-1, -1));
        previewLoading = new LinearLayout(this);
        previewLoading.setGravity(Gravity.CENTER_VERTICAL);
        previewLoading.setPadding(ui.dp(12), ui.dp(8), ui.dp(12), ui.dp(8));
        previewLoading.setBackground(ui.rounded(0xf21b1b1b, 0, 24));
        ProgressBar loadingSpinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        loadingSpinner.setIndeterminateTintList(ColorStateList.valueOf(Color.WHITE));
        loadingSpinner.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams spinnerParams = new LinearLayout.LayoutParams(ui.dp(16), ui.dp(16));
        spinnerParams.setMarginEnd(ui.dp(8));
        previewLoading.addView(loadingSpinner, spinnerParams);
        previewLoadingLabel = text("", 14, Color.WHITE);
        previewLoadingLabel.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        previewLoading.addView(previewLoadingLabel);
        FrameLayout.LayoutParams loadingParams = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        loadingParams.setMargins(ui.dp(12), 0, ui.dp(12), 0);
        image.addView(previewLoading, loadingParams);
        previewLoading.setVisibility(View.GONE);
        previewToggle = new PresentationToggle(this, true);
        previewToggle.setBackgroundColor(Color.TRANSPARENT);
        previewToggle.setOnClickListener(view -> setPreviewExpanded(!previewExpanded));
        FrameLayout.LayoutParams toggleParams = new FrameLayout.LayoutParams(ui.dp(44), ui.dp(44), Gravity.TOP | Gravity.END);
        toggleParams.setMargins(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        image.addView(previewToggle, toggleParams);
        immersiveStatus = text(MeetingLookPreviewStatus.ZOOM_HANDOFF_LOADING, 18, Color.WHITE);
        immersiveStatus.setGravity(Gravity.CENTER);
        immersiveStatus.setBackgroundColor(Color.BLACK);
        immersiveStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        image.addView(immersiveStatus, new FrameLayout.LayoutParams(-1, -1));
        immersiveStatus.setVisibility(View.GONE);
        LinearLayout.LayoutParams video = new LinearLayout.LayoutParams(-1, ui.dp(300));
        video.gravity = Gravity.CENTER_HORIZONTAL;
        resultCard.addView(image, video);
        LinearLayout previewActions = ui.column();
        previewActions.setGravity(Gravity.CENTER_HORIZONTAL);
        previewNotice = text("", 14, Color.WHITE);
        previewNotice.setGravity(Gravity.CENTER);
        previewNotice.setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8));
        previewNotice.setBackground(ui.rounded(0xf21b1b1b, 0, 16));
        previewNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        previewNotice.setVisibility(View.GONE);
        LinearLayout.LayoutParams noticeParams = new LinearLayout.LayoutParams(-2, -2);
        noticeParams.bottomMargin = ui.dp(8);
        previewActions.addView(previewNotice, noticeParams);
        previewScope = text("Private preview in Taku", 13, Color.WHITE);
        previewScope.setGravity(Gravity.CENTER);
        previewScope.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5));
        previewScope.setBackground(ui.rounded(0xe6101010, 0, 16));
        previewScope.setVisibility(View.GONE);
        LinearLayout.LayoutParams scopeParams = new LinearLayout.LayoutParams(-2, -2);
        scopeParams.bottomMargin = ui.dp(8);
        previewActions.addView(previewScope, scopeParams);
        primary = pill("Open Zoom", true);
        primary.setMinWidth(ui.dp(200));
        primary.setOnClickListener(view -> {
            if (canRetryAcceptedPreview()) startAcceptedPreview();
            else if (service != null && service.snapshot().lookConfirmed) openZoom(); else confirmLook();
        });
        primary.setVisibility(View.GONE);
        previewActions.addView(primary, new LinearLayout.LayoutParams(-2, ui.dp(44)));
        FrameLayout.LayoutParams actionParams = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        actionParams.bottomMargin = ui.dp(24);
        actionParams.leftMargin = actionParams.rightMargin = ui.dp(8);
        image.addView(previewActions, actionParams);
        stopPreview = pill("×", false);
        stopPreview.setTextSize(24);
        stopPreview.setContentDescription("Stop preview");
        stopPreview.setBackgroundColor(Color.TRANSPARENT);
        stopPreview.setOnClickListener(view -> close());
        FrameLayout.LayoutParams stopParams = new FrameLayout.LayoutParams(ui.dp(44), ui.dp(44), Gravity.TOP | Gravity.START);
        stopParams.setMarginStart(ui.dp(8)); stopParams.topMargin = ui.dp(8);
        image.addView(stopPreview, stopParams);
        messages.addView(resultCard, new LinearLayout.LayoutParams(-1, -2));
        resultCard.setVisibility(View.GONE);
        note = text("", 14, MUTED); note.setPadding(ui.dp(10), ui.dp(12), ui.dp(10), ui.dp(8));
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE); ui.add(messages, note);
        settings = pill("Connection settings", false);
        settings.setOnClickListener(view -> { stopOwnedPreview(); startActivity(new Intent(this, TryOnActivity.class)); });
        ui.add(messages, settings); settings.setVisibility(View.GONE);
        stop = pill("Stop meeting effect", false); stop.setOnClickListener(view -> stopPressed());
        ui.add(messages, stop); stop.setVisibility(View.GONE);
    }

    private void fitPreviewSize() {
        if (previewImageContainer == null || conversation == null) return;
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        if (systemRoutingWindow) return;
        int viewport = conversation.getHeight() > ui.dp(160) ? conversation.getHeight() : metrics.heightPixels;
        int width = root.getWidth() > ui.dp(160) ? root.getWidth() : metrics.widthPixels;
        int compactWidth = Math.min(width - ui.dp(24), Math.max(ui.dp(160), Math.round(width * .5f)));
        int frameWidth = previewExpanded ? -1 : compactWidth;
        int immersiveHeight = root.getHeight() > 0 ? root.getHeight() : metrics.heightPixels;
        int height = previewExpanded ? immersiveHeight
                : Math.max(ui.dp(120), Math.min(Math.round(compactWidth * 1.2f), viewport - ui.dp(20)));
        LinearLayout.LayoutParams frame = (LinearLayout.LayoutParams) previewImageContainer.getLayoutParams();
        if (frame.height != height || frame.width != frameWidth) {
            frame.height = height;
            frame.width = frameWidth;
            previewImageContainer.setLayoutParams(frame);
        }
        LinearLayout.LayoutParams garment = (LinearLayout.LayoutParams) proposalImage.getLayoutParams();
        int garmentHeight = Math.max(ui.dp(130), Math.round((width - ui.dp(64)) * .56f));
        if (garment.height != garmentHeight) {
            garment.height = garmentHeight;
            proposalImage.setLayoutParams(garment);
        }
    }

    /** Move only presentation; the same camera, result Views and confirmed look stay attached. */
    private boolean moveFloatingPreview(View view, MotionEvent event) {
        if (previewExpanded || !canTogglePreview()) {
            view.getParent().requestDisallowInterceptTouchEvent(false);
            previewDragging = false;
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                previewImageContainer.settle();
                previewTouchX = event.getRawX(); previewTouchY = event.getRawY();
                previewTouchStartX = previewDragX; previewTouchStartY = previewDragY;
                previewDragging = false;
                view.getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                float dx = event.getRawX() - previewTouchX, dy = event.getRawY() - previewTouchY;
                if (!previewDragging && Math.hypot(dx, dy) < ViewConfiguration.get(this).getScaledTouchSlop()) return true;
                previewDragging = true;
                placeFloatingPreview(previewTouchStartX + dx, previewTouchStartY + dy);
                return true;
            case MotionEvent.ACTION_UP:
                view.getParent().requestDisallowInterceptTouchEvent(false);
                if (!previewDragging) view.performClick();
                previewDragging = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                view.getParent().requestDisallowInterceptTouchEvent(false);
                previewDragging = false;
                return true;
            default: return true;
        }
    }

    private void placeFloatingPreview(float translationX, float translationY) {
        int[] position = new int[2]; previewImageContainer.getLocationInWindow(position);
        MeetingLegacyShoppingIslandGeometry.Display display = islandDisplay();
        float baseX = position[0] - resultCard.getTranslationX();
        float baseY = position[1] - resultCard.getTranslationY();
        float minimumX = display.insetLeft() + ui.dp(8) - baseX;
        float minimumY = display.insetTop() + ui.dp(8) - baseY;
        previewDragX = Math.max(minimumX, Math.min(translationX,
                Math.max(minimumX, display.width() - display.insetRight() - ui.dp(8) - previewImageContainer.getWidth() - baseX)));
        previewDragY = Math.max(minimumY, Math.min(translationY,
                Math.max(minimumY, display.height() - display.insetBottom() - ui.dp(8) - previewImageContainer.getHeight() - baseY)));
        resultCard.setTranslationX(previewDragX); resultCard.setTranslationY(previewDragY);
    }

    private boolean movePreviewTo(String text) {
        if (text == null || !canTogglePreview() || previewExpanded) return false;
        String[] coordinates = text.split(",", -1);
        if (coordinates.length != 2) return false;
        try {
            float x = Float.parseFloat(coordinates[0].trim()), y = Float.parseFloat(coordinates[1].trim());
            if (!Float.isFinite(x) || !Float.isFinite(y)) return false;
            previewImageContainer.settle();
            int[] position = new int[2]; previewImageContainer.getLocationInWindow(position);
            placeFloatingPreview(x - position[0] + resultCard.getTranslationX(),
                    y - position[1] + resultCard.getTranslationY());
            return true;
        } catch (NumberFormatException invalid) { return false; }
    }

    private void buildComposer() {
        composerRow = ui.row(); composerRow.setPadding(ui.dp(12), ui.dp(6), ui.dp(6), ui.dp(6));
        composerRow.setMinimumHeight(ui.dp(64));
        composerRow.setBackground(ui.rounded(0x14ffffff, 0x1fffffff, 32));
        composer = new EditText(this); composer.setTextSize(16); composer.setTextColor(WHITE);
        composer.setHintTextColor(0xff777777); composer.setHint("Ask Taku to do anything…");
        composer.setSingleLine(false); composer.setMaxLines(3); composer.setMinHeight(ui.dp(44));
        composer.setPadding(0, ui.dp(8), ui.dp(4), ui.dp(8)); composer.setBackgroundColor(Color.TRANSPARENT);
        composer.setTypeface(bodyTypeface(false));
        composer.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1000)}); composer.setSaveEnabled(false);
        composer.setContentDescription("Meeting look message");
        composer.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
            public void onTextChanged(CharSequence text, int start, int before, int count) {
                if (!suppressDraftEvents && text.length() > 0 && proposalState.proposal() != null) {
                    retireRecommendation(); cancelPermissionIntent(false); stopOwnedPreview(); resultCard.setVisibility(View.GONE);
                    localMessage = "Review the new outfit recommendation before trying it on.";
                }
                if (!suppressDraftEvents && service != null && previewOwned && service.zoomOutfitPrejoin()) {
                    draftInvalidated = true; clearResultFrame();
                    service.invalidateZoomOutfitConfirmation();
                    localMessage = "Send your changes to prepare a new look.";
                }
                render();
            }
            public void afterTextChanged(Editable text) { }
        });
        composerRow.addView(composer, new LinearLayout.LayoutParams(0, -2, 1));
        Button voice = voiceButton = new MicrophoneButton(this); voice.setContentDescription("Describe your meeting look by voice");
        voice.setOnClickListener(view -> startVoice());
        composerRow.addView(voice, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        send = pill("↑", true); send.setTextSize(25); send.setTextColor(Color.BLACK);
        send.setContentDescription("Send meeting look message"); send.setPadding(0, 0, 0, 0);
        send.setBackground(ui.rounded(0xffff5300, 0, 22));
        send.setOnClickListener(view -> submitPrompt(composer.getText().toString()));
        composerRow.addView(send, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(24)); root.addView(composerRow, params);
    }

    @Override protected void onStart() {
        super.onStart(); visible = true;
        bound = bindService(new Intent(this, MeetingLegacyCallTryOnService.class), connection, BIND_AUTO_CREATE);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED);
        else registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        receiverRegistered = true;
    }
    @Override protected void onResume() {
        super.onResume(); resumed = true; userLeavingPreview = false; ZoomMeetingLookGateway.attach(this);
        resumePermissionIntent(); resumeCalendarPermission(); render();
        if (autoStartVoice) { autoStartVoice = false; main.post(() -> { if (visible && resumed && !destroyed) startVoice(); }); }
        scheduleGesturePoll();
    }
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // The translucent entry gains system-bar control after onCreate.
        if (hasFocus && root != null && !destroyed)
            applySystemBars(previewExpanded || conversationExpanded && !isCompactCamera());
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent); setIntent(intent);
        if (systemIsland != null) { systemIsland.close(); systemIsland = null; }
        systemIslandFailed = false; systemIslandError = "";
        cancelPlainZoom(); cancelCalendarLookup(); retireRecommendation(); finishGestureLease();
        meetingStartTimeMs = 0;
        cancelPermissionIntent(false);
        closeSpeech(); stopOwnedPreview();
        lastPrompt = pendingPrompt = localMessage = null;
        resultCard.setVisibility(View.GONE); proposalCard.setVisibility(View.GONE); settings.setVisibility(View.GONE);
        readGlobalVoiceIntent(intent);
        conversationExpanded = previewExpanded = false;
        lastUserRequest = recommendationQuestion = null;
        try { destination = ZoomMeetingDestination.from(intent); invalidDestination = false; screenTitle.setText(destination.title()); }
        catch (IllegalArgumentException invalid) {
            invalidDestination = true;
            applyIncomingDraft(intent);
            localMessage = "This meeting link is not supported. Return to the meeting card and open it again."; render(); return;
        }
        applyIncomingDraft(intent);
        if (resumed && autoStartVoice) { autoStartVoice = false; main.post(this::startVoice); }
        render();
    }
    @Override protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        userLeavingPreview = service != null && !isFinishing() && !isChangingConfigurations()
                && !navigated && pendingPlainZoom == null && !permissionGate.waiting()
                && calendarPermissionDestination == null && interactiveAndUnlocked()
                && currentLookReady(service.snapshot());
    }
    @Override protected void onPause() {
        // A user-initiated leave may race with lock or an explicit stop. Recheck before cleanup.
        boolean leftPreview = userLeavingPreview && previewOwned && !isFinishing() && !isChangingConfigurations()
                && !handoff && !permissionGate.waiting() && calendarPermissionDestination == null
                && interactiveAndUnlocked();
        userLeavingPreview = false;
        resumed = false; cancelPlainZoom();
        if (systemIsland != null) systemIsland.dismiss();
        calendarLookupEpoch++; calendarLookupPending = false;
        // The paused permission dialog still has readable state. Commands stay
        // disabled by the same resumed/visible guard used by the native views.
        if (!permissionGate.waiting()) ZoomMeetingLookGateway.detach(this);
        // A system permission dialog pauses this Activity. Release actual media,
        // retaining only its one-shot metadata until the callback and onResume.
        closeSpeech();
        if (!navigated) {
            if (leftPreview) stopOwnedPreview(true);
            else stopOwnedPreview();
        }
        waitingSpeechPermission = permissionGate.voiceWaiting();
        super.onPause();
    }
    @Override protected void onStop() {
        if (calendarPermissionDestination != destination || proposalState.proposal() == null) retireRecommendation();
        finishGestureLease();
        visible = false; ZoomMeetingLookGateway.detach(this); cancelPermissionIntent(true); releaseComparison();
        if (systemIsland != null) { systemIsland.close(); systemIsland = null; }
        if (!navigated) stopOwnedPreview();
        if (service != null) service.removeListener(changed);
        if (bound) { unbindService(connection); bound = false; }
        service = null;
        if (receiverRegistered) { unregisterReceiver(screenOff); receiverRegistered = false; }
        super.onStop();
    }
    @Override protected void onDestroy() {
        if (systemIsland != null) { systemIsland.close(); systemIsland = null; }
        destroyed = true; cancelPlainZoom(); cancelCalendarLookup(); clearMeetingContext(); cancelPermissionIntent(false); closeSpeech(); releaseComparison(); preview.dispose(); comparisonWorker.shutdownNow();
        main.removeCallbacks(agentSubmitTimeout);
        main.removeCallbacks(proposalExpiry);
        recommendationWorker.shutdown(); garmentWorker.shutdownNow(); gestureWorker.shutdown();
        super.onDestroy();
    }

    private void applyIncomingDraft(Intent intent) {
        main.removeCallbacks(agentSubmitTimeout);
        String incoming = intent.getStringExtra(EXTRA_PROMPT);
        agentEntry = incoming != null && !incoming.isBlank() && incoming.length() <= 1000
                && incoming.indexOf(0) < 0 && !handoff && !invalidDestination;
        agentSubmitPending = agentEntry;
        agentSubmitDelayed = false;
        if (!agentEntry) return;
        interaction.consume();
        composer.setText(incoming);
        composer.setSelection(composer.length());
        main.postDelayed(agentSubmitTimeout, AGENT_SUBMIT_WAIT_MS);
    }

    private void readGlobalVoiceIntent(Intent intent) {
        genericEntry = intent.getBooleanExtra(EXTRA_GLOBAL_VOICE, false);
        autoStartVoice = intent.getBooleanExtra(EXTRA_START_VOICE, false);
        String id = intent.getStringExtra(EXTRA_GLOBAL_VOICE_ID);
        globalVoiceId = id != null && id.matches("[a-f0-9]{32}") ? id : null;
        gestureFinishRequested = gestureReleaseConsumed = false;
    }
    private void scheduleGesturePoll() {
        if (globalVoiceId != null && visible && !destroyed && !gesturePollScheduled && !gesturePollBusy) {
            gesturePollScheduled = true; main.postDelayed(gesturePoll, 100);
        }
    }
    private void pollGlobalGesture() {
        final String id = globalVoiceId;
        if (id == null || !visible || destroyed || gesturePollBusy) return;
        gesturePollBusy = true;
        gestureWorker.execute(() -> {
            Bundle lease = globalVoiceClient.status(id);
            main.post(() -> {
                gesturePollBusy = false;
                if (destroyed) return;
                if (!id.equals(globalVoiceId)) { scheduleGesturePoll(); return; }
                if (!lease.getBoolean("ok") || lease.getBoolean("cancelled")) {
                    if (genericEntry) { close(); return; }
                    closeSpeech(); localMessage = "Voice input cancelled. Press and hold the bottom edge to try again."; render(); return;
                }
                if (lease.getBoolean("released") && !gestureReleaseConsumed) {
                    gestureReleaseConsumed = true;
                    String action = lease.containsKey("releaseX") && lease.containsKey("releaseY")
                            ? compactVoice.releaseActionAt(lease.getFloat("releaseX"), lease.getFloat("releaseY")) : "finish";
                    if ("cancel".equals(action)) { cancelVoice(); return; }
                    if ("text".equals(action)) { typeInstead(); return; }
                    gestureFinishRequested = true; finishReleasedSpeech();
                }
                scheduleGesturePoll();
            });
        });
    }
    private void finishReleasedSpeech() {
        if (gestureFinishRequested && speech != null && "listening".equals(speechPhase)) {
            gestureFinishRequested = false; speech.finish();
        }
    }
    private void finishGestureLease() {
        final String previous = globalVoiceId; globalVoiceId = null;
        main.removeCallbacks(gesturePoll); gesturePollScheduled = false;
        if (previous != null && !gestureWorker.isShutdown()) gestureWorker.execute(() -> globalVoiceClient.cancel(previous));
    }
    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        previewDragX = previewDragY = 0;
        previewDragging = false;
        applyPresentation(); preview.updateTransform(); updateOriginalTransform();
    }
    @Override public void onBackPressed() {
        if (meetingContext.pending()) { clearMeetingContext(); render(); }
        else if (calendarPermissionDestination != null) { cancelCalendarLookup(); render(); }
        else if (permissionGate.waiting()) {
            cancelPermissionIntent(true); localMessage = "Permission request cancelled. Your message is still here."; render();
        } else if (handoff || pendingPlainZoom != null) close();
        else if (previewExpanded && canTogglePreview()) setPreviewExpanded(false);
        else if (conversationExpanded) setConversationExpanded(false);
        else if (!speechPhase.isEmpty()) cancelVoice();
        else close();
    }

    private void submitPrompt(String value) {
        String request = value == null ? "" : value.trim();
        if (!visible || !resumed || destroyed || handoff || pendingPlainZoom != null || invalidDestination || pendingStart || requestIssued
                || permissionGate.waiting() || recommending || confirmingProposal || generalHandoff || !speechPhase.isEmpty()
                || request.isEmpty() || request.length() > 1000 || request.indexOf('\u0000') >= 0) return;
        String previousId = proposalState.proposal() == null ? null : proposalState.proposal().id;
        String context = recommendationQuestion != null && lastUserRequest != null
                ? lastUserRequest + "\nUser clarification: " + request : request;
        if (context.length() > 1000) context = request;
        agentSubmitPending = agentSubmitDelayed = false;
        main.removeCallbacks(agentSubmitTimeout);
        addUserMessage(request);
        suppressDraftEvents = true; composer.setText(""); suppressDraftEvents = false;
        beginRecommendation(context, previousId);
    }

    private void beginRecommendation(String request, String previousId) {
        beginRecommendation(request, previousId, false);
    }

    private void retryRecommendation() {
        if (lastUserRequest != null && availableInteractionActions().contains("retryRecommendation"))
            beginRecommendation(lastUserRequest, null, true);
    }

    private void beginRecommendation(String request, String previousId, boolean retry) {
        cancelCalendarLookup();
        conversationExpanded = false;
        boolean cleanup = previewOwned && service != null && service.snapshot().active;
        // begin() reads the current proposal before atomically retiring it. Keep
        // that remote record intact for a requested alternative's context.
        retireRecommendation(previousId == null || previousId.isEmpty());
        cancelPermissionIntent(false); closeSpeech(); stopOwnedPreview();
        waitingForCleanup = cleanup;
        lastUserRequest = request; recommendationQuestion = null; localMessage = null;
        resultCard.setVisibility(View.GONE); settings.setVisibility(View.GONE);
        final long ticket = proposalState.begin(request); recommending = true;
        retryingRecommendation = retry;
        if (previousId == null && calendarPermissionDestination == null
                && checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) {
            lookupCalendarMeeting(false, meetingContext.ticket());
        }
        View focus = getCurrentFocus();
        if (focus != null) getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focus.getWindowToken(), 0);
        render();
        String meetingTitle = destination.hasMeeting() ? destination.title() : "";
        recommendationWorker.execute(() -> {
            MeetingLookRecommendationClient.Result result = recommendationClient.begin(request,
                    recommendationLanguage(), meetingTitle, previousId);
            main.post(() -> {
                if (!recommendationCurrent(ticket)) { if (result.ok && result.requestId != null) RECOMMENDATION_CLEANUP.execute(() -> recommendationClient.cancel(result.requestId)); return; }
                if (!result.ok) { recommendationFailed(ticket, result.errorCode); return; }
                recommendationRequestId = result.requestId;
                main.post(recommendationPoll);
            });
        });
    }

    private String recommendationLanguage() { return "en-US"; }
    private boolean recommendationCurrent(long ticket) {
        return !destroyed && visible && proposalState.ticket() == ticket && recommending;
    }
    private void pollRecommendation() {
        final long ticket = proposalState.ticket(); final String id = recommendationRequestId;
        if (!recommendationCurrent(ticket) || id == null) return;
        recommendationWorker.execute(() -> {
            MeetingLookRecommendationClient.Result result = recommendationClient.status(id);
            main.post(() -> {
                if (!recommendationCurrent(ticket) || !id.equals(recommendationRequestId)) return;
                if (!result.ok || "failed".equals(result.state) || "expired".equals(result.state) || "cancelled".equals(result.state)) {
                    recommendationFailed(ticket, result.errorCode); return;
                }
                if (!"ready".equals(result.state)) { main.postDelayed(recommendationPoll, 300); return; }
                if ("meeting_look".equals(result.intent)) {
                    prepareGarmentImage(ticket, id, result); return;
                }
                recommending = false;
                if ("clarify".equals(result.intent)) {
                    proposalState.cancel(); recommendationQuestion = result.question;
                    addAssistantMessage(result.question); localMessage = result.question;
                } else if ("general".equals(result.intent)) {
                    proposalState.cancel(); final String originalRequest = lastUserRequest;
                    generalHandoff = true; final long navigation = ++generalNavigationEpoch;
                    localMessage = "Opening Taku…";
                    gestureWorker.execute(() -> {
                        if (!generalHandoff || navigation != generalNavigationEpoch) return;
                        boolean opened = globalVoiceClient.continueGeneral(originalRequest, id);
                        main.post(() -> {
                            if (destroyed || !visible || navigation != generalNavigationEpoch) return;
                            generalHandoff = false;
                            if (opened) close(); else { localMessage = "Could not open the Agent conversation. Please try again later."; render(); }
                        });
                    });
                } else { proposalState.cancel(); localMessage = "Cancelled."; }
                render(); scrollToLatest();
            });
        });
    }

    /** A text proposal is never actionable until its actual generated pixels are decoded. */
    private void prepareGarmentImage(long ticket, String requestId, MeetingLookRecommendationClient.Result result) {
        if (!recommendationCurrent(ticket) || !requestId.equals(recommendationRequestId) || garmentPreparing) return;
        garmentPreparing = true; garmentImagePhase = "generating"; garmentImageError = "";
        localMessage = "Creating your outfit image. The camera is still off.";
        final MeetingLookGarmentImageClient client = new MeetingLookGarmentImageClient(this);
        garmentClient = client; render();
        garmentWorker.execute(() -> {
            MeetingLookGarmentImageClient.Result image = null;
            String error = ""; int httpStatus = 0; boolean submitted = false;
            try { image = client.generate(result.title, result.garmentPrompt); httpStatus = client.diagnosticHttpStatus(); submitted = true; }
            catch (MeetingLookGarmentImageClient.Failure failure) { error = failure.code; httpStatus = failure.httpStatus; submitted = failure.submitted; }
            catch (Exception failure) { error = "garment_image_failed"; }
            final MeetingLookGarmentImageClient.Result completed = image;
            final String failure = error; final int responseStatus = httpStatus; final boolean sent = submitted;
            main.post(() -> {
                if (!recommendationCurrent(ticket) || !requestId.equals(recommendationRequestId) || garmentClient != client) {
                    if (completed != null) completed.close(); return;
                }
                garmentClient = null; garmentPreparing = false;
                if (completed == null) {
                    garmentImagePhase = "error"; garmentImageError = failure;
                    recommendationFailed(ticket, failure);
                    garmentImageHttpStatus = responseStatus; garmentImageSubmitted = sent; render(); return;
                }
                try {
                    if (result.expiresAtElapsedMs <= SystemClock.elapsedRealtime()) {
                        completed.close(); recommendationFailed(ticket, "expired"); return;
                    }
                    if (!proposalState.complete(ticket, new MeetingLookProposalState.Proposal(result.proposalId,
                            result.title, result.garmentPrompt, result.reason, completed.sha256, result.expiresAtElapsedMs))) {
                        completed.close(); return;
                    }
                    garmentImage = completed; garmentProposalId = result.proposalId;
                    MeetingLookGarmentAssets.publish(result.proposalId, completed.sha256, completed.jpeg);
                    proposalImage.setImageBitmap(completed.image.preview);
                    proposalImage.setContentDescription("Recommended garment: " + result.title);
                    garmentImagePhase = "ready"; garmentImageHttpStatus = responseStatus; garmentImageSubmitted = sent; recommending = false;
                    addAssistantMessage(result.title + "\n" + result.reason);
                    localMessage = null;
                    main.postDelayed(proposalExpiry, Math.max(0, result.expiresAtElapsedMs - SystemClock.elapsedRealtime()));
                    interaction.consume(); render(); scrollToLatest();
                } catch (RuntimeException invalid) {
                    completed.close(); recommendationFailed(ticket, "garment_image_invalid");
                }
            });
        });
    }

    private void releaseGarmentImage() {
        main.removeCallbacks(proposalExpiry);
        MeetingLookGarmentImageClient client = garmentClient; garmentClient = null;
        if (client != null) client.cancel();
        garmentPreparing = false;
        if (proposalImage != null) proposalImage.setImageDrawable(null);
        if (previewPlaceholder != null) { previewPlaceholder.setImageDrawable(null); previewPlaceholder.setVisibility(View.GONE); }
        previewFailureState = previewFailureMessage = ""; previewServiceObserved = previewStartConsumed = false;
        if (garmentProposalId != null) MeetingLookGarmentAssets.retire(garmentProposalId);
        garmentProposalId = null;
        if (garmentImage != null) { garmentImage.close(); garmentImage = null; }
        garmentImagePhase = "idle"; garmentImageError = ""; garmentImageHttpStatus = 0; garmentImageSubmitted = false;
    }

    private boolean hasCurrentGarment(String proposalId, String sha256) {
        return garmentImage != null && proposalId != null && proposalId.equals(garmentProposalId)
                && garmentImage.sha256.equals(sha256) && !garmentImage.image.preview.isRecycled()
                && "ready".equals(garmentImagePhase) && MeetingLookGarmentAssets.matches(proposalId, sha256);
    }

    private void recommendationFailed(long ticket, String code) {
        if (destroyed || !proposalState.fail(ticket) && !proposalState.failReady(ticket)) return;
        releaseGarmentImage();
        recommending = confirmingProposal = false; acceptedProposal = null;
        localMessage = "Taku could not create an outfit recommendation. Please try again.";
        if (code != null && code.startsWith("garment_")) {
            garmentImagePhase = "error"; garmentImageError = code;
            localMessage = "garment_missing_key".equals(code) ? "Save a fal API key for outfit images in Connection settings, then request another recommendation."
                    : "garment_auth_failed".equals(code) ? "The outfit image service could not authenticate. Check your fal API key, then try again."
                    : "garment_balance_required".equals(code) ? "The outfit image service needs account credit. Check your account, then try again."
                    : "garment_timeout".equals(code) ? "The outfit image request timed out. Request another recommendation. The camera is still off."
                    : "The outfit image could not be created. Request another recommendation. The camera is still off.";
            if ("garment_missing_key".equals(code) || "garment_auth_failed".equals(code))
                settings.setVisibility(View.VISIBLE);
        }
        if ("expired".equals(code) || "proposal_expired".equals(code) || "stale_proposal".equals(code))
            localMessage = "This outfit recommendation expired. Tap Try again for a fresh one.";
        if (composer.length() == 0 && lastUserRequest != null) {
            suppressDraftEvents = true; composer.setText(lastUserRequest); composer.setSelection(composer.length()); suppressDraftEvents = false;
        }
        interaction.consume(); render();
    }

    private void retireRecommendation() { retireRecommendation(true); }
    private void retireRecommendation(boolean cancelRemote) {
        generalHandoff = false; generalNavigationEpoch++;
        String previous = recommendationRequestId; recommendationRequestId = null;
        releaseGarmentImage();
        recommending = confirmingProposal = retryingRecommendation = false; proposalState.cancel(); acceptedProposal = null;
        main.removeCallbacks(recommendationPoll);
        if (cancelRemote && previous != null) recommendationWorker.execute(() -> recommendationClient.cancel(previous));
    }

    private void requestAnotherProposal() {
        if (!availableInteractionActions().contains("anotherProposal") || lastUserRequest == null) return;
        MeetingLookProposalState.Proposal previous = proposalState.proposal();
        beginRecommendation(lastUserRequest, previous == null ? null : previous.id);
    }

    private void acceptCurrentProposal() {
        if (!availableInteractionActions().contains("acceptProposal")) return;
        final MeetingLookProposalState.Proposal proposal = proposalState.proposal();
        final long ticket = proposalState.ticket(); final String id = recommendationRequestId;
        if (proposal == null || id == null || !hasCurrentGarment(proposal.id, proposal.imageSha256)) return;
        confirmingProposal = true; interaction.consume(); render();
        recommendationWorker.execute(() -> {
            MeetingLookRecommendationClient.Result result = recommendationClient.confirm(id, proposal.id);
            main.post(() -> {
                if (destroyed || !visible || ticket != proposalState.ticket() || !confirmingProposal) return;
                confirmingProposal = false;
                if (!result.ok || !"confirmed".equals(result.state) || !proposal.id.equals(result.proposalId)
                        || !proposal.outfitPrompt.equals(result.garmentPrompt)
                        || !hasCurrentGarment(proposal.id, proposal.imageSha256)) {
                    recommendationFailed(ticket, result.errorCode); return;
                }
                acceptedProposal = proposalState.accept(proposal.id);
                if (!hasAcceptedProposal()) return;
                main.removeCallbacks(proposalExpiry);
                interaction.consume(); startAcceptedPreview();
            });
        });
    }

    private boolean hasAcceptedProposal() {
        return proposalState.isAccepted(acceptedProposal)
                && hasCurrentGarment(acceptedProposal.proposalId, acceptedProposal.imageSha256);
    }
    private boolean previewCleanupReady() {
        MeetingLegacyCallTryOnService.Snapshot snapshot = service == null ? MeetingLegacyCallTryOnService.snapshot() : service.snapshot();
        return !previewCleanupPending && !preview.hasCameraOwnership() && service != null
                && !snapshot.active && !"stopping".equals(snapshot.state);
    }
    private boolean canRetryAcceptedPreview() {
        return hasAcceptedProposal() && visible && resumed && !destroyed && !pendingStart && !requestIssued
                && !previewOwned && !handoff && !invalidDestination && pendingPlainZoom == null
                && !permissionGate.waiting() && speechPhase.isEmpty() && previewCleanupReady();
    }

    /** Retire only this page's camera; the service already owns its terminal cleanup. Never restart or stop another run. */
    private void finishTerminalPreview(MeetingLegacyCallTryOnService.Snapshot snapshot, boolean zoomHandoffFailed) {
        if (previewOwned && snapshot.zoomOutfitPrejoin && snapshot.active) previewServiceObserved = true;
        if (!previewOwned || !previewServiceObserved && !previewStartConsumed || pendingStart || requestIssued || handoff || navigated
                || snapshot.active || !MeetingLookPreviewStatus.terminal(snapshot.state)) return;
        previewFailureState = snapshot.state;
        previewFailureMessage = zoomHandoffFailed ? MeetingLookPreviewStatus.zoomHandoffFailure(snapshot.detail)
                : MeetingLookPreviewStatus.message(snapshot.state, snapshot.detail);
        localMessage = previewFailureMessage;
        previewOwned = false; previewServiceObserved = previewStartConsumed = false;
        if (service != null) service.previewHidden(meetingCameraSource);
        clearMeetingContext(); cameraGate.close(); cameraAcquiring = false;
        if (cameraTimeout != null) { main.removeCallbacks(cameraTimeout); cameraTimeout = null; }
        pendingStart = requestIssued = waitingForCleanup = false; pendingPrompt = null;
        discardStartRequest(); releaseComparison(); clearResultFrame(); cameraLive = false;
        // Closing a CameraDevice alone leaves its last TextureView buffer visible.
        preview.setVisibility(View.INVISIBLE);
        previewPlaceholder.setImageBitmap(garmentImage == null ? null : garmentImage.image.preview);
        previewPlaceholder.setVisibility(View.VISIBLE);
        final long cleanup = ++previewCleanupEpoch; previewCleanupPending = true;
        preview.close(() -> {
            if (cleanup != previewCleanupEpoch || destroyed) return;
            previewCleanupPending = false; render();
        });
        interaction.consume();
    }

    private void resetPreviewAttempt() {
        previewFailureState = previewFailureMessage = "";
        previewServiceObserved = previewStartConsumed = false;
    }

    private void startAcceptedPreview() {
        if (!hasAcceptedProposal()) return;
        String value = acceptedProposal.outfitPrompt;
        String request = value == null ? "" : value.trim();
        if (!visible || !resumed || destroyed || handoff || invalidDestination || pendingStart || requestIssued || permissionGate.waiting()
                || request.isEmpty() || request.length() > 1000 || request.indexOf('\u0000') >= 0) return;
        conversationExpanded = false;
        applyRoutingWindow(false);
        resetPreviewAttempt();
        previewDragX = previewDragY = 0;
        previewDragging = false;
        previewPlaceholder.setImageDrawable(null); previewPlaceholder.setVisibility(View.GONE); preview.setVisibility(View.VISIBLE);
        lastPrompt = pendingPrompt = request; resultCard.setVisibility(View.VISIBLE);
        MeetingLegacyRealtimeCallConfiguration configuration = MeetingLegacyRealtimeCallConfiguration.loadMeetingOutfit(this);
        if (!BuildConfig.MOCK && !configuration.hasKey(this)) {
            localMessage = "Save an XMax key in Connection settings to preview your outfit.";
            settings.setVisibility(View.VISIBLE); render(); return;
        }
        settings.setVisibility(View.GONE);
        pendingStart = true; requestIssued = false;
        if (service == null) { localMessage = "Connecting the preview…"; render(); return; }
        suppressDraftEvents = true; composer.setText(""); suppressDraftEvents = false;
        View focus = getCurrentFocus();
        if (focus != null) { getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focus.getWindowToken(), 0); focus.clearFocus(); }
        localMessage = null; resultCard.setVisibility(View.VISIBLE);
        if (previewOwned && service.snapshot().active) {
            // stop() retires the media immediately but its public stopping snapshot is posted.
            // Keep this one explicit follow-up until the exact old ownership is fully released.
            waitingForCleanup = true; service.invalidateZoomOutfitConfirmation(); service.stop();
        }
        ensurePermissions(); scrollToLatest();
    }
    private void ensurePermissions() {
        if (!pendingStart || !hasAcceptedProposal() || !visible || !resumed || permissionGate.waiting()) return;
        ArrayList<String> permissions = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) permissions.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!permissions.isEmpty()) {
            requestPermissionIntent(MeetingLookPermissionGate.Action.PREVIEW, pendingPrompt,
                    permissions.toArray(new String[0])); return;
        }
        if (!getSystemService(NotificationManager.class).areNotificationsEnabled()) {
            pendingStart = false; localMessage = "Allow notifications so you can stop the effect after opening Zoom."; render(); return;
        }
        maybeStart();
    }
    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        boolean granted = grants.length > 0 && grants.length == permissions.length;
        for (int result : grants) if (result != PackageManager.PERMISSION_GRANTED) granted = false;
        if (request == CALENDAR_PERMISSION) {
            if (!destroyed && calendarPermissionDestination != null) {
                calendarPermissionGranted = granted;
                resumeCalendarPermission(); render();
            }
            return;
        }
        if (destroyed || !permissionGate.resolve(request, granted)) return;
        waitingSpeechPermission = permissionGate.voiceWaiting();
        // Android may deliver this before onResume. No microphone, camera or
        // model can start here until the original visible page is resumed.
        resumePermissionIntent(); render();
    }

    private void requestPermissionIntent(MeetingLookPermissionGate.Action action, String draft, String[] permissions) {
        try {
            MeetingLookPermissionGate.Intent intent = permissionGate.begin(action, draft == null ? "" : draft);
            globalVoicePermission = action == MeetingLookPermissionGate.Action.VOICE && globalVoiceId != null;
            waitingSpeechPermission = action == MeetingLookPermissionGate.Action.VOICE;
            interaction.consume();
            localMessage = action == MeetingLookPermissionGate.Action.VOICE
                    ? "Allow microphone access to continue voice input." : "Allow camera and notification access to continue this preview.";
            requestPermissions(permissions, intent.requestCode);
        } catch (RuntimeException unavailable) {
            cancelPermissionIntent(true); pendingStart = false;
            localMessage = "Could not request access. Your message is still here; try again when ready.";
        }
        render();
    }

    private boolean interactiveAndUnlocked() {
        PowerManager power = getSystemService(PowerManager.class); KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        return power != null && power.isInteractive() && (keyguard == null || !keyguard.isDeviceLocked());
    }

    private void resumePermissionIntent() {
        if (destroyed || !visible || !resumed || !permissionGate.waiting()) return;
        if (!interactiveAndUnlocked()) {
            cancelPermissionIntent(true); pendingStart = false;
            localMessage = "Unlock your phone, then try again. Your message is still here."; return;
        }
        MeetingLookPermissionGate.Intent intent = permissionGate.takeResolved(true, true, true);
        if (intent == null) return;
        waitingSpeechPermission = false; interaction.consume();
        if (!intent.granted() || intent.action == MeetingLookPermissionGate.Action.VOICE
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingStart = false; restorePermissionDraft(intent);
            localMessage = intent.action == MeetingLookPermissionGate.Action.VOICE
                    ? "Microphone access was not granted. Tap the microphone to retry, or type your request."
                    : "Access was not granted. Your message is restored; tap Send to retry.";
            if (intent.action == MeetingLookPermissionGate.Action.VOICE) finishGestureLease();
            return;
        }
        localMessage = null;
        if (intent.action == MeetingLookPermissionGate.Action.VOICE) {
            if (globalVoicePermission) { globalVoicePermission = false; requireFreshGlobalGesture(); }
            else startVoice();
        }
        else {
            if (!hasAcceptedProposal()) { localMessage = "Review and approve the current outfit recommendation first."; return; }
            pendingPrompt = lastPrompt = intent.draft; pendingStart = true; requestIssued = false;
            ensurePermissions();
        }
    }

    private void cancelPermissionIntent(boolean restoreDraft) {
        globalVoicePermission = false;
        MeetingLookPermissionGate.Intent cancelled = permissionGate.cancel();
        waitingSpeechPermission = false;
        if (cancelled != null) {
            pendingStart = false; pendingPrompt = null; waitingForCleanup = false;
            interaction.consume();
            if (restoreDraft) {
                restorePermissionDraft(cancelled);
                localMessage = cancelled.action == MeetingLookPermissionGate.Action.VOICE
                        ? "Access request cancelled. Tap the microphone to retry, or type your request."
                        : "Access request cancelled. Your message is restored; tap Send to retry.";
            }
        }
    }

    private void restorePermissionDraft(MeetingLookPermissionGate.Intent intent) {
        if (composer == null || intent == null || intent.draft.isEmpty() || composer.length() > 0) return;
        suppressDraftEvents = true;
        composer.setText(intent.draft); composer.setSelection(composer.length());
        suppressDraftEvents = false;
    }
    private void requireFreshGlobalGesture() {
        finishGestureLease();
        android.widget.Toast.makeText(this, "Microphone access is allowed. Press and hold the bottom edge again to speak.", android.widget.Toast.LENGTH_LONG).show();
        finish();
    }
    private void maybeStart() {
        if (!hasAcceptedProposal() || !pendingStart || requestIssued || permissionGate.waiting() || service == null || !visible || !resumed || destroyed || handoff) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                || Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                || !getSystemService(NotificationManager.class).areNotificationsEnabled()) return;
        MeetingLegacyCallTryOnService.Snapshot snapshot = service.snapshot();
        if (waitingForCleanup && snapshot.active) { render(); return; }
        if ("stopping".equals(snapshot.state)) { render(); return; }
        if (snapshot.active || !previewOwned && !service.previewVisible(meetingCameraSource)) {
            pendingStart = false; localMessage = "Finish the other camera effect before preparing your meeting look."; render(); return;
        }
        PowerManager power = getSystemService(PowerManager.class); KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        if (power == null || !power.isInteractive() || keyguard != null && keyguard.isDeviceLocked()) {
            pendingStart = false; service.previewHidden(meetingCameraSource);
            localMessage = "Unlock your phone, then try on your outfit again."; render(); return;
        }
        previewOwned = true;
        if (!cameraAcquiring) {
            cameraAcquiring = true; cameraLive = false;
            cameraTicket = cameraGate.begin(SystemClock.elapsedRealtime());
            final long opening = cameraTicket;
            final MeetingLookProposalState.Accepted selection = acceptedProposal;
            cameraTimeout = () -> {
                if (cameraGate.waiting(opening) && pendingStart) {
                    stopOwnedPreview(); localMessage = "The camera did not become ready. Close other camera apps, then try again."; render();
                }
            };
            main.postDelayed(cameraTimeout, 8_000);
            // Retire any old preview before opening this generation; an old ready flag cannot authorize it.
            preview.close(() -> {
                if (!proposalState.isAccepted(selection) || !cameraGate.waiting(opening) || !pendingStart
                        || !visible || !resumed || destroyed || handoff) return;
                // close() releases the old coexistence lease. Acquire this generation's lease after it closes.
                if (!preview.reserveMeetingCamera()) {
                    stopOwnedPreview();
                    localMessage = "Finish the current live or character try-on before preparing your meeting look.";
                    render(); return;
                }
                preview.start();
            });
            render(); return;
        }
        if (!cameraGate.admit(cameraTicket, SystemClock.elapsedRealtime(), visible && resumed && !destroyed && !handoff,
                cameraLive && preview.isCameraOpen())) return;
        if (cameraTimeout != null) { main.removeCallbacks(cameraTimeout); cameraTimeout = null; }
        cameraAcquiring = false; draftInvalidated = false; clearResultFrame();
        if (!hasAcceptedProposal()) return;
        try {
            pendingRequest = CallTryOnRequest.putZoomOutfitPrejoin(pendingPrompt, garmentImage.image.dataUri, SystemClock.elapsedRealtime());
            requestIssued = true; pendingStart = false;
            startForegroundService(new Intent(this, MeetingLegacyCallTryOnService.class).setAction(MeetingLegacyCallTryOnService.ACTION_START)
                    .putExtra(MeetingLegacyCallTryOnService.REQUEST_ID, pendingRequest));
        } catch (RuntimeException failure) {
            discardStartRequest();
            stopOwnedPreview(); localMessage = "Could not start the preview. Send your request again when ready.";
        }
        render();
    }

    private void confirmLook() {
        if (!visible || !resumed || service == null || comparing || handoff || !hasAcceptedProposal()) return;
        MeetingLegacyCallTryOnService.Snapshot snapshot = service.snapshot();
        if (!currentLookReady(snapshot)) {
            localMessage = "Wait for the current look to appear before confirming."; render(); return;
        }
        confirmCurrentLook(snapshot.lookGeneration);
    }
    private boolean currentLookReady(MeetingLegacyCallTryOnService.Snapshot snapshot) {
        return visible && resumed && !destroyed && !handoff && !comparing && hasAcceptedProposal()
                && previewOwned && service != null && snapshot.active && snapshot.zoomOutfitPrejoin
                && snapshot.lookReady && !MeetingLookPreviewStatus.terminal(snapshot.state) && !"stopping".equals(snapshot.state)
                && !"call".equals(snapshot.phase);
    }
    private boolean confirmCurrentLook(long generation) {
        if (service == null) return false;
        MeetingLegacyCallTryOnService.Snapshot snapshot = service.snapshot();
        if (!currentLookReady(snapshot) || snapshot.lookGeneration != generation || !service.confirmZoomOutfit(generation)) {
            localMessage = "Your look has changed. Review the current preview before confirming."; render(); return false;
        }
        localMessage = null; render(); openZoom(); return true;
    }
    private void requestMeetingContext(long generation) {
        if (meetingContext.pending()) return;
        final long ticket = meetingContext.begin(acceptedProposal, generation);
        interaction.consume();
        LinearLayout fields = ui.column(); fields.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), ui.dp(8));
        EditText url = new EditText(this); url.setSingleLine(true); url.setSaveEnabled(false);
        url.setTypeface(bodyTypeface(false)); url.setTextSize(16); url.setHint("https://…zoom.us/j/…");
        url.setContentDescription("Zoom meeting invitation link");
        url.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        url.setFilters(new InputFilter[]{new InputFilter.LengthFilter(2048)}); fields.addView(url);
        EditText title = new EditText(this); title.setSingleLine(true); title.setSaveEnabled(false);
        title.setTypeface(bodyTypeface(false)); title.setTextSize(16); title.setHint("Meeting title (optional)");
        title.setContentDescription("Optional Zoom meeting title");
        title.setFilters(new InputFilter[]{new InputFilter.LengthFilter(160)}); fields.addView(title);
        meetingDialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle("Apply this look in Zoom")
                .setMessage("Paste your copied Zoom invitation here, then tap Open Zoom. Turn on your video when Zoom opens.")
                .setView(fields).setNegativeButton("Back to preview", (dialog, which) -> { clearMeetingContext(); render(); })
                .setPositiveButton("Open Zoom", null).create();
        AlertDialog shown = meetingDialog;
        shown.setOnCancelListener(dialog -> { if (meetingContext.ticket() == ticket) { clearMeetingContext(); render(); } });
        shown.show();
        shown.getWindow().setBackgroundDrawable(ui.rounded(Color.WHITE, 0, 24));
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(0xff1b1b1b);
        shown.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(0xff555555);
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String error = provideMeetingContext(ticket, url.getText().toString(), title.getText().toString());
            if ("invalid_meeting_link".equals(error)) url.setError("Enter a valid Zoom HTTPS invitation link.");
            else if ("invalid_meeting_title".equals(error)) title.setError("Use a meeting title of up to 160 characters without line breaks.");
        });
        render();
    }
    private String provideMeetingContext(long ticket, String url, String title) {
        MeetingLegacyCallTryOnService.Snapshot snapshot = service == null ? MeetingLegacyCallTryOnService.snapshot() : service.snapshot();
        if (!meetingContext.current(ticket, acceptedProposal, snapshot.lookGeneration, currentLookReady(snapshot))) {
            clearMeetingContext(); localMessage = "This look is no longer available. Try it on again before choosing a meeting."; render(); return "stale_meeting_context";
        }
        final ZoomMeetingDestination chosen;
        try { chosen = ZoomMeetingDestination.meeting(url, title); }
        catch (IllegalArgumentException invalid) { return "invalid_meeting_title".equals(invalid.getMessage()) ? "invalid_meeting_title" : "invalid_meeting_link"; }
        if (!meetingContext.consume(ticket, acceptedProposal, snapshot.lookGeneration, currentLookReady(snapshot))) return "stale_meeting_context";
        clearMeetingContext(); interaction.consume(); destination = chosen; invalidDestination = false;
        return confirmCurrentLook(snapshot.lookGeneration) ? null : "stale_meeting_context";
    }
    private boolean canFindCalendarMeeting() {
        return visible && resumed && !destroyed && !invalidDestination && !destination.hasMeeting()
                && !handoff && !navigated && !generalHandoff && pendingPlainZoom == null && !permissionGate.waiting()
                && calendarPermissionDestination == null && !calendarLookupPending && speechPhase.isEmpty()
                && !confirmingProposal;
    }

    private void findInCalendar() {
        if (!canFindCalendarMeeting()) return;
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) {
            lookupCalendarMeeting(true, meetingContext.ticket());
            return;
        }
        applyRoutingWindow(false);
        // A system permission sheet can pause this Activity. Retire the paid preview before requesting it.
        if (previewOwned) {
            stopOwnedPreview(); preview.setVisibility(View.INVISIBLE);
            previewPlaceholder.setImageBitmap(garmentImage == null ? null : garmentImage.image.preview);
            previewPlaceholder.setVisibility(View.VISIBLE);
            previewFailureState = "stopped";
            previewFailureMessage = "Live preview paused to find your meeting.";
        } else clearMeetingContext();
        calendarPermissionDestination = destination; calendarPermissionGranted = null;
        interaction.consume();
        try { requestPermissions(new String[]{Manifest.permission.READ_CALENDAR}, CALENDAR_PERMISSION); }
        catch (RuntimeException unavailable) {
            cancelCalendarLookup(); localMessage = "Calendar access is unavailable. You can paste the Zoom invitation.";
        }
        render();
    }

    private void resumeCalendarPermission() {
        if (!visible || !resumed || destroyed || calendarPermissionGranted == null) return;
        boolean granted = calendarPermissionGranted;
        ZoomMeetingDestination original = calendarPermissionDestination;
        calendarPermissionDestination = null; calendarPermissionGranted = null;
        if (original != destination || !interactiveAndUnlocked()) return;
        if (granted && checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) {
            lookupCalendarMeeting(true, meetingContext.ticket());
        } else {
            localMessage = "Calendar access was not granted. You can paste the Zoom invitation.";
            interaction.consume();
        }
    }

    private void lookupCalendarMeeting(boolean requested, long dialogTicket) {
        if (!canFindCalendarMeeting() || !interactiveAndUnlocked()) return;
        ZoomMeetingDestination original = destination;
        String titleHint = original.titleHint();
        long lookup = ++calendarLookupEpoch; calendarLookupPending = true;
        garmentWorker.execute(() -> {
            MeetingLookCalendar.Candidate candidate = null;
            try { candidate = MeetingLookCalendar.find(getContentResolver(), System.currentTimeMillis(), titleHint); }
            catch (RuntimeException unavailable) { }
            MeetingLookCalendar.Candidate found = candidate;
            main.post(() -> {
                if (lookup != calendarLookupEpoch) return;
                calendarLookupPending = false;
                if (!visible || !resumed || destroyed || !interactiveAndUnlocked() || handoff || navigated
                        || generalHandoff || pendingPlainZoom != null || destination != original) return;
                if (meetingContext.ticket() != dialogTicket) { render(); return; }
                if (found != null) {
                    destination = ZoomMeetingDestination.meeting(found.url, found.title);
                    meetingStartTimeMs = found.startTimeMs;
                    clearMeetingContext(); localMessage = null; interaction.consume();
                } else if (requested) {
                    String message = "No single upcoming Zoom meeting found. You can paste the invitation.";
                    if (meetingDialog != null) meetingDialog.setMessage(message);
                    else localMessage = message;
                }
                render();
            });
        });
        if (requested) { interaction.consume(); render(); }
    }

    private void cancelCalendarLookup() {
        calendarLookupEpoch++; calendarLookupPending = false;
        calendarPermissionDestination = null; calendarPermissionGranted = null;
    }

    private String meetingLabel() {
        if (!destination.hasMeeting()) return "";
        String title = destination.titleHint();
        if (meetingStartTimeMs == 0) return title;
        String time = android.text.format.DateFormat.getTimeFormat(this).format(new java.util.Date(meetingStartTimeMs));
        return title.isEmpty() ? time : title + " · " + time;
    }

    private void clearMeetingContext() {
        boolean changed = meetingContext.cancel();
        AlertDialog dialog = meetingDialog; meetingDialog = null;
        if (dialog != null) { dialog.setOnCancelListener(null); dialog.dismiss(); }
        if (changed) interaction.consume();
    }
    private void openZoom() {
        if (!visible || !resumed || destroyed || handoff || comparing || invalidDestination || service == null || !service.zoomOutfitConfirmed()) return;
        final Intent launch;
        try { launch = destination.launchIntent(this); }
        catch (RuntimeException unavailable) { localMessage = "Could not open the official Zoom app. Check that Zoom is installed, then try again."; render(); return; }
        MeetingLegacyCallTryOnService.LocalBinder owner = service;
        handoff = true; navigated = false; releaseComparison(); clearResultFrame(); localMessage = null; render();
        if (!owner.prepareHandoff(() -> {
            if (!mayCompleteHandoff(owner)) return;
            preview.close(() -> {
                if (!mayCompleteHandoff(owner)) return;
                if (!owner.completeHandoff(() -> {
                    if (!mayCompleteHandoff(owner)) return false;
                    navigated = true;
                    try { startActivity(launch); }
                    catch (RuntimeException failure) {
                        navigated = false; handoffFailed(owner); return false;
                    }
                    finish(); return true;
                })) handoffFailed(owner);
            });
        })) handoffFailed(owner);
    }
    private boolean mayCompleteHandoff(MeetingLegacyCallTryOnService.LocalBinder owner) {
        return visible && resumed && !destroyed && handoff && !navigated && service == owner;
    }
    private void handoffFailed(MeetingLegacyCallTryOnService.LocalBinder owner) {
        if (!mayCompleteHandoff(owner)) return;
        owner.cancelZoomHandoff(meetingCameraSource);
        render();
    }
    private boolean canOpenZoomWithoutLook(MeetingLegacyCallTryOnService.Snapshot snapshot) {
        if (!visible || !resumed || destroyed || invalidDestination
                || handoff || navigated || generalHandoff || pendingPlainZoom != null || previewCleanupPending
                || permissionGate.waiting() || meetingContext.pending() || !speechPhase.isEmpty()) return false;
        return !snapshot.active || previewOwned && snapshot.zoomOutfitPrejoin;
    }

    private void openZoomWithoutLook() {
        MeetingLegacyCallTryOnService.Snapshot snapshot = MeetingLegacyCallTryOnService.snapshot();
        if (!canOpenZoomWithoutLook(snapshot)) return;
        if (restorationUnconfirmed(snapshot)) {
            localMessage = "Original camera could not be confirmed. Check the camera before opening Zoom."; render();
            return;
        }
        try { pendingPlainZoom = destination.launchIntent(this); }
        catch (RuntimeException unavailable) {
            localMessage = "Could not open the official Zoom app. Check that Zoom is installed, then try again."; render(); return;
        }
        awaitEffectRestoration = snapshot.active;
        plainZoomDeadline = SystemClock.elapsedRealtime() + 8_000;
        retireRecommendation(); stopOwnedPreview();
        previewExpanded = false; resultCard.setVisibility(View.GONE); settings.setVisibility(View.GONE);
        localMessage = "Opening Zoom…"; render(); main.post(plainZoomPoll);
    }

    private boolean restorationUnconfirmed(MeetingLegacyCallTryOnService.Snapshot snapshot) {
        return !snapshot.active && "failed".equals(snapshot.state)
                && snapshot.detail.contains("filter restoration is not confirmed");
    }

    private void finishPlainZoom() {
        if (pendingPlainZoom == null || !visible || !resumed || destroyed) return;
        MeetingLegacyCallTryOnService.Snapshot snapshot = MeetingLegacyCallTryOnService.snapshot();
        boolean safeToOpen = !restorationUnconfirmed(snapshot) && !snapshot.active
                && (!awaitEffectRestoration || "stopped".equals(snapshot.state)) && !preview.hasCameraOwnership();
        boolean expired = SystemClock.elapsedRealtime() >= plainZoomDeadline;
        if (!safeToOpen || expired) {
            if (!restorationUnconfirmed(snapshot) && !expired) {
                main.postDelayed(plainZoomPoll, 100); return;
            }
            cancelPlainZoom(); localMessage = "Original camera could not be confirmed. Check the camera before opening Zoom.";
            render(); return;
        }
        Intent launch = pendingPlainZoom;
        cancelPlainZoom();
        try { navigated = true; startActivity(launch); finish(); }
        catch (RuntimeException failure) {
            navigated = false; localMessage = "Could not open the official Zoom app. Check that Zoom is installed, then try again."; render();
        }
    }

    private void cancelPlainZoom() {
        pendingPlainZoom = null; main.removeCallbacks(plainZoomPoll);
    }

    private void stopOwnedPreview() {
        stopOwnedPreview(false);
    }

    private void stopOwnedPreview(boolean userSwitchedApps) {
        clearMeetingContext();
        cameraGate.close(); cameraAcquiring = false;
        if (cameraTimeout != null) { main.removeCallbacks(cameraTimeout); cameraTimeout = null; }
        pendingStart = requestIssued = waitingForCleanup = false; pendingPrompt = null;
        discardStartRequest();
        boolean cancelHandoff = handoff;
        handoff = false; releaseComparison(); clearResultFrame(); preview.close(null); cameraLive = false;
        if (previewOwned && service != null && !navigated) {
            if (cancelHandoff) service.cancelZoomHandoff(meetingCameraSource);
            else if (userSwitchedApps) service.previewHiddenForAppSwitch(meetingCameraSource);
            else service.previewHidden(meetingCameraSource);
        }
        previewOwned = false;
    }
    private void close() { if (systemIsland != null) systemIsland.dismiss(); cancelPlainZoom(); cancelCalendarLookup(); retireRecommendation(); cancelPermissionIntent(false); closeSpeech(); stopOwnedPreview(); finish(); }

    private void beginComparison() {
        if (service == null || handoff || !visible || !resumed || !service.snapshot().lookReady) return;
        comparing = true; originalEpoch++; updateOriginal(); render();
    }
    private void updateOriginal() {
        if (!comparing || service == null || destroyed) return;
        final long epoch = originalEpoch;
        byte[] frame = service.zoomOutfitOriginalFrame();
        if (frame == null) {
            releaseComparison(); localMessage = "The original image is not available yet. Hold to compare again when it returns.";
            render(); return;
        }
        comparisonWorker.execute(() -> {
            Bitmap bitmap = null;
            try { bitmap = BitmapFactory.decodeByteArray(frame, 0, frame.length); }
            catch (RuntimeException | OutOfMemoryError ignored) { }
            Arrays.fill(frame, (byte) 0);
            final Bitmap decoded = bitmap;
            main.post(() -> {
                if (decoded == null) return;
                if (destroyed || !comparing || epoch != originalEpoch || !visible) { decoded.recycle(); return; }
                Bitmap old = originalBitmap; originalBitmap = decoded;
                original.setImageBitmap(decoded); updateOriginalTransform();
                original.setScaleType(resultImage.getScaleType());
                original.setVisibility(View.VISIBLE);
                if (old != null && old != decoded) old.recycle();
                main.postDelayed(() -> { if (comparing && epoch == originalEpoch) updateOriginal(); }, 200);
            });
        });
    }
    private void releaseComparison() {
        comparing = false; originalEpoch++;
        if (original != null) { original.setVisibility(View.INVISIBLE); original.setImageDrawable(null); }
        if (originalBitmap != null) { originalBitmap.recycle(); originalBitmap = null; }
    }
    private void updateOriginalTransform() {
        // The direct camera reader orients the JPEG before encoding. Match the generated preview's mirror and fit.
        original.setScaleType(ImageView.ScaleType.FIT_CENTER);
        original.setScaleX(-1f);
    }
    private void stopPressed() {
        if (service != null && service.snapshot().zoomOutfitPrejoin && "call".equals(service.snapshot().phase)) service.stop();
        stopOwnedPreview(); localMessage = "Effects stopped. Your camera will return to its original appearance."; render();
    }

    private void startVoice() {
        if (!visible || !resumed || destroyed || invalidDestination || pendingStart || requestIssued
                || recommending || confirmingProposal || generalHandoff || handoff || pendingPlainZoom != null
                || !speechPhase.isEmpty() || !allowedActions().contains("voice")) return;
        applyRoutingWindow(false);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissionIntent(MeetingLookPermissionGate.Action.VOICE, composer.getText().toString(),
                    new String[]{Manifest.permission.RECORD_AUDIO}); return;
        }
        stopOwnedPreview(); localMessage = null; inputMode = "voice";
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(composer.getWindowToken(), 0);
        voiceContinuation.begin();
        startVoiceSegment();
    }
    private void startVoiceSegment() {
        if (!visible || !resumed || destroyed || handoff) return;
        final long epoch = ++speechEpoch;
        speechPhase = "speech_preparing"; partial = ""; interaction.consume();
        waveform.setLevel(0); compactVoice.setLevel(0);
        speech = new MeetingLookSpeech(this, new MeetingLookSpeech.Listener() {
            public void phase(String phase) {
                if (epoch != speechEpoch || !visible || !resumed) return;
                speechPhase = phase; interaction.consume(); render(); finishReleasedSpeech();
            }
            public void partial(String value) { if (epoch == speechEpoch) { partial = value; render(); } }
            public void level(float level) { if (epoch == speechEpoch) { waveform.setLevel(level); compactVoice.setLevel(level); } }
            public void completed(String value) {
                if (epoch != speechEpoch || !visible || !resumed || destroyed) return;
                MeetingLookVoiceContinuation.Outcome outcome;
                try { outcome = voiceContinuation.acceptFinal(value); }
                catch (IllegalArgumentException | IllegalStateException invalid) {
                    closeSpeech(); localMessage = "I did not catch that. Try again or type your request."; render(); return;
                }
                if (outcome == MeetingLookVoiceContinuation.Outcome.NEXT_SEGMENT) {
                    speech = null; voiceContinuation.beginNextSegment();
                    speechPhase = "speech_preparing"; partial = ""; interaction.consume(); render();
                    main.post(() -> { if (epoch == speechEpoch && visible && resumed && !destroyed) startVoiceSegment(); });
                    return;
                }
                String completed = voiceContinuation.finalText();
                closeSpeech();
                if (outcome == MeetingLookVoiceContinuation.Outcome.TOO_LONG) {
                    suppressDraftEvents = true;
                    composer.setFilters(new InputFilter[0]); composer.setText(completed);
                    composer.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1000)});
                    suppressDraftEvents = false;
                    localMessage = "Your voice request is over 1,000 characters. Shorten it in the editor before sending.";
                    render(); return;
                }
                composer.setText(completed); submitPrompt(completed);
            }
            public void failed(String message) {
                if (epoch != speechEpoch) return;
                String completed = voiceContinuation.finalText();
                closeSpeech();
                if (!completed.isEmpty() && composer.length() == 0) composer.setText(completed);
                localMessage = message; render();
            }
        });
        render(); speech.start();
    }
    private void continueSpeaking() {
        if (speech == null || !allowedActions().contains("keepTalking")) return;
        try { voiceContinuation.requestContinuation(); }
        catch (IllegalStateException inactive) { return; }
        interaction.consume();
        if ("listening".equals(speechPhase)) speech.finish();
        render();
    }
    private String displayedVoiceText() {
        return speech != null || !voiceContinuation.finalText().isEmpty()
                ? voiceContinuation.textForDisplay(partial) : partial;
    }
    private void closeSpeech() {
        if (!permissionGate.voiceWaiting()) finishGestureLease();
        speechEpoch++; waitingSpeechPermission = false;
        MeetingLookSpeech previous = speech; speech = null;
        if (previous != null) previous.close();
        voiceContinuation.clear();
        boolean changed = !speechPhase.isEmpty(); speechPhase = ""; partial = ""; inputMode = "text";
        if (voiceOverlay != null) voiceOverlay.setVisibility(View.GONE);
        if (waveform != null) waveform.setLevel(0);
        if (compactVoice != null) { compactVoice.setLevel(0); compactVoice.setVisibility(View.GONE); }
        if (changed) interaction.consume();
    }
    private void cancelVoice() {
        if (genericEntry) close();
        else { cancelPermissionIntent(false); closeSpeech(); render(); }
    }
    private void typeInstead() {
        cancelPermissionIntent(true);
        String pendingDraft = displayedVoiceText();
        closeSpeech();
        if (composer.length() == 0 && pendingDraft != null && !pendingDraft.isBlank()) composer.setText(pendingDraft);
        render();
        composer.requestFocus();
        getSystemService(InputMethodManager.class).showSoftInput(composer, InputMethodManager.SHOW_IMPLICIT);
    }

    private void render() {
        if (destroyed || composer == null) return;
        if (!confirmingProposal && proposalState.readyExpired(SystemClock.elapsedRealtime())) {
            recommendationFailed(proposalState.ticket(), "expired");
            return;
        }
        refreshStartReceipt();
        MeetingLegacyCallTryOnService.Snapshot snapshot = service == null ? MeetingLegacyCallTryOnService.snapshot() : service.snapshot();
        boolean zoomHandoffFailed = handoff && !navigated && !snapshot.active;
        if (zoomHandoffFailed) handoff = false;
        finishTerminalPreview(snapshot, zoomHandoffFailed);
        if (meetingContext.pending() && !meetingContext.current(meetingContext.ticket(), acceptedProposal,
                snapshot.lookGeneration, currentLookReady(snapshot))) {
            clearMeetingContext(); localMessage = "This preview has ended. Try it on again before choosing a meeting.";
        }
        boolean own = previewOwned && snapshot.zoomOutfitPrejoin;
        boolean inCall = snapshot.active && snapshot.zoomOutfitPrejoin && "call".equals(snapshot.phase);
        interaction.update(visible && resumed, pendingStart || requestIssued || recommending || confirmingProposal || generalHandoff,
                handoff || pendingPlainZoom != null, own, snapshot.active,
                inCall, !previewFailureState.isEmpty() || lastPrompt != null && "failed".equals(snapshot.state),
                snapshot.zoomOutfitPrejoin && "stopping".equals(snapshot.state),
                own && snapshot.lookReady, own && snapshot.lookConfirmed, comparing, snapshot.lookGeneration,
                composer.getText().toString());
        MeetingLookProposalState.Proposal proposal = proposalState.proposal();
        boolean proposalVisible = proposal != null && ("proposal_ready".equals(proposalState.phase()) || confirmingProposal);
        proposalCard.setVisibility(proposalVisible && conversationExpanded ? View.VISIBLE : View.GONE);
        ui.enable(tryProposal, proposalVisible && hasCurrentGarment(proposal.id, proposal.imageSha256)
                && !confirmingProposal && !permissionGate.waiting() && calendarPermissionDestination == null && speechPhase.isEmpty());
        ui.enable(anotherProposal, proposalVisible && !confirmingProposal && !permissionGate.waiting()
                && calendarPermissionDestination == null && speechPhase.isEmpty());
        boolean livePreparing = !handoff && (pendingStart || requestIssued || own && snapshot.active && !snapshot.lookReady);
        String loadingMessage = MeetingLookPreviewStatus.loadingMessage(livePreparing && visible && resumed
                        && !inCall && !permissionGate.waiting() && resultCard.getVisibility() == View.VISIBLE
                        && (!"stopping".equals(snapshot.state) || waitingForCleanup), cameraLive,
                own && snapshot.active && !waitingForCleanup ? snapshot.state : "");
        previewLoading.setVisibility(loadingMessage.isEmpty() ? View.GONE : View.VISIBLE);
        if (!TextUtils.equals(previewLoadingLabel.getText(), loadingMessage)) previewLoadingLabel.setText(loadingMessage);
        boolean retryPreview = canRetryAcceptedPreview();
        String context = ((lastUserRequest == null ? "" : lastUserRequest) + " " + destination.titleHint())
                .toLowerCase(java.util.Locale.ROOT);
        String title = context.contains("interview") || context.contains("面试") ? "Interview look" : "Meeting look";
        boolean agentWorking = agentSubmitPending && !agentSubmitDelayed || recommending || garmentPreparing
                || confirmingProposal || generalHandoff || handoff || pendingPlainZoom != null || livePreparing;
        boolean workingStyleChanged = workingHeader != agentWorking;
        workingHeader = agentWorking;
        compactMark.setVisibility(agentWorking ? View.GONE : View.VISIBLE);
        compactWorkingMark.setVisibility(agentWorking ? View.VISIBLE : View.GONE);
        proposalTitle.setText(proposal == null ? title : proposal.title);
        proposalTitle.setContentDescription(proposal == null ? title : proposal.title + ". " + proposal.reason);
        String handoffStatus = handoff ? MeetingLookPreviewStatus.zoomHandoffLoading(snapshot.state) : "";
        compactTitle.setText(handoff ? handoffStatus : pendingPlainZoom != null ? "Opening Zoom…"
                : isCompactCamera() ? livePreparing ? "Preparing…" : "Live try-on"
                : permissionGate.waiting() ? "Allow access to continue"
                : generalHandoff ? "Opening Taku…"
                : agentWorking ? "Taku is working"
                : garmentPreparing ? "Creating your outfit…"
                : recommending ? "Choosing an outfit…"
                : isMeetingLookIsland() ? title : "Taku is here, how can I help you?");
        boolean canRetryDraft = agentSubmitPending && agentSubmitDelayed;
        compactRetry.setVisibility(!conversationExpanded && (canRetryDraft || canRetryAgentRecommendation())
                ? View.VISIBLE : View.GONE);
        compactRetry.setText(canRetryDraft ? "Continue" : "Try again");
        ui.enable(compactRetry, visible && resumed);
        if (!TextUtils.equals(immersiveStatus.getText(), handoffStatus)) immersiveStatus.setText(handoffStatus);
        immersiveStatus.setVisibility(handoff ? View.VISIBLE : View.GONE);
        boolean lookReady = currentLookReady(snapshot);
        boolean privatePreviewVisible = !handoff && !inCall && !navigated
                && (own && snapshot.active && !"stopping".equals(snapshot.state) || pendingStart || requestIssued);
        previewScope.setVisibility(privatePreviewVisible && previewExpanded ? View.VISIBLE : View.GONE);
        primary.setText(retryPreview ? "Retry try-on" : "Open Zoom");
        primary.setVisibility(!handoff && (previewExpanded || retryPreview) ? View.VISIBLE : View.GONE);
        ui.enable(primary, (lookReady || retryPreview) && !comparing
                && !handoff && pendingPlainZoom == null && !invalidDestination);
        boolean canExpandPreview = canTogglePreview();
        previewImageContainer.show(resultCard.getVisibility() == View.VISIBLE);
        ui.enable(stopPreview, visible && resumed && !meetingContext.pending() && !permissionGate.waiting());
        previewImageContainer.setClickable(canExpandPreview && !previewExpanded);
        previewImageContainer.setContentDescription(canExpandPreview && !previewExpanded
                ? "Private try-on preview. Drag to move, tap to expand." : "Private try-on preview in Taku");
        previewToggle.setVisibility(!handoff && (previewExpanded || isCompactCamera()) ? View.VISIBLE : View.GONE);
        ui.enable(previewToggle, canExpandPreview);
        ui.enable(send, visible && resumed && !permissionGate.waiting() && !inCall && !handoff && pendingPlainZoom == null && !invalidDestination && !pendingStart && !requestIssued && !recommending && !confirmingProposal && !generalHandoff && speechPhase.isEmpty() && composer.length() > 0 && composer.length() <= 1000);
        composer.setEnabled(!permissionGate.waiting() && !invalidDestination && !inCall && !handoff && pendingPlainZoom == null && !pendingStart && !requestIssued && !recommending && !confirmingProposal && !generalHandoff && speechPhase.isEmpty());
        ui.enable(voiceButton, allowedActions().contains("voice"));
        send.setVisibility(composer.length() > 0 ? View.VISIBLE : View.GONE);
        voiceButton.setVisibility(composer.length() == 0 ? View.VISIBLE : View.GONE);
        boolean suggestionEnabled = !invalidDestination && allowedActions().contains("text")
                && (composer.isEnabled() || !speechPhase.isEmpty());
        for (Button chip : suggestionButtons) ui.enable(chip, suggestionEnabled);
        stop.setVisibility(inCall && snapshot.active && !handoff ? View.VISIBLE : View.GONE);
        String message = localMessage == null || recommending || garmentPreparing || livePreparing || handoff
                || pendingPlainZoom != null || generalHandoff ? "" : localMessage;
        if (agentWorking && !livePreparing) message = garmentPreparing ? "Creating your outfit…" : "Choosing an outfit…";
        else if (canRetryDraft) message = "The request didn’t reach outfit preparation.";
        boolean showPreviewNotice = !message.isEmpty() && message.equals(previewFailureMessage)
                && resultCard.getVisibility() == View.VISIBLE;
        if (!TextUtils.equals(previewNotice.getText(), showPreviewNotice ? message : "")) {
            previewNotice.setText(showPreviewNotice ? message : "");
        }
        previewNotice.setVisibility(showPreviewNotice ? View.VISIBLE : View.GONE);
        if (showPreviewNotice) message = "";
        boolean inlineMessage = !hasMeetingLookTask() && isMeetingLookIsland() && !previewExpanded && !conversationExpanded;
        compactMessage.setText(inlineMessage ? message : "");
        compactMessage.setVisibility(compactMessage.length() > 0 ? View.VISIBLE : View.GONE);
        note.setText(inlineMessage || usesSystemIsland() ? "" : message);
        note.setTextColor(conversationExpanded || previewExpanded ? Color.WHITE : 0xff555555);
        note.setVisibility(note.length() > 0 ? View.VISIBLE : View.GONE);
        if (comparing && !interaction.ready) releaseComparison();
        boolean cleanupCompleted = waitingForCleanup && !snapshot.active && !"stopping".equals(snapshot.state)
                || "stopping".equals(lastServiceState) && !"stopping".equals(snapshot.state);
        lastServiceState = snapshot.state;
        if (pendingStart && cleanupCompleted) { waitingForCleanup = false; main.post(this::maybeStart); }
        scheduleResultPoll();
        scheduleStartReceiptPoll();
        if (voiceOverlay != null) {
            voiceOverlay.setVisibility(!speechPhase.isEmpty() && conversationExpanded ? View.VISIBLE : View.GONE);
            voiceTitle.setText("listening".equals(speechPhase) ? "Taku is listening. How can I help you?"
                    : "speech_processing".equals(speechPhase) ? "Preparing your meeting look" : "Preparing voice input…");
            voicePartial.setText(displayedVoiceText());
            compactVoice.setVisibility(!speechPhase.isEmpty() && !conversationExpanded ? View.VISIBLE : View.GONE);
            compactVoice.setState(speechPhase, displayedVoiceText(), allowedActions().contains("keepTalking"), suggestionEnabled);
            fitVoicePresentation();
        }
        if (previewExpanded && resultCard.getVisibility() != View.VISIBLE) {
            previewExpanded = false; applyPresentation();
        } else if (workingStyleChanged || styledDetailPage == null || styledDetailPage != isDetailPage()
                || styledIslandVisible != isMeetingLookIsland() || styledCompactCamera != isCompactCamera()
                || styledExpanded != conversationExpanded) applyPresentation();
        syncSystemIsland();
    }

    /** Only the one-shot registry can acknowledge delivery of this exact request. */
    private void refreshStartReceipt() {
        if (!requestIssued) return;
        CallTryOnRequest.Receipt receipt = CallTryOnRequest.receipt(pendingRequest, SystemClock.elapsedRealtime());
        if (receipt == CallTryOnRequest.Receipt.PENDING) return;
        if (receipt == CallTryOnRequest.Receipt.CONSUMED) {
            // The exact current one-shot request reached the service, even if FGS admission rejected it before an active snapshot.
            previewStartConsumed = true;
            requestIssued = false; pendingRequest = null;
            main.removeCallbacks(startReceiptPoll); startReceiptPollScheduled = false;
            interaction.consume(); return;
        }
        stopOwnedPreview();
        if (composer.length() == 0 && lastPrompt != null) {
            suppressDraftEvents = true; composer.setText(lastPrompt); composer.setSelection(composer.length()); suppressDraftEvents = false;
        }
        localMessage = "The preview request was not received. Your message is restored; tap Send to retry.";
        interaction.consume();
    }

    private void discardStartRequest() {
        CallTryOnRequest.discard(pendingRequest); pendingRequest = null; requestIssued = false;
        main.removeCallbacks(startReceiptPoll); startReceiptPollScheduled = false;
    }

    private void scheduleStartReceiptPoll() {
        if (requestIssued && !startReceiptPollScheduled && visible && resumed && !destroyed) {
            startReceiptPollScheduled = true; main.postDelayed(startReceiptPoll, 100);
        }
    }

    public Bundle interactionStatus() {
        render(); Bundle result = new Bundle();
        result.putString("schema", SCHEMA); result.putBoolean("ok", true); result.putBoolean("active", visible && resumed && !destroyed);
        result.putString("requestId", interaction.requestId()); result.putString("phase", permissionGate.waiting()
                ? "permission_wait" : !speechPhase.isEmpty() ? speechPhase : garmentPreparing ? "garment_preparing" : recommending ? "recommending"
                : confirmingProposal ? "confirming_proposal" : generalHandoff ? "opening_agent" : pendingPlainZoom != null ? "opening_zoom" : meetingContext.pending() ? "meeting_required" : "proposal_ready".equals(proposalState.phase()) ? "proposal_ready" : interaction.phase);
        result.putBoolean("meetingContextPending", meetingContext.pending());
        result.putBoolean("agentHandoffPending", agentSubmitPending);
        result.putBoolean("agentHandoffDelayed", agentSubmitDelayed);
        result.putString("recommendationPhase", proposalState.phase());
        MeetingLookProposalState.Proposal proposal = proposalState.proposal();
        result.putString("proposalId", proposal == null ? "" : proposal.id);
        result.putString("proposalTitle", proposal == null ? "" : proposal.title);
        result.putString("proposalReason", proposal == null ? "" : proposal.reason);
        result.putString("garmentImagePhase", garmentImagePhase);
        result.putString("garmentImageError", garmentImageError);
        result.putInt("garmentImageHttpStatus", garmentImageHttpStatus);
        result.putBoolean("garmentImageSubmitted", garmentImageSubmitted);
        result.putString("proposalImageUri", proposal == null || !hasCurrentGarment(proposal.id, proposal.imageSha256)
                ? "" : MeetingLookGarmentAssets.uri(getPackageName(), proposal.id));
        result.putString("proposalImageSha256", proposal == null ? "" : proposal.imageSha256);
        result.putString("proposalImageModel", garmentImage == null ? "" : garmentImage.model);
        result.putString("proposalImageSource", garmentImage == null ? "" : garmentImage.source);
        result.putString("acceptedReferenceSha256", hasAcceptedProposal() ? acceptedProposal.imageSha256 : "");
        result.putBoolean("proposalAccepted", hasAcceptedProposal());
        result.putString("previewFailureState", previewFailureState);
        result.putString("previewFailureMessage", previewFailureMessage);
        result.putBoolean("previewCameraClosed", !preview.hasCameraOwnership());
        result.putBoolean("previewCleanupPending", previewCleanupPending);
        result.putBoolean("previewCleanupReady", previewCleanupReady());
        result.putBoolean("previewLoading", previewLoading.getVisibility() == View.VISIBLE);
        result.putString("previewLoadingMessage", previewLoadingLabel.getText().toString());
        result.putBoolean("permissionPending", permissionGate.waiting());
        result.putString("permissionAction", permissionGate.actionName());
        result.putString("inputMode", inputMode); result.putString("partial", displayedVoiceText());
        result.putString("presentation", usesSystemIsland() && systemIsland != null ? systemIsland.presentation()
                : conversationExpanded ? "expanded" : "compact");
        result.putString("conversationPresentation", conversationExpanded ? "expanded" : "compact");
        result.putString("presentationOwner", usesSystemIsland() ? "system-island" : "activity");
        result.putString("systemIslandPresentation", systemIslandFailed ? "unavailable"
                : systemIsland == null ? "hidden" : systemIsland.presentation());
        result.putString("systemIslandError", systemIslandError);
        result.putString("systemIslandTitle", usesSystemIsland() ? systemIslandTitle : "");
        result.putString("systemIslandSummary", usesSystemIsland() ? systemIslandSummary : "");
        result.putString("previewPresentation", previewExpanded ? "expanded" : "compact");
        int[] previewPosition = new int[2]; previewImageContainer.getLocationInWindow(previewPosition);
        boolean previewVisible = resultCard.getVisibility() == View.VISIBLE;
        result.putInt("previewWindowX", previewVisible ? previewPosition[0] : 0);
        result.putInt("previewWindowY", previewVisible ? previewPosition[1] : 0);
        result.putInt("previewWindowWidth", previewVisible ? previewImageContainer.getWidth() : 0);
        result.putInt("previewWindowHeight", previewVisible ? previewImageContainer.getHeight() : 0);
        result.putString("draft", composer == null ? "" : composer.getText().toString());
        result.putString("userMessage", handoff ? immersiveStatus.getText().toString()
                : previewLoading.getVisibility() == View.VISIBLE ? previewLoadingLabel.getText().toString()
                : previewNotice.getVisibility() == View.VISIBLE ? previewNotice.getText().toString()
                : usesSystemIsland() ? systemIslandSummary
                : compactMessage.length() > 0 ? compactMessage.getText().toString() : note.getText().toString());
        result.putBoolean("ready", interaction.ready); result.putBoolean("confirmed", interaction.confirmed);
        result.putBoolean("comparing", interaction.comparing);
        result.putBoolean("meetingContextProvided", destination.hasMeeting());
        result.putString("meetingLabel", meetingLabel());
        result.putBoolean("calendarLookupPending", calendarLookupPending);
        result.putLong("lookGeneration", service == null ? 0 : service.snapshot().lookGeneration);
        ArrayList<String> actions = availableInteractionActions();
        result.putBoolean("canSubmit", actions.contains("submit"));
        result.putStringArrayList("allowedActions", actions);
        return result;
    }
    public Bundle respondInteraction(String requestId, String action, String text) {
        return respondInteraction(requestId, action, text, null, null);
    }
    public Bundle respondInteraction(String requestId, String action, String text, String meetingUrl, String meetingTitle) {
        render(); Bundle result = new Bundle(); result.putString("schema", SCHEMA);
        if (!visible || !resumed || destroyed || !interaction.accepts(requestId)
                || !availableInteractionActions().contains(action)) {
            result.putBoolean("ok", false); result.putString("error", "stale_or_invalid_response"); return result;
        }
        if ("submit".equals(action) && (text == null || text.isBlank() || text.length() > 1000 || text.indexOf('\u0000') >= 0)) {
            result.putBoolean("ok", false); result.putString("error", "invalid_text_request"); return result;
        }
        if ("movePreview".equals(action)) {
            boolean moved = movePreviewTo(text);
            if (moved) interaction.consume();
            result.putBoolean("ok", moved);
            if (!moved) result.putString("error", "invalid_preview_position");
            return result;
        }
        if ("setMeeting".equals(action)) {
            String error = provideMeetingContext(meetingContext.ticket(), meetingUrl, meetingTitle);
            result.putBoolean("ok", error == null); if (error != null) result.putString("error", error); return result;
        }
        interaction.consume();
        switch (action) {
            case "submit": submitPrompt(text); break;
            case "confirm": confirmLook(); break;
            case "compareStart": beginComparison(); break;
            case "compareEnd": releaseComparison(); render(); break;
            case "openZoom": openZoom(); break;
            case "openZoomWithoutLook": openZoomWithoutLook(); break;
            case "findCalendarMeeting": findInCalendar(); break;
            case "expandPreview": setPreviewExpanded(true); break;
            case "collapsePreview": setPreviewExpanded(false); break;
            case "dismissMeeting": clearMeetingContext(); render(); break;
            case "cancel": if (!speechPhase.isEmpty()) cancelVoice(); else close(); break;
            case "stop": stopPressed(); break;
            case "retry": if (hasAcceptedProposal()) { if (canRetryAcceptedPreview()) startAcceptedPreview(); }
                else retryRecommendation(); break;
            case "acceptProposal": acceptCurrentProposal(); break;
            case "anotherProposal": requestAnotherProposal(); break;
            case "retryRecommendation": retryRecommendation(); break;
            case "voice": startVoice(); break;
            case "finish": if (speech != null) speech.finish(); break;
            case "keepTalking": continueSpeaking(); break;
            case "text": typeInstead(); break;
            case "expand": if (usesSystemIsland() && systemIsland != null) systemIsland.setExpanded(true);
                else setConversationExpanded(true); break;
            case "collapse": if (usesSystemIsland() && systemIsland != null) systemIsland.setExpanded(false);
                else setConversationExpanded(false); break;
            case "openConversation": setConversationExpanded(true); break;
            default: result.putBoolean("ok", false); result.putString("error", "invalid_request"); return result;
        }
        result.putBoolean("ok", true); return result;
    }
    private ArrayList<String> availableInteractionActions() {
        ArrayList<String> actions = allowedActions();
        if (pendingPlainZoom != null || calendarPermissionDestination != null) {
            actions.retainAll(java.util.Collections.singleton("cancel")); return actions;
        }
        if (canOpenZoomWithoutLook(MeetingLegacyCallTryOnService.snapshot())) actions.add("openZoomWithoutLook");
        if ((meetingContext.pending() || "proposal_ready".equals(proposalState.phase())) && canFindCalendarMeeting())
            actions.add("findCalendarMeeting");
        if (previewExpanded) {
            actions.remove("expand");
            actions.remove("collapse");
        }
        if (canTogglePreview()) {
            actions.add(previewExpanded ? "collapsePreview" : "expandPreview");
            if (!previewExpanded) actions.add("movePreview");
        }
        if (usesSystemIsland()) {
            actions.remove("expand"); actions.remove("collapse");
            actions.add(systemIsland != null && "expanded".equals(systemIsland.presentation()) ? "collapse" : "expand");
            if (resultCard.getVisibility() != View.VISIBLE) actions.add("openConversation");
        }
        return actions;
    }

    private ArrayList<String> allowedActions() {
        if (!visible || !resumed || destroyed) return new ArrayList<>();
        if (meetingContext.pending()) return new ArrayList<>(java.util.Arrays.asList("setMeeting", "dismissMeeting"));
        if (permissionGate.waiting()) {
            ArrayList<String> actions = new ArrayList<>(); actions.add("cancel");
            actions.add(conversationExpanded ? "collapse" : "expand"); return actions;
        }
        if (invalidDestination) {
            ArrayList<String> actions = new ArrayList<>(); actions.add("cancel");
            actions.add(conversationExpanded ? "collapse" : "expand"); return actions;
        }
        if (!speechPhase.isEmpty()) {
            ArrayList<String> actions = new ArrayList<>(java.util.Arrays.asList("cancel", "text"));
            if ("listening".equals(speechPhase)) actions.add("finish");
            if (speech != null && ("listening".equals(speechPhase) || "speech_processing".equals(speechPhase))) actions.add("keepTalking");
            actions.add(conversationExpanded ? "collapse" : "expand"); return actions;
        }
        if (recommending || confirmingProposal || generalHandoff) {
            ArrayList<String> actions = new ArrayList<>(); actions.add("cancel");
            actions.add(conversationExpanded ? "collapse" : "expand"); return actions;
        }
        if ("proposal_ready".equals(proposalState.phase())) {
            ArrayList<String> actions = new ArrayList<>(java.util.Arrays.asList("cancel", "submit", "voice", "text", "anotherProposal"));
            MeetingLookProposalState.Proposal current = proposalState.proposal();
            if (current != null && hasCurrentGarment(current.id, current.imageSha256)) actions.add("acceptProposal");
            actions.add(conversationExpanded ? "collapse" : "expand"); return actions;
        }
        ArrayList<String> actions;
        if (speechPhase.isEmpty()) actions = interaction.actions(true, lastPrompt != null);
        else {
            actions = new ArrayList<>(); actions.add("cancel"); actions.add("text");
            if ("listening".equals(speechPhase)) actions.add("finish");
            if (speech != null && ("listening".equals(speechPhase) || "speech_processing".equals(speechPhase))) actions.add("keepTalking");
        }
        actions.add(conversationExpanded ? "collapse" : "expand");
        if (hasAcceptedProposal() && !canRetryAcceptedPreview()) actions.remove("retry");
        if (canRetryAcceptedPreview() && !actions.contains("retry")) actions.add("retry");
        if (!hasAcceptedProposal() && lastUserRequest != null && !recommending) actions.add("retryRecommendation");
        return actions;
    }

    private void scheduleResultPoll() {
        if (!resultPollScheduled && mayDisplayResult()) {
            resultPollScheduled = true; main.postDelayed(resultPoll, 150);
        }
    }
    private boolean mayDisplayResult() {
        return !destroyed && visible && resumed && previewOwned && !handoff && !draftInvalidated && service != null;
    }
    private void pollResultFrame() {
        if (!mayDisplayResult() || resultDecodePending) return;
        final ZoomOutfitResultFrame frame = service.zoomOutfitResultFrame();
        if (frame == null || frame.generation == renderedGeneration && frame.sequence == renderedSequence) return;
        final long epoch = resultEpoch;
        resultDecodePending = true;
        comparisonWorker.execute(() -> {
            Bitmap decoded = null;
            try {
                BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.length, bounds);
                if (bounds.outWidth == frame.width && bounds.outHeight == frame.height
                        && frame.width > 0 && frame.height > 0 && frame.width <= 1920 && frame.height <= 1920) {
                    bounds.inJustDecodeBounds = false; bounds.inSampleSize = 1;
                    while (Math.max(frame.width, frame.height) / bounds.inSampleSize > 960) bounds.inSampleSize *= 2;
                    decoded = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.length, bounds);
                }
            } catch (RuntimeException | OutOfMemoryError ignored) { }
            finally { Arrays.fill(frame.jpeg, (byte) 0); }
            final Bitmap completed = decoded;
            main.post(() -> {
                resultDecodePending = false;
                if (completed == null) return;
                if (!mayDisplayResult() || epoch != resultEpoch || frame.generation != service.snapshot().lookGeneration) {
                    completed.recycle(); return;
                }
                Bitmap previous = resultBitmap; resultBitmap = completed;
                renderedGeneration = frame.generation; renderedSequence = frame.sequence;
                resultImage.setImageBitmap(completed); resultImage.setVisibility(View.VISIBLE);
                if (previous != null && previous != completed) previous.recycle();
                resultImage.postOnAnimation(() -> {
                    if (mayDisplayResult() && epoch == resultEpoch && resultBitmap == completed
                            && resultImage.isAttachedToWindow() && resultImage.getWidth() > 0 && resultImage.getHeight() > 0)
                        service.ackZoomOutfitDisplayed(frame.generation, frame.sequence);
                });
            });
        });
    }
    private void clearResultFrame() {
        resultEpoch++; renderedGeneration = renderedSequence = 0;
        main.removeCallbacks(resultPoll); resultPollScheduled = false;
        if (resultImage != null) { resultImage.setVisibility(View.INVISIBLE); resultImage.setImageDrawable(null); }
        if (resultBitmap != null) { resultBitmap.recycle(); resultBitmap = null; }
    }

    private void addAssistantMessage(String value) {
        TextView bubble = text(value, 16, WHITE); bubble.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        bubble.setBackground(ui.roundedCorners(0x14ffffff, 0, 16, 16, 16, 4)); bubble.setMaxWidth(ui.dp(332));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2); params.gravity = Gravity.START;
        params.rightMargin = ui.dp(48); params.bottomMargin = ui.dp(24); messages.addView(bubble, params);
        historyBubbles.add(bubble); bubble.setVisibility(conversationExpanded ? View.VISIBLE : View.GONE);
    }
    private void addUserMessage(String value) {
        TextView bubble = text(value, 16, 0xff1b1b1b); bubble.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        bubble.setBackground(ui.roundedCorners(0xffd1d1d1, 0, 16, 16, 4, 16)); bubble.setMaxWidth(ui.dp(332));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2); params.gravity = Gravity.END;
        params.leftMargin = ui.dp(48); params.bottomMargin = ui.dp(24);
        bubble.setTag("user");
        int beforeCard = Math.max(0, messages.indexOfChild(resultCard));
        messages.addView(bubble, beforeCard, params);
        historyBubbles.add(bubble); bubble.setVisibility(conversationExpanded ? View.VISIBLE : View.GONE);
    }
    private void scrollToLatest() {
        conversation.post(() -> {
            if (isMeetingLookIsland() || previewExpanded) conversation.scrollTo(0, 0);
            else conversation.fullScroll(View.FOCUS_DOWN);
        });
    }

    private TextView text(String value, int size, int color) {
        TextView view = ui.text(value, size, color, false); view.setTypeface(bodyTypeface(false));
        view.setLineHeight(ui.dp(size == 16 ? 24 : size == 18 ? 28 : 20));
        if (size == 16) view.setLetterSpacing(-.01f); return view;
    }
    private Button pill(String label, boolean primary) {
        Button button = ui.button(label, primary); button.setTextSize(16); button.setTypeface(bodyTypeface(false));
        button.setMinHeight(0); button.setMinimumHeight(0); button.setMinWidth(0); button.setMinimumWidth(0);
        button.setTextColor(primary ? 0xff1b1b1b : Color.WHITE);
        button.setAllCaps(false); button.setSingleLine(true); button.setIncludeFontPadding(false);
        button.setGravity(Gravity.CENTER); button.setLineHeight(ui.dp(24)); button.setLetterSpacing(-.01f);
        button.setBackgroundTintList(null); button.setStateListAnimator(null);
        // Figma renders a centered 24dp text line inside the 40dp capsule. Its nominal
        // 52/12 padding is not a clipping constraint when the fill-width label grows.
        button.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        button.setBackground(ui.rounded(primary ? Color.WHITE : 0x14ffffff, 0, 9999));
        return button;
    }

    private void buildVoiceOverlay(FrameLayout surface) {
        voiceOverlay = new FrameLayout(this); voiceOverlay.setBackgroundColor(Color.TRANSPARENT);
        voiceOverlay.setClickable(true);
        voiceOverlay.setVisibility(View.GONE);
        voiceOverlay.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            voiceOverlay.setPadding(safe.left, conversationExpanded ? safe.top : 0, safe.right, safe.bottom); return insets;
        });
        LinearLayout panel = voicePanel = ui.column(); panel.setPadding(ui.dp(16), ui.dp(8), 0, ui.dp(16));
        panel.setMinimumHeight(ui.dp(152)); panel.setBackground(ui.rounded(0xeb000000, 0, 40)); panel.setClipToOutline(true);
        LinearLayout marker = ui.row(); marker.setPadding(0, 0, ui.dp(10), 0);
        View mark = MeetingLookHeaderStyle.listeningMark(this);
        marker.addView(mark, new LinearLayout.LayoutParams(0, ui.dp(40), 1));
        Button expand = new PresentationToggle(this);
        expand.setTranslationY(ui.dp(2));
        expand.setOnClickListener(view -> setConversationExpanded(!conversationExpanded));
        marker.addView(expand, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44))); ui.add(panel, marker);
        voiceTitle = text("Preparing voice input…", 18, WHITE); ui.add(panel, voiceTitle);
        ui.space(panel, 16);
        panel.addView(suggestions(), new LinearLayout.LayoutParams(-1, ui.dp(40)));
        FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        panelParams.setMargins(ui.dp(8), ui.dp(8), ui.dp(8), 0); voiceOverlay.addView(panel, panelParams);
        LinearLayout center = voiceCenter = ui.column(); center.setGravity(Gravity.CENTER);
        waveform = new VoiceWaveform(this); waveform.setContentDescription("Finish speaking and prepare your meeting look");
        waveform.setOnClickListener(view -> { if (speech != null) speech.finish(); });
        center.addView(waveform, new LinearLayout.LayoutParams(ui.dp(140), ui.dp(72)));
        voicePartial = text("", 18, 0xff1b1b1b); voicePartial.setGravity(Gravity.CENTER);
        voicePartial.setPadding(ui.dp(24), ui.dp(16), ui.dp(24), 0); ui.add(center, voicePartial);
        FrameLayout.LayoutParams centerParams = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
        voiceOverlay.addView(center, centerParams);
        VoiceGlowArc glow = new VoiceGlowArc(this); voiceGlow = glow;
        FrameLayout.LayoutParams glowParams = new FrameLayout.LayoutParams(-1, ui.dp(260), Gravity.BOTTOM);
        voiceOverlay.addView(glow, glowParams);
        LinearLayout actions = voiceActions = ui.row(); Button cancel = voiceCancel = pill("Cancel", false), type = voiceText = pill("Text", false);
        cancel.setOnClickListener(view -> cancelVoice()); type.setOnClickListener(view -> typeInstead());
        actions.addView(cancel, new LinearLayout.LayoutParams(0, ui.dp(56), 1));
        LinearLayout.LayoutParams typeParams = new LinearLayout.LayoutParams(0, ui.dp(56), 1); typeParams.leftMargin = ui.dp(8);
        actions.addView(type, typeParams);
        FrameLayout.LayoutParams actionParams = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        actionParams.setMargins(ui.dp(16), 0, ui.dp(16), ui.dp(56)); voiceOverlay.addView(actions, actionParams);
        surface.addView(voiceOverlay, new FrameLayout.LayoutParams(-1, -1));
    }

    private final class VoiceWaveform extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float level;
        VoiceWaveform(Context context) { super(context); setFocusable(true); setClickable(true); }
        void setLevel(float value) { level = value; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            paint.setColor(conversationExpanded ? Color.WHITE : 0xff1b1b1b); paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeWidth(ui.dp(3));
            for (int index = 0; index < 11; index++) {
                float x = getWidth() / 2f + (index - 5) * ui.dp(7);
                float height = ui.dp(3) + level * ui.dp(26) * (1f - Math.abs(index - 5) / 6f);
                canvas.drawLine(x, getHeight() / 2f - height / 2, x, getHeight() / 2f + height / 2, paint);
            }
        }
    }
    private Button icon(String label, String description) {
        Button button = pill(label, false); button.setBackgroundColor(Color.TRANSPARENT);
        button.setPadding(0, 0, 0, 0); button.setTextSize(25); button.setContentDescription(description); return button;
    }
    private final class PresentationToggle extends Button {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean cameraControl;
        PresentationToggle(Context context) { this(context, false); }
        PresentationToggle(Context context, boolean cameraControl) {
            super(context); this.cameraControl = cameraControl;
            setText(""); setBackgroundColor(Color.TRANSPARENT); setStateListAnimator(null);
            setPadding(0, 0, 0, 0); setMinWidth(0); setMinimumWidth(0);
            refreshIcon(); presentationToggles.add(this);
        }
        private boolean expanded() { return cameraControl ? previewExpanded : conversationExpanded; }
        void refreshIcon() {
            setContentDescription((expanded() ? "Collapse " : "Expand ") + (cameraControl ? "preview" : "conversation"));
            invalidate();
        }
        @Override protected void onDraw(Canvas canvas) {
            Bitmap icon = presentationIcon(expanded());
            if (icon == null) return;
            paint.setColorFilter(!conversationExpanded && getParent() == chatHeader
                    ? new android.graphics.PorterDuffColorFilter(0xff1b1b1b, android.graphics.PorterDuff.Mode.SRC_IN) : null);
            float size = ui.dp(expanded() ? 24 : 20);
            float left = (getWidth() - size) / 2f, top = (getHeight() - size) / 2f;
            canvas.drawBitmap(icon, null, new RectF(left, top, left + size, top + size), paint);
        }
    }
    private Bitmap presentationIcon(boolean collapsed) {
        Bitmap icon = collapsed ? collapseIcon : expandIcon;
        if (icon != null) return icon;
        try (java.io.InputStream source = getAssets().open("meeting-look/" + (collapsed ? "collapse" : "expand") + ".png")) {
            BitmapFactory.Options options = new BitmapFactory.Options(); options.inScaled = false;
            icon = BitmapFactory.decodeStream(source, null, options);
            if (collapsed) collapseIcon = icon; else expandIcon = icon;
        } catch (java.io.IOException unavailable) { }
        return icon;
    }
    private Typeface bodyTypeface(boolean medium) {
        Typeface face = medium ? meetingMedium : meetingBody;
        if (face == null) {
            try { face = Typeface.createFromAsset(getAssets(), "meeting-look/hanken-" + (medium ? "medium" : "regular") + ".ttf"); }
            catch (RuntimeException missing) { face = RealtimeEffectStyle.body(this); }
            if (medium) meetingMedium = face; else meetingBody = face;
        }
        return face;
    }
    private final class VoiceGlowArc extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        VoiceGlowArc(Context context) { super(context); setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO); }
        @Override protected void onDraw(Canvas canvas) {
            if (conversationExpanded) return;
            float width = getWidth(), height = getHeight();
            int[] colors = {0xff84baff, 0xffb3f7a3, 0xffffc1e9};
            for (int index = 0; index < colors.length; index++) {
                paint.setShader(new RadialGradient(width * (.2f + .3f * index), height * .98f, width * .42f,
                        new int[]{colors[index], colors[index] & 0x00ffffff}, null, Shader.TileMode.CLAMP));
                canvas.drawRect(0, 0, width, height, paint);
            }
            paint.setShader(null); paint.setColor(0x9fffffff); paint.setStyle(Paint.Style.FILL);
            canvas.drawOval(-width * .28f, height * .28f, width * 1.28f, height * 3.5f, paint);
        }
    }
    private final class MicrophoneButton extends Button {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        MicrophoneButton(Context context) { super(context); setText(""); setBackgroundColor(Color.TRANSPARENT); setStateListAnimator(null); }
        @Override protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, d = getResources().getDisplayMetrics().density;
            paint.setColor(conversationExpanded ? WHITE : 0xff1b1b1b); paint.setStrokeWidth(1.8f * d); paint.setStyle(Paint.Style.STROKE); paint.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawRoundRect(cx - 3 * d, cy - 8 * d, cx + 3 * d, cy + 3 * d, 3 * d, 3 * d, paint);
            canvas.drawArc(cx - 6 * d, cy - 5 * d, cx + 6 * d, cy + 7 * d, 0, 180, false, paint);
            canvas.drawLine(cx, cy + 7 * d, cx, cy + 11 * d, paint);
            canvas.drawLine(cx - 3 * d, cy + 11 * d, cx + 3 * d, cy + 11 * d, paint);
        }
    }
}
