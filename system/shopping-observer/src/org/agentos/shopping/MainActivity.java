// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.app.Activity;
import android.net.Uri;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Toast;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.agentos.ai.AiClient;
import org.agentos.design.TakuDialog;
import org.agentos.design.TakuListRow;

/** Explicit opt-in and connection setup; viewing this page never captures the screen. */
public final class MainActivity extends Activity {
    private static final String TRY_ON = "Choose Try on to locate the presenter’s current top and open your front-camera window. Your LIVE snapshot and camera video go to cloud AI, billed by usage for up to 60 seconds. Drag, expand or collapse the window. Close it to stop. XMax may retain the uploaded outfit reference after the session ends.";
    private static final String ACCESSIBILITY = "Enable Taku Live Try-On Observer in accessibility settings.";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService settingsWork = Executors.newSingleThreadExecutor();
    private ShoppingUi ui;
    private ReminderConnection connection;
    private TakuDialog consent;
    private boolean registering, started, appInstalled, aiAvailable;
    private String reminderState, displayedStatus, notificationState;
    private final Runnable refresh = new Runnable() {
        public void run() {
            if (!started) return;
            render();
            handler.postDelayed(this, 1000);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        ReferenceStore.purge(this);
        ui = new ShoppingUi(this);
        ui.observation.setOnClickListener(v -> save(Preferences.ENABLED, ui.observation.getChecked()));
        ui.classification.setOnClickListener(v -> recognition(ui.classification, Preferences.CLASSIFICATION,
            "Allow product recognition?",
            "When enabled, the current LIVE product title is sent to your authorized system text model to check whether the product is clothing. Model usage may incur charges. Results are cached for the same product. This sends no screenshots, chat or video and does not enable image recognition below. You can turn it off at any time."));
        ui.vision.setOnClickListener(v -> recognition(ui.vision, Preferences.VISION,
            "Allow occasional image recognition?",
            "If you stay in a LIVE room with no readable product title, one screenshot may be sent to your authorized image model before you tap Try on. This can happen even when a product card is visible. This does not record video. Model usage may incur charges. This setting is separate from text recognition and can be turned off at any time."));
        ui.accessibility.setOnClickListener(v -> accessibility());
        ui.reminders.setOnClickListener(v -> reminderSettings());
        ui.notifications.setOnClickListener(v -> notificationSettings());
        ui.ai.setOnClickListener(v -> aiSettings());
        setContentView(ui.page());
    }

    // A toggle row has already moved visually on a click. Never persist an opt-in before Allow.
    private void recognition(TakuListRow row, String key, String title, String disclosure) {
        if (!row.getChecked()) { save(key, false); return; }
        row.setChecked(false);
        if (consent != null) return;
        TakuDialog dialog = new TakuDialog(this);
        consent = dialog;
        View scroll = ui.scrollableDisclosure(disclosure);
        dialog.setContent(title, scroll == null ? disclosure : null, "Not now", "Allow", () -> {
            save(key, true);
            dialog.dismiss();
        }, false, scroll);
        dialog.setOnDismissListener(d -> { consent = null; if (started) render(); });
        dialog.show();
    }

    private void save(String key, boolean value) {
        try { Preferences.set(this, key, value); }
        catch (IllegalStateException failure) { toast("Could not save this setting. Please try again."); }
        render();
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        checkComponents();
        connection = new ReminderConnection(this, false, new ReminderConnection.Listener() {
            public void state(boolean allowed, String message) { if (started) render(); }
        });
        connection.connect();
        render();
        handler.postDelayed(refresh, 1000);
    }

    @Override protected void onStop() {
        started = false;
        handler.removeCallbacks(refresh);
        if (connection != null) connection.close();
        connection = null;
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (consent != null) consent.dismiss();
        settingsWork.shutdownNow();
        super.onDestroy();
    }

    private void checkComponents() {
        appInstalled = LiveTryOnHandoff.directAvailable(this);
        // Reading AI settings registers new callers. Do that only on a deliberate System AI tap.
        aiAvailable = getPackageManager().resolveContentProvider("org.agentos.ai", 0) != null;
        ui.ai.setValue(aiAvailable ? "Service available" : "Unavailable");
        ui.tryOnApp.setValue(appInstalled ? "Installed" : "Install or update");
        displayedStatus = null;
    }

    private void render() {
        boolean enabled = Preferences.enabled(this);
        setChecked(ui.observation, enabled);
        setChecked(ui.classification, Preferences.classification(this));
        setChecked(ui.vision, Preferences.vision(this));
        if (connection != null && !connection.stateCode.equals(reminderState)) {
            reminderState = connection.stateCode;
            ui.reminders.setValue(switch (reminderState) {
                case "ready" -> "Allowed";
                case "connecting" -> "Connecting…";
                case "quiet_hours" -> "Quiet hours";
                case "cooldown" -> "Cooling down";
                case "not_authorized" -> "Not allowed";
                case "notifications_disabled" -> "Notifications off";
                case "channel_disabled" -> "Channel off";
                default -> "Unavailable";
            });
        }
        boolean connected = ShoppingObserverService.connected();
        String notifications = ShoppingObserverService.progressNotifications(this);
        if (!notifications.equals(notificationState)) {
            notificationState = notifications;
            ui.notifications.setValue(switch (notifications) {
                case "ready" -> "Allowed";
                case "channel_disabled" -> "Channel off";
                default -> "Off";
            });
        }
        String status = !connected ? "Accessibility required" : !enabled ? "Reminders off"
            : !"ready".equals(notifications) ? "Notifications off"
            : !appInstalled ? "App required" : !aiAvailable ? "System AI unavailable"
            : ShoppingObserverService.status();
        if (status.equals(displayedStatus)) return;
        displayedStatus = status;
        ui.accessibility.setValue(connected ? "Enabled" : "Off");
        if (!connected) {
            ui.setCard(status, ACCESSIBILITY + " You decide whether to try on an outfit.", "Set up", false, this::accessibility);
        } else if (!enabled) {
            ui.setCard(status, "Turn on reminders to observe the current TikTok LIVE room and product card. This pauses when you leave or lock the screen.",
                "Turn on", false, () -> save(Preferences.ENABLED, true));
        } else if (!"ready".equals(notifications)) {
            ui.setCard(status, "Allow Live Try-On notifications so you can cancel or retry while watching LIVE.",
                "Set up", false, this::notificationSettings);
        } else if (!appInstalled || !aiAvailable) {
            ui.setCard(status, !appInstalled ? "Install the latest Live Try-On app, then check again."
                : "Check that the system AI service is installed, then try again.",
                "Check again", false, () -> { checkComponents(); render(); toast(displayedStatus); });
        } else {
            ui.setCard(status, TRY_ON, "Try on", true, this::tryOn);
        }
    }

    private void setChecked(TakuListRow row, boolean checked) {
        if (row.getChecked() != checked) row.setChecked(checked);
    }

    private void tryOn() {
        if (!ShoppingObserverService.connected()) { render(); toast(ACCESSIBILITY); return; }
        checkComponents();
        render();
        if (!Preferences.enabled(this) || !"ready".equals(notificationState) || !appInstalled || !aiAvailable) {
            toast(displayedStatus);
            return;
        }
        if (ShoppingObserverService.requestAfterSettings()) finish();
        else { render(); toast(ACCESSIBILITY); }
    }

    private void accessibility() {
        try { startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
        catch (RuntimeException unavailable) { toast(ACCESSIBILITY); }
    }

    private void notificationSettings() {
        Intent settings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        if ("channel_disabled".equals(ShoppingObserverService.progressNotifications(this))) {
            settings.setAction(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS);
            settings.putExtra(Settings.EXTRA_CHANNEL_ID, LiveFrameProgress.CHANNEL);
        }
        try { startActivity(settings); }
        catch (RuntimeException unavailable) { toast("Allow Live Try-On notifications in Android settings."); }
    }

    static Intent reminderSettingsIntent(String packageName, String stateCode) {
        if ("channel_disabled".equals(stateCode)) {
            return new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, LiveChoiceIsland.CHANNEL);
        }
        if ("notifications_disabled".equals(stateCode) || "notification_unavailable".equals(stateCode)) {
            return new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName);
        }
        return new Intent(Intent.ACTION_VIEW, Uri.parse("taku-agent://proactive-events?source=" + ReminderConnection.SOURCE));
    }

    private void reminderSettings() {
        String state = connection != null ? connection.stateCode : reminderState;
        Intent intent = reminderSettingsIntent(getPackageName(), state);
        try {
            startActivity(intent);
        } catch (RuntimeException unavailable) {
            boolean notificationRoute = Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS.equals(intent.getAction())
                || Settings.ACTION_APP_NOTIFICATION_SETTINGS.equals(intent.getAction());
            toast(notificationRoute
                ? "Allow Live Try-On notifications in Android settings."
                : "Install or update Taku Agent and the system Assistant.");
        }
    }

    private void aiSettings() {
        if (registering) return;
        registering = true;
        ui.ai.setEnabled(false);
        settingsWork.execute(() -> {
            boolean ready = false;
            try { new AiClient(getApplicationContext()).settings(); ready = true; }
            catch (Exception unavailable) { }
            boolean registered = ready;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                registering = false;
                ui.ai.setEnabled(true);
                if (!started) return;
                if (!registered) { toast("System AI is unavailable. Check that the system service is installed, then try again."); return; }
                try { new AiClient(this).openSettings(); }
                catch (RuntimeException unavailable) { toast("Allow Live Try-On Suggestions to use models in Taku AI settings."); }
            });
        });
    }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
}
