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

/** Device-local voice character model settings. This page never starts media or contacts a provider. */
public final class CosplayModelSettingsActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private MeetingLegacyUi ui;
    private CharacterModelSelector selector;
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
        getWindow().setStatusBarColor(RealtimeEffectStyle.WALL); getWindow().setNavigationBarColor(RealtimeEffectStyle.WALL);
        LinearLayout root = ui.column(); root.setBackgroundColor(RealtimeEffectStyle.WALL);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            root.setPadding(bars.left, bars.top, bars.right, bars.bottom); return insets;
        });
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true);
        LinearLayout content = ui.column(); content.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(26));
        scroll.addView(content); root.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        ui.add(content, ui.text("taku  /  CHARACTER SWAP", 12, RealtimeEffectStyle.MUTED, true)); ui.space(content, 22);
        ui.add(content, ui.text("Character model", 28, RealtimeEffectStyle.INK, true)); ui.space(content, 12);
        ui.add(content, ui.text("Compare Lucy 2.6 and XMax for voice character swap. Your LIVE try-on and call settings stay separate.", 15, RealtimeEffectStyle.MUTED, false));
        ui.space(content, 22);
        LinearLayout card = ui.card(); card.setBackground(ui.rounded(android.graphics.Color.WHITE, 0, 22));
        selector = new CharacterModelSelector();
        selector.setOnSelectionChangedListener(this::render);
        ui.add(card, selector); ui.add(content, card); ui.space(content, 18);
        status = ui.text("", 14, RealtimeEffectStyle.INK, true);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE); ui.add(content, status);
        ui.space(content, 12);
        ui.add(content, ui.text("Existing keys from Connection settings are reused. For XMax, choose the region that matches your key.", 14, RealtimeEffectStyle.MUTED, false));
        ui.space(content, 12);
        ui.add(content, ui.text("Saving does not open the camera or start a model. Return to a character video on TikTok and invoke Taku when ready. Each live preview lasts up to 60 seconds, billed by usage.", 14, RealtimeEffectStyle.MUTED, false));
        ui.space(content, 24);
        Button done = action("Done", true); done.setOnClickListener(view -> finish()); ui.add(content, done);
        setContentView(root);
        android.view.WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) bars.setSystemBarsAppearance(24, 24);
        render();
    }

    private boolean busy() {
        return MeetingLegacyCallTryOnService.observationBlocked();
    }

    private void render() {
        if (destroyed || selector == null || status == null) return;
        boolean active = busy();
        selector.setEnabled(!active);
        MeetingLegacyRealtimeCallConfiguration configuration = MeetingLegacyRealtimeCallConfiguration.loadCosplay(this);
        status.setText(active ? "Stop live effects and close the camera before changing models. The current session keeps its selection."
                : BuildConfig.MOCK ? "Demo build. No cloud connection or charges."
                : configuration.cosplayModelLabel() + (configuration.hasKey(this) ? " is ready for your next character swap." : " needs a saved key before character swap."));
        if (active && connectionDialog != null) connectionDialog.dismiss();
    }

    private void showConnectionDialog() {
        if (!resumed || destroyed || connectionDialog != null || busy() || BuildConfig.MOCK) return;
        final MeetingLegacyRealtimeCallConfiguration selected = MeetingLegacyRealtimeCallConfiguration.loadCosplay(this);
        final boolean xmax = selected.provider == MeetingLegacyRealtimeCallConfiguration.Provider.XMAX;
        final String provider = xmax ? "XMax" : "Lucy 2.6 (fal)";
        LinearLayout fields = ui.column(); fields.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), 0);
        ui.add(fields, ui.text("Enter your " + provider + " API key. It is encrypted on this device and is never shown again. Saving does not start a session."
                + (xmax ? " Use a key for the selected " + (MeetingLegacyRealtimeCallConfiguration.CHINA.equals(selected.environment) ? "China" : "Global") + " region." : ""), 14, RealtimeEffectStyle.MUTED, false));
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
            ui.add(fields, ui.text("A key is already saved. Leave it unchanged, or enter a replacement. Updating or removing this shared key also affects other Taku features using it.", 12, RealtimeEffectStyle.MUTED, false));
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
                    input.getText().clear(); dialog.dismiss(); toast("Connection saved. No character session has started.");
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
        dialog.show();
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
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
    private Button action(String label, boolean primary) {
        Button button = ui.button(label, primary); button.setTypeface(RealtimeEffectStyle.body(this));
        button.setTextSize(14); button.setMinHeight(ui.dp(46)); button.setMinimumHeight(ui.dp(46));
        button.setTextColor(primary ? android.graphics.Color.WHITE : RealtimeEffectStyle.INK);
        button.setBackground(ui.rounded(primary ? RealtimeEffectStyle.INK : android.graphics.Color.rgb(228,228,231), 0, 999));
        button.setBackgroundTintList(null); return button;
    }
    private final class CharacterModelSelector extends LinearLayout {
        private final Button lucy, xmax, global, china, configure;
        private final LinearLayout regions;
        private final TextView note;
        private Runnable changed;
        private boolean editable = true;
        CharacterModelSelector() {
            super(CosplayModelSettingsActivity.this); setOrientation(VERTICAL);
            LinearLayout models = ui.row(); lucy = choice("Lucy 2.6", models); xmax = choice("XMax", models); addView(models);
            regions = ui.row(); global = choice("Global", regions); china = choice("China", regions); addView(regions);
            configure = action("Configure key", false); configure.setOnClickListener(view -> showConnectionDialog());
            addView(configure, new LinearLayout.LayoutParams(-1, -2));
            note = ui.text("", 12, RealtimeEffectStyle.MUTED, false); addView(note);
            lucy.setOnClickListener(view -> select("lucy", null)); xmax.setOnClickListener(view -> select("xmax", null));
            global.setOnClickListener(view -> select(null, "global")); china.setOnClickListener(view -> select(null, "china"));
            refresh();
        }
        private Button choice(String label, LinearLayout row) {
            Button button = action(label, false); LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
            if (row.getChildCount() > 0) size.leftMargin = ui.dp(6); row.addView(button, size); return button;
        }
        void setOnSelectionChangedListener(Runnable listener) { changed = listener; }
        private void select(String provider, String environment) {
            if (!editable || busy()) return;
            String problem = CosplaySettings.configure(CosplayModelSettingsActivity.this, null, null, provider, environment);
            if (problem != null) toast(problem); refresh(); if (changed != null) changed.run();
        }
        @Override public void setEnabled(boolean enabled) { super.setEnabled(enabled); editable = enabled; if (lucy != null) refresh(); }
        private void refresh() {
            MeetingLegacyRealtimeCallConfiguration current = MeetingLegacyRealtimeCallConfiguration.loadCosplay(CosplayModelSettingsActivity.this);
            boolean useXmax = current.provider == MeetingLegacyRealtimeCallConfiguration.Provider.XMAX, allowed = editable && !busy();
            lucy.setText(useXmax ? "Lucy 2.6" : "✓ Lucy 2.6"); xmax.setText(useXmax ? "✓ XMax" : "XMax");
            global.setText("global".equals(current.environment) ? "✓ Global" : "Global");
            china.setText("china".equals(current.environment) ? "✓ China" : "China");
            regions.setVisibility(useXmax ? View.VISIBLE : View.GONE);
            configure.setText(useXmax ? "Configure XMax key" : "Configure Lucy (fal) key");
            for (Button button : new Button[]{lucy, xmax, global, china}) ui.enable(button, allowed);
            ui.enable(configure, allowed && !BuildConfig.MOCK);
            note.setText(current.cosplayModelLabel() + (BuildConfig.MOCK ? " · Demo build" : current.hasKey(CosplayModelSettingsActivity.this) ? " · Key configured" : " · Key not configured"));
        }
    }

}
