// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import org.json.JSONObject;
import org.taku.tryon.BuildConfig;
import org.taku.tryon.MainActivity;
import org.taku.tryon.ui.MeetingLegacyUi;
import org.taku.tryon.observation.ShoppingObservationSettingsActivity;

/** Visible, explicit setup for the manual screen-to-camera flow. Enabling never captures or calls a model. */
public final class ShoppingSetupActivity extends Activity {
    private static final int REQUEST = 7353;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MeetingLegacyUi ui;
    private TextView status, modelSummary;
    private Button enable;
    private String captureId;
    private boolean pending, resumed, destroyed, forwarded;
    private String waitingSetting;
    private long connectUntil;

    public static boolean permissionsReady(Context context) {
        return previewPermissionsReady(context) && ManualTryOnCaptureService.connected();
    }

    /** The user already has a screenshot; confirming it does not require the manual capture service. */
    public static boolean previewPermissionsReady(Context context) {
        return context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                && (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED)
                && context.getSystemService(NotificationManager.class).areNotificationsEnabled()
                && Settings.canDrawOverlays(context);
    }

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved); ui = new MeetingLegacyUi(this);
        captureId = saved == null ? getIntent().getStringExtra(ScreenCaptureStore.EXTRA_CAPTURE_ID)
                : saved.getString(ScreenCaptureStore.EXTRA_CAPTURE_ID);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(MeetingLegacyUi.BACKGROUND); getWindow().setNavigationBarColor(MeetingLegacyUi.BACKGROUND);
        LinearLayout root = ui.column(); root.setBackgroundColor(MeetingLegacyUi.BACKGROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            root.setPadding(bars.left, bars.top, bars.right, bars.bottom); return insets;
        });
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true);
        LinearLayout content = ui.column(); content.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(26));
        scroll.addView(content); root.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        ui.add(content, ui.text("taku  /  LIVE TRY-ON", 12, MeetingLegacyUi.MUTED, true)); ui.space(content, 24);
        ui.add(content, ui.text("See it.\nTry it on.", 33, MeetingLegacyUi.INK, true)); ui.space(content, 15);
        ui.add(content, ui.text("While watching a TikTok LIVE, tap Try on this screen at the bottom left. Select the clothing or hat, then confirm to try it on with your front camera.", 16, MeetingLegacyUi.MUTED, false));
        ui.space(content, 23);
        LinearLayout model = ui.card();
        ui.add(model, ui.text("TikTok try-on model", 17, MeetingLegacyUi.INK, true)); ui.space(model, 8);
        modelSummary = ui.text("", 14, MeetingLegacyUi.MUTED, false); ui.add(model, modelSummary); ui.space(model, 12);
        Button modelSettings = ui.button("Try-on model", false);
        modelSettings.setOnClickListener(view -> startActivity(new Intent(this, ShoppingModelSettingsActivity.class)));
        ui.add(model, modelSettings); ui.add(content, model); ui.space(content, 18);
        LinearLayout card = ui.card();
        ui.add(card, ui.text("01   Capture the current screen", 17, MeetingLegacyUi.INK, true)); ui.space(card, 8);
        ui.add(card, ui.text("Enable Taku Manual Try-On in system accessibility settings. It captures one image only when you tap the shortcut. It does not monitor page content or send proactive reminders.", 14, MeetingLegacyUi.MUTED, false));
        ui.space(card, 18); ui.add(card, ui.text("02   Select, then try on", 17, MeetingLegacyUi.INK, true)); ui.space(card, 8);
        ui.add(card, ui.text("Confirming your selection opens the front camera and sends your video and reference image to the try-on service. Opening the shortcut or cancelling the selection will not start cloud try-on.", 14, MeetingLegacyUi.MUTED, false));
        ui.space(card, 18); ui.add(card, ui.text("03   Keep watching with a floating window", 17, MeetingLegacyUi.INK, true)); ui.space(card, 8);
        ui.add(card, ui.text("Allow display over other apps, camera, and notifications. Move, minimize, enlarge, or close the window. Each session lasts up to 60 seconds. The timer keeps running when minimized; you can stop from the notification.", 14, MeetingLegacyUi.MUTED, false));
        ui.add(content, card); ui.space(content, 18);
        if (BuildConfig.MOCK) { ui.add(content, ui.text("Demo build: screen capture and camera work, but no model is connected. There are no try-on effects or cloud charges.", 13, Color.rgb(157, 83, 40), true)); ui.space(content, 10); }
        status = ui.text("", 13, MeetingLegacyUi.MUTED, false); status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE); ui.add(content, status);
        ui.space(content, 16);
        enable = ui.button("Enable screen try-on", true); enable.setContentDescription("Enable screen try-on");
        enable.setOnClickListener(view -> { pending = true; continueEnable(); }); ui.add(content, enable);
        ui.space(content, 10);
        Button tikTok = ui.button("Open TikTok", false); tikTok.setOnClickListener(view -> openTikTok()); ui.add(content, tikTok);
        ui.space(content, 10);
        Button connection = ui.button("Connection settings", false); connection.setOnClickListener(view -> startActivity(new Intent(this, MainActivity.class))); ui.add(content, connection);
        ui.space(content, 10);
        Button diagnostic = ui.button("Last connection report", false);
        diagnostic.setOnClickListener(view -> showConnectionDiagnostic(diagnostic)); ui.add(content, diagnostic);
        ui.space(content, 10);
        Button automatic = ui.button("Try-on reminder settings", false);
        automatic.setOnClickListener(view -> startActivity(new Intent(this, ShoppingObservationSettingsActivity.class)));
        ui.add(content, automatic); ui.space(content, 10);
        Button disable = ui.button("Hide screen try-on shortcut", false); disable.setOnClickListener(view -> {
            pending = false; ManualTryOnCaptureService.setEntryEnabled(this, false); render();
            Toast.makeText(this, "Screen try-on shortcut disabled", Toast.LENGTH_SHORT).show();
        }); ui.add(content, disable);
        setContentView(root);
        android.view.WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) bars.setSystemBarsAppearance(24, 24);
        render();
    }

    /** Reading a previous attempt never opens the camera, binds the FGS, or contacts fal. */
    private void showConnectionDiagnostic(Button button) {
        button.setEnabled(false);
        Context application = getApplicationContext();
        Thread reader = new Thread(() -> {
            JSONObject report = MeetingLegacyCallTryOnService.diagnostic(application);
            main.post(() -> {
                if (destroyed || isFinishing()) return;
                button.setEnabled(true);
                AlertDialog.Builder dialog = new AlertDialog.Builder(this).setTitle("Last connection report")
                        .setPositiveButton("Close", null);
                if (!report.optBoolean("exists", false)) {
                    dialog.setMessage("No connection report yet. After you start a try-on, its connection stages and any failure reason will appear here.");
                } else {
                    JSONObject rtc = report.optJSONObject("rtc");
                    if (rtc == null) rtc = new JSONObject();
                    String code = report.optString("failureCode", "unknown_failure");
                    boolean ended = "stopped".equals(report.optString("state")) && ("none".equals(code)
                            || MeetingLegacyCallTryOnFailures.normalCloudEnd(code) || "duration_complete".equals(code) || "session_wall_limit".equals(code));
                    String message = ended ? "The last try-on ended normally." : "none".equals(code) ? "No connection failure recorded." : code.startsWith("token_") || "missing_key".equals(code)
                            ? MeetingLegacyCallTryOnFailures.token(code, report.optInt("tokenHttpStatus", 0)) : MeetingLegacyCallTryOnFailures.cloud(code);
                    long capturedAt = report.optLong("capturedAtMs", 0);
                    String captured = capturedAt > 0 ? android.text.format.DateFormat.format("yyyy-MM-dd HH:mm:ss", capturedAt).toString() : "Not recorded";
                    dialog.setMessage(message + "\n\nRecorded at: " + captured
                            + "\nReport complete: " + (report.optBoolean("terminal", false) ? "Yes" : "Not yet")
                            + "\nLast stage: " + diagnosticStage(report.optString("stage", "unknown"))
                            + "\nError code: " + code
                            + "\nAuth HTTP: " + diagnosticValue(report, "tokenHttpStatus")
                            + "\nConnection route: " + diagnosticValue(rtc, "connectionRoute")
                            + "\nTransport stage: " + diagnosticValue(rtc, "transportStage")
                            + "\nProxy CONNECT: " + diagnosticValue(rtc, "proxyConnectStatus")
                            + "\nSignaling HTTP: " + diagnosticValue(rtc, "handshakeHttpStatus")
                            + "\nSignaling close code: " + diagnosticValue(rtc, "websocketCloseCode")
                            + "\nException type: " + diagnosticValue(rtc, "exceptionKind")
                            + "\nInitial config sent: " + diagnosticValue(rtc, "initialSignalSent")
                            + "\nPrompt acknowledged: " + diagnosticValue(rtc, "initialPromptAck")
                            + "\nReference image acknowledged: " + diagnosticValue(rtc, "initialImageAck")
                            + "\nOutbound codec: " + diagnosticValue(rtc, "outboundCodec")
                            + "\nMedia connection: " + diagnosticValue(rtc, "connectionState")
                            + "\nICE state: " + diagnosticValue(rtc, "iceConnectionState")
                            + "\nCamera input frames: " + diagnosticValue(report, "inputs")
                            + "\nRemote received packets: " + diagnosticValue(rtc, "remotePacketsReceived")
                            + "\nCloud returned frames: " + diagnosticValue(rtc, "remoteFrames")
                            + "\nLocally received frames: " + diagnosticValue(report, "outputs")
                            + "\nRestore confirmed: " + diagnosticValue(report, "restoreConfirmed"));
                    dialog.setNeutralButton("Copy report", (value, which) -> {
                        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
                        if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("Taku connection report", report.toString()));
                        Toast.makeText(this, "Sanitized connection report copied", Toast.LENGTH_SHORT).show();
                    });
                }
                dialog.show();
            });
        }, "tryon-diagnostic-reader");
        reader.setDaemon(true); reader.start();
    }

    private static String diagnosticValue(JSONObject object, String key) {
        return object.has(key) && !object.isNull(key) ? String.valueOf(object.opt(key)) : "Not recorded";
    }

    private static String diagnosticStage(String value) {
        switch (value) {
            case "source_wait": return "Waiting for camera frames";
            case "source_ready": return "Camera frames received";
            case "token_pending": return "Requesting cloud access";
            case "token_ready": return "Cloud access granted";
            case "rtc_connecting": case "opening": return "Connecting signaling";
            case "signaling_connected": return "Signaling connected";
            case "peer_creating": return "Preparing media channel";
            case "offer_sent": return "Video offer sent";
            case "answer_received": return "Video answer received";
            case "media_connected": return "Media channel connected";
            case "generation_started": return "Cloud processing started";
            case "video_live": return "Try-on video received";
            default: return "Not recorded";
        }
    }

    private void render() {
        if (status == null || destroyed) return;
        MeetingLegacyRealtimeCallConfiguration configuration = MeetingLegacyRealtimeCallConfiguration.loadShopping(this);
        modelSummary.setText(configuration.englishLabel() + (BuildConfig.MOCK ? " · Demo build"
                : configuration.hasKey(this) ? " · Key configured" : " · Key not configured"));
        boolean ready = permissionsReady(this);
        status.setText(ready ? ManualTryOnCaptureService.entryEnabled(this)
                ? "The bottom-left shortcut is on. Return to the LIVE and tap it to capture the item you want to try on." : "Permissions are ready. Enable the screen try-on shortcut below."
                : "Complete system permissions first. Reference captures are held temporarily in local memory. Hat try-on quality depends on the model.");
        enable.setText(captureId == null ? "Enable screen try-on" : "Continue with capture");
    }

    private void continueEnable() {
        if (!pending || destroyed || !resumed) return;
        ArrayList<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) missing.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!missing.isEmpty()) { requestPermissions(missing.toArray(new String[0]), REQUEST); return; }
        if (!getSystemService(NotificationManager.class).areNotificationsEnabled()) {
            openSetting("notifications", new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())); return;
        }
        if (!Settings.canDrawOverlays(this)) {
            openSetting("overlay", new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))); return;
        }
        if (captureId == null && !ManualTryOnCaptureService.connected()) {
            Intent details = new Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                    .putExtra(Intent.EXTRA_COMPONENT_NAME, new ComponentName(this, ManualTryOnCaptureService.class));
            if (details.resolveActivity(getPackageManager()) == null) details = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            openSetting("accessibility", details); return;
        }
        pending = false;
        if (captureId == null) ManualTryOnCaptureService.setEntryEnabled(this, true);
        if (captureId != null) {
            if (!ScreenCaptureStore.contains(captureId)) { captureId = null; status.setText("The capture has expired. Return to the LIVE and capture again."); return; }
            try { startActivity(new Intent(this, ScreenTryOnActivity.class).putExtra(ScreenCaptureStore.EXTRA_CAPTURE_ID, captureId));
                forwarded = true; captureId = null; finish(); }
            catch (RuntimeException failure) { status.setText("Could not open the crop. Return and try again."); }
        } else {
            render(); Toast.makeText(this, "Enabled. Return to TikTok and tap the bottom-left try-on shortcut.", Toast.LENGTH_LONG).show();
        }
    }

    private void openSetting(String name, Intent intent) {
        waitingSetting = name; pending = false;
        try { startActivity(intent); }
        catch (RuntimeException failure) { waitingSetting = null; status.setText("Allow access in system settings, then return and try again."); }
    }

    @Override protected void onResume() {
        super.onResume(); resumed = true; render();
        if (waitingSetting != null) {
            String waited = waitingSetting; waitingSetting = null;
            if ("accessibility".equals(waited)) { connectUntil = SystemClock.elapsedRealtime() + 2500; main.post(waitForCapture); }
            else if ("overlay".equals(waited) && Settings.canDrawOverlays(this)
                    || "notifications".equals(waited) && getSystemService(NotificationManager.class).areNotificationsEnabled()) {
                pending = true; continueEnable();
            }
        }
    }
    private final Runnable waitForCapture = new Runnable() {
        @Override public void run() {
            if (!resumed || destroyed) return;
            if (ManualTryOnCaptureService.connected()) { pending = true; continueEnable(); }
            else if (SystemClock.elapsedRealtime() < connectUntil) main.postDelayed(this, 100);
            else render();
        }
    };
    @Override protected void onPause() { resumed = false; main.removeCallbacks(waitForCapture); super.onPause(); }
    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != REQUEST) return;
        for (int grant : grants) if (grant != PackageManager.PERMISSION_GRANTED) { pending = false; render(); return; }
        if (grants.length == 0) { pending = false; return; }
        continueEnable();
    }
    private void openTikTok() {
        for (String pkg : new String[]{"com.zhiliaoapp.musically", "com.ss.android.ugc.trill"}) {
            Intent intent = getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent != null) { startActivity(intent); return; }
        }
        Toast.makeText(this, "TikTok is not installed on this device", Toast.LENGTH_SHORT).show();
    }
    @Override protected void onSaveInstanceState(Bundle saved) {
        saved.putString(ScreenCaptureStore.EXTRA_CAPTURE_ID, captureId); super.onSaveInstanceState(saved);
    }
    @Override protected void onDestroy() {
        destroyed = true; main.removeCallbacksAndMessages(null);
        if (!forwarded && !isChangingConfigurations()) ScreenCaptureStore.discard(captureId);
        super.onDestroy();
    }
}
