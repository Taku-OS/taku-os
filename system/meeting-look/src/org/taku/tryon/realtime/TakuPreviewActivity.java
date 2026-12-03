// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.app.Activity;
import android.app.Dialog;
import android.app.KeyguardManager;
import android.app.PictureInPictureParams;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Rational;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import org.taku.tryon.MainActivity;
import org.taku.tryon.ui.MeetingLegacyUi;

/** Local camera with the service-owned editor. Only an explicit Start action uploads frames. */
public final class TakuPreviewActivity extends Activity {
    private static final String MEET = "com.google.android.apps.tachyon", WHATSAPP = "com.whatsapp", ZOOM = "us.zoom.videomeetings";
    private static final int PAPER = RealtimeEffectStyle.WALL, INK = RealtimeEffectStyle.INK;
    private static final int MUTED = RealtimeEffectStyle.MUTED;
    private MeetingLegacyUi ui;
    private MeetingLegacyTakuCameraPreview preview;
    private ImageView returned;
    private MeetingLegacyDirectPreviewRenderer<Bitmap> directRenderer;
    private LocalPreviewFrameSource<Bitmap> localSource;
    private boolean pendingLocalOpen, screenReceiverRegistered;
    private LinearLayout root, header, editorHost, cameraFailure;
    private FrameLayout cameraFrame;
    private TextView status, cameraNote, badge, timer, callNote;
    private Button meet, whatsapp, zoom, retry, openEditor, smallWindow;
    private Dialog callDialog, infoDialog;
    private WindowInsets contentInsets;
    private MeetingLegacyCallTryOnService.LocalBinder service;
    private boolean bound, visible, resumed, destroyed, handoff, handoffNavigated, cameraLive, cameraError;
    private boolean enteringPip, pipHadSession;
    private String importedReferenceId;
    private String cameraDetail = "正在准备相机…", localMessage;
    private final Runnable changed = this::render;
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (!Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) return;
            pendingLocalOpen = false; retireLocalSource(); preview.close(null); cameraLive = false;
            cameraDetail = "屏幕已锁定，预览已停止。"; render();
        }
    };
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName component, IBinder binder) {
            service = (MeetingLegacyCallTryOnService.LocalBinder) binder;
            if (visible && resumed && !handoff) requestLocalCamera();
            attachEditor(); deliverImportedReference(); service.addListener(changed);
        }
        @Override public void onServiceDisconnected(ComponentName component) {
            retireLocalSource(); preview.close(null); cameraLive = false; service = null; render();
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved); ui = new MeetingLegacyUi(this);
        importedReferenceId = saved == null ? getIntent().getStringExtra(ImportedRealtimeReference.EXTRA_REFERENCE_ID)
                : saved.getString(ImportedRealtimeReference.EXTRA_REFERENCE_ID);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(PAPER); getWindow().setNavigationBarColor(PAPER);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Own IME insets so the editor stays above the keyboard, with the camera shrinking.
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        root = ui.column(); root.setBackgroundColor(PAPER);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            contentInsets = insets; fitContent(root); return insets;
        });

        header = ui.row(); header.setPadding(ui.dp(20), ui.dp(7), ui.dp(12), ui.dp(8));
        TextView wordmark = text("taku", 25, INK); wordmark.setTypeface(RealtimeEffectStyle.display(this));
        header.addView(wordmark, new LinearLayout.LayoutParams(-2, -2));
        TextView brandDot = text("·", 25, Color.rgb(137, 159, 143));
        LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(-2, -2); dotParams.leftMargin = ui.dp(3);
        header.addView(brandDot, dotParams);
        View divider = new View(this); divider.setBackgroundColor(Color.rgb(210, 212, 210));
        LinearLayout.LayoutParams dividerParams = new LinearLayout.LayoutParams(ui.dp(1), ui.dp(17));
        dividerParams.setMargins(ui.dp(12), 0, ui.dp(12), 0); header.addView(divider, dividerParams);
        header.addView(text("实时效果", 17, INK), new LinearLayout.LayoutParams(0, -2, 1));
        smallWindow = button("小窗", false); smallWindow.setTextSize(12);
        smallWindow.setContentDescription("小窗预览");
        smallWindow.setOnClickListener(view -> enterSmallWindow());
        header.addView(smallWindow, new LinearLayout.LayoutParams(ui.dp(62), ui.dp(40)));
        Button info = iconButton("ⓘ", "预览说明与连接设置"); info.setTextSize(20);
        info.setOnClickListener(view -> showInformation());
        header.addView(info, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        Button close = iconButton("×", "关闭 Taku 实时效果并停止预览");
        close.setOnClickListener(view -> closeFittingRoom());
        header.addView(close, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        root.addView(header, new LinearLayout.LayoutParams(-1, ui.dp(64)));

        cameraFrame = new FrameLayout(this);
        FrameLayout frame = cameraFrame;
        frame.setBackground(ui.rounded(Color.rgb(35, 38, 36), 0, 12)); frame.setClipToOutline(true);
        preview = new MeetingLegacyTakuCameraPreview(this, (detail, showingFrames) -> {
            cameraDetail = detail; cameraLive = showingFrames;
            cameraError = !showingFrames && !detail.startsWith("正在") && !detail.startsWith("Opening");
            if (cameraError) retireLocalSource();
            render();
        }, true);
        frame.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        returned = new ImageView(this); returned.setScaleType(ImageView.ScaleType.FIT_CENTER);
        returned.setBackgroundColor(Color.rgb(35, 38, 36)); returned.setVisibility(View.INVISIBLE);
        returned.setContentDescription("Taku 换角色实时预览");
        frame.addView(returned, new FrameLayout.LayoutParams(-1, -1));
        directRenderer = new MeetingLegacyDirectPreviewRenderer<>(TakuPreviewActivity::decodeReturnedFrame,
                new MeetingLegacyDirectPreviewRenderer.Display<Bitmap>() {
                    public void show(Bitmap bitmap) { returned.setImageBitmap(bitmap); returned.setVisibility(View.VISIBLE); }
                    public void clear() { returned.setVisibility(View.INVISIBLE); returned.setImageDrawable(null); }
                    public void release(Bitmap bitmap) { if (!bitmap.isRecycled()) bitmap.recycle(); }
                }, task -> root.post(task));
        localSource = new LocalPreviewFrameSource<>(preview::latestDirectFrame, directRenderer);
        badge = text("本地预览", 10, Color.WHITE);
        badge.setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6));
        badge.setBackground(ui.rounded(Color.argb(120, 23, 24, 23), 0, 12));
        FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        badgeParams.setMargins(ui.dp(13), ui.dp(13), ui.dp(13), ui.dp(13)); frame.addView(badge, badgeParams);
        timer = text("", 10, Color.WHITE);
        timer.setPadding(ui.dp(9), ui.dp(6), ui.dp(9), ui.dp(6));
        timer.setBackground(ui.rounded(Color.argb(120, 23, 24, 23), 0, 12));
        FrameLayout.LayoutParams timerParams = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        timerParams.setMargins(ui.dp(13), ui.dp(13), ui.dp(13), ui.dp(13)); frame.addView(timer, timerParams);

        cameraFailure = ui.column(); cameraFailure.setGravity(Gravity.CENTER);
        cameraFailure.setPadding(ui.dp(22), ui.dp(22), ui.dp(22), ui.dp(22));
        cameraFailure.setBackground(ui.rounded(Color.argb(225, 35, 38, 36), 0, 12));
        cameraNote = text("", 12, Color.WHITE); cameraNote.setGravity(Gravity.CENTER);
        cameraNote.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE); ui.add(cameraFailure, cameraNote);
        retry = button("重新打开相机", false); retry.setTextSize(12);
        retry.setOnClickListener(view -> {
            localMessage = null; cameraLive = false; cameraError = false; render();
            retireLocalSource();
            preview.close(() -> { if (visible && resumed && !destroyed && !handoff) requestLocalCamera(); });
        });
        LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(-2, ui.dp(44));
        retryParams.topMargin = ui.dp(13); retryParams.gravity = Gravity.CENTER_HORIZONTAL;
        cameraFailure.addView(retry, retryParams);
        FrameLayout.LayoutParams failureParams = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
        failureParams.setMargins(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(18)); frame.addView(cameraFailure, failureParams);

        status = text("", 12, Color.WHITE); status.setGravity(Gravity.CENTER);
        status.setPadding(ui.dp(14), ui.dp(11), ui.dp(14), ui.dp(11));
        status.setBackground(ui.rounded(Color.argb(220, 23, 24, 23), 0, 9));
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        FrameLayout.LayoutParams statusParams = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        statusParams.setMargins(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12)); frame.addView(status, statusParams);
        LinearLayout.LayoutParams cameraParams = new LinearLayout.LayoutParams(-1, 0, 1);
        cameraParams.setMargins(ui.dp(15), 0, ui.dp(15), 0); root.addView(frame, cameraParams);

        editorHost = ui.column(); root.addView(editorHost, new LinearLayout.LayoutParams(-1, -2));
        openEditor = button("打开效果面板", true);
        openEditor.setOnClickListener(view -> {
            if (service != null && attachEditor()) return;
            startActivity(new Intent(this, WidgetSetupActivity.class));
        });
        LinearLayout.LayoutParams editorParams = new LinearLayout.LayoutParams(-1, ui.dp(50));
        editorParams.setMargins(ui.dp(20), ui.dp(18), ui.dp(20), ui.dp(18)); root.addView(openEditor, editorParams);
        openEditor.setVisibility(View.GONE);
        setContentView(root); root.requestApplyInsets();
        WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) bars.setSystemBarsAppearance(WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS |
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        render();
    }

    @Override protected void onStart() {
        super.onStart();
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED);
        else registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        screenReceiverRegistered = true;
        bound = bindService(new Intent(this, MeetingLegacyCallTryOnService.class), connection, BIND_AUTO_CREATE);
        if (!bound) openEditor.setVisibility(View.VISIBLE);
    }

    @Override protected void onResume() {
        super.onResume(); visible = true; resumed = true;
        if (!handoff && !MeetingLegacyCallTryOnService.mayOpenLocalPreview()
                && !"stopping".equals(MeetingLegacyCallTryOnService.snapshot().state)) { refuseBusyCall(); return; }
        if (!handoff && service != null) requestLocalCamera();
        if (service != null) attachEditor();
        deliverImportedReference();
        render();
    }

    @Override protected void onPause() {
        resumed = false;
        // Home can pause this Activity before onStop. Cancel before a queued close callback can
        // launch the destination and bring a camera screen back over the user's Home action.
        if (handoff && !handoffNavigated) {
            handoff = false;
            if (service != null) service.stop();
        }
        if (!smallPresentation()) {
            pendingLocalOpen = false; retireLocalSource(); preview.close(null); cameraLive = false;
        }
        render(); super.onPause();
    }

    @Override protected void onStop() {
        visible = false;
        dismissDialogs();
        // PiP pauses this Activity without stopping it. A hidden/closed window still releases ownership.
        pendingLocalOpen = false; retireLocalSource(); preview.close(null); cameraLive = false;
        if (service != null) {
            service.detachEditor(editorHost);
            if (handoff && !handoffNavigated) { handoff = false; service.stop(); }

            service.removeListener(changed);
        }
        if (bound) { unbindService(connection); bound = false; }
        service = null;
        if (screenReceiverRegistered) { unregisterReceiver(screenOff); screenReceiverRegistered = false; }
        super.onStop();
    }

    @Override protected void onDestroy() {
        destroyed = true; dismissDialogs(); retireLocalSource();
        if (localSource != null) localSource.close(); preview.dispose();
        if (!isChangingConfigurations()) ImportedRealtimeReference.discard(importedReferenceId);
        super.onDestroy();
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString(ImportedRealtimeReference.EXTRA_REFERENCE_ID, importedReferenceId);
        super.onSaveInstanceState(state);
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent); setIntent(intent);
        String incoming = intent.getStringExtra(ImportedRealtimeReference.EXTRA_REFERENCE_ID);
        if (incoming != null) {
            if (!incoming.equals(importedReferenceId)) ImportedRealtimeReference.discard(importedReferenceId);
            importedReferenceId = incoming; deliverImportedReference();
        }
    }
    private void deliverImportedReference() {
        if (importedReferenceId == null || service == null || !resumed || destroyed || handoff || smallPresentation()) return;
        String id = importedReferenceId; importedReferenceId = null;
        getIntent().removeExtra(ImportedRealtimeReference.EXTRA_REFERENCE_ID);
        try {
            localMessage = service.importReference(id);
            if (localMessage == null) localMessage = "截图衣服已准备好，点击「开始预览」查看实时试穿。";
        } catch (RuntimeException unavailable) { localMessage = "截图衣服暂时无法载入，请重新分享图片。"; }
        finally { ImportedRealtimeReference.discard(id); }
        render();
    }

    private void refuseBusyCall() {
        ImportedRealtimeReference.discard(importedReferenceId); importedReferenceId = null;
        android.widget.Toast.makeText(this, "当前通话仍在使用实时效果，请先停止后再试穿截图。", android.widget.Toast.LENGTH_LONG).show();
        // No previewVisible()/previewHidden() calls: this Activity never acquired the existing call.
        handoffNavigated = handoff = true;
        preview.close(null); finish();
    }
    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (localSource != null) localSource.invalidatePresentation();
        preview.updateTransform();
    }

    private void fitContent(LinearLayout root) {
        if (smallPresentation()) { root.setPadding(0, 0, 0, 0); return; }
        if (contentInsets == null) return;
        android.graphics.Insets bars = contentInsets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        int bottom = Math.max(bars.bottom, contentInsets.getInsets(WindowInsets.Type.ime()).bottom);
        if (root.getPaddingLeft() != bars.left || root.getPaddingTop() != bars.top ||
                root.getPaddingRight() != bars.right || root.getPaddingBottom() != bottom)
            root.setPadding(bars.left, bars.top, bars.right, bottom);
    }

    private void requestLocalCamera() {
        if (destroyed || !visible || !resumed || handoff || service == null || localSource == null) return;
        PowerManager power = getSystemService(PowerManager.class);
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        if (power == null || !power.isInteractive() || keyguard != null && keyguard.isDeviceLocked()) {
            pendingLocalOpen = false; retireLocalSource(); preview.close(null); cameraLive = false;
            cameraDetail = "解锁手机后，返回 Taku 重新打开预览。"; return;
        }
        if ("stopping".equals(service.snapshot().state)) {
            pendingLocalOpen = true; cameraDetail = "正在结束上一轮预览…"; cameraError = false; return;
        }
        localSource.visible();
        if (!service.previewVisible(localSource)) {
            localSource.hidden(); pendingLocalOpen = false; refuseBusyCall(); return;
        }
        pendingLocalOpen = false; preview.start();
    }

    private void retireLocalSource() {
        if (localSource == null) return;
        localSource.hidden();
        if (service != null) service.previewHidden(localSource);
    }

    private static Bitmap decodeReturnedFrame(byte[] jpeg, int width, int height) {
        BitmapFactory.Options options = new BitmapFactory.Options(); options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        if (!"image/jpeg".equals(options.outMimeType) || options.outWidth != width || options.outHeight != height
                || width < 1 || height < 1 || width > MeetingLegacyDirectPreviewRenderer.MAX_EDGE || height > MeetingLegacyDirectPreviewRenderer.MAX_EDGE) return null;
        options.inJustDecodeBounds = false; options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        if (bitmap != null && (bitmap.getWidth() != width || bitmap.getHeight() != height)) { bitmap.recycle(); return null; }
        return bitmap;
    }

    private TextView text(String label, int size, int color) {
        TextView result = ui.text(label, size, color, false); result.setTypeface(RealtimeEffectStyle.body(this)); return result;
    }

    private Button button(String label, boolean primary) {
        Button result = ui.button(label, primary); result.setTypeface(RealtimeEffectStyle.body(this));
        result.setTextColor(primary ? Color.WHITE : INK);
        result.setBackground(ui.rounded(primary ? INK : Color.WHITE, primary ? 0 : RealtimeEffectStyle.LINE, 7));
        result.setMinHeight(0); result.setMinimumHeight(0); return result;
    }

    private Button iconButton(String label, String description) {
        Button result = button(label, false); result.setTextSize(26);
        result.setBackgroundColor(Color.TRANSPARENT); result.setPadding(0, 0, 0, 0);
        result.setMinWidth(0); result.setMinimumWidth(0); result.setContentDescription(description); return result;
    }

    private boolean attachEditor() {
        if (service == null || destroyed || handoff) return false;
        boolean attached = service.attachEditor(editorHost, this::showCallChoices);
        openEditor.setVisibility(attached ? View.GONE : View.VISIBLE); return attached;
    }

    private void render() {
        if (destroyed || status == null) return;
        if (pendingLocalOpen && visible && resumed && !handoff && service != null
                && !"stopping".equals(service.snapshot().state)) requestLocalCamera();
        if (service != null && visible && !handoff && editorHost.getChildCount() == 0 && MeetingLegacyCallTryOnService.widgetEnabled())
            attachEditor();
        boolean small = smallPresentation();
        openEditor.setVisibility(!small && editorHost.getChildCount() == 0 && !handoff ? View.VISIBLE : View.GONE);
        ui.enable(openEditor, visible && resumed && !handoff);
        MeetingLegacyCallTryOnService.Snapshot snapshot = service == null ? MeetingLegacyCallTryOnService.snapshot() : service.snapshot();
        if (small && snapshot.active) pipHadSession = true;
        if (small && pipHadSession && !snapshot.active && !"stopping".equals(snapshot.state)) {
            closeFittingRoom(); return;
        }
        // Restoration/deadline errors are asynchronous. Never leave the screen stuck in a handoff spinner.
        if (handoff && !handoffNavigated && !snapshot.active) {
            handoff = false; localMessage = snapshot.detail;
            if (visible && resumed) preview.start();
        }
        boolean ready = readyForHandoff(snapshot);
        ui.enable(smallWindow, visible && resumed && service != null && cameraLive && !cameraError
                && !handoff && !small && (!snapshot.active || snapshot.previewSession && "preview".equals(snapshot.phase))
                && !"stopping".equals(snapshot.state));
        badge.setText(handoff ? "正在交接相机" : snapshot.updatePending ? "正在更新效果" : ready ? "实时效果" : "本地预览");
        boolean waiting = "starting".equals(snapshot.state) || "waiting_camera".equals(snapshot.state) ||
                "handoff_waiting".equals(snapshot.state) || "handoff_preparing".equals(snapshot.state);
        timer.setVisibility(snapshot.active ? View.VISIBLE : View.GONE);
        timer.setText((waiting ? "等待 " : "") + (waiting ? snapshot.waitingSeconds : snapshot.phaseRemainingSeconds) + " 秒");
        cameraNote.setText(cameraDetail); cameraFailure.setVisibility(cameraError && !handoff ? View.VISIBLE : View.GONE);
        ui.enable(retry, visible && resumed && !handoff);
        status.setText(small ? (cameraError ? cameraDetail : snapshot.active && !ready ? snapshot.detail : "")
                : localMessage != null ? localMessage : handoff ? "正在准备通话，请稍候…" : "");
        status.setVisibility(small ? cameraError || snapshot.active && !ready ? View.VISIBLE : View.GONE
                : localMessage != null || handoff ? View.VISIBLE : View.GONE);
        if (meet != null) ui.enable(meet, visible && resumed && ready && service != null && !handoff);
        if (whatsapp != null) ui.enable(whatsapp, visible && resumed && ready && service != null && !handoff);
        if (zoom != null) ui.enable(zoom, visible && resumed && ready && service != null && !handoff);
        if (callNote != null) callNote.setText(ready ?
                "交接后请在 25 秒内打开通话相机。通话另测最多 60 秒，包含入会前预览，费用会增加。" :
                "当前效果尚未就绪或已结束，请返回预览。");
    }

    private boolean smallPresentation() { return enteringPip || isInPictureInPictureMode(); }

    private void enterSmallWindow() {
        if (!visible || !resumed || destroyed || isFinishing() || handoff || service == null
                || !cameraLive || cameraError || smallPresentation()) return;
        MeetingLegacyCallTryOnService.Snapshot snapshot = service.snapshot();
        if (!MeetingLegacyCallTryOnService.mayOpenLocalPreview()) return;
        if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            localMessage = "当前设备不支持小窗预览，请继续在这里试穿。"; render(); return;
        }
        dismissDialogs();
        View focused = getCurrentFocus();
        if (focused != null) {
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focused.getWindowToken(), 0);
            focused.clearFocus();
        }
        Rect source = new Rect(); cameraFrame.getGlobalVisibleRect(source);
        PictureInPictureParams.Builder params = new PictureInPictureParams.Builder().setAspectRatio(new Rational(3, 4));
        if (!source.isEmpty()) params.setSourceRectHint(source);
        if (Build.VERSION.SDK_INT >= 31) params.setAutoEnterEnabled(false).setSeamlessResizeEnabled(true);
        enteringPip = true; pipHadSession = snapshot.active; applyWindowPresentation();
        try {
            if (!enterPictureInPictureMode(params.build())) pipFailed();
        } catch (RuntimeException unavailable) { pipFailed(); }
        // A denied/interrupted transition must not leave the full-screen editor hidden.
        root.postDelayed(() -> { if (!destroyed && enteringPip && !isInPictureInPictureMode()) pipFailed(); }, 3000);
    }

    private void pipFailed() {
        enteringPip = false; pipHadSession = false;
        if (!resumed) { pendingLocalOpen = false; retireLocalSource(); preview.close(null); cameraLive = false; }
        localMessage = "小窗未能打开，当前预览已保留。可在系统设置中允许画中画后重试。";
        applyWindowPresentation(); render();
    }

    @Override public void onPictureInPictureModeChanged(boolean inPip, Configuration configuration) {
        super.onPictureInPictureModeChanged(inPip, configuration);
        enteringPip = false;
        if (!inPip) pipHadSession = false;
        applyWindowPresentation(); render();
        if (!inPip) deliverImportedReference();
    }

    private void applyWindowPresentation() {
        if (root == null) return;
        boolean small = smallPresentation();
        header.setVisibility(small ? View.GONE : View.VISIBLE);
        editorHost.setVisibility(small ? View.GONE : View.VISIBLE);
        if (small) openEditor.setVisibility(View.GONE);
        LinearLayout.LayoutParams layout = (LinearLayout.LayoutParams) cameraFrame.getLayoutParams();
        layout.setMargins(small ? 0 : ui.dp(15), 0, small ? 0 : ui.dp(15), 0);
        cameraFrame.setLayoutParams(layout);
        fitContent(root); preview.updateTransform();
    }

    private static boolean readyForHandoff(MeetingLegacyCallTryOnService.Snapshot value) {
        return value.active && !value.updatePending && value.previewSession && "preview".equals(value.phase) && "running".equals(value.state) && value.returnedFrames > 0 && value.remainingSeconds > 0;
    }

    private void showCallChoices() {
        if (service != null && service.localPreviewSession()) {
            localMessage = "当前角色效果只在 Taku 预览中显示，尚不能带入 Zoom 或其他通话。"; render(); return;
        }
        if (!visible || !resumed || handoff || service == null || !readyForHandoff(service.snapshot()) ||
                callDialog != null && callDialog.isShowing()) return;
        LinearLayout content = dialogContent("带入通话", "选择应用，带着当前效果见面。");
        callDialog = new Dialog(this);
        meet = callChoice("Google Meet    ↗", RealtimeEffectStyle.MIST);
        meet.setOnClickListener(view -> { callDialog.dismiss(); handoffTo(MEET); });
        whatsapp = callChoice("WhatsApp    ↗", RealtimeEffectStyle.SAGE);
        whatsapp.setOnClickListener(view -> { callDialog.dismiss(); handoffTo(WHATSAPP); });
        zoom = callChoice("Zoom · 角色会议测试    ↗", RealtimeEffectStyle.MIST);
        zoom.setOnClickListener(view -> { callDialog.dismiss(); handoffTo(ZOOM); });
        ui.add(content, meet); ui.space(content, 9); ui.add(content, whatsapp); ui.space(content, 9); ui.add(content, zoom); ui.space(content, 12);
        ui.add(content, text("Zoom 请先登录并准备好会议。这里只打开客户端，请自行选会议，并在 25 秒内打开相机预览。", 11, MUTED)); ui.space(content, 18);
        callNote = text("", 11, MUTED); ui.add(content, callNote); ui.space(content, 13);
        Button cancel = button("返回预览", false); cancel.setOnClickListener(view -> callDialog.dismiss());
        ui.add(content, cancel); render(); showDialog(callDialog, content);
    }

    private Button callChoice(String label, int tint) {
        Button result = button(label, false); result.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        result.setPadding(ui.dp(16), ui.dp(15), ui.dp(16), ui.dp(15)); result.setTextSize(15);
        result.setBackground(ui.rounded(tint, 0, 12)); result.setMinHeight(ui.dp(56)); return result;
    }

    private void showInformation() {
        if (!visible || !resumed || handoff || infoDialog != null && infoDialog.isShowing()) return;
        LinearLayout content = dialogContent("关于实时效果", "在 Taku 中预览换角色效果。");
        addInformation(content, "本地相机", "打开页面只显示本地相机。点击开始预览后，才会把画面和所选参考图发送至当前选择的模型服务处理。");
        addInformation(content, "预览与费用", "点击开始后按处理时长计费，每轮预览最多 60 秒。停止、离开页面或关闭小窗都会结束本轮处理；重新开始会创建新一轮。");
        addInformation(content, "小窗试穿", "点击右上角“小窗”后，可切回购物或直播应用。小窗沿用同一相机和本轮计时；关闭小窗会停止。普通 Home 离开仍会停止。");
        addInformation(content, "通话", "当前角色效果只在 Taku 预览中显示，尚不能带入 Zoom、WhatsApp 或 Google Meet。");
        infoDialog = new Dialog(this);
        Button settings = button("连接设置", false);
        settings.setOnClickListener(view -> { infoDialog.dismiss(); startActivity(new Intent(this, MainActivity.class)); });
        ui.add(content, settings); ui.space(content, 10);
        Button done = button("知道了", true); done.setOnClickListener(view -> infoDialog.dismiss()); ui.add(content, done);
        showDialog(infoDialog, content);
    }

    private LinearLayout dialogContent(String title, String subtitle) {
        LinearLayout content = ui.column(); content.setPadding(ui.dp(22), ui.dp(22), ui.dp(22), ui.dp(20));
        content.setBackground(ui.rounded(Color.WHITE, RealtimeEffectStyle.LINE, 22));
        TextView heading = text(title, 23, INK); heading.setTypeface(RealtimeEffectStyle.display(this)); ui.add(content, heading);
        ui.space(content, 7); ui.add(content, text(subtitle, 12, MUTED)); ui.space(content, 22); return content;
    }

    private void addInformation(LinearLayout content, String title, String description) {
        ui.add(content, text(title, 14, INK)); ui.space(content, 6);
        ui.add(content, text(description, 12, MUTED)); ui.space(content, 19);
    }

    private void showDialog(Dialog dialog, LinearLayout content) {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        ScrollView scroll = new ScrollView(this); scroll.setVerticalScrollBarEnabled(false); scroll.addView(content);
        dialog.setContentView(scroll); dialog.setCanceledOnTouchOutside(true); dialog.show();
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams params = window.getAttributes(); params.dimAmount = .38f;
            params.width = Math.min(ui.dp(370), getWindowManager().getCurrentWindowMetrics().getBounds().width() - ui.dp(28));
            params.height = WindowManager.LayoutParams.WRAP_CONTENT; params.gravity = Gravity.CENTER; window.setAttributes(params);
        }
    }

    private void dismissDialogs() {
        if (callDialog != null) { callDialog.dismiss(); callDialog = null; }
        if (infoDialog != null) { infoDialog.dismiss(); infoDialog = null; }
        meet = null; whatsapp = null; zoom = null; callNote = null;
    }

    private void handoffTo(String target) {
        if (!visible || !resumed || handoff || service == null || service.localPreviewSession()
                || !readyForHandoff(service.snapshot())) return;
        // No arbitrary package, URI, extras, meeting code or call action can reach this navigation path.
        if (!RealtimeCallTargets.allowed(target)) return;
        Intent launch = getPackageManager().getLaunchIntentForPackage(target);
        if (launch == null || launch.getComponent() == null || !target.equals(launch.getComponent().getPackageName())) {
            localMessage = "当前设备尚未安装 " + RealtimeCallTargets.label(target) + "，请先安装后再试。";
            render(); return;
        }
        launch.setAction(Intent.ACTION_MAIN); launch.addCategory(Intent.CATEGORY_LAUNCHER);
        launch.setData(null); launch.replaceExtras((Bundle) null);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        MeetingLegacyCallTryOnService.LocalBinder owner = service;
        handoff = true; handoffNavigated = false; localMessage = null; render();
        boolean accepted = owner.prepareHandoff(() -> {
            if (destroyed || !visible || !resumed || !handoff) { owner.stop(); return; }
            preview.close(() -> {
                if (destroyed || !visible || !resumed || !handoff) { owner.stop(); return; }
                if (!owner.completeHandoff()) { handoffFailed("本轮已结束，请重新试穿后再进入通话。", owner); return; }
                try { handoffNavigated = true; startActivity(launch); finish(); }
                catch (RuntimeException failure) { handoffFailed("无法打开通话应用，试穿已停止。你可以重新试穿后再试。", owner); }
            });
        });
        if (!accepted) handoffFailed("当前试穿尚未准备好，请等待效果出现后再试。", owner);
    }

    private void handoffFailed(String message, MeetingLegacyCallTryOnService.LocalBinder owner) {
        handoff = false; handoffNavigated = false; owner.stop(); localMessage = message;
        if (visible && resumed && !destroyed) requestLocalCamera(); render();
    }

    private void closeFittingRoom() {
        pendingLocalOpen = false; retireLocalSource();
        try { startService(new Intent(this, MeetingLegacyCallTryOnService.class).setAction(MeetingLegacyCallTryOnService.ACTION_WIDGET_DISABLE)); }
        catch (RuntimeException ignored) { }
        preview.close(null); finish();
    }
}
