// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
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
import android.view.Gravity;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import org.taku.tryon.MainActivity;
import org.taku.tryon.ui.MeetingLegacyUi;

/** User-visible setup establishes the camera FGS before opening Taku's local camera. No model is started. */
public final class WidgetSetupActivity extends Activity {
    private static final int PERMISSIONS = 7342;
    private static final int PAPER = Color.rgb(250, 248, 245), INK = Color.rgb(29, 29, 28);
    private final Handler main = new Handler(Looper.getMainLooper());
    private MeetingLegacyUi ui;
    private Button enable;
    private TextView status;
    private RealtimeProviderSelector providerSelector;
    private boolean pending, waitingSettings, enabling, destroyed, resumed;
    private long enableUntil;
    private String importedReferenceId;
    private boolean referenceForwarded;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state); ui = new MeetingLegacyUi(this);
        importedReferenceId = state == null ? getIntent().getStringExtra(ImportedRealtimeReference.EXTRA_REFERENCE_ID)
                : state.getString(ImportedRealtimeReference.EXTRA_REFERENCE_ID);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(PAPER); getWindow().setNavigationBarColor(PAPER);
        LinearLayout root = ui.column(); root.setBackgroundColor(PAPER);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            root.setPadding(bars.left, bars.top, bars.right, bars.bottom); return insets;
        });
        ScrollView scroll = new ScrollView(this); scroll.setFillViewport(true);
        LinearLayout content = ui.column(); content.setPadding(ui.dp(24), ui.dp(28), ui.dp(24), ui.dp(24));
        scroll.addView(content); root.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        ui.add(content, ui.text("taku  /  CAMERA", 12, Color.rgb(117, 114, 109), true));
        ui.space(content, 32); ui.add(content, ui.text(importedReferenceId == null ? "换个角色，\n先预览。" : "截图里的衣服，\n现在试穿。", 34, INK, true));
        ui.space(content, 16); ui.add(content, ui.text(importedReferenceId == null
                ? "直接在 Taku 里选择 XMax 和角色效果，\n用手机前摄查看实时预览。"
                : "衣服已按你圈选的范围准备好。\n打开自己的相机，再开始实时试穿。", 16, Color.rgb(117, 114, 109), false));
        ui.space(content, 28);
        LinearLayout steps = ui.card(); steps.setBackground(ui.rounded(Color.WHITE, Color.rgb(231, 227, 221), 22));
        ui.add(steps, ui.text("01   开启悬浮入口", 17, INK, true)); ui.space(steps, 9);
        ui.add(steps, ui.text("首次允许悬浮显示、相机和通知。开启入口不会上传画面，也不会开始收费换装。", 14, Color.rgb(117, 114, 109), false));
        ui.space(steps, 22); ui.add(steps, ui.text("02   在 Taku 里试穿", 17, INK, true)); ui.space(steps, 9);
        ui.add(steps, ui.text("打开自己的相机预览，上传服装图或描述想穿什么。点「开始试穿」后才连接云端。", 14, Color.rgb(117, 114, 109), false));
        ui.space(steps, 22); ui.add(steps, ui.text(importedReferenceId == null ? "03   小窗里，查看效果" : "03   小窗里，边看边试", 17, INK, true)); ui.space(steps, 9);
        ui.add(steps, ui.text(importedReferenceId == null
                ? "点击右上角「小窗」继续预览，关闭即可停止。当前角色效果只在 Taku 中显示，尚不能带入 Zoom 或其他通话。"
                : "点击「小窗预览」，再切回原来的应用。小窗保留同一相机和本轮计时，关闭即可停止。", 14, Color.rgb(117, 114, 109), false));
        ui.add(content, steps); ui.space(content, 22);
        ui.add(content, ui.text("XMax · 手机角色预览", 17, INK, true)); ui.space(content, 8);
        ui.add(content, ui.text("先在「连接设置」保存 XMax Key，再在这里选择 XMax。打开试衣间，选择「角色替换」，输入角色描述或选择参考图，然后点「开始预览」。打开页面不会自动连接模型。", 13, Color.rgb(117, 114, 109), false));
        ui.space(content, 10); providerSelector = new RealtimeProviderSelector(this, ui, null);
        ui.add(content, providerSelector); ui.space(content, 20);
        status = ui.text("每轮预览最多 60 秒，点击开始后按使用时长计费。可随时在面板或通知中停止；离开页面或关闭小窗也会停止。", 13, Color.rgb(117, 114, 109), false);
        status.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE); ui.add(content, status);
        ui.space(content, 20);
        enable = action("打开 Taku 试衣间", true);
        enable.setContentDescription("打开 Taku 试衣间");
        enable.setOnClickListener(view -> { if (!enabling) { pending = true; continueEnable(); } });
        ui.add(content, enable); ui.space(content, 10);
        Button connection = action("连接设置", false);
        connection.setOnClickListener(view -> startActivity(new Intent(this, MainActivity.class)));
        ui.add(content, connection); ui.space(content, 10);
        Button shopping = action("直播里，试穿当前画面", false);
        shopping.setOnClickListener(view -> startActivity(new Intent(this, ShoppingSetupActivity.class)));
        ui.add(content, shopping); ui.space(content, 10);
        Button cosplay = action("Cosplay", false);
        cosplay.setOnClickListener(view -> startActivity(new Intent(this, CosplaySetupActivity.class)));
        ui.add(content, cosplay); ui.space(content, 10);
        if (importedReferenceId == null) {
            Button meetingLook = action("Prepare for Zoom", false);
            meetingLook.setContentDescription("Preview and confirm your meeting look before opening Zoom");
            meetingLook.setOnClickListener(view -> startActivity(new Intent(this, ZoomOutfitPrejoinActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)));
            ui.add(content, meetingLook); ui.space(content, 10);
            Button zoom = action("Character in Zoom", false);
            zoom.setContentDescription("Use a character in the official Zoom app");
            zoom.setOnClickListener(view -> startActivity(new Intent(this, CallTryOnActivity.class)
                    .putExtra(RealtimeCallEntry.EXTRA_MODE, RealtimeCallEntry.ZOOM_CHARACTER)));
            ui.add(content, zoom); ui.space(content, 10);
        }
        Button back = action("暂不试穿", false);
        back.setOnClickListener(view -> finishAndRemoveTask()); ui.add(content, back);
        setContentView(root);
        WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) bars.setSystemBarsAppearance(WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    }

    private Button action(String text, boolean primary) {
        Button button = ui.button(text, primary); button.setTextColor(primary ? Color.WHITE : INK);
        button.setBackground(ui.rounded(primary ? INK : Color.rgb(239, 235, 229), 0, 18)); return button;
    }

    @Override protected void onResume() {
        super.onResume(); resumed = true;
        providerSelector.refresh();
        if (waitingSettings) { waitingSettings = false; if (pending) continueEnable(); }
        if (enabling) { main.removeCallbacks(waitForHost); main.post(waitForHost); }
    }

    @Override protected void onPause() {
        resumed = false; main.removeCallbacks(waitForHost); super.onPause();
    }

    private void continueEnable() {
        if (!pending || destroyed || enabling) return;
        if (rejectBusyCall()) return;
        ArrayList<String> permissions = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) permissions.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!permissions.isEmpty()) { requestPermissions(permissions.toArray(new String[0]), PERMISSIONS); return; }
        if (!getSystemService(NotificationManager.class).areNotificationsEnabled()) {
            pending = false;
            status.setText("请在通知设置中允许通知，保留随时停止试衣的入口，然后回到这里开启。");
            startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())); return;
        }
        if (!Settings.canDrawOverlays(this)) {
            // One request per explicit enable tap; denial does not reopen Settings in a loop.
            pending = false; waitingSettings = true;
            status.setText("请允许「显示在其他应用上层」，返回后再点开启。");
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()))); return;
        }
        pending = false; enabling = true; enable.setEnabled(false);
        status.setText("正在开启悬浮入口，尚未连接云端…");
        try { startForegroundService(new Intent(this, MeetingLegacyCallTryOnService.class).setAction(MeetingLegacyCallTryOnService.ACTION_WIDGET_ENABLE)); }
        catch (RuntimeException failure) { enableFailed(); return; }
        enableUntil = SystemClock.elapsedRealtime() + 6000;
        main.post(waitForHost);
    }

    private final Runnable waitForHost = new Runnable() {
        @Override public void run() {
            if (destroyed || !resumed || isFinishing()) return;
            if (MeetingLegacyCallTryOnService.widgetEnabled()) {
                if (rejectBusyCall()) return;
                status.setText("试衣间已就绪，正在打开本地相机。尚未连接云端。");
                // Keep this Activity visible until the camera foreground service is established.
                main.postDelayed(() -> {
                    if (destroyed || !resumed || isFinishing()) return;
                    // The permission sheet has its own launcher task. Put the actual fitting room
                    // in the normal application task so returning from Home does not create a second camera owner.
                    Intent preview = new Intent(WidgetSetupActivity.this, TakuPreviewActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    if (importedReferenceId != null) preview.putExtra(ImportedRealtimeReference.EXTRA_REFERENCE_ID, importedReferenceId);
                    try { startActivity(preview); referenceForwarded = true; finish(); }
                    catch (RuntimeException failure) { enableFailed(); }
                }, 150); return;
            }
            if (SystemClock.elapsedRealtime() >= enableUntil) { enableFailed(); return; }
            main.postDelayed(this, 100);
        }
    };

    private void enableFailed() {
        enabling = false; enable.setEnabled(true);
        status.setText("悬浮入口未能开启。请确认悬浮显示、相机和通知权限，再手动重试。");
    }

    private boolean rejectBusyCall() {
        if (importedReferenceId == null || MeetingLegacyCallTryOnService.mayOpenLocalPreview()) return false;
        ImportedRealtimeReference.discard(importedReferenceId); importedReferenceId = null;
        pending = enabling = false; enable.setEnabled(false);
        status.setText("当前通话仍在使用实时效果，请先停止，再重新分享截图试穿。原通话未改变。");
        return true;
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != PERMISSIONS) return;
        if (grants.length == 0) { pending = false; status.setText("权限申请已取消，可以稍后重新开启。"); return; }
        for (int grant : grants) if (grant != PackageManager.PERMISSION_GRANTED) {
            pending = false; status.setText("需要相机和通知权限，才能显示可随时停止的试衣入口。"); return;
        }
        continueEnable();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString(ImportedRealtimeReference.EXTRA_REFERENCE_ID, importedReferenceId);
        super.onSaveInstanceState(state);
    }
    @Override protected void onDestroy() {
        destroyed = true; main.removeCallbacks(waitForHost);
        if (!referenceForwarded && !isChangingConfigurations()) ImportedRealtimeReference.discard(importedReferenceId);
        super.onDestroy();
    }
}
