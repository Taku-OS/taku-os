// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.taku.tryon.BuildConfig;
import org.taku.tryon.importing.ImportMetadata;
import org.taku.tryon.ui.GarmentCropView;
import org.taku.tryon.ui.MeetingLegacyUi;

/** Human-confirmed screenshot crop. Cancel never changes the currently running effect. */
public final class ScreenTryOnActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService images = Executors.newSingleThreadExecutor();
    private MeetingLegacyUi ui;
    private Bitmap captured;
    private CaptureOwner captureOwner;
    private GarmentCropView crop;
    private Button confirm, cancel, outfit, hat, reset;
    private TextView message, consent;
    private ProgressBar progress;
    private String category = "outfit", requestedReferenceId;
    private boolean resumed, destroyed, preparing, waiting, retainedCapture, forwarded;
    private long generation, startedAt;
    private double[] restoredRegion;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved); ui = new MeetingLegacyUi(this);
        String token = getIntent().getStringExtra(ScreenCaptureStore.EXTRA_CAPTURE_ID);
        if (saved != null) {
            category = "accessories".equals(saved.getString("category")) ? "accessories" : "outfit";
            requestedReferenceId = saved.getString("requestedReferenceId");
            startedAt = saved.getLong("startedAt");
            try { restoredRegion = ImportMetadata.validateRegion(saved.getDoubleArray("crop")); }
            catch (IllegalArgumentException ignored) { }
        }
        Retained previous = (Retained) getLastNonConfigurationInstance();
        if (previous != null) { captureOwner = previous.owner; category = previous.category; restoredRegion = previous.region; }
        if (!ShoppingSetupActivity.previewPermissionsReady(this) && previous == null && ScreenCaptureStore.contains(token)) {
            try {
                startActivity(new Intent(this, ShoppingSetupActivity.class).putExtra(ScreenCaptureStore.EXTRA_CAPTURE_ID, token));
                forwarded = true; finish(); return;
            } catch (RuntimeException ignored) { /* Show an actionable page instead of losing the screenshot. */ }
        }
        if (captureOwner == null) {
            ScreenCaptureStore.Selection selection = ScreenCaptureStore.takeSelection(token);
            captured = selection == null ? null : selection.bitmap;
            if (selection != null && saved == null) {
                category = selection.category; restoredRegion = selection.region;
            }
            if (captured != null) captureOwner = new CaptureOwner(captured);
        } else captured = captureOwner.bitmap;
        build();
        if (captured == null) {
            message.setText("This capture has expired. Close this page, return to the LIVE, and tap Try on this screen again.");
        } else if (requestedReferenceId != null) {
            waiting = true; main.post(checkStarted);
        }
        render();
    }

    private void build() {
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        getWindow().setDimAmount(.32f);
        FrameLayout root = new FrameLayout(this);
        root.setOnClickListener(view -> cancel());
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(false);
        scroll.setBackground(ui.rounded(MeetingLegacyUi.BACKGROUND, 0, 24)); scroll.setOnClickListener(view -> { });
        LinearLayout content = ui.column(); content.setPadding(ui.dp(20), ui.dp(18), ui.dp(20), ui.dp(24));
        scroll.addView(content);
        int height = getResources().getDisplayMetrics().heightPixels;
        FrameLayout.LayoutParams sheet = new FrameLayout.LayoutParams(-1, Math.round(height * .87f), Gravity.BOTTOM);
        root.addView(scroll, sheet);
        TextView title = ui.text("Confirm your selection", 24, MeetingLegacyUi.INK, true);
        title.setContentDescription("Confirm captured item for try-on"); ui.add(content, title); ui.space(content, 9);
        ui.add(content, ui.text("Drag the box or corners to select only the clothing or hat you want to try on.", 14, MeetingLegacyUi.MUTED, false)); ui.space(content, 12);
        if (captured != null) {
            crop = new GarmentCropView(this, captured, restoredRegion == null ? new double[]{0, 0, 1, 1} : restoredRegion);
            crop.setContentDescription("Clothing or hat selection in captured image");
            content.addView(crop, new LinearLayout.LayoutParams(-1, Math.max(ui.dp(190), Math.min(ui.dp(360), height * 38 / 100))));
        }
        ui.space(content, 10);
        LinearLayout choices = ui.row();
        outfit = ui.button("Clothing", false); outfit.setContentDescription("Select clothing try-on");
        hat = ui.button("Hat", false); hat.setContentDescription("Select hat try-on");
        outfit.setOnClickListener(view -> choose("outfit")); hat.setOnClickListener(view -> choose("accessories"));
        choices.addView(outfit, new LinearLayout.LayoutParams(0, ui.dp(46), 1));
        choices.addView(hat, new LinearLayout.LayoutParams(0, ui.dp(46), 1)); ui.add(content, choices);
        reset = ui.button("Reset selection", false); reset.setContentDescription("Reset capture selection");
        reset.setOnClickListener(view -> { if (crop != null && !preparing && !waiting) crop.setRegion(new double[]{0, 0, 1, 1}); }); ui.add(content, reset);
        ui.space(content, 7);
        message = ui.text("", 13, 0xff9c5135, false); message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE); ui.add(content, message);
        progress = new ProgressBar(this); ui.add(content, progress);
        consent = ui.text("", 13, MeetingLegacyUi.MUTED, false); ui.add(content, consent); ui.space(content, 12);
        confirm = ui.button("Start live try-on", true); confirm.setContentDescription("Confirm captured item and start live try-on");
        confirm.setOnClickListener(view -> confirm()); ui.add(content, confirm);
        ui.space(content, 8);
        cancel = ui.button("Cancel", false); cancel.setContentDescription("Cancel capture try-on");
        cancel.setOnClickListener(view -> cancel()); ui.add(content, cancel);
        setContentView(root);
    }

    private void choose(String value) {
        if (preparing || waiting || captured == null) return;
        category = value; message.setText(""); render();
    }
    private void render() {
        if (confirm == null || destroyed) return;
        boolean editable = captured != null && !preparing && !waiting && requestedReferenceId == null;
        ui.enable(confirm, editable); ui.enable(outfit, editable); ui.enable(hat, editable); ui.enable(reset, editable);
        if (crop != null) crop.setEnabled(editable);
        outfit.setSelected("outfit".equals(category)); hat.setSelected("accessories".equals(category));
        outfit.setText("outfit".equals(category) ? "✓ Clothing" : "Clothing");
        hat.setText("accessories".equals(category) ? "✓ Hat" : "Hat");
        progress.setVisibility(preparing || waiting ? View.VISIBLE : View.GONE);
        confirm.setText(preparing ? "Preparing selection…" : waiting ? "Starting try-on…"
                : MeetingLegacyCallTryOnService.shoppingActive() ? "Stop and try this item" : "Start live try-on");
        ui.enable(cancel, !waiting); cancel.setText(requestedReferenceId == null ? "Cancel" : "Return to LIVE");
        consent.setText(BuildConfig.MOCK
                ? "Demo build: confirming opens only the local front-camera window. No model is connected, and there are no try-on effects or cloud charges."
                : "Confirming opens your front camera and sends your live video and selected reference image to cloud try-on for up to 60 seconds. Billing is based on usage time. Hat try-on quality depends on the model.");
    }

    private void confirm() {
        if (!resumed || destroyed || preparing || waiting || captured == null || requestedReferenceId != null) return;
        if (!ShoppingSetupActivity.previewPermissionsReady(this)) { forwardToSetup(); return; }
        MeetingLegacyRealtimeCallConfiguration configuration = MeetingLegacyRealtimeCallConfiguration.loadShopping(this);
        if (!BuildConfig.MOCK && !configuration.hasKey(this)) {
            message.setText(configuration.missingShoppingKeyMessage());
            try { startActivity(new Intent(this, ShoppingModelSettingsActivity.class)); }
            catch (RuntimeException ignored) { message.setText("Could not open Connection settings. Set up your connection from the Taku home page, then try again."); }
            return;
        }
        final double[] region;
        try { region = ImportMetadata.validateRegion(crop.region()); }
        catch (IllegalArgumentException invalid) { message.setText("Select a valid clothing or hat area again."); return; }
        final CaptureOwner owner = captureOwner.retain();
        final String target = category; final long request = ++generation;
        preparing = true; message.setText(""); render();
        images.execute(() -> {
            String id = null, error = null;
            try { id = ImportedRealtimeReference.prepareBitmap(owner.bitmap, region); }
            catch (IOException | RuntimeException | OutOfMemoryError failure) {
                error = "Could not prepare this area. Make the selection smaller and try again. Your current try-on is unchanged.";
            } finally { owner.release(); }
            final String prepared = id, problem = error;
            main.post(() -> prepared(request, target, prepared, problem));
        });
    }

    private void prepared(long request, String target, String id, String error) {
        if (destroyed || request != generation) { ImportedRealtimeReference.discard(id); return; }
        preparing = false;
        if (id == null) { message.setText(error); render(); return; }
        if (!resumed) {
            ImportedRealtimeReference.discard(id);
            message.setText("Your capture has been kept. Return to this page and tap Start live try-on again."); render(); return;
        }
        try {
            MeetingLegacyCallTryOnService.setShoppingCaptureHidden(true);
            startForegroundService(new Intent(this, MeetingLegacyCallTryOnService.class).setAction(MeetingLegacyCallTryOnService.ACTION_SHOPPING_START)
                    .putExtra(ImportedRealtimeReference.EXTRA_REFERENCE_ID, id)
                    .putExtra(MeetingLegacyCallTryOnService.EXTRA_SHOPPING_CATEGORY, target));
            requestedReferenceId = id; startedAt = SystemClock.elapsedRealtime(); waiting = true;
            message.setText(BuildConfig.MOCK ? "Opening the local camera window. This build will not connect to a model." : "Opening the front camera and starting live try-on…");
            render(); main.postDelayed(checkStarted, 120);
        } catch (RuntimeException unavailable) {
            ImportedRealtimeReference.discard(id); MeetingLegacyCallTryOnService.setShoppingCaptureHidden(false);
            message.setText("The camera service could not start. Check permissions and confirm again. Your current try-on is unchanged."); render();
        }
    }

    private final Runnable checkStarted = new Runnable() {
        @Override public void run() {
            if (destroyed || !waiting || requestedReferenceId == null) return;
            if (MeetingLegacyCallTryOnService.shoppingReady() && requestedReferenceId.equals(MeetingLegacyCallTryOnService.shoppingReferenceId())) {
                waiting = false; MeetingLegacyCallTryOnService.setShoppingCaptureHidden(false); finish(); return;
            }
            String failure = MeetingLegacyCallTryOnService.shoppingFailure(requestedReferenceId);
            if (failure != null && !failure.isEmpty()) {
                waiting = false; MeetingLegacyCallTryOnService.setShoppingCaptureHidden(false);
                message.setText(failure + " Return to the LIVE to check the status. Stop this attempt before capturing again."); render(); return;
            }
            if (SystemClock.elapsedRealtime() - startedAt > 15_000) {
                waiting = false; MeetingLegacyCallTryOnService.setShoppingCaptureHidden(false);
                message.setText(failure == null || failure.isEmpty()
                        ? "The live window is not ready yet. Return to the LIVE and check the floating shortcut. Stop this attempt before capturing again."
                        : failure + " Stop this attempt before capturing again.");
                render(); return;
            }
            main.postDelayed(this, 120);
        }
    };

    private void forwardToSetup() {
        if (captureOwner == null || preparing || waiting) return;
        String id = null;
        try {
            Bitmap copy = captured.copy(Bitmap.Config.ARGB_8888, false);
            if (copy == null) throw new IllegalStateException("copy_failed");
            id = ScreenCaptureStore.put(copy);
            startActivity(new Intent(this, ShoppingSetupActivity.class).putExtra(ScreenCaptureStore.EXTRA_CAPTURE_ID, id));
            forwarded = true; finish();
        } catch (RuntimeException | OutOfMemoryError failure) {
            ScreenCaptureStore.discard(id); message.setText("Could not continue permission setup. Close this page and capture the screen again.");
        }
    }
    private void cancel() {
        if (waiting) { message.setText("The camera window is opening. Please wait. You can stop from the notification or the window."); return; }
        ++generation; finish();
    }
    @Override public void onBackPressed() { cancel(); }
    @Override protected void onResume() {
        super.onResume(); resumed = true;
        if (!destroyed && !isFinishing()) {
            ManualTryOnCaptureService.setConfirmationVisible(true);
            MeetingLegacyCallTryOnService.setShoppingCaptureHidden(true);
        }
        if (waiting) { main.removeCallbacks(checkStarted); main.post(checkStarted); }
    }
    @Override protected void onPause() {
        resumed = false; ManualTryOnCaptureService.setConfirmationVisible(false); super.onPause();
    }
    @Override protected void onStop() {
        MeetingLegacyCallTryOnService.setShoppingCaptureHidden(false); ManualTryOnCaptureService.refreshEntry(); super.onStop();
    }
    @Override public Object onRetainNonConfigurationInstance() {
        if (captureOwner == null) return null;
        retainedCapture = true;
        return new Retained(captureOwner, category, crop == null ? new double[]{0, 0, 1, 1} : crop.region());
    }
    @Override protected void onSaveInstanceState(Bundle saved) {
        saved.putString("category", category); saved.putString("requestedReferenceId", requestedReferenceId);
        saved.putLong("startedAt", startedAt);
        if (crop != null) saved.putDoubleArray("crop", crop.region()); super.onSaveInstanceState(saved);
    }
    @Override protected void onDestroy() {
        destroyed = true; ++generation; main.removeCallbacksAndMessages(null); images.shutdown();
        if (captureOwner != null && !retainedCapture) captureOwner.release();
        captured = null; captureOwner = null;
        if (!isChangingConfigurations()) MeetingLegacyCallTryOnService.setShoppingCaptureHidden(false);
        ManualTryOnCaptureService.setConfirmationVisible(false); super.onDestroy();
    }

    /** The UI and a late preparation worker each hold a lease; neither can recycle the other's input. */
    private static final class CaptureOwner {
        final Bitmap bitmap; private int owners = 1;
        CaptureOwner(Bitmap bitmap) { this.bitmap = bitmap; }
        synchronized CaptureOwner retain() {
            if (owners < 1) throw new IllegalStateException("capture_closed"); owners++; return this;
        }
        synchronized void release() { if (owners > 0 && --owners == 0 && !bitmap.isRecycled()) bitmap.recycle(); }
    }
    private static final class Retained {
        final CaptureOwner owner; final String category; final double[] region;
        Retained(CaptureOwner owner, String category, double[] region) { this.owner = owner; this.category = category; this.region = region; }
    }
}
