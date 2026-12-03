// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.taku.tryon.BuildConfig;
import org.taku.tryon.MainActivity;
import org.taku.tryon.data.FalKeyStore;
import org.taku.tryon.ui.MeetingLegacyUi;

/** User controls for the background call session. Leaving this screen only unbinds the UI. */
public final class CallTryOnActivity extends Activity {
    private static final int PICK_REFERENCE = 7301, PERMISSIONS = 7302;
    private static final int PAPER = Color.rgb(250, 248, 245), INK = Color.rgb(29, 29, 28);
    private static final int MUTED = Color.rgb(117, 114, 109), LINE = Color.rgb(231, 227, 221);
    private static final int ORANGE = Color.rgb(255, 83, 0);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService imageWorker = Executors.newSingleThreadExecutor();
    private final Runnable changed = this::render;
    private MeetingLegacyUi ui;
    private EditText prompt;
    private Button start, apply, stop, pick, clear, returnCall;
    private TextView status, stateBadge, referenceNote, counts, sceneNote, fixedModel;
    private RealtimeEffectSelector sceneSelector;
    private RealtimeProviderSelector providerSelector;
    private LinearLayout examples;
    private RealtimeEffectPreset preset = RealtimeEffectPreset.OUTFIT;
    private boolean zoomCharacter;
    private String callTarget = "com.whatsapp";
    private MeetingLegacyRealtimeCallConfiguration zoomRunConfiguration;
    private ImageView thumbnail;
    private MeetingLegacyCallTryOnService.LocalBinder service;
    private MeetingLegacyRealtimeImage reference;
    private boolean visible, destroyed, bound, imageBusy, pendingStart;
    private long imageEpoch;
    private String localMessage;
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = (MeetingLegacyCallTryOnService.LocalBinder) binder;
            service.addListener(changed);
        }
        @Override public void onServiceDisconnected(ComponentName name) { service = null; render(); }
    };
    @Override public void onCreate(Bundle state) {
        super.onCreate(state); ui = new MeetingLegacyUi(this);
        String mode = getIntent().getStringExtra(RealtimeCallEntry.EXTRA_MODE);
        zoomCharacter = RealtimeCallEntry.zoomCharacter(mode);
        callTarget = RealtimeCallEntry.target(mode);
        preset = RealtimeCallEntry.preset(mode);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(PAPER); getWindow().setNavigationBarColor(PAPER);
        buildScreen();
        WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) bars.setSystemBarsAppearance(WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        render();
    }
    @Override protected void onStart() {
        super.onStart(); visible = true;
        bound = bindService(new Intent(this, MeetingLegacyCallTryOnService.class), connection, BIND_AUTO_CREATE);
        render();
    }
    @Override protected void onStop() {
        visible = false; pendingStart = false;
        if (service != null) service.removeListener(changed);
        if (bound) { unbindService(connection); bound = false; }
        service = null;
        // The user-started foreground service continues; only the explicit Stop button ends it.
        super.onStop();
    }
    @Override protected void onDestroy() {
        destroyed = true; imageEpoch++; imageWorker.shutdownNow();
        thumbnail.setImageDrawable(null);
        if (reference != null) reference.close();
        super.onDestroy();
    }
    private void buildScreen() {
        LinearLayout screen = ui.column(); screen.setBackgroundColor(PAPER);
        screen.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            screen.setPadding(safe.left, safe.top, safe.right, safe.bottom); return insets;
        });
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true); scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content = ui.column(); content.setPadding(ui.dp(22), ui.dp(16), ui.dp(22), ui.dp(20));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        screen.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout header = ui.row();
        header.addView(ui.text("taku  /  CAMERA", 12, MUTED, true), new LinearLayout.LayoutParams(0, -2, 1));
        Button settings = button("Connection settings", false); settings.setTextSize(12);
        settings.setOnClickListener(view -> startActivity(new Intent(this, MainActivity.class)));
        header.addView(settings, new LinearLayout.LayoutParams(-2, ui.dp(42))); ui.add(content, header);
        ui.space(content, 22); ui.add(content, ui.text(zoomCharacter ? "Character in Zoom" : "Live call effects", 29, INK, true));
        ui.space(content, 9); ui.add(content, ui.text(zoomCharacter
                ? "Choose a character for your camera in the official Zoom app."
                : "Choose an effect for your video call.", 15, MUTED, false));
        ui.space(content, 25);
        providerSelector = new RealtimeProviderSelector(this, ui, null);
        providerSelector.setVisibility(zoomCharacter ? View.GONE : View.VISIBLE);
        ui.add(content, providerSelector);
        if (zoomCharacter) {
            fixedModel = ui.text("", 14, INK, true); ui.add(content, fixedModel);
            ui.space(content, 8); ui.add(content, ui.text("Uses your saved fal key with Lucy 2.6. Other model selections stay unchanged.", 12, MUTED, false));
        }
        ui.space(content, 18);
        LinearLayout outfit = card();
        ui.add(outfit, ui.text(zoomCharacter ? "Your character" : "Choose an effect", 19, INK, true)); ui.space(outfit, 12);
        sceneSelector = new RealtimeEffectSelector(this, ui, this::selectPreset);
        sceneSelector.setVisibility(zoomCharacter ? View.GONE : View.VISIBLE);
        ui.add(outfit, sceneSelector); ui.space(outfit, 12);
        sceneNote = ui.text("", 12, MUTED, false); ui.add(outfit, sceneNote); ui.space(outfit, 12);
        prompt = new EditText(this); prompt.setTextSize(15); prompt.setTextColor(INK); prompt.setHintTextColor(MUTED);
        prompt.setHint("For example: a navy sports jacket"); prompt.setMinLines(2); prompt.setMaxLines(4);
        prompt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        prompt.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1200)});
        prompt.setGravity(Gravity.TOP); prompt.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        prompt.setBackground(ui.rounded(PAPER, 0, 13)); prompt.setSaveEnabled(false);
        prompt.setContentDescription("Effect description"); ui.add(outfit, prompt); ui.space(outfit, 10);
        examples = ui.column(); ui.add(outfit, examples); ui.space(outfit, 12);
        thumbnail = new ImageView(this); thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
        thumbnail.setContentDescription("Reference image"); thumbnail.setBackground(ui.rounded(PAPER, LINE, 12));
        thumbnail.setVisibility(View.GONE); outfit.addView(thumbnail, new LinearLayout.LayoutParams(-1, ui.dp(165)));
        ui.space(outfit, 10);
        LinearLayout row = ui.row(); pick = button("Choose reference image", false);
        pick.setOnClickListener(view -> chooseReference()); row.addView(pick, new LinearLayout.LayoutParams(0, ui.dp(48), 1));
        clear = button("Remove", false); clear.setOnClickListener(view -> clearReference());
        row.addView(clear, new LinearLayout.LayoutParams(ui.dp(70), ui.dp(48))); ui.add(outfit, row);
        ui.space(outfit, 8); referenceNote = ui.text(zoomCharacter ? "Choose a character image · JPG / PNG / WebP, up to 8 MB"
                : "Optional reference · JPG / PNG / WebP, up to 8 MB", 11, MUTED, false);
        ui.add(outfit, referenceNote); ui.add(content, outfit);
        ui.space(content, 16);
        LinearLayout session = card();
        stateBadge = ui.text("Effects off", 14, ORANGE, true); ui.add(session, stateBadge); ui.space(session, 12);
        status = ui.text("", 15, INK, false); status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE); ui.add(session, status);
        ui.space(session, 12); counts = ui.text("", 12, MUTED, false); ui.add(session, counts); ui.add(content, session);
        ui.space(content, 20);
        ui.add(content, ui.text(zoomCharacter
                ? "1  In Zoom, join your meeting and turn on video.\n2  Return here, choose your character and tap Start character.\n3  Tap Return to Zoom within 25 seconds.\n4  Tap Stop here or in the notification to restore your camera."
                : "1  Open a video preview or join a video call.\n2  Start the effect here, then return to the camera within 25 seconds.\n3  Lucy supports live prompt updates; stop XMax before changing its effect.\n4  Stop here or in the notification to restore your camera.", 14, MUTED, false));
        if (zoomCharacter) {
            ui.space(content, 12); ui.add(content, ui.text("Requires the TakuOS system camera bridge. On a phone without it, a Taku preview cannot appear in Zoom. This screen does not create or join meetings.", 12, MUTED, false));
        }
        ui.space(content, 12); ui.add(content, ui.text("Up to 60 seconds per session. The cloud stays disconnected while waiting for the camera. After connection, camera video and your reference are sent to the selected model, billed by usage.", 12, MUTED, false));
        if (BuildConfig.MOCK) { ui.space(content, 12); ui.add(content, ui.text("Demo build. No camera bridge or cloud connection, and no cloud charges.", 13, ORANGE, true)); }
        LinearLayout dock = ui.column(); dock.setPadding(ui.dp(22), ui.dp(12), ui.dp(22), ui.dp(16));
        start = button(zoomCharacter ? "Start character" : "Start call effects", true); start.setOnClickListener(view -> startPressed());
        apply = button("Apply effect", true); apply.setOnClickListener(view -> applyPressed());
        stop = button("Stop effects", false); stop.setOnClickListener(view -> {
            localMessage = null;
            if (service != null) service.stop();
            else startService(new Intent(this, MeetingLegacyCallTryOnService.class).setAction(MeetingLegacyCallTryOnService.ACTION_STOP));
            render();
        });
        returnCall = button("Return to " + RealtimeCallTargets.label(callTarget), true);
        returnCall.setContentDescription("Return to your existing " + RealtimeCallTargets.label(callTarget) + " video call");
        returnCall.setOnClickListener(view -> returnToCall());
        dock.addView(start, new LinearLayout.LayoutParams(-1, ui.dp(54)));
        dock.addView(apply, new LinearLayout.LayoutParams(-1, ui.dp(54)));
        dock.addView(returnCall, new LinearLayout.LayoutParams(-1, ui.dp(54)));
        LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(-1, ui.dp(54));
        stopParams.topMargin = ui.dp(8);
        dock.addView(stop, stopParams);
        screen.addView(dock, new LinearLayout.LayoutParams(-1, -2));
        configurePreset(); setContentView(screen); screen.requestApplyInsets();
    }
    private LinearLayout card() {
        LinearLayout result = ui.column(); result.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(18));
        result.setBackground(ui.rounded(Color.WHITE, LINE, 22)); return result;
    }
    private Button button(String label, boolean primary) {
        Button result = ui.button(label, primary); result.setTextColor(primary ? Color.WHITE : INK);
        result.setBackground(ui.rounded(primary ? INK : Color.rgb(239, 235, 229), 0, primary ? 27 : 13)); return result;
    }
    private void render() {
        if (destroyed || status == null) return;
        MeetingLegacyCallTryOnService.Snapshot value = service == null ? MeetingLegacyCallTryOnService.snapshot() : service.snapshot();
        if (fixedModel != null) {
            MeetingLegacyRealtimeCallConfiguration owned = service == null ? null : service.configuration();
            String activeModel = owned != null && owned.provider == MeetingLegacyRealtimeCallConfiguration.Provider.LUCY
                    && service.falProfile() == MeetingLegacyFalRealtimeProfile.CHARACTER_26 ? "Lucy 2.6" : owned == null ? "" : owned.englishLabel();
            fixedModel.setText(value.active && owned != null ? "Session model: " + activeModel : "Lucy 2.6 · Character");
        }
        boolean foreignPreview = zoomCharacter && (value.active && value.previewSession || MeetingLegacyCallTryOnService.shoppingActive()
                || MeetingLegacyCallTryOnService.shoppingStartingOrStopping() || service != null && service.localPreviewSession());
        boolean waitingForCamera = value.active && !foreignPreview && "waiting_camera".equals(value.state);
        String explanation = foreignPreview ? "Close the current Taku preview or try-on first. It cannot be transferred to Zoom from this screen."
                : waitingForCamera ? "Return to your existing " + RealtimeCallTargets.label(callTarget)
                + " video call within 25 seconds and keep its camera on. Processing waits for call camera video." : value.detail;
        if (value.active && value.updateDetail != null && !value.updateDetail.isEmpty()) explanation = value.updateDetail;
        status.setText(localMessage == null ? explanation : localMessage + (value.active && value.updateDetail != null && !value.updateDetail.isEmpty() ? "\n" + value.updateDetail : ""));
        String label = "waiting_camera".equals(value.state) ? "Waiting for call camera" : "starting".equals(value.state) ? "Preparing" :
                "authorizing".equals(value.state) || "connecting".equals(value.state) ? "Connecting" :
                "running".equals(value.state) ? (value.updatePending ? "Waiting for effect confirmation" : "Live effects active") : "stopping".equals(value.state) ? "Stopping" :
                "failed".equals(value.state) ? "Stopped · Check details" : "mock".equals(value.state) ? "Demo build" : "Effects off";
        stateBadge.setText(label);
        counts.setText(zoomCharacter ? value.active
                ? ("waiting_camera".equals(value.state) || "starting".equals(value.state)
                        ? "Return to Zoom within " + value.remainingSeconds + "s" : value.remainingSeconds + "s remaining")
                : "Choose a character. Start when your Zoom video is on."
                : value.active ? (("waiting_camera".equals(value.state) || "starting".equals(value.state) ? "Camera wait: " : "Remaining: ") + value.remainingSeconds + "s · Returned " + value.returnedFrames + " frames") :
                "Stopping does not reconnect automatically. Start again when ready.");
        boolean editable = canEdit(value);
        boolean xmax = !zoomCharacter && MeetingLegacyRealtimeCallConfiguration.load(this).provider == MeetingLegacyRealtimeCallConfiguration.Provider.XMAX;
        providerSelector.setEnabled(editable && !value.active);
        sceneSelector.setEnabled(editable);
        enableExamples(examples, editable);
        ui.enable(start, editable && !value.active); ui.enable(pick, editable && !value.active); ui.enable(clear, editable && reference != null);
        referenceNote.setText(value.active ? zoomCharacter ? "Stop the current session before changing your character." : xmax ? "Stop XMax before changing the description or reference image." : "Stop before replacing a reference. During a Lucy session, change the prompt or remove the reference, then tap Apply effect." :
                (reference == null ? referenceHint() : "Reference ready on this device. It is sent only when you start. " + referenceHint()) + " JPG / PNG / WebP, up to 8 MB.");
        prompt.setEnabled(editable); start.setVisibility(value.active ? View.GONE : View.VISIBLE);
        apply.setVisibility(!zoomCharacter && !xmax && value.active && "running".equals(value.state) ? View.VISIBLE : View.GONE);
        apply.setText(value.updatePending ? "Waiting for confirmation…" : "Apply effect");
        ui.enable(apply, editable && value.active && service != null && "running".equals(value.state));
        returnCall.setVisibility(waitingForCamera ? View.VISIBLE : View.GONE);
        ui.enable(returnCall, visible && waitingForCamera);
        stop.setVisibility(value.active ? View.VISIBLE : View.GONE); ui.enable(stop, !"stopping".equals(value.state));
        clear.setVisibility(reference == null ? View.GONE : View.VISIBLE);
    }

    private boolean canEdit(MeetingLegacyCallTryOnService.Snapshot value) {
        if (zoomCharacter && (service == null || value.active
                || service.localPreviewSession() || MeetingLegacyCallTryOnService.shoppingActive()
                || MeetingLegacyCallTryOnService.shoppingStartingOrStopping())) return false;
        return visible && !pendingStart && !imageBusy && !value.updatePending &&
                (!value.active || "running".equals(value.state) &&
                        MeetingLegacyRealtimeCallConfiguration.load(this).provider == MeetingLegacyRealtimeCallConfiguration.Provider.LUCY);
    }
    private void selectPreset(RealtimeEffectPreset value) {
        if (zoomCharacter) return; // The explicit Zoom character entry never routes to outfit try-on.
        if (!canEdit(MeetingLegacyCallTryOnService.snapshot()) || value == preset) return;
        preset = value; imageEpoch++;
        thumbnail.setImageDrawable(null); thumbnail.setVisibility(View.GONE);
        if (reference != null) reference.close(); reference = null; prompt.setText("");
        configurePreset(); localMessage = "Selected " + preset.label + ". Previous description and reference cleared. Start or apply to send."; render();
    }
    private void configurePreset() {
        sceneSelector.setSelected(preset);
        sceneNote.setText(zoomCharacter ? "Replace your appearance with a character while following your movement and expression. Results depend on the model." : preset.description);
        prompt.setHint(zoomCharacter ? "Optional details for your character" : preset.hint);
        referenceNote.setText(referenceHint() + " JPG / PNG / WebP, up to 8 MB.");
        examples.removeAllViews(); LinearLayout row = ui.row();
        if (zoomCharacter) return;
        for (RealtimeEffectPreset.Example example : preset.examples) {
            Button chip = button(example.label, false); chip.setTextSize(11);
            chip.setOnClickListener(view -> {
                if (!canEdit(MeetingLegacyCallTryOnService.snapshot())) return;
                prompt.setText(example.prompt); prompt.setSelection(prompt.length()); localMessage = null; render();
            });
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ui.dp(44), 1);
            if (row.getChildCount() > 0) params.leftMargin = ui.dp(6);
            row.addView(chip, params);
        }
        ui.add(examples, row);
    }
    private void enableExamples(LinearLayout parent, boolean enabled) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i); child.setEnabled(enabled);
            if (child instanceof LinearLayout) enableExamples((LinearLayout) child, enabled);
        }
        parent.setAlpha(enabled ? 1f : .45f);
    }
    private void applyPressed() {
        MeetingLegacyCallTryOnService.Snapshot value = service == null ? MeetingLegacyCallTryOnService.snapshot() : service.snapshot();
        if (!canEdit(value) || !value.active || !"running".equals(value.state) || service == null) return;
        String text = preset.buildPrompt(prompt.getText().toString(), reference != null);
        if (text.length() > 2000) { localMessage = "Keep the effect description within 1,200 characters."; render(); return; }
        boolean accepted = service.update(text, reference == null ? null : reference.dataUri);
        localMessage = accepted ? null : "Could not apply the effect. Check the session details before retrying.";
        render();
    }
    /** Navigation only: opening the existing app task never dials or starts/retries a paid session. */
    private void returnToCall() {
        if (!visible || !RealtimeCallTargets.allowed(callTarget)) return;
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(callTarget);
            if (launch == null || launch.getComponent() == null ||
                    !callTarget.equals(launch.getComponent().getPackageName())) {
                localMessage = RealtimeCallTargets.label(callTarget) + " is not installed. Install it and join a video call first.";
                render(); return;
            }
            launch.setAction(Intent.ACTION_MAIN);
            launch.addCategory(Intent.CATEGORY_LAUNCHER);
            launch.setData(null);
            launch.replaceExtras((Bundle) null);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            localMessage = null;
            startActivity(launch);
        } catch (RuntimeException failure) {
            localMessage = "Could not open " + RealtimeCallTargets.label(callTarget) + ". Return through Recents, or stop the effect here.";
            render();
        }
    }
    private void startPressed() {
        MeetingLegacyCallTryOnService.Snapshot value = MeetingLegacyCallTryOnService.snapshot();
        if (!canEdit(value) || value.active) return;
        if (zoomCharacter && reference == null) {
            localMessage = "Choose a character image before starting Lucy 2.6."; render(); return;
        }
        MeetingLegacyRealtimeCallConfiguration configuration = zoomCharacter ? RealtimeCallEntry.zoomConfiguration(this) : MeetingLegacyRealtimeCallConfiguration.load(this);
        if (!BuildConfig.MOCK && !configuration.hasKey(this)) {
            localMessage = "Save your " + (configuration.provider == MeetingLegacyRealtimeCallConfiguration.Provider.LUCY ? "fal" : "XMax")
                    + " key in Connection settings first."; render(); return;
        }
        if (prompt.getText().length() > 1200) { localMessage = "Keep the effect description within 1,200 characters."; render(); return; }
        zoomRunConfiguration = zoomCharacter ? configuration : null;
        pendingStart = true; localMessage = null; ensurePermissions();
    }
    private void ensurePermissions() {
        ArrayList<String> needed = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) needed.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!needed.isEmpty()) { requestPermissions(needed.toArray(new String[0]), PERMISSIONS); render(); return; }
        if (!getSystemService(NotificationManager.class).areNotificationsEnabled()) {
            pendingStart = false; localMessage = "Allow notifications in system settings so you can stop live effects at any time."; render();
            new AlertDialog.Builder(this).setMessage(localMessage).setNegativeButton("Cancel", null)
                    .setPositiveButton("Open settings", (dialog, which) -> startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()))).show(); return;
        }
        launch();
    }
    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != PERMISSIONS || destroyed || !pendingStart) return;
        if (!visible || grants.length == 0) { pendingStart = false; render(); return; }
        for (int result : grants) if (result != PackageManager.PERMISSION_GRANTED) {
            pendingStart = false; localMessage = "Required permissions were not granted. Cloud processing has not started."; render(); return;
        }
        ensurePermissions();
    }
    private void launch() {
        if (zoomCharacter) { prepareZoomCharacter(); return; }
        launchRequest(preset.buildPrompt(prompt.getText().toString(), reference != null), reference == null ? null : reference.dataUri);
    }
    private void prepareZoomCharacter() {
        final MeetingLegacyRealtimeImage selected = reference;
        if (!visible || destroyed || !pendingStart || selected == null || zoomRunConfiguration == null) {
            pendingStart = false; localMessage = "Choose a character image before starting Lucy 2.6."; render(); return;
        }
        final long epoch = ++imageEpoch;
        final String text = RealtimeCallEntry.zoomPrompt(prompt.getText().toString());
        imageBusy = true; localMessage = "Preparing your character…"; render();
        imageWorker.execute(() -> {
            String prepared = null;
            try { prepared = selected.lucyCharacterDataUri(); }
            catch (IOException | RuntimeException | OutOfMemoryError ignored) { }
            final String encoded = prepared;
            main.post(() -> {
                if (destroyed || epoch != imageEpoch) return;
                imageBusy = false;
                if (!visible || !pendingStart || reference != selected) { localMessage = null; render(); return; }
                if (encoded == null) {
                    pendingStart = false;
                    localMessage = "Could not prepare this character image for Lucy. Choose another image and try again."; render(); return;
                }
                launchRequest(text, encoded);
            });
        });
    }
    private void launchRequest(String text, String referenceDataUri) {
        String id = null;
        try {
            id = zoomCharacter ? CallTryOnRequest.putZoomCharacter(text, referenceDataUri,
                    zoomRunConfiguration.environment, SystemClock.elapsedRealtime())
                    : CallTryOnRequest.put(text, referenceDataUri, SystemClock.elapsedRealtime());
            startForegroundService(new Intent(this, MeetingLegacyCallTryOnService.class).setAction(MeetingLegacyCallTryOnService.ACTION_START).putExtra(MeetingLegacyCallTryOnService.REQUEST_ID, id));
            localMessage = "Starting…";
        } catch (RuntimeException failure) { CallTryOnRequest.discard(id); localMessage = "Could not start live effects. Keep this screen visible and try again."; }
        pendingStart = false; render();
        // Status callbacks from the service become the source of truth after the request handoff.
        main.postDelayed(() -> { if (!destroyed) { localMessage = null; render(); } }, 700);
    }
    private void chooseReference() {
        MeetingLegacyCallTryOnService.Snapshot value = MeetingLegacyCallTryOnService.snapshot();
        if (!canEdit(value) || value.active) return;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/jpeg", "image/png", "image/webp"})
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(picker, PICK_REFERENCE); }
        catch (RuntimeException failure) { localMessage = "No image picker is available on this device."; render(); }
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_REFERENCE || result != RESULT_OK || data == null || data.getData() == null || destroyed) return;
        Uri uri = data.getData(); long epoch = ++imageEpoch;
        imageBusy = true; localMessage = "Preparing your reference on this device…"; render();
        imageWorker.execute(() -> {
            MeetingLegacyRealtimeImage loaded = null; String error = null;
            try { loaded = MeetingLegacyRealtimeImage.read(getApplicationContext(), uri); }
            catch (IOException | RuntimeException | OutOfMemoryError failure) { error = "Could not read this reference. Choose a valid JPG, PNG, or WebP image under 8 MB."; }
            final MeetingLegacyRealtimeImage image = loaded; final String message = error;
            main.post(() -> {
                if (destroyed || epoch != imageEpoch) { if (image != null) image.close(); return; }
                imageBusy = false;
                if (image != null) {
                    thumbnail.setImageDrawable(null); if (reference != null) reference.close(); reference = image;
                    thumbnail.setImageBitmap(image.preview); thumbnail.setVisibility(View.VISIBLE);
                    referenceNote.setText("Reference ready on this device. Start or apply to send. " + referenceHint()); localMessage = "Reference ready. It has not been sent.";
                } else localMessage = message;
                render();
            });
        });
    }
    private void clearReference() {
        if (!canEdit(MeetingLegacyCallTryOnService.snapshot())) return;
        thumbnail.setImageDrawable(null); thumbnail.setVisibility(View.GONE);
        if (reference != null) reference.close(); reference = null;
        referenceNote.setText(referenceHint() + " JPG / PNG / WebP, up to 8 MB.");
        localMessage = "Reference removed locally. Start or apply to update the effect."; render();
    }
    private String referenceHint() {
        return zoomCharacter ? "Choose a clear image of the character you want to become." : preset.referenceHint;
    }
}
