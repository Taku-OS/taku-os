// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.observation;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import org.taku.tryon.realtime.MeetingLegacyCallTryOnService;
import org.taku.tryon.realtime.ManualTryOnCaptureService;
import org.taku.tryon.realtime.ScreenCaptureStore;
import org.taku.tryon.realtime.ScreenTryOnActivity;
import org.taku.tryon.BuildConfig;

/** Explicit opt-in TikTok observation. One three-frame batch per content, no automatic retries. */
public final class ShoppingObservationService extends AccessibilityService {
    private static final String PREFS = "shopping-observation", ENABLED = "enabled";
    private static final long MAX_FRAME_AGE_MS = 15_000;
    private static volatile ShoppingObservationService current;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService captureWork = Executors.newSingleThreadExecutor();
    private final ExecutorService analysisWork = Executors.newSingleThreadExecutor();
    private static final ObservationPolicy policy = new ObservationPolicy();
    private final TikTokContentTracker tracker = new TikTokContentTracker();
    private final List<ObservationFrame> frames = new ArrayList<>();
    private volatile boolean destroyed, captureBusy;
    private volatile boolean observing;
    private boolean accepting, batchFinished;
    private volatile long lifecycleEpoch;
    private long captureSequence, lastTreeCheck;
    private String contentKey, dedupKey, phase = "disabled";
    private int treeNodes;
    private long captures, analyses, offered, accepted, rejected, staleResults, captureFailures;
    private AccessibilityEvent pendingEvent;
    private Runnable captureTimeout;
    private GarmentSuggestionWindow suggestion;
    private ObservationFrame selected;
    private GarmentObservationResult selectedResult;

    public static boolean connected() { ShoppingObservationService service = current; return service != null && !service.destroyed; }
    public static boolean enabled(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false);
    }
    public static void setEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply();
        ShoppingObservationService service = current;
        if (service != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) service.refreshSettings();
            else service.main.post(service::refreshSettings);
        }
    }
    /** Manual capture/confirmation always wins over an unaccepted automatic candidate. */
    public static void onManualInteraction() {
        ShoppingObservationService service = current;
        if (service == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) service.invalidate("manual_flow");
        else service.main.post(() -> service.invalidate("manual_flow"));
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected(); current = this; refreshSettings();
    }
    private void refreshSettings() {
        if (destroyed) return;
        observing = enabled(this);
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.eventTypes = observing ? AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED | AccessibilityEvent.TYPE_WINDOWS_CHANGED
                    | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED | AccessibilityEvent.TYPE_VIEW_SCROLLED : 0;
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
            setServiceInfo(info);
        }
        main.removeCallbacks(tick);
        if (!observing) invalidate("disabled");
        else { lastTreeCheck = 0; main.post(tick); }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!observing || destroyed || event == null) return;
        if (tracker.noteMainVideoScroll(event)) { invalidateIfNeeded("paging"); lastTreeCheck = 0; }
        if (pendingEvent != null && pendingEvent.getEventType() == AccessibilityEvent.TYPE_VIEW_SCROLLED
                && event.getEventType() != AccessibilityEvent.TYPE_VIEW_SCROLLED) return;
        if (pendingEvent != null) pendingEvent.recycle();
        pendingEvent = AccessibilityEvent.obtain(event);
        main.removeCallbacks(inspectEvent); main.postDelayed(inspectEvent, 120);
    }
    private final Runnable inspectEvent = () -> {
        AccessibilityEvent event = pendingEvent; pendingEvent = null;
        try { if (observing && !destroyed && !accepting) inspect(event); }
        finally { if (event != null) event.recycle(); }
    };

    private boolean userFlowBusy() {
        return ManualTryOnCaptureService.isUserFlowBusy() || MeetingLegacyCallTryOnService.observationBlocked();
    }
    private boolean unlocked() {
        PowerManager power = getSystemService(PowerManager.class);
        KeyguardManager lock = getSystemService(KeyguardManager.class);
        return power != null && power.isInteractive() && lock != null && !lock.isKeyguardLocked();
    }
    private void inspect(AccessibilityEvent event) {
        if (!observing || destroyed || accepting) return;
        if (!unlocked()) { invalidateIfNeeded("locked"); return; }
        if (userFlowBusy()) { invalidateIfNeeded("manual_flow"); return; }
        final TikTokContentTracker.Update update;
        try { update = tracker.inspect(this, event); }
        catch (RuntimeException unavailable) { invalidateIfNeeded("unknown_window"); return; }
        lastTreeCheck = SystemClock.elapsedRealtime(); treeNodes = update.nodes;
        if (!update.eligible) { invalidateIfNeeded(update.phase); return; }
        if (!update.contentKey.equals(contentKey)) {
            invalidate("new_content"); contentKey = update.contentKey; dedupKey = update.dedupKey;
            policy.observe(contentKey, dedupKey, lastTreeCheck);
        }
        if (!batchFinished && suggestion == null && !captureBusy && !policy.analysisInFlight()) phase = "tracking";
    }
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!observing || destroyed) return;
            long now = SystemClock.elapsedRealtime();
            if (!accepting) {
                if (!unlocked()) invalidateIfNeeded("locked");
                else if (userFlowBusy()) invalidateIfNeeded("manual_flow");
                else {
                    if (lastTreeCheck == 0 || now - lastTreeCheck >= 1000) inspect(null);
                    if (contentKey != null && suggestion == null) {
                        ObservationPolicy.Sample sample = policy.nextSample(now);
                        if (sample != null) {
                            if (captureBusy) invalidate("capture_overlap"); else capture(sample);
                        } else if (!batchFinished && policy.batchAborted()) {
                            close(frames); frames.clear(); batchFinished = true; phase = "batch_expired";
                        }
                    }
                }
            }
            main.postDelayed(this, 100);
        }
    };

    private void capture(ObservationPolicy.Sample sample) {
        // Recheck the exact foreground just before hiding overlays and acquiring pixels.
        inspect(null);
        if (!policy.isCurrent(sample.generation, sample.contentKey) || userFlowBusy() || !unlocked()) return;
        captureBusy = true; phase = "capturing"; final long sequence = ++captureSequence;
        final long lifecycle = lifecycleEpoch;
        ManualTryOnCaptureService.setObservationCaptureHidden(true);
        captureTimeout = () -> {
            if (captureBusy && sequence == captureSequence && lifecycle == lifecycleEpoch) {
                captureFailures++; invalidate("capture_timeout");
                // The in-flight API still owns its callback; leave captureBusy until it really returns.
            }
        };
        main.postDelayed(captureTimeout, 1600);
        Choreographer.getInstance().postFrameCallback(first -> {
            if (!valid(sample, lifecycle)) { endCapture(sequence); return; }
            Choreographer.getInstance().postFrameCallback(second -> main.postDelayed(() -> {
                inspect(null);
                if (!valid(sample, lifecycle) || !unlocked() || userFlowBusy()) { endCapture(sequence); return; }
                try {
                    takeScreenshot(Display.DEFAULT_DISPLAY, task -> {
                        try { captureWork.execute(task); } catch (RejectedExecutionException stopped) { task.run(); }
                    }, new TakeScreenshotCallback() {
                        @Override public void onSuccess(ScreenshotResult result) {
                            Bitmap hardware = null, software = null;
                            ObservationFrame frame = null;
                            try {
                                if (!valid(sample, lifecycle)) return;
                                hardware = Bitmap.wrapHardwareBuffer(result.getHardwareBuffer(), result.getColorSpace());
                                if (hardware == null || (long) hardware.getWidth() * hardware.getHeight() > 16_000_000L)
                                    throw new IllegalStateException("screen_bounds");
                                software = hardware.copy(Bitmap.Config.ARGB_8888, false);
                                if (software == null) throw new IllegalStateException("copy_failed");
                                frame = ObservationFrame.fromBitmap(software, SystemClock.elapsedRealtime());
                            } catch (Exception | OutOfMemoryError failure) { /* Fixed metadata only below. */ }
                            finally {
                                if (software != null) software.recycle(); if (hardware != null) hardware.recycle();
                                result.getHardwareBuffer().close();
                                final ObservationFrame ready = frame;
                                if (!main.post(() -> frameReady(sample, lifecycle, sequence, ready)) && ready != null) ready.close();
                            }
                        }
                        @Override public void onFailure(int code) { main.post(() -> frameReady(sample, lifecycle, sequence, null)); }
                    });
                } catch (RuntimeException failure) { frameReady(sample, lifecycle, sequence, null); }
            }, 120));
        });
    }
    private boolean valid(ObservationPolicy.Sample sample, long lifecycle) {
        return !destroyed && observing && lifecycle == lifecycleEpoch && policy.isCurrent(sample.generation, sample.contentKey);
    }
    private void endCapture(long sequence) {
        if (sequence != captureSequence) return;
        captureBusy = false;
        if (captureTimeout != null) main.removeCallbacks(captureTimeout); captureTimeout = null;
        // Never restore the manual pill above a confirmation that acquired ownership meanwhile.
        ManualTryOnCaptureService.setObservationCaptureHidden(false);
    }
    private void frameReady(ObservationPolicy.Sample sample, long lifecycle, long sequence, ObservationFrame frame) {
        endCapture(sequence);
        if (!valid(sample, lifecycle)) { if (frame != null) frame.close(); return; }
        inspect(null);
        if (frame == null || !valid(sample, lifecycle) || !policy.recordFrame(sample, SystemClock.elapsedRealtime())) {
            if (frame != null) frame.close(); captureFailures++; invalidate("capture_failed"); return;
        }
        frames.add(frame); captures++; phase = "tracking";
        if (frames.size() == 3) {
            batchFinished = true;
            if (BuildConfig.MOCK) { close(frames); frames.clear(); phase = "mock_batch_complete"; }
            else if (policy.beginAnalysis(sample.generation)) analyze(sample.generation, sample.contentKey, lifecycle);
            else { close(frames); frames.clear(); phase = "analysis_busy"; }
        }
    }
    private void analyze(long epoch, String key, long lifecycle) {
        List<ObservationFrame> batch = new ArrayList<>(frames); frames.clear(); analyses++; phase = "analyzing";
        analysisWork.execute(() -> {
            GarmentObservationResult result = null;
            try { result = new ThreeFrameAnalyzer(getApplicationContext()).analyze(batch,
                    () -> !destroyed && observing && lifecycle == lifecycleEpoch && policy.isCurrent(epoch, key)
                            && unlocked() && !userFlowBusy() && fresh(batch.get(2))); }
            catch (Exception | OutOfMemoryError failure) { /* No error body, caption, key or pixels in diagnostics. */ }
            finally { policy.finishAnalysis(epoch); }
            GarmentObservationResult answer = result;
            if (!main.post(() -> analyzed(epoch, key, lifecycle, batch, answer))) close(batch);
        });
    }
    private void analyzed(long epoch, String key, long lifecycle, List<ObservationFrame> batch, GarmentObservationResult result) {
        if (destroyed || !observing || lifecycle != lifecycleEpoch || !policy.isCurrent(epoch, key)) { staleResults++; close(batch); return; }
        inspect(null);
        if (lifecycle != lifecycleEpoch || !policy.isCurrent(epoch, key) || result == null || !result.shouldOffer()
                || result.selectedFrame != 2 || batch.size() != 3 || !fresh(batch.get(2))) { close(batch); phase = "no_offer"; return; }
        String item = dedupKey + ":" + result.category;
        if (!policy.reserveOffer(epoch, item, SystemClock.elapsedRealtime())) { close(batch); phase = "cooldown"; return; }
        selected = batch.get(2); batch.get(0).close(); batch.get(1).close();
        selectedResult = result;
        try {
            suggestion = new GarmentSuggestionWindow(this, result.category, new GarmentSuggestionWindow.Actions() {
                public void yes() { acceptSuggestion(); }
                public void no() { rejected++; policy.dismiss(item, SystemClock.elapsedRealtime()); invalidate("declined"); }
            });
            offered++; phase = "suggesting";
            final long visibleEpoch = lifecycleEpoch;
            main.postDelayed(() -> { if (visibleEpoch == lifecycleEpoch && suggestion != null) invalidate("suggestion_expired"); },
                    Math.max(1, MAX_FRAME_AGE_MS - (SystemClock.elapsedRealtime() - selected.capturedAtMs)));
        } catch (RuntimeException unavailable) { invalidate("suggestion_unavailable"); }
    }
    private void acceptSuggestion() {
        if (selected == null || selectedResult == null || !fresh(selected) || !observing || !unlocked() || userFlowBusy()) { invalidate("offer_invalid"); return; }
        inspect(null);
        if (selected == null || selectedResult == null) return;
        ObservationFrame original = selected; selected = null;
        GarmentObservationResult result = selectedResult;
        long capturedAt = original.capturedAtMs;
        String key = contentKey;
        invalidate("accepted"); accepting = true; final long lifecycle = lifecycleEpoch;
        captureWork.execute(() -> {
            Bitmap bitmap = null;
            try { bitmap = original.decode(); } catch (Exception | OutOfMemoryError ignored) { }
            finally { original.close(); }
            Bitmap ready = bitmap;
            if (!main.post(() -> handoff(lifecycle, key, capturedAt, result, ready)) && ready != null) ready.recycle();
        });
    }
    private void handoff(long lifecycle, String key, long capturedAt, GarmentObservationResult result, Bitmap bitmap) {
        accepting = false;
        if (bitmap == null) { phase = "handoff_failed"; return; }
        if (destroyed || !observing || lifecycle != lifecycleEpoch || !unlocked() || userFlowBusy()
                || SystemClock.elapsedRealtime() - capturedAt >= MAX_FRAME_AGE_MS) { bitmap.recycle(); return; }
        TikTokContentTracker.Update now;
        try { now = tracker.inspect(this, null); }
        catch (RuntimeException unknown) { bitmap.recycle(); return; }
        if (!now.eligible || !now.contentKey.equals(key)) { bitmap.recycle(); return; }
        String id = null;
        try {
            id = ScreenCaptureStore.putSelection(bitmap, "hat".equals(result.category) ? "accessories" : "outfit", result.region);
            startActivity(new Intent(this, ScreenTryOnActivity.class).putExtra(ScreenCaptureStore.EXTRA_CAPTURE_ID, id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
            accepted++; phase = "handoff";
        } catch (RuntimeException failure) {
            if (id == null) bitmap.recycle(); else ScreenCaptureStore.discard(id); phase = "handoff_failed";
        }
    }

    private void invalidateIfNeeded(String reason) {
        if (contentKey != null || suggestion != null || !frames.isEmpty() || accepting) invalidate(reason); else phase = reason;
    }
    private void invalidate(String reason) {
        lifecycleEpoch++; policy.invalidate(); contentKey = dedupKey = null; accepting = false; batchFinished = false; phase = reason;
        close(frames); frames.clear();
        if (suggestion != null) suggestion.close(); suggestion = null;
        if (selected != null) selected.close(); selected = null; selectedResult = null;
        // The capture/API workers release their own leases when their real callbacks/finally run.
        ManualTryOnCaptureService.setObservationCaptureHidden(false);
    }
    private static void close(List<ObservationFrame> values) { for (ObservationFrame frame : values) frame.close(); }
    private static boolean fresh(ObservationFrame frame) {
        long age = SystemClock.elapsedRealtime() - frame.capturedAtMs; return age >= 0 && age < MAX_FRAME_AGE_MS;
    }
    @Override public void onInterrupt() { observing = false; invalidate("interrupted"); main.removeCallbacks(tick); }
    @Override public void onDestroy() {
        destroyed = true; observing = false; if (current == this) current = null;
        invalidate("destroyed"); main.removeCallbacks(tick); main.removeCallbacks(inspectEvent);
        if (captureTimeout != null) main.removeCallbacks(captureTimeout);
        if (pendingEvent != null) pendingEvent.recycle(); pendingEvent = null;
        captureWork.shutdown(); analysisWork.shutdown(); super.onDestroy();
    }
    @Override protected void dump(FileDescriptor fd, PrintWriter out, String[] args) {
        out.println("observation enabled=" + observing + " phase=" + phase + " framesCaptured=" + captures
                + " bufferedFrames=" + (frames.size() + (selected != null ? 1 : 0)) + " modelRequests=" + analyses
                + " batchesUsed=" + policy.batchesUsed(SystemClock.elapsedRealtime()) + " generation=" + lifecycleEpoch);
        out.println("ShoppingObservation phase=" + phase + " enabled=" + observing + " treeNodes=" + treeNodes);
        out.println("captures=" + captures + " analyses=" + analyses + " offers=" + offered + " accepted=" + accepted
                + " rejected=" + rejected + " stale=" + staleResults + " captureFailures=" + captureFailures);
        out.println("captureBusy=" + captureBusy + " analysisBusy=" + policy.analysisInFlight()
                + " batchesInWindow=" + policy.batchesUsed(SystemClock.elapsedRealtime()));
        out.println(tracker.scrollDiagnostic());
    }
}
