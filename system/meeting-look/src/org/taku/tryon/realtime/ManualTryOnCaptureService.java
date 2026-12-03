// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import org.taku.tryon.ui.MeetingLegacyUi;
import org.taku.tryon.observation.ShoppingObservationService;

/** Only a visible, explicit tap takes one screenshot. No events, text, classifier or polling. */
public final class ManualTryOnCaptureService extends AccessibilityService {
    private static final String PREFS = "manual-shopping-entry", ENABLED = "manualEntryEnabled";
    private static final int MAX_EDGE = 1920;
    private static volatile ManualTryOnCaptureService current;
    private static volatile boolean confirmationVisible;
    private static volatile boolean observationCaptureHidden;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService images = Executors.newSingleThreadExecutor();
    private WindowManager windows;
    private LinearLayout entry;
    private boolean entryAttached;
    private volatile boolean capturing, destroyed;
    private volatile long epoch;
    private long captureStarted;
    private Runnable captureTimeout;

    public static boolean connected() { return current != null && !current.destroyed; }
    public static boolean isUserFlowBusy() {
        ManualTryOnCaptureService service = current;
        return confirmationVisible || service != null && service.capturing;
    }
    public static boolean entryEnabled(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false);
    }
    public static void setEntryEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply();
        refreshEntry();
    }
    public static void refreshEntry() {
        ManualTryOnCaptureService service = current;
        if (service != null) service.main.post(service::updateEntry);
    }
    public static void setConfirmationVisible(boolean visible) {
        if (visible) ShoppingObservationService.onManualInteraction();
        confirmationVisible = visible; refreshEntry();
    }
    /** Presentation-only suppression while the independent observer removes overlays for one frame. */
    public static void setObservationCaptureHidden(boolean hidden) {
        observationCaptureHidden = hidden; refreshEntry();
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected(); current = this; windows = getSystemService(WindowManager.class);
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) { info.eventTypes = 0; setServiceInfo(info); }
        updateEntry();
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) { /* Deliberately no observation. */ }

    private void updateEntry() {
        if (destroyed) return;
        if (!entryEnabled(this)) { cancelCapture(); removeEntry(); return; }
        if (confirmationVisible || observationCaptureHidden) { removeEntry(); return; }
        if (entry == null) {
            MeetingLegacyUi ui = new MeetingLegacyUi(this); entry = ui.row(); entry.setGravity(Gravity.CENTER_VERTICAL);
            entry.setBackground(ui.rounded(0xff30372e, 0, 28)); entry.setElevation(ui.dp(8));
            entry.setPadding(ui.dp(8), ui.dp(3), ui.dp(4), ui.dp(3));
            Button capture = ui.button("t·  Try on this screen", false);
            capture.setTextColor(0xfffafbf4); capture.setTextSize(12); capture.setBackgroundColor(0x00000000);
            capture.setContentDescription("Try on this screen"); capture.setOnClickListener(view -> captureOnce());
            entry.addView(capture, new LinearLayout.LayoutParams(-2, ui.dp(44)));
            Button close = ui.button("×", false); close.setTextColor(0xfffafbf4);
            close.setBackgroundColor(0x00000000); close.setContentDescription("Hide screen try-on shortcut");
            close.setOnClickListener(view -> setEntryEnabled(this, false));
            entry.addView(close, new LinearLayout.LayoutParams(ui.dp(38), ui.dp(44)));
        }
        if (!entryAttached && !capturing) {
            WindowManager.LayoutParams params = new WindowManager.LayoutParams(-2, -2,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.BOTTOM | Gravity.LEFT; params.x = dp(14); params.y = dp(142);
            params.setTitle("Taku Screen Try-On");
            try { windows.addView(entry, params); entryAttached = true; }
            catch (RuntimeException unavailable) { toast("The shortcut could not be shown. Enable it again in try-on settings."); }
        }
    }

    private void captureOnce() {
        if (destroyed || capturing || !entryEnabled(this)) return;
        if (!unlocked()) { toast("Wake and unlock the screen before trying on this item."); return; }
        ShoppingObservationService.onManualInteraction();
        capturing = true; captureStarted = SystemClock.elapsedRealtime(); final long request = ++epoch;
        removeEntry(); MeetingLegacyCallTryOnService.setShoppingCaptureHidden(true);
        captureTimeout = () -> { if (valid(request)) fail(request, "Screen capture did not finish. Return to the page and tap try-on again."); };
        main.postDelayed(captureTimeout, 6000);
        // Remove both overlays from the compositor before capturing the underlying shopping page.
        Choreographer.getInstance().postFrameCallback(first -> {
            if (!valid(request)) return;
            Choreographer.getInstance().postFrameCallback(second -> {
                if (valid(request)) main.postDelayed(() -> take(request), 120);
            });
        });
    }

    private void take(long request) {
        if (!valid(request)) return;
        if (!unlocked()) { fail(request, "The screen is locked. This capture was cancelled."); return; }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, task -> {
                try { images.execute(task); }
                catch (RejectedExecutionException stopped) { task.run(); } // A late callback must still close its buffer.
            }, new TakeScreenshotCallback() {
                @Override public void onSuccess(ScreenshotResult result) {
                    Bitmap hardware = null, software = null, bounded = null;
                    try {
                        if (!valid(request)) return;
                        hardware = Bitmap.wrapHardwareBuffer(result.getHardwareBuffer(), result.getColorSpace());
                        if (hardware == null || hardware.getWidth() < 1 || hardware.getHeight() < 1
                                || (long) hardware.getWidth() * hardware.getHeight() > 16_000_000L)
                            throw new IllegalStateException("screen_bounds");
                        software = hardware.copy(Bitmap.Config.ARGB_8888, false);
                        if (software == null) throw new IllegalStateException("copy_failed");
                        float scale = Math.min(1f, (float) MAX_EDGE / Math.max(software.getWidth(), software.getHeight()));
                        bounded = Bitmap.createScaledBitmap(software, Math.max(1, Math.round(software.getWidth() * scale)),
                                Math.max(1, Math.round(software.getHeight() * scale)), true);
                        if (bounded == software) software = null;
                        final Bitmap ready = bounded; bounded = null;
                        if (!main.post(() -> captured(request, ready))) ready.recycle();
                    } catch (RuntimeException | OutOfMemoryError failure) {
                        main.post(() -> fail(request, "Could not prepare this capture. Tap try-on again in a moment."));
                    } finally {
                        if (bounded != null) bounded.recycle(); if (software != null) software.recycle();
                        if (hardware != null) hardware.recycle(); result.getHardwareBuffer().close();
                    }
                }
                @Override public void onFailure(int code) {
                    main.post(() -> fail(request, code == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW
                            ? "This page blocks screen capture, so it cannot be used for try-on." : "This screen cannot be captured right now. Return to the page and try again."));
                }
            });
        } catch (RuntimeException failure) { fail(request, "Screen capture access is unavailable. Check the capture service in try-on settings."); }
    }

    private void captured(long request, Bitmap bitmap) {
        if (!valid(request) || !unlocked() || SystemClock.elapsedRealtime() - captureStarted > 6000) {
            bitmap.recycle(); if (valid(request)) fail(request, "Screen capture cancelled. Tap again to retry."); return;
        }
        String id = null;
        try {
            id = ScreenCaptureStore.put(bitmap);
            startActivity(new Intent(this, ScreenTryOnActivity.class).putExtra(ScreenCaptureStore.EXTRA_CAPTURE_ID, id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
            finishCapture(false); // The visible confirmation sheet now owns presentation hiding.
            final String token = id;
            main.postDelayed(() -> {
                if (ScreenCaptureStore.contains(token)) {
                    MeetingLegacyCallTryOnService.setShoppingCaptureHidden(false); updateEntry();
                }
            }, 5000);
        } catch (RuntimeException failure) {
            if (id == null) bitmap.recycle(); else ScreenCaptureStore.discard(id);
            fail(request, "Could not open capture confirmation. Tap try-on again.");
        }
    }

    private boolean valid(long request) { return !destroyed && capturing && request == epoch; }
    private void fail(long request, String message) {
        if (!valid(request)) return;
        finishCapture(true); toast(message);
    }
    private void finishCapture(boolean restorePresentation) {
        ++epoch; capturing = false;
        if (captureTimeout != null) main.removeCallbacks(captureTimeout); captureTimeout = null;
        if (restorePresentation) MeetingLegacyCallTryOnService.setShoppingCaptureHidden(false);
        if (restorePresentation) updateEntry();
    }
    private void cancelCapture() {
        ++epoch; capturing = false;
        if (captureTimeout != null) main.removeCallbacks(captureTimeout); captureTimeout = null;
        MeetingLegacyCallTryOnService.setShoppingCaptureHidden(false);
    }
    private boolean unlocked() {
        PowerManager power = getSystemService(PowerManager.class);
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        return power != null && power.isInteractive() && keyguard != null && !keyguard.isKeyguardLocked();
    }
    private void removeEntry() {
        if (!entryAttached || windows == null) return;
        try { windows.removeViewImmediate(entry); } catch (RuntimeException ignored) { }
        entryAttached = false;
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
    @Override public void onInterrupt() { cancelCapture(); removeEntry(); }
    @Override public void onDestroy() {
        destroyed = true; if (current == this) current = null;
        cancelCapture(); removeEntry(); ScreenCaptureStore.clearPending();
        main.removeCallbacksAndMessages(null); images.shutdownNow(); super.onDestroy();
    }
}
