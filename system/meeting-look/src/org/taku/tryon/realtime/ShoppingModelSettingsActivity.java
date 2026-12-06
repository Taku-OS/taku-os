// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import org.taku.tryon.BuildConfig;
import org.taku.tryon.data.FalKeyStore;
import org.taku.tryon.data.XmaxKeyStore;
import org.taku.tryon.ui.MeetingLegacyUi;

/** Device-local TikTok model settings. This page never starts media or contacts a provider. */
public final class ShoppingModelSettingsActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private MeetingLegacyUi ui;
    private RealtimeProviderSelector selector;
    private TextView status;
    private AlertDialog connectionDialog;
    private boolean resumed, destroyed;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!resumed || destroyed) return;
            render(); main.postDelayed(this, 1000);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved); ui = new MeetingLegacyUi(this);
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
        ui.add(content, ui.text("taku  /  LIVE TRY-ON", 12, MeetingLegacyUi.MUTED, true)); ui.space(content, 22);
        ui.add(content, ui.text("TikTok try-on model", 28, MeetingLegacyUi.INK, true)); ui.space(content, 12);
        ui.add(content, ui.text("Choose a model for TikTok LIVE. Taku preview and live-call model settings stay separate.", 15, MeetingLegacyUi.MUTED, false));
        ui.space(content, 22);
        LinearLayout card = ui.card();
        selector = new RealtimeProviderSelector(this, ui, this::showConnectionDialog, true);
        selector.setOnSelectionChangedListener(this::render);
        ui.add(card, selector); ui.add(content, card); ui.space(content, 18);
        status = ui.text("", 14, MeetingLegacyUi.INK, true);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE); ui.add(content, status);
        ui.space(content, 12);
        ui.add(content, ui.text("Existing keys from Connection settings are reused. For XMax, choose the region that matches your key.", 14, MeetingLegacyUi.MUTED, false));
        ui.space(content, 12);
        ui.add(content, ui.text("Changing or saving these settings does not open the camera or start cloud try-on. Return to the LIVE and choose Try on when ready. Each session can run for up to 60 seconds, billed by usage.", 14, MeetingLegacyUi.MUTED, false));
        ui.space(content, 24);
        Button done = ui.button("Done", true); done.setOnClickListener(view -> finish()); ui.add(content, done);
        setContentView(root);
        android.view.WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) bars.setSystemBarsAppearance(24, 24);
        render();
    }

    private boolean busy() {
        return MeetingLegacyCallTryOnService.snapshot().active || MeetingLegacyCallTryOnService.shoppingActive()
                || MeetingLegacyCallTryOnService.shoppingStartingOrStopping();
    }

    private void render() {
        if (destroyed || selector == null || status == null) return;
        boolean active = busy();
        selector.setEnabled(!active);
        MeetingLegacyRealtimeCallConfiguration configuration = MeetingLegacyRealtimeCallConfiguration.loadShopping(this);
        status.setText(active ? "Stop live effects before changing settings. The current session keeps its model and region."
                : BuildConfig.MOCK ? "Demo build. No cloud connection or charges."
                : configuration.englishLabel() + (configuration.hasKey(this) ? " is ready for your next try-on." : " needs a saved key before try-on."));
        if (active && connectionDialog != null) connectionDialog.dismiss();
    }

    private void showConnectionDialog() {
        if (!resumed || destroyed || connectionDialog != null || busy() || BuildConfig.MOCK) return;
        final MeetingLegacyRealtimeCallConfiguration selected = MeetingLegacyRealtimeCallConfiguration.loadShopping(this);
        final boolean xmax = selected.provider == MeetingLegacyRealtimeCallConfiguration.Provider.XMAX;
        final String provider = xmax ? "XMax" : "Lucy (fal)";
        LinearLayout fields = ui.column(); fields.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), 0);
        ui.add(fields, ui.text("Enter your " + provider + " API key. It is encrypted on this device and is never shown again. Saving does not start try-on."
                + (xmax ? " Use a key for the selected " + (MeetingLegacyRealtimeCallConfiguration.CHINA.equals(selected.environment) ? "China" : "Global") + " region." : ""), 14, MeetingLegacyUi.MUTED, false));
        ui.space(fields, 12);
        EditText input = new EditText(this);
        input.setSingleLine(true); input.setHint(provider + " API key"); input.setContentDescription(provider + " API key");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setTransformationMethod(PasswordTransformationMethod.getInstance());
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(xmax ? 4096 : 1024)});
        input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        input.setSaveEnabled(false); input.setSaveFromParentEnabled(false);
        fields.addView(input, new LinearLayout.LayoutParams(-1, ui.dp(52)));
        boolean configured = selected.hasKey(this);
        if (configured) {
            ui.space(fields, 10);
            ui.add(fields, ui.text("A key is already saved. Leave it unchanged, or enter a replacement. Updating or removing this shared key also affects other Taku features using it.", 12, MeetingLegacyUi.MUTED, false));
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(provider + " connection").setView(fields)
                .setPositiveButton("Save", null).setNegativeButton("Cancel", null);
        if (configured) builder.setNeutralButton("Remove saved key", null);
        final AlertDialog dialog = builder.create(); connectionDialog = dialog;
        dialog.setOnDismissListener(value -> {
            input.getText().clear();
            if (connectionDialog == dialog) connectionDialog = null;
            render();
        });
        dialog.setOnShowListener(value -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                if (!canEditConnection()) { input.getText().clear(); dialog.dismiss(); return; }
                try {
                    if (xmax) new XmaxKeyStore(this).set(input.getText().toString());
                    else new FalKeyStore(this).set(input.getText().toString());
                    input.getText().clear(); dialog.dismiss(); toast("Connection saved. No try-on has started.");
                } catch (IllegalArgumentException invalid) {
                    input.getText().clear(); input.setError("Check the API key format and try again.");
                } catch (Exception unavailable) {
                    input.getText().clear(); input.setError("Could not save the key. Please try again.");
                }
            });
            if (configured) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                if (!canEditConnection()) { input.getText().clear(); dialog.dismiss(); return; }
                try {
                    if (xmax) new XmaxKeyStore(this).clear(); else new FalKeyStore(this).clear();
                    input.getText().clear(); dialog.dismiss(); toast("Saved key removed.");
                } catch (Exception unavailable) { toast("Could not remove the key. Please try again."); }
            });
        });
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    private boolean canEditConnection() {
        if (resumed && !destroyed && !busy() && !BuildConfig.MOCK) return true;
        toast("Stop live effects before changing the connection."); return false;
    }
    private void toast(String value) { Toast.makeText(this, value, Toast.LENGTH_SHORT).show(); }
    @Override protected void onResume() {
        super.onResume(); resumed = true; main.removeCallbacks(refresh); main.post(refresh);
    }
    @Override protected void onPause() {
        resumed = false; main.removeCallbacks(refresh);
        if (connectionDialog != null) connectionDialog.dismiss();
        super.onPause();
    }
    @Override protected void onDestroy() {
        destroyed = true; main.removeCallbacksAndMessages(null);
        if (connectionDialog != null) connectionDialog.dismiss();
        super.onDestroy();
    }
}
