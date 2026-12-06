// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.Map;
import org.json.JSONObject;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.taku.tryon.BuildConfig;
import org.taku.tryon.data.XmaxKeyStore;
import org.agentos.proactivity.api.ActionPresentationClient.Session;

/** User-started camera FGS. Preview and one explicit call phase are separately bounded; idle widgets own no frames. */
public final class MeetingLegacyCallTryOnService extends Service {
    static final String ACTION_START = "org.taku.tryon.call.START", ACTION_STOP = "org.taku.tryon.call.STOP";
    public static final String ACTION_WIDGET_ENABLE = "org.taku.tryon.call.WIDGET_ENABLE";
    public static final String ACTION_WIDGET_DISABLE = "org.taku.tryon.call.WIDGET_DISABLE";
    public static final String ACTION_WIDGET_EXPAND = "org.taku.tryon.call.WIDGET_EXPAND";
    public static final String ACTION_SHOPPING_START = "org.taku.tryon.shopping.START";
    static final String ACTION_COSPLAY_START = "org.taku.tryon.cosplay.START";
    public static final String EXTRA_SHOPPING_CATEGORY = "org.taku.tryon.extra.SHOPPING_CATEGORY";
    private static final String ACTION_SHOPPING_EXPAND = "org.taku.tryon.shopping.EXPAND";
    static final String REQUEST_ID = "requestId";
    private static final String CHANNEL = "call-tryon";
    private static final int NOTIFICATION_ID = 7204;
    private static final String MEETING_STATUS_CHANNEL = "meeting-look-status";
    private static final int MEETING_STATUS_NOTIFICATION_ID = 7209;
    private static final String MEETING_PREVIEW_LEFT = "Preview ended when you left Taku. This look was never applied in Zoom.";
    private static final String MEETING_CAMERA_WAIT = "Choose or start a meeting in Zoom, then turn on video within 25 seconds to apply your outfit.";
    private static final String CLOUD_CLEANUP_WARNING = "Xmax cloud close was not confirmed. Check account usage; temporary credentials remain subject to their expiry and points limit.";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledThreadPoolExecutor bridgeWorker = new ScheduledThreadPoolExecutor(1);
    private final ExecutorService tokenWorker = Executors.newSingleThreadExecutor();
    private final CallTryOnState gate = new CallTryOnState();
    private final CallTryOnDeadline hardDeadline = new CallTryOnDeadline(gate, SystemClock::elapsedRealtime,
            new CallTryOnDeadline.Listener() {
                @Override public void closed(long epoch, String reason) {
                    lastFailureCode = reason;
                    SessionResources run = resources;
                    MediaSegment segment = run != null && run.epoch == epoch ? run.segment : null;
                    String message = "handoff_prepare_timeout".equals(reason) && segment != null
                            && segment.previewCloudClosed != null && !segment.previewCloudClosed.isDone()
                            ? MeetingLookPreviewStatus.ZOOM_PREVIEW_CLEANUP_TIMEOUT
                            : MeetingLegacyCallTryOnFailures.deadline(reason, gate.phase());
                    closeResources(epoch, "duration_complete".equals(reason) || "session_wall_limit".equals(reason) ? "stopped" : "failed",
                            message, reason);
                }
                @Override public void rebind(long epoch) { rotateSegment(epoch, false, null); }
            });
    private final ArrayList<Runnable> listeners = new ArrayList<>();
    private final CallTryOnNotificationState notificationState = new CallTryOnNotificationState();
    private final LocalBinder binder = new LocalBinder();
    private final AtomicReference<SourceFrame> pendingSource = new AtomicReference<>();
    private final AtomicBoolean sourceScheduled = new AtomicBoolean();
    private final AtomicReference<RemoteFrame> pendingRemote = new AtomicReference<>();
    private final AtomicBoolean returnScheduled = new AtomicBoolean();
    private volatile long activeEpoch;
    private volatile boolean acceptingFrames;
    private MeetingLegacyTryOnFrameBridge bridge;
    private volatile SessionResources resources;
    private String prompt, reference;
    private volatile String state = "stopped", detail = "Choose an effect, then start in preview or a call.";
    private boolean foreground, destroyed, tokenRequested, widgetHost;
    private CallTryOnWidgetWindow widgetWindow;
    private String pendingWidgetRequestId;
    private static volatile boolean widgetVisible;
    private volatile boolean stopping, previewHandoff, handoffPrepared;
    private volatile boolean previewOwnerVisible;
    private final LocalPreviewOwnership<MeetingLegacyLocalShoppingFrameBridge.Source> localPreview = new LocalPreviewOwnership<>();
    private volatile MeetingLegacyShoppingPreviewWindow shoppingWindow;
    private ShoppingRetryWindow shoppingRetryWindow;
    private Session shoppingPresentationSession;
    private boolean shoppingUsesSystemCards;
    private final ShoppingRetryState shoppingRetry = new ShoppingRetryState();
    private volatile boolean shoppingRetryReady;
    private MeetingLegacyRealtimeImage shoppingReference;
    private MeetingLegacyRealtimeCallConfiguration shoppingConfiguration;
    private String shoppingCategory, shoppingPrompt;
    private ShoppingRequest pendingShopping;
    private volatile boolean shoppingOwned, shoppingClosingCamera;
    private long shoppingMockStartedAt, shoppingPreparedAt;
    private static volatile MeetingLegacyCallTryOnService shoppingHost;
    private static volatile boolean shoppingVisible, shoppingTransition, shoppingWindowReady, shoppingCaptureHidden;
    private static volatile boolean shoppingPresentationAttached;
    private static volatile String shoppingAcceptedReference, shoppingFailure = "";
    private static volatile String shoppingLastRequestId;
    private static final ShoppingStartAcks<Session> shoppingAcks = new ShoppingStartAcks<>();
    private static final AtomicInteger shoppingCleanups = new AtomicInteger();
    private String lastShoppingToast;
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) return;
            if (shoppingOwned || pendingShopping != null) stopShopping("stopped", "Screen off. Try-on stopped.", false);
            else if (resources != null && resources.zoomOutfitPrejoin && "preview".equals(gate.phase()))
                stopRun("stopped", "Screen off. Meeting look preview stopped.");
            else if (localPreview.current() != null) {
                localPreview.clear(); previewOwnerVisible = false;
                stopRun("stopped", "Screen off. Local preview effects stopped.");
            }
        }
    };
    private volatile String lastFailureCode = "none";
    private volatile boolean updatePending;
    private boolean cloudCleanupUnconfirmed;
    private volatile String updateDetail = "";
    private SessionUpdate updateRequest;
    private volatile long inputs, outputs;
    private long notifyAt;
    private int latestStartId;
    private static volatile Snapshot last = new Snapshot("stopped", "Live effects are off.", false, 60, 0, 0);

    public static final class Snapshot {
        public final String state, detail, phase;
        public final boolean previewSession;
        public final long waitingSeconds, phaseRemainingSeconds;
        public final boolean active;
        public final boolean updatePending;
        public final String updateDetail;
        public final boolean zoomOutfitPrejoin, lookReady, lookConfirmed;
        public final long lookGeneration;
        public final long remainingSeconds, sourceFrames, returnedFrames;
        Snapshot(String state, String detail, boolean active, long remaining, long inputs, long outputs) {
            this(state, detail, active, remaining, inputs, outputs, "call", false, remaining, remaining);
        }
        Snapshot(String state, String detail, boolean active, long remaining, long inputs, long outputs,
                String phase, boolean previewSession, long waitingSeconds, long phaseRemainingSeconds) {
            this(state, detail, active, remaining, inputs, outputs, phase, previewSession, waitingSeconds,
                    phaseRemainingSeconds, false, "");
        }
        Snapshot(String state, String detail, boolean active, long remaining, long inputs, long outputs,
                String phase, boolean previewSession, long waitingSeconds, long phaseRemainingSeconds,
                boolean updatePending, String updateDetail) {
            this(state, detail, active, remaining, inputs, outputs, phase, previewSession, waitingSeconds,
                    phaseRemainingSeconds, updatePending, updateDetail, false, false, false, 0);
        }
        Snapshot(String state, String detail, boolean active, long remaining, long inputs, long outputs,
                String phase, boolean previewSession, long waitingSeconds, long phaseRemainingSeconds,
                boolean updatePending, String updateDetail, boolean zoomOutfitPrejoin,
                boolean lookReady, boolean lookConfirmed, long lookGeneration) {
            this.phase = phase; this.previewSession = previewSession;
            this.waitingSeconds = waitingSeconds; this.phaseRemainingSeconds = phaseRemainingSeconds;
            this.state = state; this.detail = detail; this.active = active;
            remainingSeconds = remaining; sourceFrames = inputs; returnedFrames = outputs;
            this.updatePending = updatePending; this.updateDetail = updateDetail;
            this.zoomOutfitPrejoin = zoomOutfitPrejoin; this.lookReady = lookReady;
            this.lookConfirmed = lookConfirmed; this.lookGeneration = lookGeneration;
        }
    }
    public static Snapshot snapshot() { return last; }
    /** A read never creates/binds the camera service or starts a cloud request. */
    public static JSONObject diagnostic(Context context) { return new MeetingLegacyCallTryOnDiagnosticStore(context).read(); }
    static boolean mayOpenLocalPreview() {
        Snapshot value = last;
        return !shoppingVisible && !shoppingStartingOrStopping() && !"stopping".equals(value.state) && (!value.active
                || value.previewSession && "preview".equals(value.phase));
    }
    /** True only after an explicitly enabled camera FGS has successfully attached its control window. */
    public static boolean widgetEnabled() { return widgetVisible; }
    public static boolean shoppingActive() { return shoppingVisible; }
    public static boolean shoppingStartingOrStopping() { return shoppingTransition || shoppingCleanups.get() > 0; }
    /** Keep automatic screen observation away from any of our own camera previews or active calls. */
    public static boolean observationBlocked() {
        MeetingLegacyCallTryOnService host = shoppingHost;
        Snapshot value = last;
        return widgetVisible || shoppingVisible || shoppingStartingOrStopping() || value.active
                || "stopping".equals(value.state) || host != null && host.previewOwnerVisible;
    }
    /** The confirmation page can leave once its exact new reference has a visible FGS-owned window. */
    public static boolean shoppingReady() { return shoppingVisible && shoppingPresentationAttached && shoppingAcceptedReference != null; }
    static boolean shoppingReady(String requestedReferenceId) {
        return requestedReferenceId != null && requestedReferenceId.equals(shoppingAcceptedReference)
            && shoppingReady() && shoppingAcks.state(requestedReferenceId) == ShoppingStartAcks.State.ATTACHED;
    }
    /** Process-local opaque capability for the visible confirmation page; never included in dumps. */
    public static String shoppingReferenceId() { return shoppingAcceptedReference; }
    public static String shoppingFailure() { return shoppingFailure; }
    public static String shoppingFailure(String requestedReferenceId) {
        return shoppingAcks.failure(requestedReferenceId);
    }
    static boolean registerShoppingRequest(String id) { return shoppingAcks.register(id); }
    /** A separate, ticket-authorized entry shares only the existing exact-reference startup receipt. */
    static boolean registerCosplayRequest(String id) { return shoppingAcks.register(id); }
    static MeetingLegacyRealtimeCallConfiguration cosplayConfiguration(Context context) {
        return MeetingLegacyRealtimeCallConfiguration.loadCosplay(context);
    }
    /** Disabling voice cosplay stops only its current window, never an unrelated try-on or call. */
    static void stopCosplay() {
        MeetingLegacyCallTryOnService host = shoppingHost;
        if (host == null) return;
        Runnable stop = () -> {
            if (!host.destroyed && shoppingHost == host && host.shoppingOwned && "cosplay".equals(host.shoppingCategory))
                host.stopShopping("stopped", "Voice character swap disabled. Closing the camera.", false);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) stop.run(); else host.main.post(stop);
    }
    static boolean registerShoppingRequest(String id, String outfitPrompt) { return shoppingAcks.register(id, outfitPrompt); }
    static boolean registerShoppingRequest(String id, String outfitPrompt, Session presentation) {
        return shoppingAcks.register(id, outfitPrompt, presentation);
    }
    /** A failed startup may already have transferred presentation to the FGS-owned retry card. */
    static boolean shoppingRetryOwnsPresentation(Session session) {
        MeetingLegacyCallTryOnService host = shoppingHost;
        return session != null && host != null && !host.destroyed && host.shoppingOwned && host.shoppingRetry.waiting()
                && host.shoppingPresentationSession == session;
    }
    /** A real Cancel from the outgoing opening card may race its own early camera failure. */
    static void cancelShoppingPresentationRetry(Session session) {
        MeetingLegacyCallTryOnService host = shoppingHost;
        if (session == null || host == null) return;
        Runnable cancel = () -> {
            if (shoppingHost == host && !host.destroyed && host.shoppingOwned && host.shoppingRetry.waiting()
                    && host.shoppingPresentationSession == session)
                host.stopShopping("stopped", "Try-on cancelled.", false);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) cancel.run(); else host.main.post(cancel);
    }
    /** Cancels only this startup capability, including a not-yet-delivered service Intent. */
    static void cancelShoppingRequest(String id) {
        if (id == null) return;
        shoppingAcks.cancel(id); ImportedRealtimeReference.discard(id);
        MeetingLegacyCallTryOnService host = shoppingHost;
        if (host == null) return;
        Runnable stop = () -> {
            if (host.destroyed || shoppingHost != host) return;
            ShoppingRequest pending = host.pendingShopping;
            if (pending != null && id.equals(pending.id)) {
                host.pendingShopping = null; pending.image.close();
            }
            if (host.shoppingOwned && id.equals(shoppingAcceptedReference))
                host.stopShopping("stopped", "Try-on cancelled. Closing the camera.", false);
        };
        if (Looper.myLooper() == Looper.getMainLooper()) stop.run(); else host.main.post(stop);
    }
    public static void setShoppingCaptureHidden(boolean hidden) {
        shoppingCaptureHidden = hidden;
        MeetingLegacyCallTryOnService host = shoppingHost;
        if (host == null) return;
        Runnable update = () -> {
            if (host.destroyed || shoppingHost != host) return;
            if (host.shoppingWindow != null) host.shoppingWindow.setCaptureHidden(shoppingCaptureHidden);
            if (host.shoppingRetryWindow != null) host.shoppingRetryWindow.setCaptureHidden(shoppingCaptureHidden);
            if (host.widgetWindow != null) host.widgetWindow.setCaptureHidden(shoppingCaptureHidden);
        };
        if (Looper.myLooper() == host.main.getLooper()) update.run(); else host.main.post(update);
    }
    public final class LocalBinder extends Binder {
        void addListener(Runnable listener) { if (!listeners.contains(listener)) listeners.add(listener); listener.run(); }
        void removeListener(Runnable listener) { listeners.remove(listener); }
        Snapshot snapshot() { return last; }
        MeetingLegacyRealtimeCallConfiguration configuration() {
            SessionResources owned = resources;
            return owned == null ? null : owned.configuration;
        }
        public MeetingLegacyFalRealtimeProfile falProfile() {
            SessionResources owned = resources;
            return owned == null ? null : owned.falProfile;
        }
        boolean previewVisible(MeetingLegacyLocalShoppingFrameBridge.Source source) {
            SessionResources owned = resources;
            if (owned != null && owned.localPreviewSource != source) return false;
            if (!previewAvailable() || !localPreview.attach(source)) return false;
            previewOwnerVisible = true; return true;
        }
        boolean localPreviewSession() {
            SessionResources owned = resources;
            MeetingLegacyLocalShoppingFrameBridge.Source source = localPreview.current();
            return source != null && !(source instanceof MeetingLookCameraSource)
                    || owned != null && owned.localPreviewSession;
        }
        boolean attachEditor(android.widget.LinearLayout host, Runnable handoff) {
            if (destroyed || !widgetHost || widgetWindow == null) return false;
            widgetWindow.setLocalPreviewOnly(localPreview.current() != null);
            widgetWindow.attachTo(host, handoff); return true;
        }
        void detachEditor(android.widget.LinearLayout host) {
            if (widgetWindow != null) widgetWindow.detachFrom(host);
        }
        String importReference(String id) {
            if (destroyed || stopping || gate.active() || resources != null || pendingWidgetRequestId != null)
                return "Stop the current session before sharing another outfit.";
            if (widgetWindow == null || !widgetHost)
                return "Preview is not ready. Share the screenshot again.";
            MeetingLegacyRealtimeImage image = ImportedRealtimeReference.take(id);
            if (image == null) return "This image expired. Share it again and select the outfit.";
            if (!widgetWindow.acceptImportedReference(image)) {
                image.close(); return "The reference image is still being prepared. Share it again shortly.";
            }
            return null;
        }
        void stop() {
            stopRun("stopped", localPreviewSession() ? "Local preview effects stopped." : "Effects stopped. Restoring the original picture and filters.");
        }
        public boolean update(String description, String referenceImage) { return updateEffect(description, referenceImage); }
        boolean zoomOutfitPrejoin() {
            SessionResources run = resources;
            return run != null && run.zoomOutfitPrejoin && !run.closing.get() && gate.accepts(run.epoch);
        }
        boolean zoomOutfitConfirmed() {
            SessionResources run = resources;
            return run != null && run.zoomOutfitPrejoin && !run.closing.get() && !stopping
                    && gate.accepts(run.epoch) && run.prejoin.confirmed(run.epoch);
        }
        boolean confirmZoomOutfit() { return confirmZoomOutfit(activeEpoch); }
        boolean confirmZoomOutfit(long expectedGeneration) {
            if (Looper.myLooper() != main.getLooper()) return false;
            SessionResources run = zoomOutfitPreview();
            if (run == null || expectedGeneration != run.epoch || updatePending || !"running".equals(state)
                    || !run.prejoin.confirm(expectedGeneration)) return false;
            publish(state, "Look confirmed. Open Zoom when you are ready."); return true;
        }
        void invalidateZoomOutfitConfirmation() {
            if (Looper.myLooper() != main.getLooper()) return;
            SessionResources run = zoomOutfitPreview();
            if (run == null) return;
            run.prejoin.draftChanged(run.epoch);
            run.resultPreviewFrame = run.deliveredResultFrame = null;
            publish(state, "Your request changed. Stop and preview the new look before confirming it.");
        }
        /** The UI must decode and display this genuine returned frame before acknowledging it. */
        ZoomOutfitResultFrame zoomOutfitResultFrame() {
            SessionResources run = zoomOutfitPreview();
            ZoomOutfitResultFrame result = run == null ? null : run.resultPreviewFrame;
            if (result == null) return null;
            if (!result.fresh(SystemClock.elapsedRealtime())) {
                if (run.resultPreviewFrame == result) run.resultPreviewFrame = null;
                return null;
            }
            if (!run.prejoin.acquireFrame(run.epoch, result.sequence, result.receivedAt,
                    SystemClock.elapsedRealtime())) return null;
            // Keep one acquired result alive while decoding; a new RTC frame may replace only latest.
            run.deliveredResultFrame = result;
            return result.copy();
        }
        boolean ackZoomOutfitDisplayed(long expectedGeneration, long sequence) {
            if (Looper.myLooper() != main.getLooper()) return false;
            SessionResources run = zoomOutfitPreview();
            ZoomOutfitResultFrame result = run == null ? null : run.deliveredResultFrame;
            long now = SystemClock.elapsedRealtime();
            if (run == null || result == null || expectedGeneration != run.epoch
                    || result.generation != expectedGeneration || result.sequence != sequence || !result.fresh(now)
                    || !run.prejoin.displayedFrame(expectedGeneration, sequence, now)) return false;
            if (run.deliveredResultFrame == result) run.deliveredResultFrame = null;
            if (!last.lookReady) publish(state, "Review your look, then use it in Zoom.");
            return true;
        }
        /** Bounded, transient original pixels for press-and-hold comparison, never a processed/frozen demo. */
        byte[] zoomOutfitOriginalFrame() {
            SessionResources run = zoomOutfitPreview();
            SourceFrame original = run == null ? null : run.originalPreviewFrame;
            if (original == null || !CallTryOnState.freshFrame(original.receivedAt, SystemClock.elapsedRealtime())
                    || !accepts(run, original.segment)) return null;
            return original.frame.jpeg.clone();
        }
        /** Phase 1: retire the exact old media segment before releasing Camera2. */
        boolean prepareHandoff(Runnable ready) {
            SessionResources run = resources;
            if (run != null && run.zoomOutfitPrejoin && !run.prejoin.mayHandoff(run.epoch)) return false;
            if (ready == null || destroyed || shoppingOwned || localPreviewSession() || stopping || updatePending || outputs == 0 || !"running".equals(state) ||
                    !gate.beginHandoff(activeEpoch, SystemClock.elapsedRealtime())) return false;
            if (run != null && run.zoomOutfitPrejoin && !run.prejoin.beginHandoff(run.epoch)) return false;
            if (run != null) {
                run.originalPreviewFrame = null; run.resultPreviewFrame = run.deliveredResultFrame = null;
            }
            previewHandoff = true; handoffPrepared = false;
            if (widgetWindow != null) widgetWindow.collapse();
            rotateSegment(activeEpoch, true, ready); return true;
        }
        /** Phase 2: UI calls only after its CameraDevice.onClosed; a new bridge must never capture local tail frames. */
        boolean completeHandoff() {
            return completeHandoff(null);
        }
        boolean completeHandoff(BooleanSupplier launchZoom) {
            SessionResources owned = resources;
            if (owned != null && owned.zoomOutfitPrejoin && !owned.prejoin.handoffAdmitted(owned.epoch)) return false;
            if (localPreviewSession() || !previewHandoff || !handoffPrepared || stopping || destroyed ||
                    !gate.completeHandoff(activeEpoch, SystemClock.elapsedRealtime())) return false;
            handoffPrepared = false; previewOwnerVisible = false;
            if (owned == null || owned.closing.get()) return false;
            if (owned.zoomOutfitPrejoin) {
                if (!localPreview.detach(owned.localPreviewSource)) return false;
                owned.zoomHandoffCompleted = true;
            }
            openSegment(owned, launchZoom); return true;
        }
        void cancelZoomHandoff(MeetingLookCameraSource source) {
            SessionResources owned = resources;
            if (owned != null && owned.zoomOutfitPrejoin && owned.localPreviewSource == source) {
                localPreview.detach(source);
                previewOwnerVisible = false;
                finish(owned.epoch, "stopped", "Camera handoff stopped. Restoring the original picture and filters.");
            }
        }
        void previewHiddenForAppSwitch(MeetingLookCameraSource source) {
            SessionResources run = zoomOutfitPreview();
            if (run == null || !run.prejoin.ready(run.epoch)) {
                previewHidden(source);
                return;
            }
            if (run.localPreviewSource != source || !localPreview.detach(source) || !gate.stop(run.epoch)) return;
            previewOwnerVisible = false;
            hardDeadline.cancelFinished();
            run.zoomPreviewLeft = true;
            closeResources(run.epoch, "stopped", MEETING_PREVIEW_LEFT, "none");
        }
        void previewHidden(MeetingLegacyLocalShoppingFrameBridge.Source source) {
            if (!localPreview.detach(source)) return;
            previewOwnerVisible = false;
            stopRun("stopped", source instanceof MeetingLookCameraSource ? "Meeting look preview closed."
                    : "Local preview closed. Effects stopped.");
        }
    }
    private SessionResources zoomOutfitPreview() {
        SessionResources run = resources;
        return run != null && run.zoomOutfitPrejoin && !run.closing.get() && gate.accepts(run.epoch)
                && !destroyed && !stopping && !previewHandoff && previewOwnerVisible
                && "preview".equals(gate.phase()) ? run : null;
    }
    private boolean previewAvailable() {
        return !destroyed && !stopping && !shoppingOwned && !shoppingClosingCamera && pendingShopping == null
                && !previewHandoff && !handoffPrepared
                && (!gate.active() || gate.previewMode() && "preview".equals(gate.phase()));
    }
    @Override public void onCreate() {
        super.onCreate(); bridgeWorker.setRemoveOnCancelPolicy(true);
        bridgeWorker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        shoppingHost = this;
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED);
        else registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
    }
    @Override public IBinder onBind(Intent ignored) { return binder; }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        latestStartId = startId;
        if (intent == null) { if (!widgetHost && !shoppingOwned && !gate.active() && !stopping) stopSelf(startId); return START_NOT_STICKY; }
        if (ACTION_SHOPPING_START.equals(intent.getAction())) {
            acceptShopping(intent, false); return START_NOT_STICKY;
        }
        if (ACTION_COSPLAY_START.equals(intent.getAction())) {
            acceptShopping(intent, true); return START_NOT_STICKY;
        }
        if (ACTION_SHOPPING_EXPAND.equals(intent.getAction())) {
            if (shoppingWindow != null) shoppingWindow.expand();
            if (shoppingRetryWindow != null) shoppingRetryWindow.expand();
            return START_NOT_STICKY;
        }
        if (ACTION_WIDGET_ENABLE.equals(intent.getAction())) {
            enableWidget();
            return START_NOT_STICKY;
        }
        if (ACTION_WIDGET_EXPAND.equals(intent.getAction())) {
            if (widgetHost && widgetWindow != null) widgetWindow.expand();
            return START_NOT_STICKY;
        }
        if (ACTION_WIDGET_DISABLE.equals(intent.getAction())) {
            disableWidget();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            if (shoppingOwned || pendingShopping != null || shoppingClosingCamera) {
                stopShopping("stopped", "Try-on stopped. Restoring the original picture.", false); return START_NOT_STICKY;
            }
            stopRun("stopped", "Try-on stopped. Restoring the original picture and filters.");
            if (!gate.active() && !stopping && !widgetHost) releaseHost();
            return START_NOT_STICKY;
        }
        String requestId = intent.getStringExtra(REQUEST_ID);
        CallTryOnRequest request = CallTryOnRequest.take(requestId, SystemClock.elapsedRealtime());
        if (requestId != null && requestId.equals(pendingWidgetRequestId)) pendingWidgetRequestId = null;
        if (!ACTION_START.equals(intent.getAction()) || request == null) {
            // A restarted process cannot resurrect an old request or charge a new session.
            if (!gate.active() && !stopping) {
                publish("stopped", "This start request expired. Start again when ready."); if (!widgetHost) releaseHost();
            }
            return START_NOT_STICKY;
        }
        if (gate.active() || stopping || resources != null || shoppingOwned || shoppingClosingCamera) return START_NOT_STICKY;
        if (request.zoomCharacter && (previewOwnerVisible || localPreview.current() != null)) {
            publish("failed", "Close the current Taku preview before starting a character in Zoom.");
            if (!widgetHost) releaseHost(); return START_NOT_STICKY;
        }
        boolean meetingCamera = localPreview.current() instanceof MeetingLookCameraSource;
        if (request.zoomOutfitPrejoin && (!previewOwnerVisible || !meetingCamera)) {
            publish("failed", "Open the Taku meeting camera before preparing your look.");
            if (!widgetHost) releaseHost(); return START_NOT_STICKY;
        }
        if (meetingCamera && !request.zoomOutfitPrejoin) return START_NOT_STICKY;
        if (BuildConfig.MOCK) { publish("mock", "Demo build: no camera bridge or fal connection, and no cloud charges."); if (!widgetHost) releaseHost(); return START_NOT_STICKY; }
        if (!permissionsGranted()) { publish("failed", "Allow camera access and notifications, then start again."); if (!widgetHost) releaseHost(); return START_NOT_STICKY; }
        MeetingLegacyRealtimeCallConfiguration configuration = null;
        if (request.zoomOutfitPrejoin) {
            configuration = MeetingLegacyRealtimeCallConfiguration.loadMeetingOutfit(this);
            if (!configuration.hasKey(this)) {
                publish("failed", "Save an XMax key in Connection settings to preview your outfit.");
                if (!widgetHost) releaseHost();
                return START_NOT_STICKY;
            }
        } else if (request.zoomCharacter) {
            configuration = new MeetingLegacyRealtimeCallConfiguration(
                    MeetingLegacyRealtimeCallConfiguration.Provider.LUCY, request.environment);
        }
        if (!ensureForeground("Preparing live call effects…")) return START_NOT_STICKY;
        beginRun(request.zoomOutfitPrejoin ? RealtimeEffectPreset.OUTFIT.buildPrompt(request.prompt, request.reference != null)
                : request.prompt, request.reference, previewOwnerVisible, configuration,
                request.zoomCharacter ? MeetingLegacyFalRealtimeProfile.CHARACTER_26 : null, request.zoomOutfitPrejoin);
        return START_NOT_STICKY;
    }
    /** Shopping and calls share RTC and deadlines, with separate camera transport ownership. */
    private void beginRun(String description, String referenceImage, boolean previewMode) {
        beginRun(description, referenceImage, previewMode, null, null);
    }
    private void beginRun(String description, String referenceImage, boolean previewMode,
            MeetingLegacyRealtimeCallConfiguration fixedConfiguration, MeetingLegacyFalRealtimeProfile fixedProfile) {
        beginRun(description, referenceImage, previewMode, fixedConfiguration, fixedProfile, false);
    }
    private void beginRun(String description, String referenceImage, boolean previewMode,
            MeetingLegacyRealtimeCallConfiguration fixedConfiguration, MeetingLegacyFalRealtimeProfile fixedProfile, boolean zoomOutfitPrejoin) {
        prompt = description; reference = referenceImage;
        cloudCleanupUnconfirmed = false;
        clearUpdate("");
        inputs = outputs = 0; tokenRequested = false; acceptingFrames = false;
        previewHandoff = handoffPrepared = false; lastFailureCode = "none";
        activeEpoch = gate.begin(SystemClock.elapsedRealtime(), previewMode);
        final long epoch = activeEpoch;
        resources = new SessionResources(epoch, shoppingOwned, fixedConfiguration != null ? fixedConfiguration
                : shoppingOwned ? shoppingConfiguration : MeetingLegacyRealtimeCallConfiguration.forRun(this, false),
                !shoppingOwned && previewMode ? localPreview.current() : null,
                fixedProfile != null ? fixedProfile : shoppingOwned && "cosplay".equals(shoppingCategory)
                        && shoppingConfiguration.provider == MeetingLegacyRealtimeCallConfiguration.Provider.LUCY
                        ? MeetingLegacyFalRealtimeProfile.CHARACTER_26 : MeetingLegacyFalRealtimeProfile.LEGACY_VTON, zoomOutfitPrejoin);
        if (zoomOutfitPrejoin) {
            try {
                getSystemService(NotificationManager.class).cancel(MEETING_STATUS_NOTIFICATION_ID);
            } catch (RuntimeException notificationUnavailable) {
                // A stale status notification cannot block a new preview.
            }
        }
        if (shoppingOwned) gate.allowShoppingRecovery(epoch);
        hardDeadline.start(epoch);
        resources.diagnostic = new MeetingLegacyCallTryOnDiagnosticRecorder(new MeetingLegacyCallTryOnDiagnosticStore(this),
                shoppingOwned ? "shopping" : previewMode ? "preview" : widgetHost ? "widget" : "call",
                gate.phase(), SystemClock::elapsedRealtime, System::currentTimeMillis);
        resources.diagnostic.provider(resources.configuration.provider == MeetingLegacyRealtimeCallConfiguration.Provider.XMAX ? "xmax" : "lucy", resources.configuration.environment);
        publish("starting", "Preparing the camera…");
        openSegment(resources);
        main.post(tick);
    }
    private void acceptShopping(Intent intent, boolean cosplay) {
        String id = intent.getStringExtra(ImportedRealtimeReference.EXTRA_REFERENCE_ID);
        String category = intent.getStringExtra(EXTRA_SHOPPING_CATEGORY);
        if (id != null && (id.equals(shoppingAcceptedReference) || pendingShopping != null && id.equals(pendingShopping.id))) return;
        shoppingLastRequestId = id; shoppingFailure = "";
        if (cosplay && (!"cosplay".equals(category) || !shoppingAcks.pending(id)
                || !CosplaySettings.enabled(this) || CosplaySettings.voiceOnly(this))) {
            rejectShopping(id, "This character request ended. Enable voice character swap and ask Taku again."); return;
        }
        if (!shoppingAcks.accept(id)) {
            rejectShopping(id, "This try-on request ended. Please confirm again."); return;
        }
        if (id == null || !(cosplay ? "cosplay".equals(category)
                : "outfit".equals(category) || "accessories".equals(category))) {
            rejectShopping(id, "This item expired. Capture and select it again."); return;
        }
        if ((cosplay && observationBlocked()) || destroyed || shoppingClosingCamera || pendingShopping != null || stopping || !shoppingOwned && shoppingStartingOrStopping() ||
                !shoppingOwned && (previewOwnerVisible || gate.active() || resources != null || pendingWidgetRequestId != null)) {
            rejectShopping(id, "The camera or call is using live effects. Stop it before trying again."); return;
        }
        if (!permissionsGranted() || !Settings.canDrawOverlays(this)) {
            rejectShopping(id, "Allow camera access, notifications, and display over other apps, then confirm try-on."); return;
        }
        MeetingLegacyRealtimeCallConfiguration configuration = cosplay ? cosplayConfiguration(this) : MeetingLegacyRealtimeCallConfiguration.loadShopping(this);
        if (!BuildConfig.MOCK && !configuration.hasKey(this)) {
            rejectShopping(id, configuration.missingShoppingKeyMessage()); return;
        }
        MeetingLegacyRealtimeImage image = ImportedRealtimeReference.take(id);
        if (image == null) { rejectShopping(id, "This image expired. Capture and select it again."); return; }
        if (!ensureForeground("Preparing live try-on…")) {
            image.close(); rejectShopping(id, "Could not start the camera service. Go back and try again."); return;
        }
        // Voice cosplay uses only its fixed clothing/accessories preset, never a caller-provided model prompt or legacy action token.
        String incomingPrompt = shoppingAcks.takePrompt(id);
        Session incomingPresentation = shoppingAcks.takePresentation(id);
        ShoppingRequest request = new ShoppingRequest(id, category, image, cosplay ? null : incomingPrompt,
                cosplay ? null : incomingPresentation, configuration);
        if (shoppingOwned && resources != null) {
            // A user-confirmed replacement is a new bounded run, only after the exact
            // previous bridge has restored. The same local CameraDevice remains open.
            pendingShopping = request; shoppingTransition = true; shoppingWindowReady = false; shoppingPresentationAttached = false;
            stopRun("stopped", "Finishing the previous item and restoring the original picture…");
        } else applyShopping(request);
    }
    private void rejectShopping(String id, String message) {
        ImportedRealtimeReference.discard(id); shoppingFailure = message; shoppingAcks.fail(id, message);
        if (!shoppingOwned && !widgetHost && !gate.active() && !stopping && resources == null) releaseHost();
    }
    private void applyShopping(ShoppingRequest request) {
        if (!shoppingAcks.pending(request.id)) { request.image.close(); return; }
        if (destroyed || stopping || resources != null || gate.active()) {
            request.image.close(); shoppingFailure = "The previous session is still ending. Please confirm again.";
            shoppingAcks.fail(request.id, shoppingFailure); return;
        }
        clearShoppingRetry();
        shoppingTransition = true; shoppingWindowReady = false; shoppingPresentationAttached = false; shoppingVisible = shoppingOwned = true;
        if (!request.id.equals(shoppingAcceptedReference)) shoppingAcks.cancel(shoppingAcceptedReference);
        shoppingAcceptedReference = request.id; shoppingFailure = "";
        lastShoppingToast = null;
        widgetHost = false; closeWidgetWindow(); previewOwnerVisible = true;
        if (shoppingReference != null) shoppingReference.close();
        shoppingReference = request.image; shoppingCategory = request.category; shoppingPrompt = request.prompt;
        shoppingConfiguration = request.configuration;
        shoppingPresentationSession = request.presentation;
        shoppingUsesSystemCards = request.presentation != null;
        shoppingMockStartedAt = 0; shoppingPreparedAt = SystemClock.elapsedRealtime();
        openShoppingPreview();
    }
    private void openShoppingPreview() {
        try {
            if (shoppingWindow == null) {
                shoppingWindow = new MeetingLegacyShoppingPreviewWindow(this, new MeetingLegacyShoppingPreviewWindow.Actions() {
                    @Override public void presentationReady(MeetingLegacyShoppingPreviewWindow window) { acknowledgeShoppingPresentation(window); }
                    @Override public void cameraReady() { beginShoppingWhenCameraReady(); }
                    @Override public void failed(String message) { stopShopping("failed", message, true); }
                    @Override public void close() { stopShopping("stopped", "Try-on closed. Restoring the original picture.", false); }
                }, !BuildConfig.MOCK);
                if ("cosplay".equals(shoppingCategory))
                    shoppingWindow.setCharacterModel(shoppingConfiguration.provider == MeetingLegacyRealtimeCallConfiguration.Provider.LUCY
                            ? "Lucy 2.6" : "XMax");
                shoppingWindow.setCaptureHidden(shoppingCaptureHidden);
                shoppingWindow.show();
            }
            acknowledgeShoppingPresentation(shoppingWindow);
            shoppingWindow.render(last);
            main.removeCallbacks(shoppingTick); main.post(shoppingTick);
            beginShoppingWhenCameraReady();
        } catch (RuntimeException | LinkageError unavailable) {
            stopShopping("failed", "Could not open the try-on window. Check camera and overlay permissions, then try again.", true);
        }
    }
    /** The system host attaches asynchronously; only the current live window can acknowledge its reference. */
    private void acknowledgeShoppingPresentation(MeetingLegacyShoppingPreviewWindow window) {
        if (window == null || window != shoppingWindow || destroyed || stopping || !shoppingOwned) return;
        shoppingPresentationAttached = foreground && window.isAttached();
        if (shoppingPresentationAttached && shoppingAcceptedReference != null)
            shoppingAcks.attached(shoppingAcceptedReference);
    }
    private void beginShoppingWhenCameraReady() {
        if (!shoppingOwned || destroyed || stopping || shoppingRetry.waiting() || shoppingWindow == null || shoppingReference == null || shoppingConfiguration == null
                || !shoppingWindow.isAttached() || !shoppingWindow.isCameraOpen()) return;
        shoppingWindowReady = true; shoppingTransition = false;
        if (BuildConfig.MOCK) {
            if (shoppingMockStartedAt == 0) {
                shoppingMockStartedAt = SystemClock.elapsedRealtime();
                publish("shopping_mock", "Local preview · Demo build, no model connection or cloud charges.");
            }
            return;
        }
        if (resources != null || gate.active()) return;
        if ("cosplay".equals(shoppingCategory) && CosplaySettings.voiceOnly(this)) {
            stopShopping("stopped", "Voice recognition only. Live preview is paused.", false); return;
        }
        RealtimeEffectPreset preset = "cosplay".equals(shoppingCategory) ? RealtimeEffectPreset.COSPLAY
                : "accessories".equals(shoppingCategory) ? RealtimeEffectPreset.ACCESSORIES : RealtimeEffectPreset.OUTFIT;
        String description = preset.buildPrompt("cosplay".equals(shoppingCategory) ? null : shoppingPrompt, true);
        if (shoppingConfiguration.provider == MeetingLegacyRealtimeCallConfiguration.Provider.LUCY) {
            try {
                // Both Lucy profiles need an aligned cloud reference, including
                // shopping crops whose arbitrary dimensions otherwise fail at startup.
                beginRun(description,
                        shoppingReference.lucyCharacterDataUri(), true);
            } catch (java.io.IOException invalid) {
                stopShopping("failed", "Could not prepare this try-on image for Lucy. Choose a clearer reference and try again.", true);
            }
        } else beginRun(description, shoppingReference.dataUri, true);
    }
    private final Runnable shoppingTick = new Runnable() {
        @Override public void run() {
            if (!shoppingOwned || destroyed) return;
            if (shoppingRetry.waiting()) return; // The failure overlay owns its own bounded, camera-free wait.
            if (!Settings.canDrawOverlays(MeetingLegacyCallTryOnService.this) || !permissionsGranted()) {
                stopShopping("failed", "Camera, notification, or overlay permission was turned off. Try-on stopped.", true); return;
            }
            if (!getSystemService(android.os.PowerManager.class).isInteractive()) {
                stopShopping("stopped", "Screen off. Try-on stopped.", false); return;
            }
            if (!shoppingWindowReady && !stopping && SystemClock.elapsedRealtime() - shoppingPreparedAt >= 12_000) {
                stopShopping("failed", "The camera is not ready. Try-on stopped. Please try again.", true); return;
            }
            if (BuildConfig.MOCK && shoppingMockStartedAt > 0 && SystemClock.elapsedRealtime() - shoppingMockStartedAt >= 60_000) {
                stopShopping("stopped", "This local preview has ended.", false); return;
            }
            if (shoppingWindow != null) shoppingWindow.render(last);
            main.postDelayed(this, 250);
        }
    };
    private void stopShopping(String finalState, String message, boolean failed) {
        if (failed) reportShoppingFailure(message);
        ShoppingRequest pending = pendingShopping; pendingShopping = null;
        if (pending != null) {
            if (failed) shoppingAcks.fail(pending.id, message);
            else shoppingAcks.cancel(pending.id);
            pending.image.close();
        }
        shoppingTransition = true; shoppingWindowReady = false;
        if (resources != null && resources.shoppingSession) {
            stopRun(finalState, message);
            // A genuine failure retains pixels only after the exact run is invalidated.
            // The Main cleanup callback decides whether it can offer an explicit retry.
            if (failed && canRetainShoppingRetry()) return;
        } else if (failed && !stopping && prepareShoppingRetry(message)) {
            shoppingRetry.bridgeRestored(true); // No bridge/run was opened for this local camera failure.
            prompt = reference = null; publish("failed", message); updateShoppingRetry(); return;
        }
        closeShoppingWindow();
        if (resources == null && !stopping) {
            prompt = reference = null; publish(finalState, message);
            if (!shoppingClosingCamera) { shoppingTransition = false; releaseHost(); }
        }
    }
    private void closeShoppingWindow() {
        clearShoppingRetry();
        shoppingAcks.cancel(shoppingAcceptedReference);
        shoppingOwned = false;
        if (shoppingHost == this || shoppingHost == null) {
            shoppingVisible = shoppingWindowReady = shoppingPresentationAttached = false; shoppingAcceptedReference = null;
        }
        previewOwnerVisible = false; main.removeCallbacks(shoppingTick);
        if (shoppingReference != null) { shoppingReference.close(); shoppingReference = null; }
        shoppingCategory = shoppingPrompt = null; shoppingMockStartedAt = 0;
        shoppingConfiguration = null;
        shoppingPresentationSession = null;
        closeShoppingCamera();
    }
    /** CameraDevice.onClosed is independent from the bridge restoration ACK. */
    private void closeShoppingCamera() {
        MeetingLegacyShoppingPreviewWindow closing = shoppingWindow; shoppingWindow = null;
        if (closing != null) {
            shoppingClosingCamera = true; shoppingCleanups.incrementAndGet();
            closing.close(() -> {
                shoppingClosingCamera = false; shoppingCleanups.decrementAndGet();
                if (shoppingHost == this || shoppingHost == null) shoppingTransition = stopping || pendingShopping != null;
                if (shoppingRetry.waiting()) { shoppingRetry.cameraClosed(); updateShoppingRetry(); }
                if (!shoppingOwned && !stopping && resources == null && pendingShopping == null && !widgetHost) releaseHost();
            });
        } else if (!shoppingClosingCamera) {
            if (shoppingRetry.waiting()) shoppingRetry.cameraClosed();
            if (!stopping && pendingShopping == null && (shoppingHost == this || shoppingHost == null)) shoppingTransition = false;
        }
    }

    private boolean canRetainShoppingRetry() {
        return !destroyed && foreground && shoppingOwned && pendingShopping == null && shoppingReference != null && shoppingConfiguration != null
                && !shoppingReference.preview.isRecycled() && permissionsGranted() && Settings.canDrawOverlays(this)
                && getSystemService(android.os.PowerManager.class).isInteractive()
                && !getSystemService(android.app.KeyguardManager.class).isDeviceLocked();
    }
    /** Main only. This UI holds no camera or cloud connection and never starts by itself. */
    private boolean prepareShoppingRetry(String message) {
        if (shoppingPresentationSession == null || !canRetainShoppingRetry()) return false;
        if (!shoppingRetry.waiting() && !shoppingRetry.failed(SystemClock.elapsedRealtime())) return false;
        shoppingRetryReady = false;
        shoppingAcks.fail(shoppingAcceptedReference, message);
        shoppingAcceptedReference = null; // Never redeem/replay the old startup capability on Retry.
        shoppingPresentationAttached = shoppingWindowReady = false; previewOwnerVisible = false;
        main.removeCallbacks(shoppingTick);
        closeShoppingCamera();
        try {
            if (shoppingRetryWindow == null) shoppingRetryWindow = new ShoppingRetryWindow(this, shoppingPresentationSession, new ShoppingRetryWindow.Actions() {
                @Override public void retry() { retryShopping(); }
                @Override public void close() { stopShopping("stopped", "Try-on closed.", false); }
            });
            shoppingRetryWindow.setCaptureHidden(shoppingCaptureHidden);
            shoppingRetryWindow.show(message, false);
            main.removeCallbacks(shoppingRetryTick); main.post(shoppingRetryTick);
            return true;
        } catch (RuntimeException | LinkageError unavailable) {
            clearShoppingRetry(); return false;
        }
    }
    private void updateShoppingRetry() {
        if (!shoppingRetry.waiting() || destroyed) return;
        if (shoppingRetry.expired(SystemClock.elapsedRealtime()) || !canRetainShoppingRetry()) {
            stopShopping("stopped", "Retry ended. Return to the LIVE to try another outfit.", false); return;
        }
        shoppingRetryReady = resources == null && !stopping && !shoppingClosingCamera
                && shoppingRetry.ready(SystemClock.elapsedRealtime());
        if (shoppingRetryWindow != null) shoppingRetryWindow.setRetryEnabled(shoppingRetryReady);
    }
    private final Runnable shoppingRetryTick = new Runnable() {
        @Override public void run() {
            updateShoppingRetry();
            if (shoppingRetry.waiting() && !destroyed) main.postDelayed(this, 250);
        }
    };
    /** Only the visible Retry button reaches here. Every click consumes one failed attempt. */
    private void retryShopping() {
        if (!canRetainShoppingRetry() || shoppingCaptureHidden) {
            stopShopping("stopped", "Retry ended. Return to the LIVE to try another outfit.", false); return;
        }
        if (shoppingConfiguration == null || !BuildConfig.MOCK && !shoppingConfiguration.hasKey(this)) {
            stopShopping("stopped", shoppingConfiguration == null ? "This try-on configuration expired. Return to the LIVE and try again."
                    : shoppingConfiguration.missingShoppingKeyMessage(), false); return;
        }
        if (resources != null || stopping || shoppingClosingCamera || gate.active()
                || !shoppingRetry.take(SystemClock.elapsedRealtime())) { updateShoppingRetry(); return; }
        clearShoppingRetry();
        shoppingFailure = ""; lastShoppingToast = null; lastFailureCode = "none";
        shoppingTransition = true; shoppingWindowReady = shoppingPresentationAttached = false;
        previewOwnerVisible = true; shoppingPreparedAt = SystemClock.elapsedRealtime(); shoppingMockStartedAt = 0;
        // Reuse the bounded in-memory garment, not the observer reminder/history or an old RTC/token.
        publish("starting", "Preparing retry…"); openShoppingPreview();
    }
    private void clearShoppingRetry() {
        shoppingRetryReady = false; shoppingRetry.clear(); main.removeCallbacks(shoppingRetryTick);
        ShoppingRetryWindow closing = shoppingRetryWindow; shoppingRetryWindow = null;
        if (closing != null) closing.close();
    }
    private void reportShoppingFailure(String message) {
        shoppingFailure = message;
        shoppingAcks.fail(shoppingAcceptedReference, message);
        // The capture page handles its own failures while hidden. Once back in the
        // shopping app, explain a fixed product failure instead of silently vanishing.
        if (!shoppingUsesSystemCards && !shoppingCaptureHidden && !destroyed && !message.equals(lastShoppingToast)) {
            lastShoppingToast = message;
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show();
        }
    }
    private void enableWidget() {
        if (shoppingOwned || shoppingClosingCamera || pendingShopping != null) return;
        if (widgetHost && widgetWindow != null && widgetVisible) {
            try { widgetWindow.render(last); } catch (RuntimeException failure) { disableWidget(); }
            return;
        }
        if (!permissionsGranted() || !Settings.canDrawOverlays(this)) {
            publish("failed", "Allow camera access, notifications, and display over other apps in settings.");
            if (!gate.active() && !stopping) releaseHost();
            return;
        }
        if (!ensureForeground("Try-on controls are open. Cloud processing has not started.")) return;
        try {
            widgetWindow = new CallTryOnWidgetWindow(this, new CallTryOnWidgetWindow.Actions() {
                @Override public void start(String description, String referenceImage) { startFromWidget(description, referenceImage); }
                @Override public boolean update(String description, String referenceImage) { return updateEffect(description, referenceImage); }
                @Override public void stop() { stopRun("stopped", "Try-on stopped. Restoring the original picture and filters."); }
                @Override public void closeWidget() { disableWidget(); }
            });
            widgetWindow.show();
            widgetWindow.setCaptureHidden(shoppingCaptureHidden);
            widgetHost = true; widgetVisible = true;
            if (!gate.active() && !stopping) publish("widget_idle", "Choose a scene and start in video preview. Check the effect before joining a call.");
            else widgetWindow.render(last);
            refreshNotification();
        } catch (RuntimeException failure) {
            closeWidgetWindow(); widgetHost = false;
            publish("failed", "Could not show try-on controls. Check overlay permission, then reopen them.");
            if (!gate.active() && !stopping) releaseHost();
        }
    }
    private void startFromWidget(String description, String referenceImage) {
        if (!widgetHost || !widgetVisible || destroyed || gate.active() || stopping || resources != null || pendingWidgetRequestId != null) return;
        if (!BuildConfig.MOCK && !hasRealtimeKey()) {
            widgetWindow.showMessage("Save the selected live-call provider Key in connection settings. Processing has not started."); return;
        }
        String id = null;
        try {
            id = CallTryOnRequest.put(description, referenceImage, SystemClock.elapsedRealtime());
            pendingWidgetRequestId = id;
            // Only the one-shot opaque ID crosses the Intent boundary; clicking again never retries a paid session.
            startService(new Intent(this, MeetingLegacyCallTryOnService.class).setAction(ACTION_START).putExtra(REQUEST_ID, id));
        } catch (RuntimeException failure) {
            CallTryOnRequest.discard(id);
            pendingWidgetRequestId = null;
            if (widgetWindow != null) widgetWindow.showMessage("The outfit is invalid or the service is not ready. Check and try again.");
        }
    }
    /** Local UI controls only: never starts a session, mints a token or changes any deadline. */
    private boolean updateEffect(String description, String referenceImage) {
        // LocalBinder is deliberately synchronous; only the UI/Main actor may reserve an update.
        if (Looper.myLooper() != main.getLooper()) return false;
        SessionResources run = resources;
        if (run != null && run.zoomOutfitPrejoin && !run.closing.get()) {
            run.prejoin.draftChanged(run.epoch);
            run.resultPreviewFrame = run.deliveredResultFrame = null;
            updateDetail = "Stop and preview the revised look before confirming it for Zoom.";
            publish(state, detail); return false;
        }
        MediaSegment segment = run == null ? null : run.segment;
        if (BuildConfig.MOCK || destroyed || stopping || gate.handoffWaiting() || handoffPrepared || updatePending ||
                !"running".equals(state) || !accepts(run, segment)) return false;
        try {
            if (description == null || description.isBlank() || description.length() > 2000)
                throw new IllegalArgumentException("invalid_update");
            CallTryOnRequest.validate(description, referenceImage);
        } catch (RuntimeException invalid) {
            updateDetail = "Check the effect description and reference image before applying."; publish(state, detail); return false;
        }
        MeetingLegacyRealtimeCallTransport current = segment.rtc.get();
        if (current == null) return false;
        SessionUpdate accepted = new SessionUpdate(run, segment, description, referenceImage);
        if (!current.update(description, referenceImage, code -> main.post(() -> {
            if (updateRequest != accepted || !accepts(run, segment) || stopping || !"running".equals(state)) return;
            updateRequest = null; updatePending = false;
            if ("updated".equals(code)) {
                // Only an ACK-confirmed pair survives camera/app handoff. A rejected,
                // timed-out or retired segment never commits its draft to the run.
                prompt = accepted.prompt; reference = accepted.reference;
                updateDetail = "Effect updated. The remaining session time is unchanged.";
            } else if ("update_rejected".equals(code)) {
                updateDetail = "The model rejected this update. The picture may have changed partially. Stop and start again.";
            } else {
                updateDetail = "The update was not confirmed. The video connection is still open. Stop and start again to retry.";
            }
            publish(state, detail);
        }))) {
            String availability = current.updateAvailability();
            updateDetail = "unsupported".equals(availability) ?
                    "Stop, then start a new session to change Xmax settings." :
                    "initial_unconfirmed".equals(availability) ?
                    "The initial settings are not confirmed yet. Stop and start again to change the effect." :
                    "unconfirmed".equals(availability) ? "The previous update was not confirmed. Stop and start again before updating." :
                    "The effect service is not ready. No update was sent.";
            publish(state, detail); return false;
        }
        updateRequest = accepted; updatePending = true;
        updateDetail = "Waiting for the model to confirm the update…";
        publish(state, detail); return true;
    }
    private void clearUpdate(String message) {
        updateRequest = null; updatePending = false; updateDetail = message;
    }
    private boolean ensureForeground(String text) {
        if (foreground) return true; // The real foreground setup established the camera FGS before leaving its Activity.
        notificationState.reset();
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Live try-on", NotificationManager.IMPORTANCE_LOW));
            boolean widget = widgetHost, activeOrStopping = gate.active() || stopping;
            notificationState.publish(text, widget, activeOrStopping, () ->
                    startForeground(NOTIFICATION_ID, notification(text, widget, activeOrStopping), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA));
            foreground = true;
            return true;
        } catch (RuntimeException failure) {
            publish("failed", "Could not start the foreground service. Cloud processing has not started.");
            if (!widgetHost && !gate.active() && !stopping) releaseHost();
            return false;
        }
    }
    private void disableWidget() {
        if (shoppingOwned || pendingShopping != null || shoppingClosingCamera) {
            stopShopping("stopped", "Try-on closed. Restoring the original picture.", false); return;
        }
        cancelPendingWidgetRequest();
        widgetHost = false; closeWidgetWindow();
        if (gate.active()) stopRun("stopped", "Try-on controls closed. Restoring the original picture and filters.");
        else if (!stopping && resources == null) {
            publish("stopped", "Try-on controls closed. No cloud connection."); releaseHost();
        }
    }
    private void closeWidgetWindow() {
        widgetVisible = false;
        CallTryOnWidgetWindow closing = widgetWindow; widgetWindow = null;
        if (closing != null) try { closing.close(); } catch (RuntimeException ignored) { }
    }
    private void releaseHost() {
        if (shoppingOwned || pendingShopping != null || shoppingClosingCamera || stopping) return;
        notificationState.reset();
        if (foreground) { stopForeground(STOP_FOREGROUND_REMOVE); foreground = false; }
        stopSelf(latestStartId);
    }
    private void refreshNotification() {
        if (!foreground) return;
        String text = detail;
        boolean widget = widgetHost, activeOrStopping = gate.active() || stopping;
        try {
            notificationState.publish(text, widget, activeOrStopping, () ->
                    getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, notification(text, widget, activeOrStopping)));
        }
        catch (RuntimeException failure) {
            notificationState.reset();
            widgetHost = false; closeWidgetWindow();
            foreground = false;
            try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (RuntimeException ignored) { }
            if (shoppingOwned || pendingShopping != null) stopShopping("failed", "Notifications are unavailable. Try-on stopped.", true);
            else if (gate.active()) stopRun("failed", "Notifications are unavailable. Live effects stopped.");
            else if (!stopping && resources == null) releaseHost();
        }
    }
    private boolean permissionsGranted() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
                (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
                getSystemService(NotificationManager.class).areNotificationsEnabled();
    }
    private boolean accepts(SessionResources run, MediaSegment segment) {
        return run != null && segment != null && resources == run && run.segment == segment &&
                !run.closing.get() && !segment.closing.get() && gate.acceptsSegment(run.epoch, segment.id)
                && (!segment.localFrames || localPreview.owns(run.localPreviewSource));
    }
    private void openSegment(SessionResources run) {
        openSegment(run, null);
    }
    private void openSegment(SessionResources run, BooleanSupplier launchZoom) {
        if (resources != run || run.closing.get() || !gate.accepts(run.epoch)) return;
        MeetingLegacyShoppingPreviewWindow shopping = shoppingWindow;
        if (run.shoppingSession && shopping == null) {
            fail(run.epoch, "The try-on window closed. Confirm again to start."); return;
        }
        boolean localFrames = run.localPreviewSource != null && !run.zoomHandoffCompleted;
        if (localFrames && !localPreview.owns(run.localPreviewSource)) {
            fail(run.epoch, "The local preview closed. Start again in Taku."); return;
        }
        MeetingLegacyTryOnFrameBridge transport = run.shoppingSession ? new MeetingLegacyLocalShoppingFrameBridge(shopping)
                : localFrames ? new MeetingLegacyLocalShoppingFrameBridge(run.localPreviewSource)
                : new MeetingLegacyCallTryOnBridge(getApplicationContext());
        MediaSegment segment = new MediaSegment(run.epoch, gate.segment(), transport, localFrames,
                localFrames && run.zoomOutfitPrejoin
                        && run.configuration.provider == MeetingLegacyRealtimeCallConfiguration.Provider.XMAX);
        run.segment = segment; bridge = segment.bridge; acceptingFrames = true; tokenRequested = false;
        if (run.diagnostic != null) run.diagnostic.segment(segment.id);
        publish(gate.handoffWaiting() ? "handoff_waiting" : "starting", run.shoppingSession ?
                "Preparing live try-on video…" : gate.handoffWaiting() ?
                run.zoomHandoffCompleted ? MEETING_CAMERA_WAIT :
                "Camera handed off. Open call preview within 25 seconds. The call test runs for up to 60 seconds after the first frame." :
                "Preparing the camera…");
        bridgeWorker.execute(() -> {
            try {
                if (!accepts(run, segment)) return;
                long remaining = gate.cloudRemaining(SystemClock.elapsedRealtime());
                if (remaining <= 0 || gate.expired(run.epoch, SystemClock.elapsedRealtime()) != null) {
                    hardDeadline.check(run.epoch); return;
                }
                segment.bridge.start(remaining);
                if (!accepts(run, segment)) return;
                main.post(() -> {
                    if (!accepts(run, segment)) return;
                    if (launchZoom != null && gate.expired(run.epoch, SystemClock.elapsedRealtime()) != null) {
                        hardDeadline.check(run.epoch); return;
                    }
                    publish(gate.handoffWaiting() ? "handoff_waiting" : "waiting_camera",
                            run.shoppingSession ? "Camera ready. Connecting try-on when video arrives." :
                            gate.handoffWaiting() ? run.zoomHandoffCompleted ? MEETING_CAMERA_WAIT :
                            "Open the call app camera preview within 25 seconds to continue with this effect." :
                            "Ready. Open camera preview within 25 seconds. Cloud processing stays off while waiting.");
                    if (launchZoom != null && accepts(run, segment)) run.zoomOpened = launchZoom.getAsBoolean();
                });
                schedulePoll(run, segment, 0);
            } catch (MeetingLegacyCallTryOnBridge.Failure failure) { failSegment(run, segment, MeetingLegacyCallTryOnFailures.bridgeCode(failure.code), bridgeMessage(failure.code)); }
        });
    }
    /** Called only after the gate has invalidated the old segment. All bridge stop/start operations share one IO actor. */
    private void rotateSegment(long epoch, boolean explicit, Runnable ready) {
        SessionResources run = resources;
        if (run == null || run.epoch != epoch || run.closing.get() || !gate.accepts(epoch)) return;
        MediaSegment previous = run.segment;
        long replacementSegment = gate.segment();
        boolean awaitPreviewCloudClose = explicit && run.zoomOutfitPrejoin
                && run.configuration.provider == MeetingLegacyRealtimeCallConfiguration.Provider.XMAX;
        acceptingFrames = false; pendingSource.set(null); pendingRemote.set(null);
        clearUpdate("");
        if (previous != null) previous.closeTransports();
        main.post(() -> {
            if (resources == run && gate.accepts(epoch)) publish("handoff_preparing", explicit ?
                "Saving the current effect and handing off the camera for your call." :
                run.shoppingSession ? "Reconnecting the camera. The remaining try-on time is unchanged." :
                "The call camera is switching. Reconnecting the effect, up to twice. Waiting counts toward the remaining call time.");
        });
        bridgeWorker.execute(() -> {
            boolean restored = previous == null || previous.bridge.stop();
            main.post(() -> {
                if (!rotationActive(run, previous, replacementSegment)) return;
                if (!gate.confirmRestore(epoch, replacementSegment, restored)) {
                    fail(epoch, "Camera restoration was not confirmed. Handoff stopped. Stop the camera and check the effect service."); return;
                }
                if (!awaitPreviewCloudClose) {
                    finishRotation(run, ready);
                    return;
                }
                if (previous == null || previous.previewCloudClosed == null) {
                    fail(epoch, MeetingLookPreviewStatus.ZOOM_PREVIEW_CLEANUP_UNCONFIRMED);
                    return;
                }
                // Zoom opens a separate XMax session. The stop request alone does not release the previous session.
                previous.previewCloudClosed.thenAccept(confirmed -> main.post(() -> {
                    if (!rotationActive(run, previous, replacementSegment)) return;
                    if (confirmed) finishRotation(run, ready);
                    else fail(epoch, MeetingLookPreviewStatus.ZOOM_PREVIEW_CLEANUP_UNCONFIRMED);
                }));
            });
        });
    }
    private boolean rotationActive(SessionResources run, MediaSegment previous, long replacementSegment) {
        if (resources != run || run.segment != previous || run.closing.get()
                || !gate.acceptsSegment(run.epoch, replacementSegment)) return false;
        if (gate.expired(run.epoch, SystemClock.elapsedRealtime()) == null) return true;
        hardDeadline.check(run.epoch);
        return false;
    }
    private void finishRotation(SessionResources run, Runnable ready) {
        run.segment = null; bridge = null; tokenRequested = false;
        if (ready == null) {
            openSegment(run);
            return;
        }
        handoffPrepared = true;
        // User stop/deadline always invalidates the run before this callback can launch another app.
        if (gate.accepts(run.epoch) && gate.expired(run.epoch, SystemClock.elapsedRealtime()) == null
                && !stopping && previewHandoff) ready.run();
    }
    private void schedulePoll(SessionResources run, MediaSegment segment, long delayMs) {
        if (!acceptingFrames || !accepts(run, segment) || bridgeWorker.isShutdown()) return;
        bridgeWorker.schedule(() -> poll(run, segment), delayMs, TimeUnit.MILLISECONDS);
    }
    private void poll(SessionResources run, MediaSegment segment) {
        if (!acceptingFrames || !accepts(run, segment)) return;
        try {
            MeetingLegacyCallTryOnBridge.Frame frame = segment.bridge.source(segment.lastSourceSequence);
            if (frame != null) {
                if (!accepts(run, segment)) return;
                MeetingLegacyCallTryOnBridge.Frame previous = segment.identity;
                if ((previous != null && (!frame.sameIdentity(previous) || frame.width != previous.width
                        || frame.height != previous.height)) || frame.copiedNs <= segment.lastCopiedNs) {
                    if (!hardDeadline.rebind(run.epoch, segment.id)) failSegment(run, segment, "source_identity_changed", "The camera or video stream changed. Try-on stopped. Please start again.");
                    return;
                }
                long receivedAt = SystemClock.elapsedRealtime();
                if (!hardDeadline.sourceSegment(run.epoch, segment.id, receivedAt) || !accepts(run, segment)) return;
                segment.lastSourceSequence = frame.sequence; segment.lastCopiedNs = frame.copiedNs; segment.identity = frame;
                if (run.zoomOutfitPrejoin && "preview".equals(gate.phase()) && !previewHandoff)
                    run.originalPreviewFrame = new SourceFrame(run, segment, frame, receivedAt);
                MeetingLegacyShoppingPreviewWindow shopping = shoppingWindow;
                if (run.shoppingSession && shopping != null) shopping.offerOriginalFrame(frame.jpeg, frame.width, frame.height);
                pendingSource.set(new SourceFrame(run, segment, frame, receivedAt)); scheduleSource();
            }
            // The local camera targets 15 fps. Poll faster than its cadence;
            // the Binder-based call bridge keeps its existing polling budget.
            schedulePoll(run, segment, run.shoppingSession || segment.localFrames ? 33 : 70);
        } catch (MeetingLegacyCallTryOnBridge.Failure failure) { failSegment(run, segment, MeetingLegacyCallTryOnFailures.bridgeCode(failure.code), bridgeMessage(failure.code)); }
    }
    private void scheduleSource() {
        if (!acceptingFrames || !sourceScheduled.compareAndSet(false, true)) return;
        main.post(() -> {
            try {
                SourceFrame source = pendingSource.getAndSet(null);
                if (source != null && accepts(source.run, source.segment)) acceptSource(source);
            } finally {
                sourceScheduled.set(false);
                if (pendingSource.get() != null) scheduleSource();
            }
        });
    }
    private void acceptSource(SourceFrame source) {
        SessionResources run = source.run; MediaSegment segment = source.segment;
        if (!accepts(run, segment)) return;
        if (!CallTryOnState.freshFrame(source.receivedAt, SystemClock.elapsedRealtime())) {
            // A late Main callback may contain an old frame while bridge IO already observes fresh frames.
            // Drop that frame; only a currently stalled exact segment may recover or terminate.
            hardDeadline.checkSegment(run.epoch, segment.id); return;
        }
        inputs++;
        if (!segment.tokenRequested) {
            if (run.diagnostic != null) run.diagnostic.stage(segment.id, "source_ready", 0);
            segment.tokenRequested = true; tokenRequested = true;
            if (run.diagnostic != null) run.diagnostic.stage(segment.id, "token_pending", 0);
            publish("authorizing", "Camera video received. Connecting to try-on…");
            requestToken(run, segment);
        }
        MeetingLegacyRealtimeCallTransport current = segment.rtc.get();
        if (current != null) {
            MeetingLegacyCallTryOnBridge.Frame frame = source.frame;
            try { current.sendFrame(frame.jpeg, frame.width, frame.height, frame.copiedNs); }
            catch (RuntimeException | LinkageError failure) { failSegment(run, segment, "Could not send camera video. Try-on stopped."); }
        }
    }
    private boolean hasRealtimeKey() {
        return MeetingLegacyRealtimeCallConfiguration.load(this).hasKey(this);
    }
    private void requestToken(SessionResources run, MediaSegment segment) {
        if (!accepts(run, segment)) return;
        if (gate.expired(run.epoch, SystemClock.elapsedRealtime()) != null) { hardDeadline.check(run.epoch); return; }
        if (run.configuration.provider == MeetingLegacyRealtimeCallConfiguration.Provider.XMAX) {
            // Key decryption is local. The transport owns temporary authorization and cancellation;
            // no network request can start before the transport is attached to this exact segment.
            Future<?> task = tokenWorker.submit(() -> {
                try {
                    final String key = new XmaxKeyStore(this).get();
                    main.post(() -> startTransport(run, segment, key, 0));
                } catch (Exception ignored) {
                    failSegment(run, segment, "missing_key", "Save your Xmax Key in live-call connection settings.");
                }
            });
            segment.tokenTask = task;
            if (!accepts(run, segment)) task.cancel(true);
            return;
        }
        final MeetingLegacyFalRealtimeTokenClient client = new MeetingLegacyFalRealtimeTokenClient(this, run.falProfile);
        if (!segment.token.attach(client) || !accepts(run, segment)) return;
        Future<?> task = tokenWorker.submit(() -> {
            try {
                final String jwt = client.mint();
                main.post(() -> startTransport(run, segment, jwt, client.diagnosticHttpStatus()));
            } catch (MeetingLegacyFalRealtimeTokenClient.Failure failure) {
                if (!accepts(run, segment)) return;
                if (run.diagnostic != null) run.diagnostic.stage(segment.id, "token_pending", failure.httpStatus);
                failSegment(run, segment, failure.code, MeetingLegacyCallTryOnFailures.token(failure.code, failure.httpStatus));
            }
        });
        segment.tokenTask = task;
        if (!accepts(run, segment)) task.cancel(true);
    }
    private void startTransport(SessionResources run, MediaSegment segment, String credential, int httpStatus) {
        if (!accepts(run, segment)) return;
        if (gate.expired(run.epoch, SystemClock.elapsedRealtime()) != null) { hardDeadline.check(run.epoch); return; }
        if (run.diagnostic != null) run.diagnostic.stage(segment.id, "token_ready", httpStatus);
        publish("connecting", "Connecting to cloud video…");
        try {
            MeetingLegacyCallTryOnRtc.Listener listener = new MeetingLegacyCallTryOnRtc.Listener() {
                            @Override public void onCleanup(boolean confirmed) {
                                if (run.diagnostic != null) run.diagnostic.cloudCleanup(confirmed);
                                segment.confirmPreviewCloudClose(confirmed);
                                if (!confirmed) main.post(() -> {
                                    if (destroyed || activeEpoch != run.epoch) return;
                                    cloudCleanupUnconfirmed = true; publish(state, detail);
                                });
                            }
                            @Override public void onDiagnostic(Map<String, Object> value) {
                                if (accepts(run, segment) && run.diagnostic != null) run.diagnostic.rtc(segment.id, value);
                            }
                            @Override public void onState(String value) {
                                main.post(() -> {
                                    if (!accepts(run, segment)) return;
                                    if ("media_connected".equals(value)) publish("connecting", "Video connected. Waiting for your try-on…");
                                    else if ("live".equals(value) && segment.outputs == 0) publish("connecting", run.shoppingSession || segment.localFrames ?
                                            "Cloud video received. Displaying live results in Taku…" : "Cloud video received. Applying it to the camera…");
                                });
                            }
                            @Override public void onRemoteFrame(byte[] jpeg, int width, int height) {
                                queueReturn(run, segment, jpeg, width, height);
                            }
                            @Override public void onFailure(String code) {
                                if (!accepts(run, segment)) return;
                                MeetingLegacyRealtimeCallTransport failedRtc = segment.rtc.get();
                                finishSegment(run, segment, MeetingLegacyCallTryOnFailures.normalCloudEnd(code) ? "stopped" : "failed",
                                        MeetingLegacyCallTryOnFailures.cloud(code, failedRtc == null ? null : failedRtc.diagnosticSnapshot()), code);
                            }
                        };
            MeetingLegacyRealtimeCallTransport prepared = run.configuration.provider == MeetingLegacyRealtimeCallConfiguration.Provider.XMAX
                    ? new MeetingLegacyXmaxCallTransport(getApplicationContext(), run.configuration.environment, listener)
                    : new MeetingLegacyCallTryOnRtc(getApplicationContext(), listener, run.falProfile);
            if (!segment.rtc.attach(prepared) || !accepts(run, segment)) { segment.rtc.close(); return; }
            if (run.diagnostic != null) run.diagnostic.stage(segment.id, "rtc_connecting", 0);
            prepared.start(credential, prompt, reference);
            // The run keeps its chosen provider/region and effect across explicit camera handoff.
            MeetingLegacyCallTryOnBridge.Frame latest = segment.identity;
            if (latest != null && accepts(run, segment)) prepared.sendFrame(latest.jpeg, latest.width, latest.height, latest.copiedNs);
        } catch (RuntimeException | LinkageError failure) {
            failSegment(run, segment, "rtc_start_failed", "Could not connect to cloud video. Check connection diagnostics.");
        }
    }
    private void queueReturn(SessionResources run, MediaSegment segment, byte[] jpeg, int width, int height) {
        if (!acceptingFrames || !accepts(run, segment)) return;
        if (jpeg == null || jpeg.length < 4 || jpeg.length > MeetingLegacyCallTryOnBridge.MAX_JPEG ||
                width < 1 || height < 1 || width > 1920 || height > 1920) {
            failSegment(run, segment, "The returned video is invalid. Try-on stopped."); return;
        }
        pendingRemote.set(new RemoteFrame(run, segment, jpeg.clone(), width, height)); scheduleReturn();
    }
    private void scheduleReturn() {
        if (!acceptingFrames || !returnScheduled.compareAndSet(false, true)) return;
        bridgeWorker.execute(() -> {
            RemoteFrame remote = pendingRemote.getAndSet(null);
            try {
                if (remote == null || !acceptingFrames || !accepts(remote.run, remote.segment)) return;
                MediaSegment segment = remote.segment; MeetingLegacyCallTryOnBridge.Frame identity = segment.identity;
                if (identity == null) return;
                final long returnedSequence = ++segment.returnSequence;
                boolean accepted = segment.bridge.submit(remote.jpeg, remote.width, remote.height, returnedSequence, identity);
                if (!accepted) return;
                main.post(() -> {
                    if (accepts(remote.run, segment)) {
                        outputs++; segment.outputs++;
                        if (remote.run.zoomOutfitPrejoin && !previewHandoff && "preview".equals(gate.phase())) {
                            long receivedAt = SystemClock.elapsedRealtime();
                            if (remote.run.prejoin.acceptedFrame(remote.run.epoch, returnedSequence, receivedAt))
                                remote.run.resultPreviewFrame = new ZoomOutfitResultFrame(remote.jpeg, remote.run.epoch,
                                        returnedSequence, remote.width, remote.height, receivedAt);
                        }
                        if (segment.outputs == 1) publish("running", remote.run.shoppingSession ?
                                "Live try-on is ready. Minimize, expand, or close this window." : remote.run.localPreviewSession ?
                                "Live effects are ready in Taku preview only. Other apps keep their own camera picture." : previewHandoff ?
                                "The effect is now in your call camera. The call test lasts up to 60 seconds; switching or reconnecting does not reset the timer." :
                                remote.run.zoomOutfitPrejoin ? "Taku preview is ready. Tap Try in Zoom to apply the outfit in Zoom." :
                                "The effect is in your camera. Check it before joining a call.");
                    }
                });
            } catch (MeetingLegacyCallTryOnBridge.Failure failure) {
                if (remote != null) failSegment(remote.run, remote.segment, MeetingLegacyCallTryOnFailures.bridgeCode(failure.code), bridgeMessage(failure.code));
            } finally { returnScheduled.set(false); if (pendingRemote.get() != null) scheduleReturn(); }
        });
    }
    private void failSegment(SessionResources run, MediaSegment segment, String message) {
        failSegment(run, segment, "segment_failure", message);
    }
    private void failSegment(SessionResources run, MediaSegment segment, String code, String message) {
        if (!accepts(run, segment)) return;
        finishSegment(run, segment, "failed", message, code);
    }
    private void finishSegment(SessionResources run, MediaSegment segment, String finalState, String message) {
        finishSegment(run, segment, finalState, message, lastFailureCode);
    }
    private void finishSegment(SessionResources run, MediaSegment segment, String finalState, String message, String code) {
        if (resources == run && !run.closing.get() && gate.stopSegment(run.epoch, segment.id)) {
            hardDeadline.cancelFinished(); closeResources(run.epoch, finalState, message, code);
        }
    }
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!gate.active() || destroyed) return;
            long now = SystemClock.elapsedRealtime();
            SessionResources run = resources;
            ZoomOutfitResultFrame cached = run == null ? null : run.resultPreviewFrame;
            if (cached != null && !cached.fresh(now) && run.resultPreviewFrame == cached)
                run.resultPreviewFrame = null;
            ZoomOutfitResultFrame delivered = run == null ? null : run.deliveredResultFrame;
            if (delivered != null && !delivered.fresh(now) && run.deliveredResultFrame == delivered)
                run.deliveredResultFrame = null;
            if (now - notifyAt >= 1000) {
                notifyAt = now; publish(state, detail);
            }
            main.postDelayed(this, 100);
        }
    };
    private void fail(long epoch, String message) { if (gate.accepts(epoch)) lastFailureCode = "session_failure"; finish(epoch, "failed", message); }
    private void stopRun(String finalState, String message) { cancelPendingWidgetRequest(); finish(activeEpoch, finalState, message); }
    private void cancelPendingWidgetRequest() {
        CallTryOnRequest.discard(pendingWidgetRequestId); pendingWidgetRequestId = null;
    }
    private void finish(long epoch, String finalState, String message) {
        if (gate.stop(epoch)) { hardDeadline.cancelFinished(); closeResources(epoch, finalState, message); }
    }
    /** May run on the independent deadline thread even when Main or bridge IO is blocked. */
    private void closeResources(long epoch, String finalState, String message) {
        closeResources(epoch, finalState, message, lastFailureCode);
    }
    private void closeResources(long epoch, String finalState, String message, String code) {
        final SessionResources owned = resources;
        if (owned == null || owned.epoch != epoch || !owned.closing.compareAndSet(false, true)) return;
        owned.originalPreviewFrame = null;
        owned.resultPreviewFrame = owned.deliveredResultFrame = null;
        if (owned.prejoin != null) owned.prejoin.close(epoch);
        lastFailureCode = MeetingLegacyCallTryOnFailures.safeCode(code);
        if (owned.shoppingSession) shoppingCleanups.incrementAndGet();
        acceptingFrames = false; pendingSource.set(null); pendingRemote.set(null); stopping = true;
        clearUpdate("");
        handoffPrepared = false;
        // Slots are race-safe: a late Main token callback cannot publish/start a fresh RTC after this close.
        MediaSegment segment = owned.segment;
        if (owned.diagnostic != null) {
            MeetingLegacyRealtimeCallTransport rtc = segment == null ? null : segment.rtc.get();
            if (rtc != null) owned.diagnostic.rtc(segment.id, rtc.diagnosticSnapshot());
            owned.diagnostic.finish(gate.phase(), finalState, lastFailureCode, inputs, outputs, gate.recoveries());
        }
        if (segment != null) {
            segment.closeTransports();
            // Release a pending handoff continuation on cancellation or deadline.
            segment.confirmPreviewCloudClose(false);
        }
        main.post(() -> {
            main.removeCallbacks(tick);
            prompt = reference = null;
            if (owned.shoppingSession && pendingShopping == null) {
                if (!"failed".equals(finalState) || !prepareShoppingRetry(message)) closeShoppingWindow();
            }
            if (resources == owned) publish("stopping", message);
        });
        final MeetingLegacyTryOnFrameBridge ownedBridge = segment == null ? null : segment.bridge;
        Runnable restore = () -> {
            boolean restored = ownedBridge == null || ownedBridge.stop();
            if (owned.diagnostic != null) owned.diagnostic.restored(restored);
            main.post(() -> {
                if (owned.shoppingSession) shoppingCleanups.decrementAndGet();
                if (resources != owned) return;
                resources = null; bridge = null; stopping = false; tokenRequested = false; previewHandoff = false;
                // Keep the originating bridge/provider failure available in dumps;
                // the fixed result text below independently reports failed restore.
                if (!restored && "none".equals(lastFailureCode)) lastFailureCode = "restore_unconfirmed";
                String result = restored ? message.replace("Restoring the original picture and filters.", "The original picture and filters have been restored.")
                        .replace("Restoring the original picture.", "The original picture has been restored.") :
                        "Try-on disconnected, but filter restoration is not confirmed. Stop the camera and check the effect service.";
                if (owned.shoppingSession) {
                    ShoppingRequest next = pendingShopping; pendingShopping = null;
                    if (restored && next != null && shoppingOwned && !destroyed) {
                        applyShopping(next); return;
                    }
                    if (next != null) {
                        next.image.close(); shoppingAcks.fail(next.id, "The previous session could not finish closing. Stop and try again.");
                    }
                    if ((!restored || "failed".equals(finalState)) && (shoppingHost == this || shoppingHost == null)) reportShoppingFailure(result);
                    if (restored && "failed".equals(finalState) && shoppingRetry.waiting() && canRetainShoppingRetry()) {
                        shoppingRetry.bridgeRestored(true);
                        publish("failed", result); updateShoppingRetry(); return;
                    }
                    closeShoppingWindow();
                    if (shoppingHost == this || shoppingHost == null) shoppingTransition = shoppingClosingCamera;
                }
                publish(restored ? finalState : "failed", result);
                if (owned.zoomPreviewLeft || owned.zoomOpened) {
                    String ending = meetingLookEnding(owned.zoomPreviewLeft, restored, finalState, code, message);
                    if (ending != null) showMeetingLookEnded(ending);
                }
                if (widgetHost && !destroyed) refreshNotification();
                else releaseHost();
            });
        };
        try { bridgeWorker.execute(restore); }
        catch (RejectedExecutionException shutdownRace) {
            Thread cleanup = new Thread(restore, "tryon-final-restore"); cleanup.setDaemon(true); cleanup.start();
        }
    }
    private static String meetingLookEnding(boolean leftPreview, boolean restored, String state, String code,
            String failureMessage) {
        String reason;
        if (leftPreview) reason = MEETING_PREVIEW_LEFT;
        else if ("camera_wait_timeout".equals(code) || "handoff_wait_timeout".equals(code))
            reason = "Zoom did not send camera video within 25 seconds. On retry, choose or start a meeting in Zoom and turn on video before the wait ends.";
        else if ("camera_stalled".equals(code) || "camera_stopped".equals(code))
            reason = "Zoom camera video stopped. Start a new preview to try again.";
        else if ("return_stalled".equals(code))
            reason = "Zoom sent camera video, but the outfit effect did not arrive in time. Start a new preview to try again.";
        else if ("duration_complete".equals(code) || "session_wall_limit".equals(code) || MeetingLegacyCallTryOnFailures.normalCloudEnd(code))
            reason = "The Zoom outfit session reached its time limit.";
        // The service constructs this text from its fixed bridge, camera and cloud error messages.
        else if ("failed".equals(state)) reason = failureMessage;
        else if (restored) return null;
        else reason = "The Zoom outfit session ended.";
        if (!restored) return reason + " Camera restoration is unconfirmed. Turn off video in Zoom and check your camera.";
        return leftPreview ? reason : reason + " Your camera returned to its original view.";
    }

    private void showMeetingLookEnded(String message) {
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (!manager.areNotificationsEnabled()) return;
            manager.createNotificationChannel(new NotificationChannel(
                    MEETING_STATUS_CHANNEL, "Meeting look status", NotificationManager.IMPORTANCE_DEFAULT));
            Intent entry = new Intent(this, ZoomOutfitPrejoinActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent open = PendingIntent.getActivity(this, MEETING_STATUS_NOTIFICATION_ID, entry,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            manager.notify(MEETING_STATUS_NOTIFICATION_ID,
                    new Notification.Builder(this, MEETING_STATUS_CHANNEL)
                            .setSmallIcon(android.R.drawable.ic_menu_camera)
                            .setContentTitle("Meeting look ended")
                            .setContentText(message)
                            .setStyle(new Notification.BigTextStyle().bigText(message))
                            .setContentIntent(open)
                            .addAction(new Notification.Action.Builder(null, "Open Meeting Look", open).build())
                            .setVisibility(Notification.VISIBILITY_PRIVATE)
                            .setAutoCancel(true)
                            .build());
        } catch (RuntimeException notificationUnavailable) {
            // Camera restoration and service shutdown take precedence.
        }
    }
    private Notification notification(String text, boolean widget, boolean activeOrStopping) {
        Intent stop = new Intent(this, MeetingLegacyCallTryOnService.class).setAction(ACTION_STOP);
        PendingIntent stopAction = PendingIntent.getService(this, 7204, stop, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        SessionResources current = resources;
        boolean outfitPrejoin = current != null && current.zoomOutfitPrejoin;
        Intent openIntent = outfitPrejoin ? new Intent(this, ZoomOutfitPrejoinActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                : widget ? new Intent().setClassName(this, "org.taku.tryon.realtime.WidgetSetupActivity")
                : new Intent(this, CallTryOnActivity.class);
        PendingIntent open = shoppingOwned ? PendingIntent.getService(this, 7207,
                new Intent(this, MeetingLegacyCallTryOnService.class).setAction(ACTION_SHOPPING_EXPAND), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE) :
                PendingIntent.getActivity(this, 7205, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder result = new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(outfitPrejoin ? "Taku Meeting Look" : shoppingOwned ? "Taku Live Try-On" : "Taku Live Call Effects").setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true);
        if (!widget || activeOrStopping)
            result.addAction(new Notification.Action.Builder(null, "Stop try-on", stopAction).build());
        if (widget) {
            PendingIntent close = PendingIntent.getService(this, 7206, new Intent(this, MeetingLegacyCallTryOnService.class).setAction(ACTION_WIDGET_DISABLE),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            result.addAction(new Notification.Action.Builder(null, "Close controls", close).build());
        }
        return result.build();
    }
    private void publish(String value, String message) {
        if (cloudCleanupUnconfirmed && !message.contains(CLOUD_CLEANUP_WARNING)) message += "\n" + CLOUD_CLEANUP_WARNING;
        state = value; detail = message;
        SessionResources owned = resources;
        if (owned != null && owned.diagnostic != null)
            owned.diagnostic.progress(gate.phase(), value, inputs, outputs, gate.recoveries());
        long now = SystemClock.elapsedRealtime();
        long waitSeconds = (gate.waitingRemaining(now) + 999) / 1000;
        long phaseSeconds = (gate.cloudRemaining(now) + 999) / 1000;
        boolean waiting = "waiting_camera".equals(value) || "starting".equals(value) || gate.handoffWaiting();
        last = new Snapshot(value, message, gate.active() || stopping, waiting ? waitSeconds : phaseSeconds,
                inputs, outputs, gate.phase(), gate.previewMode(), waitSeconds, phaseSeconds, updatePending, updateDetail,
                owned != null && owned.zoomOutfitPrejoin, owned != null && owned.prejoin != null && owned.prejoin.ready(owned.epoch),
                owned != null && owned.prejoin != null && owned.prejoin.confirmed(owned.epoch),
                owned != null && owned.prejoin != null ? owned.prejoin.generation() : 0);
        for (Runnable listener : new ArrayList<>(listeners)) listener.run();
        if (widgetWindow != null) {
            try { widgetWindow.render(last); }
            catch (RuntimeException failure) { disableWidget(); }
        }
        if (shoppingWindow != null) shoppingWindow.render(last);
        refreshNotification();
    }
    private static String bridgeMessage(String code) {
        return MeetingLegacyCallTryOnFailures.bridge(code);
    }
    /** Diagnostics intentionally contain only fixed product text and monotonic counters; never session material. */
    @Override protected void dump(FileDescriptor fd, PrintWriter writer, String[] args) {
        long now = SystemClock.elapsedRealtime();
        writer.println("taku_call_tryon_v2");
        writer.println("state=" + state + " detail=" + detail);
        writer.println("active=" + gate.active() + " stopping=" + stopping + " phase=" + gate.phase());
        writer.println("runAgeMs=" + gate.runAge(now) + " phaseAgeMs=" + gate.phaseAge(now) +
                " handoffAgeMs=" + gate.handoffAge(now) + " sourceAgeMs=" + gate.sourceAge(now));
        writer.println("phaseRemainingMs=" + gate.cloudRemaining(now) + " waitRemainingMs=" + gate.waitingRemaining(now) +
                " hardRemainingMs=" + gate.hardRemaining(now));
        writer.println("inputs=" + inputs + " outputs=" + outputs + " segment=" + gate.segment() + " recoveries=" + gate.recoveries());
        writer.println("lastFailureCode=" + lastFailureCode);
        writer.println("localPreviewOwned=" + (localPreview.current() != null) + " localPreviewSession=" + (resources != null && resources.localPreviewSession));
        Snapshot current = last;
        writer.println("zoomOutfitPrejoin=" + current.zoomOutfitPrejoin + " lookReady=" + current.lookReady
                + " lookConfirmed=" + current.lookConfirmed + " lookGeneration=" + current.lookGeneration);
        writer.println("shoppingRetryWaiting=" + shoppingRetry.waiting() + " shoppingRetryReady=" + shoppingRetryReady);
        SessionResources owned = resources;
        if (owned != null && owned.diagnostic != null) writer.println("connectionDiagnostic=" + owned.diagnostic.snapshot());
        MeetingLegacyShoppingPreviewWindow shopping = shoppingWindow;
        if (shopping != null) writer.println(shopping.camera.continuityDiagnostic());
        if (shoppingReference != null) writer.println("shoppingReferenceIdentity=" + System.identityHashCode(shoppingReference)
                + " referenceWidth=" + shoppingReference.preview.getWidth() + " referenceHeight=" + shoppingReference.preview.getHeight());
        writer.println("shopping=" + shoppingOwned + " shoppingTransition=" + shoppingTransition +
                " collapsed=" + (shopping != null && shopping.collapsed) + " expanded=" + (shopping != null && shopping.expanded) +
                " presentation=" + (shopping == null ? "none" : shopping.presentation()) +
                " " + (shopping == null ? "windowX=0 windowY=0 windowWidth=0 windowHeight=0" : shopping.geometryDiagnostic()) +
                " cameraopen=" + (shopping != null && shopping.isCameraOpen()) + " captureHidden=" + shoppingCaptureHidden +
                " referencecategory=" + (shoppingCategory == null ? "none" : shoppingCategory) +
                " shoppingReady=" + shoppingReady() + " shoppingEpoch=" + activeEpoch);
    }
    @Override public void onDestroy() {
        shoppingAcks.fail(shoppingAcceptedReference, "The try-on service closed. Please try again.");
        if (pendingShopping != null) shoppingAcks.fail(pendingShopping.id, "The try-on service closed. Please try again.");
        destroyed = true;
        localPreview.clear(); previewOwnerVisible = false;
        if (shoppingHost == this) shoppingHost = null;
        try { unregisterReceiver(screenOff); } catch (RuntimeException ignored) { }
        ShoppingRequest pending = pendingShopping; pendingShopping = null;
        if (pending != null) pending.image.close();
        closeShoppingWindow();
        widgetHost = false; closeWidgetWindow();
        stopRun("stopped", "The try-on service closed. Restoring the original picture and filters.");
        main.removeCallbacks(tick); listeners.clear();
        hardDeadline.close(); tokenWorker.shutdownNow(); bridgeWorker.shutdown();
        super.onDestroy();
    }
    private static final class SessionResources {
        final long epoch;
        final boolean shoppingSession;
        final boolean localPreviewSession;
        final boolean zoomOutfitPrejoin;
        volatile boolean zoomHandoffCompleted;
        boolean zoomOpened;
        boolean zoomPreviewLeft;
        final ZoomOutfitPrejoinState prejoin;
        volatile SourceFrame originalPreviewFrame;
        volatile ZoomOutfitResultFrame resultPreviewFrame;
        volatile ZoomOutfitResultFrame deliveredResultFrame;
        final MeetingLegacyLocalShoppingFrameBridge.Source localPreviewSource;
        final MeetingLegacyRealtimeCallConfiguration configuration;
        final MeetingLegacyFalRealtimeProfile falProfile;
        final AtomicBoolean closing = new AtomicBoolean();
        volatile MediaSegment segment;
        volatile MeetingLegacyCallTryOnDiagnosticRecorder diagnostic;
        SessionResources(long epoch) { this(epoch, false); }
        SessionResources(long epoch, boolean shoppingSession) {
            this(epoch, shoppingSession, new MeetingLegacyRealtimeCallConfiguration(MeetingLegacyRealtimeCallConfiguration.Provider.LUCY, "global"));
        }
        SessionResources(long epoch, boolean shoppingSession, MeetingLegacyRealtimeCallConfiguration configuration) {
            this(epoch, shoppingSession, configuration, null);
        }
        SessionResources(long epoch, boolean shoppingSession, MeetingLegacyRealtimeCallConfiguration configuration,
                MeetingLegacyLocalShoppingFrameBridge.Source localPreviewSource) {
            this(epoch, shoppingSession, configuration, localPreviewSource, MeetingLegacyFalRealtimeProfile.LEGACY_VTON);
        }
        SessionResources(long epoch, boolean shoppingSession, MeetingLegacyRealtimeCallConfiguration configuration,
                MeetingLegacyLocalShoppingFrameBridge.Source localPreviewSource, MeetingLegacyFalRealtimeProfile falProfile) {
            this(epoch, shoppingSession, configuration, localPreviewSource, falProfile, false);
        }
        SessionResources(long epoch, boolean shoppingSession, MeetingLegacyRealtimeCallConfiguration configuration,
                MeetingLegacyLocalShoppingFrameBridge.Source localPreviewSource, MeetingLegacyFalRealtimeProfile falProfile, boolean zoomOutfitPrejoin) {
            if (zoomOutfitPrejoin && (shoppingSession || !(localPreviewSource instanceof MeetingLookCameraSource)))
                throw new IllegalArgumentException("invalid_prejoin_transport");
            this.epoch = epoch; this.shoppingSession = shoppingSession; this.configuration = configuration;
            this.falProfile = falProfile;
            this.localPreviewSource = localPreviewSource;
            localPreviewSession = !zoomOutfitPrejoin && !shoppingSession && localPreviewSource != null;
            this.zoomOutfitPrejoin = zoomOutfitPrejoin;
            prejoin = zoomOutfitPrejoin ? new ZoomOutfitPrejoinState(epoch) : null;
        }
    }
    private static final class ShoppingRequest {
        final String id, category, prompt; final MeetingLegacyRealtimeImage image; final Session presentation;
        final MeetingLegacyRealtimeCallConfiguration configuration;
        ShoppingRequest(String id, String category, MeetingLegacyRealtimeImage image, String prompt, Session presentation, MeetingLegacyRealtimeCallConfiguration configuration) {
            this.id = id; this.category = category; this.image = image; this.prompt = prompt; this.presentation = presentation;
            this.configuration = configuration;
        }
    }
    private static final class SessionUpdate {
        final SessionResources run; final MediaSegment segment;
        final String prompt, reference;
        SessionUpdate(SessionResources run, MediaSegment segment, String prompt, String reference) {
            this.run = run; this.segment = segment; this.prompt = prompt; this.reference = reference;
        }
    }
    /** A bridge lease and RTC are never reused across camera producers, even if their source tuple is identical. */
    private static final class MediaSegment {
        final long epoch, id;
        final MeetingLegacyTryOnFrameBridge bridge;
        final boolean localFrames;
        final AtomicBoolean closing = new AtomicBoolean();
        final CompletableFuture<Boolean> previewCloudClosed;
        final CallTryOnTransportSlot<MeetingLegacyRealtimeCallTransport> rtc = new CallTryOnTransportSlot<>(value -> {
            try { value.stop(); }
            catch (RuntimeException | LinkageError ignored) { confirmPreviewCloudClose(false); }
        });
        final CallTryOnTransportSlot<MeetingLegacyFalRealtimeTokenClient> token = new CallTryOnTransportSlot<>(value -> {
            Thread cancel = new Thread(value::cancel, "tryon-token-cancel"); cancel.setDaemon(true); cancel.start();
        });
        volatile Future<?> tokenTask;
        volatile MeetingLegacyCallTryOnBridge.Frame identity;
        volatile boolean tokenRequested;
        long lastSourceSequence = -1, lastCopiedNs = -1, returnSequence, outputs;
        MediaSegment(long epoch, long id, MeetingLegacyTryOnFrameBridge bridge, boolean localFrames, boolean meetingPreview) {
            this.epoch = epoch; this.id = id; this.bridge = bridge; this.localFrames = localFrames;
            previewCloudClosed = meetingPreview ? new CompletableFuture<>() : null;
        }
        void confirmPreviewCloudClose(boolean confirmed) {
            if (previewCloudClosed != null) previewCloudClosed.complete(confirmed);
        }
        void closeTransports() {
            if (!closing.compareAndSet(false, true)) return;
            identity = null;
            if (previewCloudClosed != null && rtc.get() == null) confirmPreviewCloudClose(false);
            rtc.close(); token.close();
            Future<?> task = tokenTask;
            if (task != null) task.cancel(true);
        }
    }
    private static final class SourceFrame {
        final SessionResources run; final MediaSegment segment; final long receivedAt; final MeetingLegacyCallTryOnBridge.Frame frame;
        SourceFrame(SessionResources run, MediaSegment segment, MeetingLegacyCallTryOnBridge.Frame frame, long receivedAt) {
            this.run = run; this.segment = segment; this.frame = frame; this.receivedAt = receivedAt;
        }
    }
    private static final class RemoteFrame {
        final SessionResources run; final MediaSegment segment; final byte[] jpeg; final int width, height;
        RemoteFrame(SessionResources run, MediaSegment segment, byte[] jpeg, int width, int height) {
            this.run = run; this.segment = segment; this.jpeg = jpeg; this.width = width; this.height = height;
        }
    }
}
