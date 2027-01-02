package org.agentos.notebook;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.agentos.ai.NotebookSocialSource;
import org.json.JSONException;
import org.json.JSONObject;

public final class NotebookScreenshotService extends AccessibilityService {
    private static final String TAG = "NotebookScreenshot";
    private static final long WINDOW_SAMPLE_DELAY_MS = 60;
    private static final long X_SAMPLE_DELAY_MS = 150;
    private static volatile NotebookScreenshotService active;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService saves = Executors.newSingleThreadExecutor();
    private final SharedPreferences.OnSharedPreferenceChangeListener settingsListener =
            (prefs, key) -> main.post(this::updateObserver);
    // Source sampling is optional. Only SystemUI creates an actionable screenshot.
    private volatile boolean sampling;
    private final ArrayDeque<SourceChange> sources = new ArrayDeque<>();
    private long windowChangedAt;
    private final Runnable sampleWindow = () -> rememberSource(windowChangedAt);
    private final Runnable sampleXSource = this::sampleXSource;
    private SourceChange lastXSnapshot;
    private int lastXChangedWindow = -1;
    private long lastXChangedAt;

    static JSONObject backgroundSourceUi(JSONObject input) throws IOException {
        NotebookScreenshotService service = active;
        if (service == null) throw new IOException("NOTEBOOK_SCREEN_SERVICE_UNAVAILABLE");
        var work = new java.util.concurrent.FutureTask<>(
                () -> NotebookBackgroundControls.call(active == service ? service : null, input));
        service.main.post(work);
        try {
            return work.get(4, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("NOTEBOOK_BACKGROUND_CANCELLED", interrupted);
        } catch (java.util.concurrent.TimeoutException timeout) {
            throw new IOException("NOTEBOOK_BACKGROUND_TIMEOUT", timeout);
        } catch (java.util.concurrent.ExecutionException failure) {
            throw new IOException("NOTEBOOK_BACKGROUND_UI_UNAVAILABLE", failure.getCause());
        } finally {
            work.cancel(false);
        }
    }

    private record SourceChange(long at, ScreenSource source) {}

    static SharedPreferences settings(Context context) {
        return context.getSharedPreferences("notebook", MODE_PRIVATE);
    }

    static void setEnabled(Context context, boolean enabled) {
        settings(context).edit().putBoolean("enabled", enabled).apply();
    }

    static boolean canReadImages(Context context) {
        return context.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED;
    }

    static void refreshPermissions() {
        var service = active;
        if (service != null) service.updateObserver();
    }

    static JSONObject status(Context context) throws JSONException {
        var service = active;
        JSONObject result = new JSONObject()
                .put("enabled", settings(context).getBoolean("enabled", false))
                .put("accessibilityConnected", service != null)
                .put("imageAccess", canReadImages(context))
                .put("overlayHost", "sidekick")
                .put("observing", service != null && service.sampling)
                .put("state", "sidekick");
        return result;
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        active = this;
        settings(this).registerOnSharedPreferenceChangeListener(settingsListener);
        LibraryAccess.onLock(this, FORGET_SCREEN);
        updateObserver();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (!sampling || event.getDisplayId() != android.view.Display.DEFAULT_DISPLAY) return;
        int type = event.getEventType();
        boolean windowChanged = type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED;
        boolean xChanged = "com.twitter.android".contentEquals(
                event.getPackageName() == null ? "" : event.getPackageName());
        if (!windowChanged && !xChanged) return;
        long at = System.currentTimeMillis() - Math.max(0, SystemClock.uptimeMillis() - event.getEventTime());
        if (xChanged && at >= lastXChangedAt) {
            lastXSnapshot = null;
            lastXChangedWindow = event.getWindowId();
            lastXChangedAt = at;
            main.removeCallbacks(sampleXSource);
            main.postDelayed(sampleXSource, X_SAMPLE_DELAY_MS);
        }
        if (windowChanged) {
            windowChangedAt = Math.max(windowChangedAt, at);
            if (!main.hasCallbacks(sampleWindow)) {
                main.postDelayed(sampleWindow, WINDOW_SAMPLE_DELAY_MS);
            }
        }
    }

    @Override public void onInterrupt() { clearSources(); }

    @Override public void onDestroy() {
        active = null;
        settings(this).unregisterOnSharedPreferenceChangeListener(settingsListener);
        clearSources();
        saves.shutdown();
        super.onDestroy();
    }

    private static final Runnable FORGET_SCREEN = () -> {
        var service = active;
        if (service != null) service.clearSources();
    };

    /** Between the screen turning off and the keyguard appearing nothing may be collected again either. */
    private boolean mayReadScreen() {
        return sampling && getSystemService(PowerManager.class).isInteractive() && LibraryAccess.readable(this);
    }

    private void clearSources() {
        sources.clear();
        main.removeCallbacks(sampleWindow);
        main.removeCallbacks(sampleXSource);
        lastXSnapshot = null;
        lastXChangedWindow = -1;
        lastXChangedAt = 0;
        windowChangedAt = 0;
    }

    private void updateObserver() {
        if (active != this) return;
        sampling = settings(this).getBoolean("enabled", false) && canReadImages(this);
        if (sampling) rememberSource(System.currentTimeMillis());
        else clearSources();
    }

    private void rememberSource(long at) {
        if (!mayReadScreen()) return;
        ScreenSource source = ScreenSource.read(this, false);
        if (source == ScreenSource.UNKNOWN) return;
        SourceChange latest = sources.peekLast();
        if (latest != null && (latest.source().matches(source) || at < latest.at())) return;
        sources.addLast(new SourceChange(at, source));
        if (sources.size() > 12) sources.removeFirst();
        if (latest != null && "com.twitter.android".equals(latest.source().packageName())
                && !"com.twitter.android".equals(source.packageName())) {
            saves.execute(() -> NotebookSourceJob.resumeAfterLeavingSource(this));
        }
    }

    private ScreenSource sourceFor(long capturedAt) {
        if (!mayReadScreen()) return ScreenSource.UNKNOWN;
        if (main.hasCallbacks(sampleWindow)) {
            main.removeCallbacks(sampleWindow);
            sampleWindow.run();
        }
        for (var history = sources.descendingIterator(); history.hasNext();) {
            SourceChange seen = history.next();
            if (seen.at() > capturedAt) continue;
            if (screenshotSourceLabel(seen.source().packageName()) == null) return seen.source();
            ScreenSource current = ScreenSource.read(this, false);
            if (!seen.source().matches(current)) return seen.source();
            if (lastXSnapshot != null && lastXSnapshot.source().matches(current)
                    && current.windowId() == lastXChangedWindow && lastXSnapshot.at() >= lastXChangedAt
                    && lastXSnapshot.at() <= capturedAt) {
                return current.withPost(lastXSnapshot.source().post());
            }
            return current.withPost(null);
        }
        return ScreenSource.UNKNOWN;
    }

    private void sampleXSource() {
        int window = lastXChangedWindow;
        long changedAt = lastXChangedAt;
        if (!mayReadScreen() || window == -1) return;
        // The platform refuses to capture a protected window, so this is the test for one. The pixels are dropped unseen.
        takeScreenshotOfWindow(window, getMainExecutor(), new TakeScreenshotCallback() {
            @Override public void onSuccess(ScreenshotResult shot) {
                shot.getHardwareBuffer().close();
                if (!mayReadScreen() || window != lastXChangedWindow || changedAt != lastXChangedAt) return;
                ScreenSource source = ScreenSource.read(NotebookScreenshotService.this, false, true);
                if ("com.twitter.android".equals(source.packageName()) && source.windowId() == window)
                    lastXSnapshot = new SourceChange(System.currentTimeMillis(), source);
            }

            @Override public void onFailure(int code) { }
        });
    }

    private static String screenshotSourceLabel(String packageName) {
        if ("com.discord".equals(packageName)) return "Discord";
        var source = NotebookSocialSource.byPackage(packageName);
        return source == null ? null : source.displayName();
    }

    private static ScreenSource source(String pkg, String label, String url, long at) {
        var service = active;
        if (service != null && service.sampling) {
            FutureTask<ScreenSource> read = new FutureTask<>(() -> service.sourceFor(at));
            service.main.post(read);
            try {
                ScreenSource sampled = read.get(800, TimeUnit.MILLISECONDS);
                if (pkg.equals(sampled.packageName())) return sampled;
            } catch (Exception ignored) {
                read.cancel(false);
            }
        }
        return new ScreenSource(pkg, label, url.isBlank() ? null : url, -1, List.of(), null);
    }

    private static final NotebookSidekick.Operations IMAGES = new NotebookSidekick.Operations(25_000);

    static JSONObject sidekickOperation(Context context, JSONObject plan, boolean cancel) throws IOException, JSONException {
        if (!cancel && (!canReadImages(context) || !context.getSystemService(PowerManager.class).isInteractive()
                || context.getSystemService(KeyguardManager.class).isDeviceLocked())) throw new IOException("PERMISSION_DENIED");
        return IMAGES.poll(plan.getInt("callerUid"), plan.getString("selectionId"), plan.getString("operationId"), cancel);
    }

    /** Called by the system Assistant only. Bind every operation to the same exported MediaStore row. */
    static JSONObject sidekickAction(Context context, JSONObject plan) throws IOException, JSONException {
        var action = NotebookSidekick.parse(plan, System.currentTimeMillis(),
                context.getSystemService(PowerManager.class).isInteractive()
                        && !context.getSystemService(KeyguardManager.class).isDeviceLocked());
        if (!canReadImages(context)) throw new IOException("PERMISSION_DENIED");
        String pkg = action.pkg();
        String label = action.label();
        long at = action.capturedAt();
        var uri = android.net.Uri.parse(action.uri());
        if ("EXTRACT".equals(action.handler()) || "TRANSLATE".equals(action.handler())) {
            // The image endpoint applies Notebook's per-purpose AI switch, not Memory's text switch.
            return IMAGES.start(plan.getInt("callerUid"), plan.getString("selectionId"),
                    at + 60_000 - System.currentTimeMillis(), action, prompt -> {
                String image = new NotebookAnalysis(context).encodeScreenshot(uri);
                LibraryAccess.require(context);
                String text = new org.agentos.ai.AiClient(context).image(prompt, image).getString("text");
                LibraryAccess.require(context);
                return text;
            });
        }
        ScreenSource source = source(pkg, label, action.sourceUrl(), at);
        String title = NotebookAnalysis.screenTitle(source);
        if (title.isEmpty()) title = label + " screenshot";
        if ("SAVE".equals(action.handler())) {
            var saved = new NotebookStore(context).saveScreenshot(uri, title, pkg, label, source.url(), at,
                    NotebookPostEvidence.fromCapturedXPost(source.post()));
            try {
                if (saved.filingPending || saved.summary.isEmpty()) NotebookFilingJob.schedule(context);
                else NotebookArrivalIntent.prepare(context, saved);
                NotebookSourceJob.onSave(context, saved);
            } catch (RuntimeException unavailable) {
                Log.w(TAG, "Post-save background work unavailable: " + LibraryAccess.code(unavailable));
            }
            return new JSONObject().put("note", saved.toJson());
        }
        var capture = new SystemScreenshots.Capture(uri, context.getContentResolver().getType(uri), at,
                SystemClock.elapsedRealtime(), System.currentTimeMillis(), 0);
        try {
            NotebookActions.open(context, action.intentAction(), capture, source, title);
        } catch (android.content.ActivityNotFoundException unavailable) {
            throw new IOException("NOTEBOOK_ACTION_UNAVAILABLE");
        }
        return new JSONObject().put("opened", true);
    }
}
