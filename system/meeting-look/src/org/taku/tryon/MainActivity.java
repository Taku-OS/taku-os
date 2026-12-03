// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.taku.tryon.ui.MeetingLegacyUi;
import org.taku.tryon.data.XmaxKeyStore;
import org.taku.tryon.realtime.MeetingLegacyCallTryOnService;
import org.taku.tryon.realtime.RealtimeProviderSelector;

import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Native, ordinary-UID UI. All business actions are delegated to AppRuntime. */
public final class MainActivity extends Activity {
    private static final int PICK_PERSON = 4101, PICK_GARMENT = 4102;
    private final ExecutorService images = Executors.newSingleThreadExecutor();
    private final Runnable listener = this::render;
    private AppRuntime runtime;
    private MeetingLegacyUi ui;
    private PhotoSlot person, garment;
    private LinearLayout mockBanner, statusCard, resultCard, historyCard, historyRows;
    private TextView keyStatus, xmaxKeyStatus, error, statusTitle, statusBody, resultNote;
    private Button xmaxKeyButton;
    private RealtimeProviderSelector providerSelector;
    private Button keyButton, prepareButton, refreshButton, saveButton, shareButton, newButton;
    private ProgressBar progress;
    private ImageView resultImage;
    private String resultImageUri = "";
    private int resultVersion;
    private boolean listening, resumed;
    private boolean preparePending;
    private String previousConfirmationId = "";
    private AlertDialog keyDialog, xmaxKeyDialog, confirmationDialog, newDraftDialog;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        runtime = AppRuntime.get(getApplicationContext());
        ui = new MeetingLegacyUi(this);
        getWindow().setStatusBarColor(MeetingLegacyUi.BACKGROUND);
        getWindow().setNavigationBarColor(MeetingLegacyUi.BACKGROUND);
        buildScreen();
        // setContentView must create the DecorView before Window can supply its controller.
        WindowInsetsController bars = getWindow().getInsetsController();
        if (bars != null) bars.setSystemBarsAppearance(
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        render();
    }

    @Override protected void onStart() {
        super.onStart();
        if (!listening) { runtime.addListener(listener); listening = true; }
        render();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        render();
    }

    @Override protected void onPause() {
        resumed = false;
        clearPendingPreparation();
        if (keyDialog != null) keyDialog.dismiss();
        if (xmaxKeyDialog != null) xmaxKeyDialog.dismiss();
        if (confirmationDialog != null) confirmationDialog.dismiss();
        super.onPause();
    }

    @Override protected void onStop() {
        clearPendingPreparation();
        if (confirmationDialog != null) confirmationDialog.dismiss();
        if (listening) { runtime.removeListener(listener); listening = false; }
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (keyDialog != null) keyDialog.dismiss();
        if (xmaxKeyDialog != null) xmaxKeyDialog.dismiss();
        if (confirmationDialog != null) confirmationDialog.dismiss();
        if (newDraftDialog != null) newDraftDialog.dismiss();
        images.shutdownNow();
        super.onDestroy();
    }

    private void buildScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(MeetingLegacyUi.BACKGROUND);
        scroll.setClipToPadding(false);
        LinearLayout content = ui.column();
        content.setPadding(ui.dp(20), ui.dp(24), ui.dp(20), ui.dp(24));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(MeetingLegacyUi.BACKGROUND);
        frame.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        frame.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            frame.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        setContentView(frame);

        ui.add(content, ui.text("TAKU  /  试衣间", 13, MeetingLegacyUi.ACCENT, true));
        ui.space(content, 14);
        ui.add(content, ui.text("先试试，再决定。", 29, MeetingLegacyUi.INK, true));
        ui.space(content, 9);
        ui.add(content, ui.text("选一张人物照和衣服商品图，看看新的搭配。", 15, MeetingLegacyUi.MUTED, false));
        ui.space(content, 20);

        mockBanner = ui.card();
        mockBanner.setBackground(ui.rounded(Color.rgb(255, 245, 218), Color.rgb(235, 213, 157), 16));
        ui.add(mockBanner, ui.text("模拟预览 · 不调用真实模型", 15, Color.rgb(120, 79, 16), true));
        ui.space(mockBanner, 5);
        ui.add(mockBanner, ui.text("图片与任务结果用于功能演示，不产生 fal 费用。", 13, Color.rgb(133, 105, 48), false));
        if (BuildConfig.MOCK) {
            ui.space(mockBanner, 12);
            Button demo = ui.button("载入演示图片", false);
            demo.setOnClickListener(view -> runtime.loadDemo());
            ui.add(mockBanner, demo);
        }
        ui.add(content, mockBanner);
        ui.space(content, 16);

        LinearLayout account = ui.card();
        LinearLayout keyRow = ui.row();
        LinearLayout keyCopy = ui.column();
        ui.add(keyCopy, ui.text("你的 fal 连接", 16, MeetingLegacyUi.INK, true));
        keyStatus = ui.text("尚未配置 API key", 13, MeetingLegacyUi.MUTED, false);
        ui.space(keyCopy, 6); ui.add(keyCopy, keyStatus);
        keyRow.addView(keyCopy, new LinearLayout.LayoutParams(0, -2, 1));
        keyButton = ui.button("设置", false);
        keyButton.setOnClickListener(view -> showKeyDialog());
        keyRow.addView(keyButton, new LinearLayout.LayoutParams(ui.dp(78), ui.dp(46)));
        ui.add(account, keyRow);
        ui.add(content, account);
        ui.space(content, 12);
        LinearLayout realtime = ui.card();
        ui.add(realtime, ui.text("实时效果模型", 16, MeetingLegacyUi.INK, true)); ui.space(realtime, 8);
        providerSelector = new RealtimeProviderSelector(this, ui, this::showXmaxKeyDialog);
        ui.add(realtime, providerSelector); ui.space(realtime, 8);
        LinearLayout xmaxRow = ui.row();
        xmaxKeyStatus = ui.text("", 12, MeetingLegacyUi.MUTED, false);
        xmaxRow.addView(xmaxKeyStatus, new LinearLayout.LayoutParams(0, -2, 1));
        xmaxKeyButton = ui.button("XMax 密钥", false); xmaxKeyButton.setTextSize(12);
        xmaxKeyButton.setOnClickListener(view -> showXmaxKeyDialog());
        xmaxRow.addView(xmaxKeyButton, new LinearLayout.LayoutParams(-2, ui.dp(46)));
        ui.add(realtime, xmaxRow); ui.add(content, realtime); ui.space(content, 12);
        Button widget = ui.button("实时效果 · 手机角色预览", true);
        widget.setOnClickListener(view -> startActivity(new Intent(this, org.taku.tryon.realtime.WidgetSetupActivity.class)));
        ui.add(content, widget);
        ui.space(content, 10);
        Button callTryOn = ui.button("通话实时换装", false);
        callTryOn.setOnClickListener(view -> startActivity(new Intent(this, org.taku.tryon.realtime.CallTryOnActivity.class)));
        ui.add(content, callTryOn);
        ui.space(content, 24);

        ui.add(content, ui.text("01  准备照片", 17, MeetingLegacyUi.INK, true));
        ui.space(content, 12);
        LinearLayout photoRow = ui.row();
        photoRow.setGravity(Gravity.TOP);
        person = new PhotoSlot("人物照片", "清晰、正面、尽量完整", PICK_PERSON);
        garment = new PhotoSlot("衣服商品图", "衣服清晰，背景简单", PICK_GARMENT);
        photoRow.addView(person.card, new LinearLayout.LayoutParams(0, -2, 1));
        View gap = new View(this);
        photoRow.addView(gap, new LinearLayout.LayoutParams(ui.dp(12), 1));
        photoRow.addView(garment.card, new LinearLayout.LayoutParams(0, -2, 1));
        ui.add(content, photoRow);
        ui.space(content, 10);
        ui.add(content, ui.text("选图后先在本机准备；确认生成时才上传。", 13, MeetingLegacyUi.MUTED, false));
        ui.space(content, 18);
        prepareButton = ui.button("开始试穿", true);
        prepareButton.setOnClickListener(view -> startTryOn());
        ui.add(content, prepareButton);

        error = ui.text("", 14, Color.rgb(155, 55, 43), false);
        error.setPadding(ui.dp(2), ui.dp(12), ui.dp(2), ui.dp(2));
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(content, error);
        ui.space(content, 16);

        statusCard = ui.card();
        LinearLayout statusHeading = ui.row();
        progress = new ProgressBar(this);
        statusHeading.addView(progress, new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24)));
        statusTitle = ui.text("", 17, MeetingLegacyUi.INK, true);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, -2, 1);
        titleParams.leftMargin = ui.dp(10);
        statusHeading.addView(statusTitle, titleParams);
        ui.add(statusCard, statusHeading);
        statusBody = ui.text("", 14, MeetingLegacyUi.MUTED, false);
        ui.space(statusCard, 10); ui.add(statusCard, statusBody);
        refreshButton = ui.button("查询原任务", false);
        refreshButton.setOnClickListener(view -> runtime.refresh());
        ui.space(statusCard, 14); ui.add(statusCard, refreshButton);
        ui.add(content, statusCard);
        ui.space(content, 16);

        resultCard = ui.card();
        ui.add(resultCard, ui.text("02  试穿效果", 17, MeetingLegacyUi.INK, true));
        ui.space(resultCard, 14);
        resultImage = new ImageView(this);
        resultImage.setContentDescription("AI 生成的试穿效果图");
        resultImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        resultImage.setBackground(ui.rounded(MeetingLegacyUi.BACKGROUND, 0, 12));
        resultCard.addView(resultImage, new LinearLayout.LayoutParams(-1, ui.dp(390)));
        ui.space(resultCard, 14);
        LinearLayout actions = ui.row();
        saveButton = ui.button("保存到相册", true);
        saveButton.setOnClickListener(view -> runtime.exportResult());
        shareButton = ui.button("分享图片", false);
        shareButton.setOnClickListener(view -> shareResult());
        actions.addView(saveButton, new LinearLayout.LayoutParams(0, -2, 1));
        View actionGap = new View(this);
        actions.addView(actionGap, new LinearLayout.LayoutParams(ui.dp(10), 1));
        actions.addView(shareButton, new LinearLayout.LayoutParams(0, -2, 1));
        ui.add(resultCard, actions);
        resultNote = ui.text("AI 效果仅供搭配参考，不代表真实尺码或合身程度。", 12, MeetingLegacyUi.MUTED, false);
        ui.space(resultCard, 12); ui.add(resultCard, resultNote);
        ui.add(content, resultCard);

        newButton = ui.button("开始新的试穿", false);
        newButton.setOnClickListener(view -> startNewDraft());
        ui.space(content, 12); ui.add(content, newButton);

        historyCard = ui.card();
        ui.add(historyCard, ui.text("最近记录", 16, MeetingLegacyUi.INK, true));
        historyRows = ui.column();
        ui.space(historyCard, 10); ui.add(historyCard, historyRows);
        ui.space(content, 20); ui.add(content, historyCard);
        ui.space(content, 20);
        ui.add(content, ui.text("照片试穿 · 由你决定每一次生成", 12, MeetingLegacyUi.MUTED, false));
    }

    private void render() {
        if (isFinishing() || isDestroyed() || runtime == null || person == null) return;
        JSONObject state = runtime.state();
        boolean busy = state.optBoolean("busy");
        boolean mock = BuildConfig.MOCK || state.optBoolean("mock");
        boolean configured = state.optBoolean("keyConfigured", runtime.hasKey());
        boolean callActive = MeetingLegacyCallTryOnService.snapshot().active;
        mockBanner.setVisibility(mock ? View.VISIBLE : View.GONE);
        keyStatus.setText(mock ? "模拟模式，无需 API key" : configured ? "已配置 · 密钥已隐藏" : "尚未配置 API key");
        keyButton.setText(configured ? "管理" : "设置");
        keyButton.setVisibility(mock ? View.GONE : View.VISIBLE);
        ui.enable(keyButton, !busy && !callActive);
        providerSelector.setEnabled(!callActive);
        xmaxKeyStatus.setText(new XmaxKeyStore(this).hasKey() ? "XMax Key 已配置 · 密钥已隐藏" : "XMax Key 尚未配置");
        ui.enable(xmaxKeyButton, !callActive && !mock);

        JSONObject draft = state.optJSONObject("draft");
        JSONObject personAsset = draft == null ? null : draft.optJSONObject("person");
        JSONObject garmentAsset = draft == null ? null : draft.optJSONObject("garment");
        person.update(personAsset, busy);
        garment.update(garmentAsset, busy);
        boolean ready = personAsset != null && garmentAsset != null;
        JSONObject confirmation = state.optJSONObject("confirmation");
        JSONObject job = state.optJSONObject("job");
        String status = job == null ? "" : job.optString("status").toLowerCase(Locale.ROOT);
        boolean terminal = complete(status) || status.equals("failed") || status.equals("error") || status.equals("cancelled");
        boolean hasJob = job != null && !job.optString("id").isEmpty();
        String failure = state.optString("error");
        JSONObject confirmationToShow = finishPendingPreparation(confirmation, busy, failure, hasJob);

        prepareButton.setVisibility(hasJob ? View.GONE : View.VISIBLE);
        prepareButton.setText(preparePending ? "正在准备…" : "开始试穿");
        ui.enable(prepareButton, !busy && !preparePending && ready && (configured || mock));

        error.setText(failure);
        error.setVisibility(failure.isEmpty() ? View.GONE : View.VISIBLE);
        Uri result = runtime.resultUri();
        String resultUri = result == null ? "" : result.toString();
        statusCard.setVisibility(hasJob ? View.VISIBLE : View.GONE);
        progress.setVisibility(busy || (hasJob && !terminal && !unknown(status)) ? View.VISIBLE : View.GONE);
        statusTitle.setText(complete(status) && resultUri.isEmpty() ? "正在保存结果" : statusLabel(status));
        String message = job == null ? "" : job.optString("message");
        if (message.isEmpty()) message = statusExplanation(status);
        statusBody.setText(message);
        ui.enable(refreshButton, !busy);
        refreshButton.setText(complete(status) ? "刷新记录" : "查询原任务");

        resultCard.setVisibility(resultUri.isEmpty() ? View.GONE : View.VISIBLE);
        if (!resultUri.equals(resultImageUri)) {
            resultImageUri = resultUri;
            int version = ++resultVersion;
            resultImage.setImageDrawable(null);
            if (!resultUri.isEmpty()) loadImage(resultUri, resultImage, () -> version == resultVersion);
        }
        ui.enable(saveButton, !busy && !resultUri.isEmpty());
        ui.enable(shareButton, !busy && !resultUri.isEmpty());
        newButton.setVisibility(hasJob || personAsset != null || garmentAsset != null ? View.VISIBLE : View.GONE);
        ui.enable(newButton, !busy && (!hasJob || terminal || unknown(status)));

        JSONArray history = state.optJSONArray("history");
        historyRows.removeAllViews();
        int count = history == null ? 0 : Math.min(5, history.length());
        historyCard.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
        for (int i = 0; i < count; i++) {
            JSONObject item = history.optJSONObject(i);
            if (item == null) continue;
            final String jobId = item.optString("id");
            if (jobId.isEmpty()) continue;
            long when = item.optLong("createdAt");
            String label = when > 0 ? new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(when)) + "  ·  " : "";
            String title = label + statusLabel(item.optString("status").toLowerCase(Locale.ROOT));
            Button entry = ui.button(title + "  ›", false);
            entry.setTextSize(13);
            entry.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            entry.setContentDescription("查看试穿记录 " + title);
            entry.setOnClickListener(view -> runtime.selectJob(jobId));
            ui.enable(entry, !busy);
            ui.add(historyRows, entry);
            if (i + 1 < count) ui.space(historyRows, 9);
        }
        if (confirmationToShow != null) showConfirmation(confirmationToShow);
    }

    private void clearPendingPreparation() {
        preparePending = false;
        previousConfirmationId = "";
    }

    private void startTryOn() {
        JSONObject state = runtime.state();
        JSONObject job = state.optJSONObject("job");
        if (!resumed || state.optBoolean("busy") || preparePending || confirmationDialog != null
                || (job != null && !job.optString("id").isEmpty())) return;
        JSONObject confirmation = state.optJSONObject("confirmation");
        previousConfirmationId = confirmation == null ? "" : confirmation.optString("id");
        preparePending = true;
        runtime.prepare();
        render();
    }

    private JSONObject finishPendingPreparation(JSONObject confirmation, boolean busy, String failure, boolean hasJob) {
        if (!preparePending || busy) return null;
        String id = confirmation == null ? "" : confirmation.optString("id");
        boolean fresh = !id.isEmpty() && !id.equals(previousConfirmationId);
        // This is a response to this Activity's button press, never a restored/API preparation.
        // Clear before opening a dialog so another state notification cannot open it twice.
        clearPendingPreparation();
        return resumed && listening && failure.isEmpty() && !hasJob && fresh ? confirmation : null;
    }

    private void choose(int request) {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType("image/*");
        pick.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/jpeg", "image/png", "image/webp"});
        pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(pick, request); }
        catch (android.content.ActivityNotFoundException error) { toast("未找到系统图片选择器"); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        if (request != PICK_PERSON && request != PICK_GARMENT) return;
        runtime.importImage(request == PICK_PERSON ? "person" : "garment", data.getData());
    }

    private void showKeyDialog() {
        if (MeetingLegacyCallTryOnService.snapshot().active) { toast("请先停止实时效果，再修改连接配置。"); return; }
        LinearLayout fields = ui.column();
        fields.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0);
        ui.add(fields, ui.text("填写你自己的 fal API key。它只保存在这台设备，页面不会回显。", 14, MeetingLegacyUi.MUTED, false));
        ui.space(fields, 12);
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint("fal API key");
        input.setContentDescription("fal API key");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        ui.add(fields, input);
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle("设置 fal 连接").setView(fields)
                .setNegativeButton("取消", null).setPositiveButton("保存", null);
        if (runtime.hasKey()) builder.setNeutralButton("移除密钥", (dialog, which) -> {
            if (MeetingLegacyCallTryOnService.snapshot().active) { toast("请先停止实时效果，再修改连接配置。"); return; }
            runtime.clearKey();
        });
        keyDialog = builder.create();
        keyDialog.setOnDismissListener(dialog -> { input.setText(""); keyDialog = null; });
        keyDialog.setOnShowListener(dialog -> keyDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (MeetingLegacyCallTryOnService.snapshot().active) { input.setError("请先停止实时效果"); return; }
            String value = input.getText().toString().trim();
            if (value.isEmpty()) { input.setError("请填写 API key"); return; }
            runtime.setKey(value);
            input.setText("");
            keyDialog.dismiss();
        }));
        if (keyDialog.getWindow() != null)
            keyDialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        keyDialog.show();
    }

    private void showXmaxKeyDialog() {
        if (BuildConfig.MOCK) { toast("模拟构建不保存真实模型密钥。"); return; }
        if (MeetingLegacyCallTryOnService.snapshot().active) { toast("请先停止实时效果，再修改连接配置。"); return; }
        if (xmaxKeyDialog != null) return;
        XmaxKeyStore store = new XmaxKeyStore(this);
        LinearLayout fields = ui.column(); fields.setPadding(ui.dp(24), ui.dp(8), ui.dp(24), 0);
        ui.add(fields, ui.text("填写自己的 XMax API Key。密钥加密保存在本机，不会回显。中国区或全球区在实时模型中选择；请使用对应区域的 Key。保存不会连接模型。", 13, MeetingLegacyUi.MUTED, false));
        EditText input = new EditText(this); input.setSingleLine(true); input.setHint("XMax API Key");
        input.setContentDescription("XMax API Key");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setSaveEnabled(false); input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        ui.space(fields, 12); ui.add(fields, input);
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle("配置 XMax 连接").setView(fields)
                .setNegativeButton("取消", null).setPositiveButton("保存", null);
        if (store.hasKey()) builder.setNeutralButton("移除密钥", null);
        xmaxKeyDialog = builder.create();
        xmaxKeyDialog.setOnDismissListener(dialog -> { input.setText(""); xmaxKeyDialog = null; render(); });
        xmaxKeyDialog.setOnShowListener(dialog -> {
            xmaxKeyDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                if (MeetingLegacyCallTryOnService.snapshot().active) { input.setError("请先停止实时效果"); return; }
                try { store.set(input.getText().toString()); input.setText(""); xmaxKeyDialog.dismiss(); }
                catch (IllegalArgumentException invalid) { input.setError("请检查 XMax Key 的格式"); }
                catch (Exception failure) { input.setError("无法保存密钥，请重试"); }
            });
            if (store.hasKey()) xmaxKeyDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                if (MeetingLegacyCallTryOnService.snapshot().active) { input.setError("请先停止实时效果"); return; }
                try { store.clear(); xmaxKeyDialog.dismiss(); }
                catch (Exception failure) { input.setError("无法移除密钥，请重试"); }
            });
        });
        if (xmaxKeyDialog.getWindow() != null) xmaxKeyDialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        xmaxKeyDialog.show();
    }

    private void showConfirmation(JSONObject confirmation) {
        if (!resumed || !listening || isFinishing() || isDestroyed() || confirmationDialog != null
                || confirmation == null || confirmation.optString("id").isEmpty()) return;
        final String confirmationId = confirmation.optString("id");
        String estimate = confirmation.optString("estimatedUsd", "—");
        boolean mock = BuildConfig.MOCK || runtime.state().optBoolean("mock");
        String body = mock ? "这次使用模拟结果，不会调用 fal 或产生费用。" :
                "将上传当前人物照和衣服图，生成 1 张效果图。\n\n预计 US$ " + estimate + "，费用由你的 fal 账号支付，以实际账单为准。";
        confirmationDialog = new AlertDialog.Builder(this).setTitle(mock ? "确认模拟试穿" : "确认这次试穿")
                .setMessage(body).setNegativeButton("再想想", null)
                .setPositiveButton(mock ? "开始模拟" : "确认并生成", (dialog, which) -> runtime.submitConfirmed(confirmationId)).create();
        confirmationDialog.setOnDismissListener(dialog -> confirmationDialog = null);
        confirmationDialog.show();
    }

    private void startNewDraft() {
        JSONObject job = runtime.state().optJSONObject("job");
        String status = job == null ? "" : job.optString("status").toLowerCase(Locale.ROOT);
        if (!unknown(status)) { runtime.newDraft(); return; }
        newDraftDialog = new AlertDialog.Builder(this).setTitle("先核对原任务")
                .setMessage("原任务可能已接受且仍会收费，请先核对 fal 记录。\n\n开始新的试穿不会取消原任务；新的试穿会另外收费。")
                .setNegativeButton("返回核对", null)
                .setPositiveButton("仍要开始新试穿", (dialog, which) -> runtime.newDraft()).create();
        newDraftDialog.setOnDismissListener(dialog -> newDraftDialog = null);
        newDraftDialog.show();
    }

    private void shareResult() {
        Uri uri = runtime.resultUri();
        if (uri == null || !"content".equals(uri.getScheme())) { toast("图片尚未准备好，请查询原任务"); return; }
        String mime = getContentResolver().getType(uri);
        Intent share = new Intent(Intent.ACTION_SEND).setType(mime == null ? "image/*" : mime).putExtra(Intent.EXTRA_STREAM, uri);
        share.setClipData(ClipData.newRawUri("试穿效果图", uri));
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivity(Intent.createChooser(share, "分享试穿效果")); }
        catch (android.content.ActivityNotFoundException error) { toast("没有可接收图片的应用"); }
    }

    private void loadImage(String value, ImageView target, Current current) {
        if (images.isShutdown()) return;
        images.execute(() -> {
            Bitmap bitmap = null;
            try {
                Uri uri = Uri.parse(value);
                if (!"content".equals(uri.getScheme())) return;
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                try (InputStream input = getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(input, null, options); }
                if (options.outWidth < 1 || options.outHeight < 1) return;
                options.inSampleSize = 1;
                while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > 1600) options.inSampleSize *= 2;
                options.inJustDecodeBounds = false;
                try (InputStream input = getContentResolver().openInputStream(uri)) { bitmap = BitmapFactory.decodeStream(input, null, options); }
            } catch (Exception ignored) { /* The runtime owns actionable asset errors. */ }
            final Bitmap output = bitmap;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !current.isCurrent()) { if (output != null) output.recycle(); return; }
                target.setImageBitmap(output);
            });
        });
    }

    private boolean complete(String status) { return status.equals("completed") || status.equals("succeeded") || status.equals("success"); }
    private boolean unknown(String status) { return status.equals("unknown") || status.equals("submission_unknown") || status.equals("submit_unknown"); }

    private String statusLabel(String status) {
        if (complete(status)) return "试穿已完成";
        if (unknown(status)) return "结果待确认";
        switch (status) {
            case "failed": case "error": return "这次试穿未完成";
            case "cancelled": return "任务已取消";
            case "queued": case "pending": return "正在等待生成";
            case "submitting": return "正在提交";
            case "downloading": case "archiving": return "正在保存结果";
            default: return "正在生成试穿图";
        }
    }

    private String statusExplanation(String status) {
        if (complete(status)) return "结果已保存在本机，可以保存到相册或分享。";
        if (unknown(status)) return "连接中断，暂时无法确认结果。查询原任务即可，不会自动再次生成。";
        if (status.equals("failed") || status.equals("error")) return "查看提示后决定下一步。费用请以 fal 账单为准。";
        return "请稍等。重新打开应用后可以继续查询同一个任务。";
    }

    private void toast(String value) { Toast.makeText(this, value, Toast.LENGTH_SHORT).show(); }
    private interface Current { boolean isCurrent(); }

    private final class PhotoSlot {
        final LinearLayout card;
        final ImageView image;
        final TextView placeholder;
        final Button choose;
        String uri = "";
        int version;
        PhotoSlot(String title, String hint, int request) {
            card = ui.card();
            card.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
            FrameLayout preview = new FrameLayout(MainActivity.this);
            preview.setBackground(ui.rounded(MeetingLegacyUi.BACKGROUND, 0, 12));
            image = new ImageView(MainActivity.this);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            image.setContentDescription(title + "预览");
            preview.addView(image, new FrameLayout.LayoutParams(-1, -1));
            placeholder = ui.text("＋", 36, Color.rgb(138, 157, 143), false);
            placeholder.setGravity(Gravity.CENTER);
            preview.addView(placeholder, new FrameLayout.LayoutParams(-1, -1));
            card.addView(preview, new LinearLayout.LayoutParams(-1, ui.dp(170)));
            ui.space(card, 12);
            ui.add(card, ui.text(title, 16, MeetingLegacyUi.INK, true));
            ui.space(card, 5);
            ui.add(card, ui.text(hint, 12, MeetingLegacyUi.MUTED, false));
            ui.space(card, 12);
            choose = ui.button("选择照片", false);
            choose.setContentDescription("选择" + title);
            choose.setOnClickListener(view -> choose(request));
            ui.add(card, choose);
        }
        void update(JSONObject asset, boolean busy) {
            String next = asset == null ? "" : asset.optString("uri");
            ui.enable(choose, !busy);
            choose.setText(next.isEmpty() ? "选择照片" : "更换照片");
            placeholder.setVisibility(next.isEmpty() ? View.VISIBLE : View.GONE);
            if (next.equals(uri)) return;
            uri = next;
            int expected = ++version;
            image.setImageDrawable(null);
            if (!next.isEmpty()) loadImage(next, image, () -> version == expected);
        }
    }
}
