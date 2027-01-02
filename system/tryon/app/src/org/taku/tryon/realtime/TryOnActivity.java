// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import android.Manifest;
import org.taku.cosplay.api.CosplayContract;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.List;
import org.agentos.design.*;
import org.taku.tryon.contract.OutfitContract;
import org.taku.tryon.data.FalKeyStore;
import org.taku.tryon.ui.Ui;

import static org.agentos.design.TakuButtonHierarchy.*;
import static org.agentos.design.TakuListRowType.*;
import static org.taku.tryon.realtime.TryOnController.CHARACTER;
import static org.taku.tryon.realtime.TryOnController.OUTFIT;
import static org.taku.tryon.realtime.TryOnController.MEETING;

/** The visible start boundary. Editing, authorizing and selecting a model never start a session. */
public class TryOnActivity extends Activity {
    static final String OUTFIT_SETTINGS = "org.taku.tryon.action.OUTFIT_SETTINGS";
    private static final int PICK = 31, CAMERA = 32, NOTIFICATIONS = 33;
    private static final String BILLING = "Uses your front camera. Cloud charges may apply.";
    private final Handler main = new Handler(Looper.getMainLooper());
    private Ui ui;
    private ScrollView scroll;
    private TakuHeader header;
    private TryOnDialogs dialogs;
    private LinearLayout controls;
    private TextView outfit, character, meeting, detail, referenceTitle;
    private TakuButton alternative;
    private android.widget.ImageView suggested;
    private MeetingSuggestion suggestion;
    private MeetingConsent.Ticket confirmedSuggestion;
    private boolean resumed;
    private LinearLayout preferences;
    private boolean settingsOpen;
    private ReferenceTile tile;
    private TakuTextField prompt;
    private TakuButton change, primary;
    private TakuStatusIndicator indicator;
    private TakuListGroup models;
    private TakuListRow sourceRow, provider, region, key, matting, camera, overlay, notifications;
    private String mode = OUTFIT, reference = "";
    private long expires, referenceGeneration, revision = -1;
    private boolean expired, syncing, showRegion, pendingAction, takuSignedIn;
    private RealtimeCallConfiguration config;
    private CallTryOnService.Snapshot snapshot;
    private boolean busy;
    private long changes;
    private TryOnStep step;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            // Camera counters change with every frame. The editor only shows time and presentation.
            CallTryOnService.Snapshot next = CallTryOnService.snapshot();
            if (step == TryOnStep.ACTIVE && next.active && busy == CallTryOnService.busy()
                    && changes == TryOnController.changes() && expired == isExpired()) {
                boolean changed = snapshot.remainingSeconds != next.remainingSeconds
                        || !snapshot.detail.equals(next.detail) || !snapshot.presentation.equals(next.presentation);
                snapshot = next;
                if (changed) renderAction();
            } else if (stale()) {
                render();
            }
            main.postDelayed(this, 500);
        }
    };

    private boolean stale() {
        return changes != TryOnController.changes() || snapshot != CallTryOnService.snapshot()
                || busy != CallTryOnService.busy() || expired != isExpired();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        // A recreation must not redeem the same notification or start a second paid attempt.
        if (state == null && !allowResultIntent(getIntent())) { finish(); return; }
        pendingAction = state == null;
        ui = new Ui(this);
        dialogs = new TryOnDialogs(this, ui, this::render);
        getWindow().setDecorFitsSystemWindows(false);
        LinearLayout root = ui.column();
        root.setBackgroundColor(ui.colors.backgroundsPrimary);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            v.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsets.CONSUMED;
        });
        header = new TakuHeader(this);
        suggestion = new MeetingSuggestion(this, this::render, this::toast);
        header.setTitle("Taku Try-On");
        header.setAction(false, TakuIcon.ARROW_LEFT, "Back", v -> finish());
        header.setAction(true, TakuIcon.SETTINGS, "Settings", v -> toggleSettings());
        ui.add(root, header, 0);

        scroll = new ScrollView(this);
        scroll.setId(android.R.id.list);
        scroll.setVerticalScrollBarEnabled(false);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout page = ui.column();
        page.setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(24));
        page.setFocusableInTouchMode(true);
        scroll.addView(page);
        buildEditor(page);
        preferences = ui.column();
        ui.add(page, preferences, 0);
        buildSettings(preferences);
        preferences.setVisibility(View.GONE);
        setContentView(root);
        page.requestFocus();
        render();
    }

    private void buildEditor(LinearLayout page) {
        LinearLayout editor = ui.card();
        ui.add(page, editor, 0);
        LinearLayout tabs = ui.row();
        tabs.setBackground(TakuShapes.fill(this, ui.colors.fillsControlBackground, TakuRadius.FULL));
        int inset = ui.dp(4);
        tabs.setPadding(inset, inset, inset, inset);
        outfit = tab("Outfit", OUTFIT);
        character = tab("Character", CHARACTER);
        ui.flex(tabs, outfit, 0);
        ui.flex(tabs, character, 4);
        meeting = tab("Meeting", MEETING);
        ui.flex(tabs, meeting, 4);
        ui.add(editor, tabs, 0);

        LinearLayout imageHeader = ui.row();
        imageHeader.setPadding(inset, 0, 0, 0);
        imageHeader.setMinimumHeight(ui.dp(52));
        referenceTitle = ui.text("Reference image", TakuText.LABEL_16, ui.colors.labelsPrimary);
        ui.flex(imageHeader, referenceTitle, 0);
        change = ui.button("Change", TERTIARY, this::pick);
        change.setIcon(TakuIcon.PHOTOS);
        change.setSize(TakuButtonSize.COMPACT);
        imageHeader.addView(change);
        ui.add(editor, imageHeader, 0);
        tile = new ReferenceTile(this, ui, this::pick, this::render);
        int height = Math.min(ui.dp(248), Math.max(ui.dp(172), getResources().getDisplayMetrics().heightPixels / 4));
        editor.addView(tile, new LinearLayout.LayoutParams(-1, height));
        suggested = new android.widget.ImageView(this);
        suggested.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        suggested.setContentDescription("Suggested outfit. Review before trying it on.");
        editor.addView(suggested, new LinearLayout.LayoutParams(-1, height));
        prompt = new TakuTextField(this);
        prompt.editText.setFilters(new InputFilter[]{new InputFilter.LengthFilter(2000)});
        prompt.editText.setImeOptions(EditorInfo.IME_ACTION_DONE);
        prompt.editText.setContentDescription("Optional description");
        prompt.editText.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (syncing) return;
                Bundle edit = new Bundle();
                edit.putString("prompt", s.toString());
                Bundle saved = TryOnController.draft(TryOnActivity.this, edit);
                if (!saved.getBoolean("ok")) {
                    error(saved);
                    revision = -1;
                    main.post(TryOnActivity.this::render);
                    return;
                }
                // A local keystroke already updated the view. Only acknowledge that one change:
                // a concurrent Agent edit still needs a refresh before a start can be accepted.
                long current = TryOnController.changes();
                if (step == TryOnStep.RETRY) {
                    render();
                } else if (current == changes + 1 && saved.getLong("revision") == revision + 1) {
                    changes = current;
                    revision = saved.getLong("revision");
                }
            }
        });
        ui.add(editor, prompt, 12);
        indicator = new TakuStatusIndicator(this);
        indicator.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(editor, indicator, 16);
        detail = ui.text("", TakuText.BODY_14, ui.colors.labelsTertiary);
        ui.add(editor, detail, 4);
        android.content.res.Configuration screen = getResources().getConfiguration();
        boolean stack = screen.screenWidthDp < 360 || screen.fontScale > 1.15f;
        controls = stack ? ui.column() : ui.row();
        for (String operation : List.of("Minimize", "Expand", "Full screen")) {
            String id = operation.toLowerCase(java.util.Locale.ROOT).replace(" ", "");
            TakuButton button = ui.button(operation, SECONDARY, () -> result(TryOnController.presentation(id)));
            button.setSize(TakuButtonSize.COMPACT);
            int gap = controls.getChildCount() == 0 ? 0 : 8;
            if (stack) ui.add(controls, button, gap);
            else ui.flex(controls, button, gap);
        }
        ui.add(editor, controls, 12);
        alternative = ui.button("Change outfit", SECONDARY, this::anotherLook);
        ui.add(editor, alternative, 12);
        primary = ui.button("", PRIMARY, this::reviewOrAct);
        primary.setFilterTouchesWhenObscured(true);
        primary.setSize(TakuButtonSize.COMFORTABLE);
        ui.add(editor, primary, 12);
    }

    private TextView tab(String label, String value) {
        TextView tab = ui.text(label, TakuText.LABEL_16, ui.colors.labelsPrimary);
        tab.setGravity(Gravity.CENTER);
        tab.setFocusable(true);
        tab.setMinimumHeight(ui.dp(40));
        tab.setOnClickListener(v -> {
            if (value.equals(mode) || busy || suggestion.loading()) return;
            suggestion.close();
            Bundle change = new Bundle();
            change.putString("mode", value);
            if (MEETING.equals(value) || MEETING.equals(mode)) {
                change.putString("referenceUri", "");
                change.putString("prompt", "");
                change.putLong("referenceExpires", 0);
            }
            result(TryOnController.draft(this, change));
        });
        return tab;
    }

    private void select(TextView tab, boolean selected) {
        tab.setSelected(selected);
        tab.setEnabled(!busy);
        tab.setTextColor(selected ? ui.colors.labelsPrimary : ui.colors.labelsTertiary);
        int fill = TakuTheme.isDark(this) ? ui.colors.fillsControlBackground : ui.colors.backgroundsPrimary;
        tab.setBackground(selected ? TakuShapes.fill(this, fill, TakuRadius.FULL) : null);
    }

    private void buildSettings(LinearLayout page) {
        sourceRow = ui.item("Connection", NAV, () -> dialogs.chooseSource(mode));
        provider = ui.item("Model provider", NAV, () -> dialogs.choose(mode, false));
        region = ui.item("Provider region", NAV, () -> dialogs.choose(mode, true));
        key = ui.item("Own API key", NAV, () -> dialogs.key(config.providerId(), config.hasOwnKey(this)));
        matting = ui.item("fal matting key", NAV, () ->
                dialogs.key("matting", FalKeyStore.forMatting(this).hasKey()));
        models = ui.group(page, "Model & keys", sourceRow, provider, key, matting);

        TakuListRow language = ui.item("Assistant voice language", EXTERNAL, () ->
                launch(new Intent().setComponent(new ComponentName(CosplayContract.SPEECH_SETTINGS_PACKAGE,
                        CosplayContract.SPEECH_SETTINGS_ACTIVITY)), "Install Taku Audio to change the Assistant language."));
        ui.group(page, "Assistant", language);

        camera = ui.item("Camera access", NAV, () -> permission(Manifest.permission.CAMERA, CAMERA));
        overlay = ui.item("Display over other apps", NAV, this::openOverlay);
        notifications = ui.item("Notifications", NAV, () -> permission(Manifest.permission.POST_NOTIFICATIONS, NOTIFICATIONS));
        ui.group(page, "System", camera, overlay, notifications, ui.item("Video diagnostics", NAV, dialogs::diagnostics));
    }

    private void providerKey() {
        if (config.supportsTakuAccount() && config.source == RealtimeCallConfiguration.Source.TAKU && !takuSignedIn) {
            dialogs.connectChoice(mode);
        } else {
            dialogs.key(config.providerId(), config.hasOwnKey(this));
        }
    }

    private void toggleSettings() {
        settingsOpen = !settingsOpen;
        preferences.setVisibility(settingsOpen ? View.VISIBLE : View.GONE);
        if (settingsOpen) scroll.post(() -> jump(preferences)); else scroll.smoothScrollTo(0, 0);
    }

    private void jump(View target) {
        getWindow().getInsetsController().hide(WindowInsets.Type.ime());
        prompt.editText.clearFocus();
        scroll.smoothScrollTo(0, Math.max(0, target.getTop() - ui.dp(12)));
    }

    private void renderSettings(boolean cameraAllowed, boolean overlayAllowed, boolean hasKey) {
        boolean useTaku = config.effectiveSource(this) == RealtimeCallConfiguration.Source.TAKU;
        boolean takuXmax = config.provider == RealtimeCallConfiguration.Provider.XMAX && useTaku;
        boolean regional = !"lucy".equals(config.providerId()) && !takuXmax;
        if (regional != showRegion) {
            models.removeAllRows();
            models.addRow(sourceRow);
            models.addRow(provider);
            if (regional) models.addRow(region);
            models.addRow(key);
            models.addRow(matting);
            showRegion = regional;
        }
        String sourceLabel;
        if (!config.supportsTakuAccount()) {
            sourceLabel = "Own API key only";
        } else if (config.source == RealtimeCallConfiguration.Source.BYOK) {
            sourceLabel = "My own API key";
        } else if (takuSignedIn) {
            sourceLabel = "Taku account (Signed in)";
        } else if (!useTaku) {
            sourceLabel = "Own API key (Signed out)";
        } else {
            sourceLabel = "Taku account (Sign in)";
        }
        sourceRow.setValue(sourceLabel);
        provider.setValue(config.displayName());
        region.setValue("china".equals(config.environment) ? "China" : "Global");
        key.setValue(config.hasOwnKey(this) ? "Saved" : "Add key");
        matting.setValue(useTaku && takuSignedIn ? "Taku account" : (FalKeyStore.forMatting(this).hasKey() ? "Saved" : "Add key"));
        for (TakuListRow row : List.of(sourceRow, provider, region, key, matting)) row.setEnabled(!busy);
        camera.setValue(cameraAllowed ? "Allowed" : "Allow");
        overlay.setValue(overlayAllowed ? "Allowed" : "Allow");
        notifications.setValue(granted(Manifest.permission.POST_NOTIFICATIONS) ? "Allowed" : "Allow");
    }

    private boolean isExpired() { return expires > 0 && SystemClock.elapsedRealtime() >= expires; }

    private void syncDraft() {
        Bundle draft;
        String uri;
        long nextGeneration;
        synchronized (TryOnController.class) {
            draft = TryOnController.draft(this, null);
            uri = draft.getString("referenceUri", "");
            nextGeneration = TryOnController.referenceGeneration(Uri.parse(uri));
        }
        boolean updated = revision != draft.getLong("revision");
        if (!updated && referenceGeneration == nextGeneration && expired == isExpired()) return;
        String nextMode = draft.getString("mode", OUTFIT);
        String text = draft.getString("prompt", "");
        long nextExpiry = draft.getLong("referenceExpires");
        boolean reload = revision < 0 || !uri.equals(reference) || expires != nextExpiry
                || referenceGeneration != nextGeneration || expired != isExpired()
                || (!nextMode.equals(mode) && uri.isEmpty());
        if (reload || !text.contentEquals(prompt.editText.getText())) suggestion.close();
        reference = uri;
        referenceGeneration = nextGeneration;
        mode = nextMode;
        expires = nextExpiry;
        expired = isExpired();
        revision = draft.getLong("revision");
        syncing = true;
        if (!text.contentEquals(prompt.editText.getText())) prompt.editText.setText(text);
        prompt.editText.setHint(CHARACTER.equals(mode) ? "Describe the character (optional)" : "Describe the outfit (optional)");
        syncing = false;
        if (reload) tile.load(reference, referenceGeneration, CHARACTER.equals(mode), expired);
    }

    private void render() {
        if (isDestroyed() || isFinishing()) return;
        changes = TryOnController.changes();
        snapshot = CallTryOnService.snapshot();
        busy = CallTryOnService.busy();
        syncDraft();
        config = TryOnController.configuration(this, mode);
        takuSignedIn = TryOnDevkitClient.isSignedIn(this);
        boolean hasKey = config.hasKey(this);
        boolean cameraAllowed = granted(Manifest.permission.CAMERA);
        boolean overlayAllowed = TryOnController.overlayAllowed(this);
        boolean retry = "failed".equals(snapshot.state) && TryOnController.matchesPrevious(mode,
                reference, prompt.editText.getText().toString(), expires, referenceGeneration);
        step = TryOnStep.next(snapshot.active, busy, !reference.isEmpty(), tile.loading(), tile.ready(referenceGeneration),
                hasKey, cameraAllowed, overlayAllowed, retry);
        select(outfit, OUTFIT.equals(mode));
        select(character, CHARACTER.equals(mode));
        select(meeting, MEETING.equals(mode));
        change.setVisibility(reference.isEmpty() ? View.INVISIBLE : View.VISIBLE);
        change.setEnabled(!busy);
        tile.setEnabled(!busy);
        prompt.setEnabled(!busy);
        renderSettings(cameraAllowed, overlayAllowed, hasKey);
        renderAction();
        renderMeeting(hasKey, cameraAllowed, overlayAllowed);
    }

    private void renderMeeting(boolean hasKey, boolean cameraAllowed, boolean overlayAllowed) {
        boolean meetingMode = MEETING.equals(mode);
        boolean generating = suggestion.loading();
        boolean ready = suggestion.image() != null;
        boolean recommend = meetingMode && reference.isEmpty() && !busy;
        suggested.setImageBitmap(suggestion.image());
        suggested.setVisibility(ready ? View.VISIBLE : View.GONE);
        referenceTitle.setText(recommend ? (ready ? "Suggested outfit" : "Your meeting look") : "Reference image");
        tile.setVisibility(ready || recommend ? View.GONE : View.VISIBLE);
        tile.setEnabled(!busy && !generating);
        alternative.setVisibility(meetingMode && !busy && (ready || !reference.isEmpty()) ? View.VISIBLE : View.GONE);
        alternative.setText(ready ? "Change outfit" : "Suggest another look");
        change.setText(recommend && !ready ? "Use a photo" : "Change");
        change.setEnabled(!busy && !generating);
        if (recommend) change.setVisibility(View.VISIBLE);
        if (!meetingMode) return;
        prompt.editText.setHint("Who are you meeting? How would you like to look?");
        prompt.setEnabled(!busy && !generating && !ready);
        if (!recommend) return;
        primary.setEnabled(true);
        primary.setHierarchy(PRIMARY);
        if (generating) {
            primary.setText("Cancel");
            status(TakuStatusTone.IDLE, "Creating your outfit…", "Your camera is off.");
            return;
        }
        boolean needsGenAuth = !ready && !MeetingSuggestion.canGenerate(this);
        boolean canSignIn = config.supportsTakuAccount() && config.source == RealtimeCallConfiguration.Source.TAKU && !takuSignedIn;
        primary.setText(needsGenAuth ? (canSignIn ? "Sign in or add fal key" : "Add fal key")
                : !hasKey ? (canSignIn ? "Sign in or add key" : "Add provider key")
                : !cameraAllowed ? "Allow camera access" : !overlayAllowed ? "Allow display over other apps" : "Try on");
        status(TakuStatusTone.IDLE, ready ? "Review your outfit" : "Private meeting look",
                ready ? "Try on starts a private camera preview. Charges may apply. Apply separately to share it."
                    : "Choose your own photo or tap Try on to generate an outfit from your request. Image generation may cost extra. Your camera stays off until you review the outfit.");
    }

    private void anotherLook() {
        if (busy || !MEETING.equals(mode)) return;
        suggestion.close();
        updateImage("");
    }

    private void reviewOrAct() {
        if (!hasWindowFocus() || isFinishing() || !ScreenOutfitFeedback.unlocked(this)) return;
        if (busy || !MEETING.equals(mode) || !reference.isEmpty()) { act(); return; }
        if (suggestion.loading()) { suggestion.close(); render(); return; }
        if (stale()) { render(); return; }
        if (suggestion.image() == null && !MeetingSuggestion.canGenerate(this)) {
            if (!takuSignedIn && config.source == RealtimeCallConfiguration.Source.TAKU) dialogs.connectChoice(MEETING, true);
            else dialogs.key("lucy", false);
            return;
        }
        if (!config.hasKey(this)) { providerKey(); return; }
        if (!granted(Manifest.permission.CAMERA)) { permission(Manifest.permission.CAMERA, CAMERA); return; }
        if (!TryOnController.overlayAllowed(this)) { openOverlay(); return; }
        if (suggestion.image() == null) {
            String brief = prompt.editText.getText().toString().trim();
            if (brief.length() > 900) { toast("Shorten the meeting description to 900 characters."); return; }
            suggestion.generate(brief);
        } else {
            byte[] confirmed = suggestion.confirmedImage();
            if (confirmed == null) { suggestion.close(); render(); return; }
            Bundle outcome = TryOnController.startScreenOutfit(this, confirmed, suggestion.deadline(), MEETING);
            if (outcome.getBoolean("ok")) suggestion.close();
            result(outcome);
        }
    }

    private void renderAction() {
        String name = config.displayName();
        controls.setVisibility(step == TryOnStep.ACTIVE && !"closed".equals(snapshot.presentation)
                ? View.VISIBLE : View.GONE);
        primary.setEnabled(step != TryOnStep.LOADING && step != TryOnStep.EMPTY);
        boolean canSignIn = config.supportsTakuAccount() && config.source == RealtimeCallConfiguration.Source.TAKU && !takuSignedIn;
        primary.setText(step == TryOnStep.START || step == TryOnStep.RETRY ? "Try on"
                : (step == TryOnStep.KEY && canSignIn) ? "Sign in or add key" : step.button);
        primary.setHierarchy(switch (step) {
            case ACTIVE, CLOSING -> TakuButtonHierarchy.DESTRUCTIVE;
            case START, RETRY -> PRIMARY;
            default -> PRIMARY;
        });
        switch (step) {
            case EMPTY -> status(TakuStatusTone.IDLE, "No reference selected", config.hasKey(this)
                    ? "Choose a photo to set up your preview."
                    : canSignIn ? "Choose a photo, then sign in to Taku or add your own " + name + " key."
                    : "Choose a photo and add your " + name + " key below.");
            case LOADING -> status(TakuStatusTone.IDLE, "Checking image", "Your camera is still off.");
            case REPLACE -> status(TakuStatusTone.ERROR, expired ? "Reference expired" : "Image unavailable",
                    "Choose a new reference to continue.");
            case KEY -> status(TakuStatusTone.IDLE, canSignIn ? "Sign in or add " + name + " key" : name + " key needed",
                    canSignIn ? "Sign in to your Taku account to use " + name + " directly, or enter your own API key."
                    : "Your key is encrypted on this device.");
            case CAMERA -> status(TakuStatusTone.IDLE, "Camera access needed",
                    "Use your front camera to see the look on you.");
            case OVERLAY -> status(TakuStatusTone.IDLE, "Preview permission needed",
                    "Let Taku Try-On show a floating preview over other apps.");
            case START -> status(TakuStatusTone.ACTIVE, "Ready to preview", BILLING);
            case RETRY -> status(TakuStatusTone.ERROR, "Preview interrupted",
                    snapshot.detail + "\nRetrying starts a new session. Charges may apply.");
            case ACTIVE -> status(TakuStatusTone.ACTIVE, snapshot.detail, snapshot.remainingSeconds
                    + "s left · Stop closes the camera and cloud session.");
            case CLOSING -> status(TakuStatusTone.IDLE, "Finishing the previous session",
                    "Wait before starting again. Tap Stop to retry cleanup.");
        }
    }

    private void status(TakuStatusTone tone, String title, String message) {
        indicator.setTone(tone);
        indicator.setText(title);
        detail.setText(message);
    }

    private void act() {
        // A new video frame must never swallow Stop. A late tap after cleanup only refreshes.
        if (step == TryOnStep.ACTIVE || step == TryOnStep.CLOSING) {
            if (CallTryOnService.busy()) result(TryOnController.stop(this));
            else render();
            return;
        }
        // A change from the Agent or a previous attempt must not turn a setup tap into a start.
        if (stale()) { render(); return; }
        switch (step) {
            case REPLACE -> pick();
            case KEY -> providerKey();
            case CAMERA -> permission(Manifest.permission.CAMERA, CAMERA);
            case OVERLAY -> openOverlay();
            case START, RETRY -> startPreview();
            default -> { }
        }
    }

    private void startPreview() {
        Bundle outcome;
        synchronized (TryOnController.class) {
            if (stale() || !tile.ready(TryOnController.referenceGeneration(Uri.parse(reference)))) {
                render();
                return;
            }
            if (step == TryOnStep.RETRY) {
                outcome = TryOnController.retry(this);
            } else {
                outcome = TryOnController.start(this, (Bundle) null);
            }
        }
        result(outcome);
    }

    private void pick() {
        if (CallTryOnService.busy()) { render(); return; }
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("image/*").putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/jpeg","image/png","image/webp"})
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(picker, PICK); }
        catch (ActivityNotFoundException absent) { toast("No image picker is available."); }
    }

    @Override protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (request != PICK || code != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (!"content".equals(uri.getScheme())) { toast("Choose an image from Files."); return; }
        try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (SecurityException transientGrant) { /* Some document providers only allow this session. */ }
        updateImage(uri.toString());
    }

    private void updateImage(String uri) {
        suggestion.close();
        Bundle edit = new Bundle();
        edit.putString("referenceUri", uri);
        edit.putLong("referenceExpires", 0);
        revision = -1;
        result(TryOnController.draft(this, edit));
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void permission(String name, int request) {
        if (granted(name) || (!shouldShowRequestPermissionRationale(name)
                && getPreferences(MODE_PRIVATE).getBoolean(name, false))) {
            launch(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())),
                    "Open Settings to change app permissions.");
        } else {
            getPreferences(MODE_PRIVATE).edit().putBoolean(name, true).apply();
            requestPermissions(new String[]{name}, request);
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == CAMERA || request == NOTIFICATIONS) {
            render();
            if (results.length > 0 && results[0] != PackageManager.PERMISSION_GRANTED)
                toast("Permission not granted. You can change it in Settings.");
        }
    }

    private void openOverlay() {
        launch(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())),
                "Open Settings to allow display over other apps.");
    }

    private void launch(Intent intent, String message) {
        try { startActivity(intent); }
        catch (ActivityNotFoundException | SecurityException unavailable) { toast(message); }
    }

    private void result(Bundle result) {
        if (!result.getBoolean("ok")) error(result);
        render();
    }

    private void error(Bundle result) { toast(TryOnFeedback.message(result.getString("code"))); }

    private void toast(String text) {
        if (header.isAttachedToWindow() && !isFinishing()) TakuToast.show(header, TakuToastTone.ERROR, text);
        else header.post(() -> { if (header.isAttachedToWindow() && !isFinishing()) TakuToast.show(header, TakuToastTone.ERROR, text); });
    }

    protected boolean allowResultIntent(Intent intent) { return true; }

    @Override protected void onResume() {
        super.onResume();
        if (ui == null) return;
        resumed = true;
        TryOnController.visible(true);
        render();
        main.postDelayed(refresh, 500);
        if (pendingAction) handleAction(getIntent());
        generateConfirmedSuggestion();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && resumed) {
            if (pendingAction) handleAction(getIntent());
            generateConfirmedSuggestion();
        }
    }

    // Consume the Home tap once. Leaving for any setup prompt requires another explicit tap.
    private void generateConfirmedSuggestion() {
        if (confirmedSuggestion == null || !resumed || !hasWindowFocus()) return;
        var ticket = confirmedSuggestion;
        confirmedSuggestion = null;
        if (stale() || busy || !MEETING.equals(mode) || !reference.isEmpty()
                || !ticket.brief().contentEquals(prompt.editText.getText()) || !ScreenOutfitFeedback.unlocked(this)
                || SystemClock.elapsedRealtime() >= ticket.deadline() || !MeetingSuggestion.canGenerate(this)
                || !config.hasKey(this) || !granted(Manifest.permission.CAMERA)
                || !TryOnController.overlayAllowed(this)) return;
        suggestion.generate(ticket.brief());
    }

    @Override protected void onPause() {
        resumed = false;
        confirmedSuggestion = null;
        if (ui != null) {
            if (!ScreenOutfitFeedback.unlocked(this)) {
                suggested.setImageDrawable(null);
                suggestion.close();
            } else suggestion.cancelPending();
            TryOnController.visible(false);
            main.removeCallbacks(refresh);
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (suggestion != null) suggestion.close();
        if (tile != null) tile.release();
        if (dialogs != null) dialogs.dismiss();
        super.onDestroy();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (!allowResultIntent(intent)) return;
        setIntent(intent);
        pendingAction = true;
        if (hasWindowFocus()) handleAction(intent);
    }

    private void handleAction(Intent intent) {
        pendingAction = false;
        confirmedSuggestion = null;
        if (intent == null) return;
        String reviewMode = intent.getStringExtra("reviewMode");
        if (intent.hasExtra(OutfitContract.EXTRA_LOOK)) {
            String id = intent.getStringExtra(OutfitContract.EXTRA_LOOK);
            intent.removeExtra(OutfitContract.EXTRA_LOOK);
            confirmedSuggestion = MeetingConsent.consume(id, SystemClock.elapsedRealtime());
            if (confirmedSuggestion == null || !ScreenOutfitFeedback.unlocked(this)) {
                confirmedSuggestion = null;
                toast("That suggestion expired. Ask Taku again.");
                return;
            }
            reviewMode = MEETING;
        }
        if (OUTFIT.equals(reviewMode) || CHARACTER.equals(reviewMode) || MEETING.equals(reviewMode)) {
            suggestion.close();
            Bundle change = new Bundle();
            change.putString("mode", reviewMode);
            change.putString("referenceUri", "");
            change.putLong("referenceExpires", 0);
            change.putString("prompt", confirmedSuggestion == null ? "" : confirmedSuggestion.brief());
            Bundle saved = TryOnController.draft(this, change);
            if (!saved.getBoolean("ok")) confirmedSuggestion = null;
            result(saved);
            if (settingsOpen) toggleSettings();
            scroll.scrollTo(0, 0);
            generateConfirmedSuggestion();
            return;
        }
        if (OUTFIT_SETTINGS.equals(intent.getAction())) {
            scroll.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!settingsOpen) toggleSettings();
                // Opening the missing provider must not overwrite a saved editor draft.
                String requested = intent.getStringExtra("settingsMode");
                String selected = CHARACTER.equals(requested) || MEETING.equals(requested) ? requested : OUTFIT;
                RealtimeCallConfiguration model = TryOnController.configuration(this, selected);
                if (!busy && !model.hasKey(this)) {
                    if (model.supportsTakuAccount() && model.source == RealtimeCallConfiguration.Source.TAKU && !takuSignedIn) {
                        dialogs.connectChoice(selected);
                    } else {
                        dialogs.key(model.providerId(), model.hasOwnKey(this));
                    }
                }
            });
        } else if (this instanceof TryOnRetryActivity && "retry".equals(intent.getAction())) {
            result(TryOnController.retry(this));
        } else if (this instanceof TryOnRetryActivity && "expand".equals(intent.getAction())
                && CallTryOnService.busy()) {
            TryOnController.presentation("expand");
            finish();
        }
    }
}
