// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Toast;
import java.util.Arrays;
import org.taku.tryon.contract.OutfitContract;

/** A single user-confirmed outfit. Intent extras never supply a picture, URI or generation instructions. */
public class DirectOutfitTryOnActivity extends Activity {
    private static final int CAMERA = 1, OVERLAY = 2, NOTIFICATIONS = 3;
    private static final long STARTUP_MS = 15_000;
    private final Handler main = new Handler(Looper.getMainLooper());
    private byte[] image;
    String mode = TryOnController.OUTFIT;
    private long expires, generation, startupDeadline;
    private boolean askedCamera, askedOverlay, askedNotifications, visible;
    private int permissionRequest;
    private boolean showingCard;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        Intent launch = getIntent();
        setIntent(new Intent(this, getClass()));
        if (saved != null) { finish(); return; }
        getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
        getWindow().setWindowAnimations(0);
        overridePendingTransition(0, 0);
        bridge();
        receive(launch);
    }

    void receive(Intent launch) {
        String ticket = ticket(launch);
        if (ticket == null) { finish(); return; }
        CosplayRequestStore.Request request = CosplayRequestStore.takeOutfit(ticket, SystemClock.elapsedRealtime());
        if (request == null) { fail("reference_expired"); return; }
        ScreenOutfitFeedback.dismissCurrent();
        if (CosplayPolicy.TARGET_SCREEN_CHARACTER.equals(request.target())) mode = TryOnController.CHARACTER;
        if (CosplayPolicy.TARGET_SCREEN_MEETING.equals(request.target())) mode = TryOnController.MEETING;
        confirmed(request.jpeg(), request.confirmedAtElapsedMs() + OutfitContract.CONFIRMATION_TTL_MS);
    }

    final void confirmed(byte[] selected, long deadline) {
        image = selected;
        expires = deadline;
        main.postDelayed(() -> { if (image != null) fail("reference_expired"); },
                Math.max(0, expires - SystemClock.elapsedRealtime()));
    }

    final void bridge() {
        if (showingCard) {
            getWindow().getInsetsController().show(WindowInsets.Type.statusBars());
            showingCard = false;
        }
        View bridge = new View(this);
        bridge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        setContentView(bridge);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        getWindow().setGravity(Gravity.TOP | Gravity.LEFT);
        getWindow().setLayout(1, 1);
    }

    final void card(ScreenOutfitCard view) {
        if (isFinishing() || !ScreenOutfitFeedback.unlocked(this)) { finish(); return; }
        getWindow().setDecorFitsSystemWindows(false);
        WindowManager.LayoutParams layout = getWindow().getAttributes();
        ScreenOutfitFeedback.placeCard(this, layout);
        layout.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        getWindow().setAttributes(layout);
        setContentView(view);
        getWindow().getInsetsController().hide(WindowInsets.Type.statusBars());
        showingCard = true;
    }

    private static String ticket(Intent intent) {
        try {
            Bundle extras = intent.getExtras();
            if (intent.getAction() != null || intent.getData() != null || intent.getClipData() != null
                    || intent.getType() != null || intent.getSelector() != null || extras == null || extras.size() != 1
                    || !(extras.get(OutfitContract.EXTRA_TICKET) instanceof String ticket)
                    || !CosplayPolicy.validTicket(ticket)) return null;
            return ticket;
        } catch (RuntimeException malformed) { return null; }
    }

    @Override protected void onNewIntent(Intent intent) {
        // Never redeem another capability on an already-running bridge.
        super.onNewIntent(new Intent(this, DirectOutfitTryOnActivity.class));
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] grants) {
        super.onRequestPermissionsResult(code, names, grants);
        if ((code == CAMERA || code == NOTIFICATIONS) && permissionRequest == code) permissionRequest = 0;
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == OVERLAY && permissionRequest == OVERLAY) permissionRequest = 0;
    }

    @Override protected void onResume() {
        super.onResume();
        startConfirmed();
    }

    final void startConfirmed() {
        if (isFinishing() || image == null || permissionRequest != 0) return;
        if (!ScreenOutfitFeedback.unlocked(this) || SystemClock.elapsedRealtime() >= expires) {
            fail("reference_expired");
            return;
        }
        if (CallTryOnService.busy()) { fail("busy"); return; }
        RealtimeCallConfiguration config = TryOnController.configuration(this, mode);
        if (!config.hasKey(this)) { fail("missing_key"); return; }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (askedCamera) { fail("camera_permission_required"); return; }
            askedCamera = true;
            permissionRequest = CAMERA;
            try { requestPermissions(new String[] {Manifest.permission.CAMERA}, CAMERA); }
            catch (RuntimeException denied) { permissionRequest = 0; fail("camera_permission_required"); }
            return;
        }
        if (!TryOnController.overlayAllowed(this)) {
            if (askedOverlay) { fail("overlay_permission_required"); return; }
            askedOverlay = true;
            permissionRequest = OVERLAY;
            try {
                startActivityForResult(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())), OVERLAY);
            } catch (RuntimeException denied) { permissionRequest = 0; fail("overlay_permission_required"); }
            return;
        }

        // Only SystemUI-capable builds need this prompt. Declining it keeps local controls
        // available. Do not re-prompt after a denial or start a model while Android is asking.
        if (!askedNotifications && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED &&
                !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS) &&
                ScreenOutfitIsland.supported(this)) {
            askedNotifications = true;
            permissionRequest = NOTIFICATIONS;
            try {
                requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATIONS);
                return;
            } catch (RuntimeException unavailable) { permissionRequest = 0; }
        }

        visible = true;
        TryOnController.visible(true);
        Bundle result;
        try { result = TryOnController.startScreenOutfit(this, image, expires, mode); }
        catch (RuntimeException unavailable) { fail("invalid_reference"); return; }
        finally { erase(); }
        if (!result.getBoolean("ok")) { fail(result.getString("code")); return; }
        generation = result.getLong("attemptGeneration");
        startupDeadline = Math.min(expires, SystemClock.elapsedRealtime() + STARTUP_MS);
        waitForWindow();
    }

    private void waitForWindow() {
        if (generation == 0 || isFinishing()) return;
        int state = CallTryOnService.startupState(generation);
        if (state == CallTryOnService.STARTUP_ATTACHED || state == CallTryOnService.STARTUP_ENDED) {
            // The actual preview now owns the camera, or the service already handled failure.
            generation = 0;
            finish();
        } else if (SystemClock.elapsedRealtime() >= startupDeadline) {
            fail("live_start_timeout");
        } else {
            main.postDelayed(this::waitForWindow, 100);
        }
    }

    private void settings(String title, String detail, Intent intent) {
        card(ScreenOutfitCard.message(this, title, detail, "Not now", this::finish, "Open settings", () -> {
            try { startActivity(intent); }
            catch (RuntimeException unavailable) {
                Toast.makeText(this, "Couldn’t open settings.", Toast.LENGTH_SHORT).show();
            }
            finish();
        }));
    }

    private void erase() {
        if (image != null) Arrays.fill(image, (byte) 0);
        image = null;
    }

    private void fail(String code) {
        erase();
        if (permissionRequest != 0 || !ScreenOutfitFeedback.unlocked(this)) { finish(); return; }
        Uri app = Uri.parse("package:" + getPackageName());
        switch (code) {
            case "missing_key" -> settings("Set up try-on first.",
                    "Connect a model in Try-On settings, then come back to this photo.",
                    new Intent(this, TryOnActivity.class).setAction(TryOnActivity.OUTFIT_SETTINGS).putExtra("settingsMode", mode));
            case "camera_permission_required" -> settings("Camera access is off.",
                    "Allow camera access in Settings to see a live preview.",
                    new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app));
            case "overlay_permission_required" -> settings("Floating previews are off.",
                    "Allow Try-On to display over other apps in Settings.",
                    new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, app));
            case "reference_expired" -> card(ScreenOutfitCard.expired(this, this::finish));
            default -> {
                Toast.makeText(this, TryOnFeedback.message(code), Toast.LENGTH_SHORT).show();
                finish();
            }
        }
    }

    @Override protected void onPause() {
        if (visible) { TryOnController.visible(false); visible = false; }
        if (permissionRequest == 0) {
            release();
            if (!isFinishing()) finish();
        }
        super.onPause();
    }

    private void release() {
        main.removeCallbacksAndMessages(null);
        erase();
        if (generation != 0) { CallTryOnService.cancelStartup(generation); generation = 0; }
    }

    @Override protected void onDestroy() {
        release();
        super.onDestroy();
    }
}
