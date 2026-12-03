// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.observation;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.agentos.ai.AiClient;
import org.json.JSONObject;
import org.taku.tryon.BuildConfig;
import org.taku.tryon.ui.MeetingLegacyUi;

/** Opt-in and system-controlled grants only. This page never captures images or runs recognition. */
public final class ShoppingObservationSettingsActivity extends Activity {
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private MeetingLegacyUi ui;
    private TextView status;
    private Button ai;
    private Switch enabled;
    private volatile boolean destroyed;
    private boolean checking;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved); ui = new MeetingLegacyUi(this);
        ScrollView scroll = new ScrollView(this); scroll.setBackgroundColor(MeetingLegacyUi.BACKGROUND);
        LinearLayout body = ui.column(); body.setPadding(ui.dp(24), ui.dp(36), ui.dp(24), ui.dp(30)); scroll.addView(body);
        ui.add(body, ui.text("主动试穿建议", 29, MeetingLegacyUi.INK, true)); ui.space(body, 16);
        ui.add(body, ui.text("只在你开启后观察 TikTok 当前视频。同一内容停留 6、8、10 秒时各截一帧，将三帧拼图发送到系统 AI，判断是否值得询问试穿。", 16, MeetingLegacyUi.INK, false));
        ui.space(body, 13);
        ui.add(body, ui.text("截图仅临时保存在内存，不保存到相册或文件。切视频、离开 TikTok、锁屏、手动试穿或打开评论时，会取消当前观察；内容身份不明时不猜测。每 15 分钟最多 12 批识别，建议间隔至少 60 秒，可随时关闭。", 14, MeetingLegacyUi.MUTED, false));
        ui.space(body, 13);
        ui.add(body, ui.text("系统 AI 可能按已配置服务计费。接受建议只会把选中原帧交给框选页；你再次确认后，才会开启前置相机与独立的实时换装服务。", 14, MeetingLegacyUi.MUTED, false));
        if (BuildConfig.MOCK) {
            ui.space(body, 13); ui.add(body, ui.text("模拟构建只验证真实采样和生命周期，三帧后即清理；不调用系统 AI、不展示识别建议，也不产生识别或换装云端费用。", 14, 0xff9c5135, true));
        }
        ui.space(body, 20);
        enabled = new Switch(this); enabled.setText("允许三帧观察与主动建议"); enabled.setTextSize(16);
        enabled.setContentDescription("允许三帧主动试穿观察");
        enabled.setChecked(ShoppingObservationService.enabled(this));
        enabled.setOnCheckedChangeListener((button, value) -> { ShoppingObservationService.setEnabled(this, value); render(); });
        ui.add(body, enabled); ui.space(body, 15);
        Button accessibility = ui.button("手动开启观察辅助服务", true);
        accessibility.setContentDescription("开启主动试穿辅助服务");
        accessibility.setOnClickListener(view -> {
            Intent detail = new Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                    .putExtra(Intent.EXTRA_COMPONENT_NAME, new ComponentName(this, ShoppingObservationService.class));
            if (detail.resolveActivity(getPackageManager()) == null) detail = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            try { startActivity(detail); } catch (RuntimeException unavailable) { status.setText("请到系统无障碍设置手动开启 Taku 主动试穿观察。"); }
        }); ui.add(body, accessibility); ui.space(body, 10);
        ai = ui.button("登记并授权系统 AI", false); ai.setContentDescription("授权主动试穿系统AI");
        ai.setOnClickListener(view -> registerAi(true)); ui.add(body, ai); ui.space(body, 13);
        status = ui.text("", 13, MeetingLegacyUi.MUTED, false); ui.add(body, status);
        ui.space(body, 15);
        Button back = ui.button("返回", false); back.setOnClickListener(view -> finish()); ui.add(body, back);
        setContentView(scroll); render();
    }

    private void registerAi(boolean open) {
        if (checking || destroyed) return;
        checking = true; ai.setEnabled(false); status.setText("正在向系统登记本应用，尚未发送任何截图…");
        worker.execute(() -> {
            boolean registered = false, permitted = false;
            try {
                JSONObject settings = new AiClient(getApplicationContext()).settings();
                registered = true; permitted = settings.optBoolean("enabled");
            } catch (Exception unavailable) { /* No provider response/key in UI. */ }
            final boolean ready = registered, authorized = permitted;
            runOnUiThread(() -> {
                if (destroyed) return;
                checking = false; ai.setEnabled(true);
                if (!ready) { status.setText("系统 AI 暂不可用，请确认 Taku 系统服务已安装后重试。尚未发送截图。"); return; }
                status.setText(authorized ? "本应用已获系统 AI 授权。辅助服务开启后才会按已允许的规则观察。"
                        : "本应用已登记。请在系统 AI 设置中单独授权并配置识别模型。");
                if (open) {
                    try { new AiClient(this).openSettings(); }
                    catch (RuntimeException unavailable) { status.setText("请到 Taku 系统 AI 设置中手动授权本应用。"); }
                }
            });
        });
    }
    private void render() {
        if (status == null || destroyed || checking) return;
        status.setText(!ShoppingObservationService.enabled(this) ? "主动观察已关闭。手动试穿入口可继续独立使用。"
                : ShoppingObservationService.connected() ? "已允许主动观察。仅 TikTok 前台可识别内容会开始计时。"
                : "已记住你的选择，请在系统设置中手动开启此观察辅助服务。");
    }
    @Override protected void onResume() { super.onResume(); render(); }
    @Override protected void onDestroy() { destroyed = true; worker.shutdown(); super.onDestroy(); }
}
