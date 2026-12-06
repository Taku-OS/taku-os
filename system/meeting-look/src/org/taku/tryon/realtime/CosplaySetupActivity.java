// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.view.Gravity;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import org.taku.tryon.BuildConfig;
import org.taku.tryon.ui.MeetingLegacyUi;

/** Explicit voice-route opt-in. Opening or enabling this page never captures, records or calls a model. */
public final class CosplaySetupActivity extends Activity {
    private static final int ACCESS_REQUEST = 7371;
    private MeetingLegacyUi ui;
    private TextView status, connection, mode, instructions, language, commandExample;
    private Button enable, disable, voiceOnly, preview, english, mandarin;
    private boolean resumed, enabling;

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
        LinearLayout content = ui.column(); content.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(24));
        scroll.addView(content); root.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        LinearLayout header = ui.row();
        Button back = action("‹", false); back.setTextSize(26); back.setContentDescription("Go back");
        back.setBackgroundColor(Color.TRANSPARENT); back.setPadding(0,0,0,0);
        back.setOnClickListener(view -> finish());
        header.addView(back, new LinearLayout.LayoutParams(ui.dp(40),ui.dp(44)));
        TextView title = text("Character swap",18,RealtimeEffectStyle.INK); header.addView(title);
        ui.add(content,header); ui.space(content,24);
        ui.add(content,text("Become the character on screen.",21,RealtimeEffectStyle.INK)); ui.space(content,8);
        ui.add(content,text("Replace your appearance with the selected character while following your movements and expressions.",13,RealtimeEffectStyle.MUTED)); ui.space(content,20);
        LinearLayout card = ui.card(); card.setBackground(ui.rounded(RealtimeEffectStyle.INK,0,22));
        ui.add(card,text("From video to a live character",16,Color.WHITE)); ui.space(card,10);
        instructions=text("",14,Color.rgb(190,190,190)); ui.add(card,instructions);
        ui.space(card,16); ui.add(card,text("Character · Costume · Cape · Necklace · Hairstyle",11,Color.rgb(160,160,160)));
        ui.add(content,card); ui.space(content,18);
        ui.add(content,text("Speech recognition runs on this phone. Unclear requests may send the recognized text to your configured Agent model. Live preview sends the selected frame and front camera to your chosen model for up to 60 seconds, billed by usage.",12,RealtimeEffectStyle.MUTED));
        ui.space(content,18);
        language=text("",14,RealtimeEffectStyle.INK);ui.add(content,language);ui.space(content,10);
        LinearLayout languages=ui.row();
        english=action("English",false);english.setContentDescription("Use English voice commands");
        english.setOnClickListener(view->changeLanguage("en-US"));
        mandarin=action("Mandarin",false);mandarin.setContentDescription("Use Mandarin voice commands");
        mandarin.setOnClickListener(view->changeLanguage("zh-CN"));
        LinearLayout.LayoutParams englishChoice=new LinearLayout.LayoutParams(0,-2,1);englishChoice.setMargins(0,0,ui.dp(6),0);
        languages.addView(english,englishChoice);languages.addView(mandarin,new LinearLayout.LayoutParams(0,-2,1));ui.add(content,languages);
        ui.space(content,10);commandExample=text("",13,RealtimeEffectStyle.MUTED);ui.add(content,commandExample);
        ui.space(content,20);
        mode = text("",14,RealtimeEffectStyle.INK); ui.add(content,mode); ui.space(content,10);
        LinearLayout modes=ui.row();
        voiceOnly=action("Voice only",false);voiceOnly.setOnClickListener(view->changeMode(true));
        preview=action("Live preview",false);preview.setOnClickListener(view->changeMode(false));
        LinearLayout.LayoutParams choice=new LinearLayout.LayoutParams(0,-2,1);choice.setMargins(0,0,ui.dp(6),0);
        modes.addView(voiceOnly,choice);modes.addView(preview,new LinearLayout.LayoutParams(0,-2,1));ui.add(content,modes);
        ui.space(content,20);
        connection = text("", 14, RealtimeEffectStyle.MUTED); ui.add(content, connection); ui.space(content, 10);
        Button model = action("Connection settings", false);
        model.setOnClickListener(view -> openModelSettings()); ui.add(content, model); ui.space(content, 18);
        status = text("", 14, RealtimeEffectStyle.MUTED); status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(content, status); ui.space(content, 16);
        enable = action("Enable voice character swap", true);
        enable.setOnClickListener(view -> { enabling = true; continueEnable(); }); ui.add(content, enable);
        disable = action("Disable voice character swap", true);
        disable.setOnClickListener(view -> {
            enabling = false;
            String problem=CosplaySettings.configure(this,false,null);
            if(problem==null)render();else status.setText(problem);
        }); ui.add(content, disable); ui.space(content, 16);
        ui.add(content, text("Voice recognition runs on your phone. Taku listens only when you invoke it on TikTok. Stop a preview from its window or notification.", 12, RealtimeEffectStyle.MUTED));
        ui.space(content, 18);
        Button done = action("Done", false); done.setOnClickListener(view -> finish()); ui.add(content, done);
        setContentView(root);
        android.view.WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) bars.setSystemBarsAppearance(24, 24);
    }

    private Button action(String text, boolean primary) {
        Button button=ui.button(text,primary); button.setTypeface(RealtimeEffectStyle.body(this));
        button.setTextSize(14); button.setMinHeight(ui.dp(46)); button.setMinimumHeight(ui.dp(46));
        button.setTextColor(primary ? Color.WHITE : RealtimeEffectStyle.INK);
        button.setBackground(ui.rounded(primary ? RealtimeEffectStyle.INK : Color.rgb(228,228,231),0,999));
        button.setBackgroundTintList(null);
        return button;
    }

    private TextView text(String value, int size, int color) {
        TextView view = ui.text(value, size, color, false);
        view.setTypeface(RealtimeEffectStyle.body(this)); return view;
    }

    private void render() {
        if (status == null) return;
        boolean enabled = CosplaySettings.enabled(this), onlyVoice=CosplaySettings.voiceOnly(this);
        boolean useEnglish="en-US".equals(CosplaySettings.speechLanguage(this));
        language.setText("Voice language · "+(useEnglish ? "English" : "Mandarin"));
        english.setSelected(useEnglish);mandarin.setSelected(!useEnglish);
        english.setEnabled(!useEnglish);mandarin.setEnabled(useEnglish);
        english.setAlpha(useEnglish?.55f:1f);mandarin.setAlpha(useEnglish?1f:.55f);
        commandExample.setText(useEnglish ? "Say: “Turn me into this character.”" : "Say: “帮我变成这个角色”");
        instructions.setText("Open a character video on TikTok and hold the power button. Wait for “Listening…”, then speak in "
                +(useEnglish ? "English" : "Mandarin")+". Your floating character preview opens over the video.");
        MeetingLegacyRealtimeCallConfiguration config = MeetingLegacyCallTryOnService.cosplayConfiguration(this);
        boolean keyReady = BuildConfig.MOCK || config.hasKey(this);
        connection.setText(config.cosplayModelLabel()
                + (BuildConfig.MOCK ? " · Demo build" : keyReady ? " · Key configured" : " · Key not configured")
                );
        mode.setText(onlyVoice ? "After voice input · Recognize only" : "After voice input · Open character preview");
        voiceOnly.setSelected(onlyVoice);preview.setSelected(!onlyVoice);
        voiceOnly.setEnabled(!onlyVoice);preview.setEnabled(onlyVoice);
        voiceOnly.setAlpha(onlyVoice?.55f:1f);preview.setAlpha(onlyVoice?1f:.55f);
        status.setText(enabled ? onlyVoice ? "Ready on TikTok. Live preview is paused." : "Ready on TikTok. Invoke Taku to become the character."
                : "Enable voice character swap when you are ready.");
        enable.setEnabled(!enabled); disable.setEnabled(enabled);
        enable.setVisibility(enabled ? View.GONE : View.VISIBLE);
        disable.setVisibility(enabled ? View.VISIBLE : View.GONE);
    }

    private void continueEnable() {
        if (!enabling || !resumed || isFinishing()) return;
        if(CosplaySettings.voiceOnly(this)) { saveEnabled();return; }
        ArrayList<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) missing.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!missing.isEmpty()) { requestPermissions(missing.toArray(new String[0]), ACCESS_REQUEST); return; }
        NotificationManager notifications = getSystemService(NotificationManager.class);
        if (notifications == null || !notifications.areNotificationsEnabled()) {
            enabling = false;
            openAccess(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()),
                    "Allow notifications so you can stop a session at any time. Return here and enable voice character swap again."); return;
        }
        if (!Settings.canDrawOverlays(this)) {
            enabling = false;
            openAccess(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())),
                    "Allow display over other apps for the camera preview. Return here and enable voice character swap again."); return;
        }
        if (!BuildConfig.MOCK && !MeetingLegacyCallTryOnService.cosplayConfiguration(this).hasKey(this)) {
            MeetingLegacyRealtimeCallConfiguration config = MeetingLegacyRealtimeCallConfiguration.loadCosplay(this);
            enabling = false; status.setText("Save your " + (config.provider == MeetingLegacyRealtimeCallConfiguration.Provider.LUCY
                    ? "Lucy (fal) key" : "XMax key and account region") + ", then return here and enable voice character swap.");
            openModelSettings(); return;
        }
        saveEnabled();
    }
    private void changeMode(boolean onlyVoice) {
        enabling=false;
        String problem=CosplaySettings.configure(this,null,onlyVoice);
        if(problem==null)render();else status.setText(problem);
    }
    private void changeLanguage(String selected) {
        enabling=false;
        String problem=CosplaySettings.configure(this,null,null,null,null,selected);
        if(problem==null)render();else status.setText(problem);
    }
    private void saveEnabled() {
        enabling=false;
        String problem=CosplaySettings.configure(this,true,null);
        if(problem==null)render();else status.setText(problem);
    }
    private void openModelSettings() {
        try { startActivity(new Intent(this, CosplayModelSettingsActivity.class)); }
        catch (RuntimeException unavailable) { status.setText("Could not open connection settings. Please try again."); }
    }
    private void openAccess(Intent intent, String explanation) {
        status.setText(explanation);
        try { startActivity(intent); }
        catch (RuntimeException unavailable) { status.setText("Open Android app settings to allow camera, notifications, and display over other apps, then return here."); }
    }
    @Override protected void onResume() { super.onResume(); resumed = true; render(); if (enabling) continueEnable(); }
    @Override protected void onPause() { resumed = false; super.onPause(); }
    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != ACCESS_REQUEST) return;
        for (int grant : grants) if (grant != PackageManager.PERMISSION_GRANTED) {
            enabling = false; status.setText("Camera and notification access are needed for a preview you can stop at any time."); return;
        }
        if (grants.length == 0) { enabling = false; status.setText("Access was cancelled. You can enable voice character swap later."); return; }
        continueEnable();
    }
}
