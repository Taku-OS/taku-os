// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import org.taku.tryon.MainActivity;
import org.taku.tryon.BuildConfig;
import org.taku.tryon.ui.MeetingLegacyUi;

/** Shared local settings; selecting a provider never connects or starts a paid session. */
public final class RealtimeProviderSelector extends LinearLayout {
    private final Context context;
    private final MeetingLegacyUi ui;
    private final Button lucy, xmax, global, china, configure;
    private final TextView note;
    private final LinearLayout regions;
    private final boolean shopping;
    private boolean editable = true;
    private Runnable selectionChanged;

    public RealtimeProviderSelector(Context context, MeetingLegacyUi ui, Runnable configureXmax) {
        this(context, ui, configureXmax, false);
    }
    public RealtimeProviderSelector(Context context, MeetingLegacyUi ui, Runnable configureXmax, boolean shopping) {
        super(context); this.context = context; this.ui = ui; this.shopping = shopping; setOrientation(VERTICAL);
        LinearLayout providers = ui.row();
        lucy = choice("Lucy", providers); xmax = choice("XMax", providers); addView(providers);
        regions = ui.row(); global = choice("Global", regions); china = choice("China", regions); addView(regions);
        configure = ui.button("Configure XMax key", false); configure.setTextSize(11);
        configure.setOnClickListener(view -> {
            if (!allowed()) return;
            if (configureXmax != null) configureXmax.run();
            else context.startActivity(new Intent(context, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        });
        addView(configure, new LinearLayout.LayoutParams(-1, ui.dp(42)));
        note = ui.text("", 10, MeetingLegacyUi.MUTED, false); addView(note);
        lucy.setOnClickListener(view -> select(MeetingLegacyRealtimeCallConfiguration.Provider.LUCY, null));
        xmax.setOnClickListener(view -> select(MeetingLegacyRealtimeCallConfiguration.Provider.XMAX, null));
        global.setOnClickListener(view -> select(null, MeetingLegacyRealtimeCallConfiguration.GLOBAL));
        china.setOnClickListener(view -> select(null, MeetingLegacyRealtimeCallConfiguration.CHINA));
        refresh();
    }
    public void setOnSelectionChangedListener(Runnable listener) { selectionChanged = listener; }
    private Button choice(String label, LinearLayout row) {
        Button button = ui.button(label, false); button.setTextSize(11);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ui.dp(42), 1);
        if (row.getChildCount() > 0) params.leftMargin = ui.dp(6);
        row.addView(button, params); return button;
    }
    private boolean allowed() {
        return editable && !MeetingLegacyCallTryOnService.snapshot().active && !MeetingLegacyCallTryOnService.shoppingActive()
                && !MeetingLegacyCallTryOnService.shoppingStartingOrStopping();
    }
    private MeetingLegacyRealtimeCallConfiguration configuration() {
        return shopping ? MeetingLegacyRealtimeCallConfiguration.loadShopping(context) : MeetingLegacyRealtimeCallConfiguration.load(context);
    }
    private void select(MeetingLegacyRealtimeCallConfiguration.Provider provider, String environment) {
        if (!allowed()) return;
        MeetingLegacyRealtimeCallConfiguration current = configuration();
        try {
            MeetingLegacyRealtimeCallConfiguration selected = new MeetingLegacyRealtimeCallConfiguration(provider == null ? current.provider : provider,
                    environment == null ? current.environment : environment);
            if (shopping) selected.saveShopping(context); else selected.save(context);
        }
        catch (java.io.IOException failure) { Toast.makeText(context, "Could not save the model selection. Please try again.", Toast.LENGTH_SHORT).show(); }
        refresh();
        if (selectionChanged != null) selectionChanged.run();
    }
    @Override public void setEnabled(boolean enabled) { super.setEnabled(enabled); editable = enabled; if (lucy != null) refresh(); }
    public void refresh() {
        MeetingLegacyRealtimeCallConfiguration current = configuration();
        boolean enabled = allowed(), useXmax = current.provider == MeetingLegacyRealtimeCallConfiguration.Provider.XMAX;
        lucy.setSelected(!useXmax); xmax.setSelected(useXmax);
        lucy.setText(!useXmax ? "✓ Lucy" : "Lucy"); xmax.setText(useXmax ? "✓ XMax" : "XMax");
        global.setText(MeetingLegacyRealtimeCallConfiguration.GLOBAL.equals(current.environment) ? "✓ Global" : "Global");
        china.setText(MeetingLegacyRealtimeCallConfiguration.CHINA.equals(current.environment) ? "✓ China" : "China");
        global.setSelected(MeetingLegacyRealtimeCallConfiguration.GLOBAL.equals(current.environment));
        china.setSelected(MeetingLegacyRealtimeCallConfiguration.CHINA.equals(current.environment));
        configure.setText(useXmax ? "Configure XMax key" : "Configure Lucy key");
        regions.setVisibility(useXmax ? View.VISIBLE : View.GONE);
        configure.setVisibility(shopping || useXmax ? View.VISIBLE : View.GONE);
        for (Button button : new Button[]{lucy, xmax, global, china}) ui.enable(button, enabled);
        ui.enable(configure, enabled && !BuildConfig.MOCK);
        note.setText(!enabled ? "This session keeps its model and region. Stop live effects before changing settings."
                : BuildConfig.MOCK ? "Demo build. No real keys, model connections, or cloud charges."
                : current.englishLabel() + (current.hasKey(context) ? " · Key configured" : " · Key not configured")
                + (shopping ? "\nUsed for TikTok live try-on. Selection alone does not start a session."
                    : "\nUsed for Taku preview and live calls. TikTok has its own model selection."));
    }
}
