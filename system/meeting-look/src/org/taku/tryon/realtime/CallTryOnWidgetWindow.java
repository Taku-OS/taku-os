// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.content.ComponentCallbacks;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowInsetsAnimation;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.List;
import org.taku.tryon.ui.MeetingLegacyUi;

/** UI only. Session ownership and all camera/cloud work remain in MeetingLegacyCallTryOnService. */
public final class CallTryOnWidgetWindow {
    public interface Actions {
        void start(String prompt, String referenceDataUri);
        boolean update(String prompt, String referenceDataUri);
        void stop();
        void closeWidget();
    }

    private static final int PAPER = RealtimeEffectStyle.WALL;
    private static final int INK = RealtimeEffectStyle.INK;
    private static final int MUTED = RealtimeEffectStyle.MUTED;
    private static final int LINE = RealtimeEffectStyle.LINE;
    private static final int ORANGE = Color.rgb(255, 83, 0);

    private final Context context;
    private final Actions actions;
    private final MeetingLegacyUi ui;
    private final WindowManager windows;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinearLayout pill;
    private final Sheet drawer;
    private final WindowManager.LayoutParams pillParams, drawerParams;
    private final TextView pillLabel, badge, detail, sessionNote, imageNote, sceneNote, designHeading;
    private final Button uploadTab, designTab, choose, remove, start, apply, stop, keep, edit, cancelEdit;
    private final RealtimeEffectSelector sceneSelector;
    private final RealtimeProviderSelector providerSelector;
    private final LinearLayout uploadPanel, designPanel, examples, statusCard, inputArea, overlayHeader;
    private LinearLayout inlineHost;
    private Runnable onHandoff;
    private boolean editing = true;
    private boolean pickerFromInline;
    private final ProgressBar progress;
    private final EditText prompt;
    private final ImageView thumbnail;
    private final ScrollView scroll;
    private MeetingLegacyCallTryOnService.Snapshot snapshot;
    private MeetingLegacyRealtimeImage reference;
    private RealtimeEffectPreset preset = RealtimeEffectPreset.OUTFIT;
    private View attached;
    private boolean expanded, closed, imageBusy, pendingStart, design;
    private boolean captureHidden;
    private String localMessage, pendingReferenceId;
    private long imageEpoch;
    private String lastState;
    private boolean localPreviewOnly;
    private WindowInsets latestInsets;
    private int imeBottom, layoutWidth, layoutHeight;
    private boolean layoutScheduled;
    private final Runnable layoutUpdate = () -> {
        layoutScheduled = false;
        updateWindowGeometry();
    };
    private final ComponentCallbacks configuration = new ComponentCallbacks() {
        @Override public void onConfigurationChanged(Configuration ignored) {
            if (closed) return;
            imeBottom = 0; latestInsets = null;
            drawer.requestApplyInsets(); scheduleGeometry();
        }
        @Override public void onLowMemory() { }
    };

    public CallTryOnWidgetWindow(Context context, Actions actions) {
        this.context = context;
        this.actions = actions;
        ui = new MeetingLegacyUi(context);
        windows = context.getSystemService(WindowManager.class);
        snapshot = MeetingLegacyCallTryOnService.snapshot();

        pill = ui.row();
        pill.setPadding(ui.dp(14), ui.dp(11), ui.dp(7), ui.dp(11));
        pill.setElevation(ui.dp(9));
        pill.setBackground(ui.rounded(INK, 0, 26));
        pill.setOnClickListener(view -> openFromPill());
        pill.setContentDescription("展开 Taku 实时效果");
        LinearLayout pillHandle = ui.row();
        pillHandle.setGravity(Gravity.CENTER_VERTICAL);
        pillHandle.setPadding(0, ui.dp(2), ui.dp(10), ui.dp(2));
        pillHandle.addView(new CameraMark(context), new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22)));
        pillLabel = ui.text("AI 实时效果", 13, Color.WHITE, true);
        LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(-2, -2);
        labelParams.leftMargin = ui.dp(8);
        pillHandle.addView(pillLabel, labelParams);
        pillHandle.setContentDescription("展开 Taku 实时效果，可拖动位置");
        pillHandle.setClickable(true);
        pillHandle.setOnClickListener(view -> openFromPill());
        pill.addView(pillHandle, new LinearLayout.LayoutParams(-2, -2));
        Button pillClose = iconButton("×", "关闭面板并停止实时效果");
        pillClose.setTextColor(Color.WHITE);
        pillClose.setOnClickListener(view -> actions.closeWidget());
        pill.addView(pillClose, new LinearLayout.LayoutParams(ui.dp(36), ui.dp(34)));

        pillParams = params(-2, -2, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE |
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
        pillParams.gravity = Gravity.TOP | Gravity.LEFT;
        Rect bounds = bounds();
        pillParams.x = ui.dp(16);
        pillParams.y = Math.max(ui.dp(70), bounds.height() - ui.dp(230));
        installDrag(pillHandle);

        drawer = new Sheet(context);
        drawer.setOrientation(LinearLayout.VERTICAL);
        drawer.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(12));
        drawer.setBackground(sheetBackground());
        drawer.setElevation(ui.dp(12));
        drawer.setFocusableInTouchMode(true);
        drawer.setOnTouchListener((view, event) -> {
            if (inlineHost == null && event.getAction() == MotionEvent.ACTION_OUTSIDE) { collapse(); return true; }
            return false;
        });
        overlayHeader = ui.column();
        View handle = new View(context);
        handle.setBackground(ui.rounded(Color.rgb(190, 194, 190), 0, 2));
        LinearLayout.LayoutParams handleParams = new LinearLayout.LayoutParams(ui.dp(30), ui.dp(3));
        handleParams.gravity = Gravity.CENTER_HORIZONTAL; handleParams.bottomMargin = ui.dp(8);
        overlayHeader.addView(handle, handleParams);
        LinearLayout heading = ui.row();
        TextView title = text("taku  /  实时效果", 18, INK);
        title.setTypeface(RealtimeEffectStyle.display(context));
        heading.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button minimize = iconButton("—", "收起面板，查看实时预览");
        minimize.setOnClickListener(view -> collapse());
        heading.addView(minimize, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        Button close = iconButton("×", "关闭面板并停止实时效果");
        close.setOnClickListener(view -> actions.closeWidget());
        heading.addView(close, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        ui.add(overlayHeader, heading); ui.add(drawer, overlayHeader);

        scroll = new ScrollView(context);
        scroll.setFillViewport(false); scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content = ui.column();
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        drawer.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        inputArea = ui.column();
        LinearLayout tabs = ui.row();
        tabs.setPadding(0, 0, 0, ui.dp(8));
        uploadTab = tab("选效果"); designTab = tab("文字描述");
        uploadTab.setOnClickListener(view -> selectTab(false));
        designTab.setOnClickListener(view -> selectTab(true));
        tabs.addView(uploadTab, new LinearLayout.LayoutParams(-2, ui.dp(44)));
        LinearLayout.LayoutParams tabParams = new LinearLayout.LayoutParams(-2, ui.dp(44));
        tabParams.leftMargin = ui.dp(5); tabs.addView(designTab, tabParams);
        tabs.addView(new View(context), new LinearLayout.LayoutParams(0, 1, 1));
        cancelEdit = button("返回预览", false); cancelEdit.setTextSize(11);
        cancelEdit.setTextColor(MUTED); cancelEdit.setBackgroundColor(Color.TRANSPARENT);
        cancelEdit.setOnClickListener(view -> cancelEditing());
        tabs.addView(cancelEdit, new LinearLayout.LayoutParams(-2, ui.dp(44)));
        ui.add(inputArea, tabs);
        providerSelector = new RealtimeProviderSelector(context, ui, null);
        ui.add(inputArea, providerSelector); ui.space(inputArea, 6);
        sceneSelector = new RealtimeEffectSelector(context, ui, this::selectPreset, true);
        ui.add(inputArea, sceneSelector);
        sceneNote = text("", 10, MUTED); sceneNote.setPadding(0, ui.dp(5), 0, 0);
        ui.add(inputArea, sceneNote);
        uploadPanel = ui.column();
        thumbnail = new ImageView(context);
        thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
        thumbnail.setContentDescription("当前场景的参考图");
        thumbnail.setBackground(ui.rounded(Color.WHITE, LINE, 9));
        thumbnail.setVisibility(View.GONE);
        uploadPanel.addView(thumbnail, new LinearLayout.LayoutParams(-1, ui.dp(64)));
        LinearLayout referenceRow = ui.row();
        choose = button("＋  用自己的参考图", false); choose.setTextSize(11);
        choose.setGravity(Gravity.START | Gravity.CENTER_VERTICAL); choose.setPadding(0, 0, 0, 0);
        choose.setBackgroundColor(Color.TRANSPARENT); choose.setTextColor(MUTED);
        choose.setOnClickListener(view -> chooseReference());
        referenceRow.addView(choose, new LinearLayout.LayoutParams(0, ui.dp(44), 1));
        remove = iconButton("移除", "移除当前场景参考图"); remove.setTextSize(11);
        remove.setOnClickListener(view -> clearReference());
        referenceRow.addView(remove, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(44)));
        ui.add(uploadPanel, referenceRow);
        imageNote = text("", 10, MUTED); ui.add(uploadPanel, imageNote);
        ui.add(inputArea, uploadPanel);
        designPanel = ui.column();
        designHeading = text("描述想要的效果", 12, INK);
        designHeading.setVisibility(View.GONE); ui.add(designPanel, designHeading);
        prompt = new EditText(context);
        prompt.setTypeface(RealtimeEffectStyle.body(context));
        prompt.setTextSize(14); prompt.setTextColor(INK); prompt.setHintTextColor(MUTED);
        prompt.setMinLines(3); prompt.setMaxLines(3); prompt.setGravity(Gravity.TOP);
        prompt.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        prompt.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI | EditorInfo.IME_ACTION_DONE);
        prompt.setFilters(new InputFilter[]{new InputFilter.LengthFilter(1200)});
        prompt.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        prompt.setBackground(ui.rounded(Color.WHITE, LINE, 12)); prompt.setSaveEnabled(false);
        prompt.setContentDescription("输入当前场景的效果要求");
        prompt.setOnFocusChangeListener((view, focused) -> scheduleGeometry());
        prompt.setOnEditorActionListener((view, action, event) -> {
            if (action == EditorInfo.IME_ACTION_DONE) { hideKeyboard(); drawer.requestFocus(); return true; }
            return false;
        });
        ui.add(designPanel, prompt); ui.space(designPanel, 5);
        examples = ui.column(); ui.add(designPanel, examples);
        ui.add(inputArea, designPanel); ui.add(content, inputArea);

        statusCard = ui.column();
        statusCard.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        statusCard.setBackground(ui.rounded(Color.WHITE, LINE, 12));
        LinearLayout statusRow = ui.row();
        progress = new ProgressBar(context);
        progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Color.rgb(96, 114, 96)));
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(ui.dp(17), ui.dp(17));
        progressParams.rightMargin = ui.dp(8); statusRow.addView(progress, progressParams);
        badge = text("", 17, INK); badge.setTypeface(RealtimeEffectStyle.display(context));
        statusRow.addView(badge, new LinearLayout.LayoutParams(0, -2, 1));
        ui.add(statusCard, statusRow); ui.space(statusCard, 5);
        detail = text("", 11, MUTED);
        detail.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.add(statusCard, detail);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(-1, -2);
        statusParams.topMargin = ui.dp(8); content.addView(statusCard, statusParams);
        edit = button("换个效果  ↗", false); edit.setTextSize(12); edit.setTextColor(Color.rgb(96, 114, 96));
        edit.setGravity(Gravity.START | Gravity.CENTER_VERTICAL); edit.setBackgroundColor(Color.TRANSPARENT);
        edit.setOnClickListener(view -> { editing = true; updateUi(); });
        content.addView(edit, new LinearLayout.LayoutParams(-1, ui.dp(44)));

        LinearLayout dock = ui.column(); dock.setPadding(0, ui.dp(10), 0, 0);
        start = button("开始预览  →", true); start.setOnClickListener(view -> startPressed());
        dock.addView(start, new LinearLayout.LayoutParams(-1, ui.dp(50)));
        apply = button("应用新效果  →", true); apply.setOnClickListener(view -> applyPressed());
        dock.addView(apply, new LinearLayout.LayoutParams(-1, ui.dp(50)));
        keep = button("带入通话  →", true); keep.setOnClickListener(view -> {
            if (inlineHost != null && handoffReady() && onHandoff != null) onHandoff.run();
            else collapse();
        });
        dock.addView(keep, new LinearLayout.LayoutParams(-1, ui.dp(50)));
        stop = button("停止效果", false); stop.setTextSize(12); stop.setBackgroundColor(Color.TRANSPARENT);
        stop.setOnClickListener(view -> { localMessage = null; pendingStart = false; editing = true; actions.stop(); });
        dock.addView(stop, new LinearLayout.LayoutParams(-1, ui.dp(44)));
        sessionNote = text("预览最多 60 秒 · 按使用时长计费", 10, MUTED);
        sessionNote.setGravity(Gravity.CENTER); sessionNote.setPadding(0, ui.dp(9), 0, ui.dp(2));
        ui.add(dock, sessionNote); ui.add(drawer, dock);
        drawerParams = params(-1, drawerHeight(), WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL |
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH);
        drawerParams.gravity = Gravity.BOTTOM;
        // Application overlays are not reliably resized by ADJUST_RESIZE. Own the geometry
        // explicitly so both the editor and the dock stay above the keyboard.
        drawerParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING |
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN;
        drawerParams.setFitInsetsTypes(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        installOverlayInsets();
        drawer.getViewTreeObserver().addOnGlobalLayoutListener(this::scheduleGeometry);
        context.registerComponentCallbacks(configuration);
        configurePreset();
        prompt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                if (!closed) { localMessage = null; updateUi(); }
            }
            @Override public void afterTextChanged(Editable value) { }
        });
        updateUi();
    }

    private void installOverlayInsets() {
        drawer.setOnApplyWindowInsetsListener((view, insets) -> {
            latestInsets = insets; scheduleGeometry(); return insets;
        });
        drawer.setWindowInsetsAnimationCallback(new WindowInsetsAnimation.Callback(
                WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            @Override public WindowInsets onProgress(WindowInsets insets, List<WindowInsetsAnimation> running) {
                latestInsets = insets; scheduleGeometry(); return insets;
            }
            @Override public void onEnd(WindowInsetsAnimation animation) {
                drawer.requestApplyInsets(); scheduleGeometry();
            }
        });
    }

    /** Initially unobtrusive: user taps the pill before the focusable input drawer is shown. */
    public void show() {
        if (closed || attached != null || inlineHost != null) return;
        windows.addView(pill, pillParams); attached = pill; expanded = false; scheduleGeometry();
    }

    public void render(MeetingLegacyCallTryOnService.Snapshot value) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(() -> render(value)); return; }
        if (closed || value == null) return;
        if (!value.state.equals(lastState) || value.active) {
            localMessage = null;
            if (value.active || "failed".equals(value.state)) pendingStart = false;
        }
        boolean wasReady = snapshot.active && "running".equals(snapshot.state) && snapshot.returnedFrames > 0;
        boolean becameReady = value.active && "running".equals(value.state) && value.returnedFrames > 0 && !value.updatePending;
        if (becameReady && (!wasReady || snapshot.updatePending)) editing = false;
        if (!value.active) editing = true;
        lastState = value.state; snapshot = value; updateUi();
    }

    public void showMessage(String message) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(() -> showMessage(message)); return; }
        if (closed) return;
        pendingStart = false; localMessage = message; updateUi(); expand();
    }

    /** Temporarily hide our chrome from an explicit screenshot without changing the run or editor. */
    void setCaptureHidden(boolean hidden) {
        captureHidden = hidden;
        pill.setAlpha(hidden ? 0f : 1f); drawer.setAlpha(hidden ? 0f : 1f);
        for (WindowManager.LayoutParams value : new WindowManager.LayoutParams[]{pillParams, drawerParams}) {
            if (hidden) value.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            else value.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        }
        if (inlineHost != null) inlineHost.setAlpha(hidden ? 0f : 1f);
        if (attached != null) {
            try { windows.updateViewLayout(attached, attached == pill ? pillParams : drawerParams); }
            catch (RuntimeException unavailable) { actions.closeWidget(); }
        }
    }

    /** An explicitly cropped screenshot only prepares the editor; it never starts or updates a model. */
    boolean acceptImportedReference(MeetingLegacyRealtimeImage image) {
        if (image == null || closed || busy() || snapshot.active) return false;
        imageEpoch++; cancelReference();
        thumbnail.setImageDrawable(null);
        if (reference != null) reference.close();
        reference = image;
        preset = RealtimeEffectPreset.OUTFIT; design = false; editing = true;
        prompt.setText(""); configurePreset();
        thumbnail.setImageBitmap(image.preview);
        localMessage = "截图里的衣服已准备好。点击开始预览后，才会上传相机画面和衣服图片。";
        updateUi();
        return true;
    }

    public void close() {
        if (closed) return;
        closed = true; imageEpoch++; pendingStart = false;
        cancelReference(); hideKeyboard();
        if (inlineHost != null) inlineHost.removeView(drawer);
        inlineHost = null; onHandoff = null;
        if (attached != null) {
            try { windows.removeViewImmediate(attached); } catch (RuntimeException ignored) { }
            attached = null;
        }
        thumbnail.setImageDrawable(null);
        if (reference != null) reference.close();
        reference = null; prompt.setText(""); localMessage = null;
        main.removeCallbacks(layoutUpdate); layoutScheduled = false;
        context.unregisterComponentCallbacks(configuration);
        // A queued picker delivery still owns a bitmap. Let its closed/epoch guard recycle it.
    }

    private WindowManager.LayoutParams params(int width, int height, int flags) {
        WindowManager.LayoutParams result = new WindowManager.LayoutParams(width, height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT);
        result.setTitle("Taku AI 实时效果");
        return result;
    }

    void setLocalPreviewOnly(boolean value) { localPreviewOnly = value; updateUi(); }

    /** Move the same draft/editor into the foreground camera page; never opens another camera. */
    public void attachTo(LinearLayout host, Runnable handoff) {
        if (closed || host == null) return;
        if (inlineHost == host) { onHandoff = handoff; return; }
        if (attached != null) { windows.removeViewImmediate(attached); attached = null; }
        if (inlineHost != null) inlineHost.removeView(drawer);
        inlineHost = host; onHandoff = handoff; expanded = true;
        drawer.setOnApplyWindowInsetsListener(null);
        drawer.setWindowInsetsAnimationCallback(null);
        overlayHeader.setVisibility(View.GONE); drawer.setElevation(0); drawer.setBackgroundColor(PAPER);
        drawer.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(10));
        scroll.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        host.addView(drawer, new LinearLayout.LayoutParams(-1, -2)); updateUi();
    }

    public void detachFrom(LinearLayout host) {
        if (inlineHost != host || host == null) return;
        hideKeyboard(); prompt.clearFocus(); host.removeView(drawer);
        inlineHost = null; onHandoff = null; expanded = false;
        installOverlayInsets();
        overlayHeader.setVisibility(View.VISIBLE); drawer.setElevation(ui.dp(12)); drawer.setBackground(sheetBackground());
        scroll.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1));
        if (!closed) {
            try { show(); }
            catch (RuntimeException unavailable) { actions.closeWidget(); }
        }
    }

    private void openFromPill() {
        if (closed) return;
        if (!snapshot.active || snapshot.previewSession && "preview".equals(snapshot.phase)) {
            try {
                context.startActivity(new Intent(context, TakuPreviewActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
                return;
            } catch (RuntimeException unavailable) { /* Keep controls available if navigation fails. */ }
        }
        expand();
    }

    public void expand() {
        if (closed) return;
        if (inlineHost != null) { editing = true; updateUi(); return; }
        if (expanded) return;
        resetDrawerGeometry();
        if (replaceWindow(drawer, drawerParams)) {
            expanded = true; drawer.requestFocus(); drawer.requestApplyInsets(); scheduleGeometry();
        }
    }

    public void collapse() {
        if (closed || !expanded) return;
        hideKeyboard(); prompt.clearFocus();
        if (inlineHost != null) { if (snapshot.active) editing = false; updateUi(); return; }
        if (replaceWindow(pill, pillParams)) { expanded = false; resetDrawerGeometry(); }
    }

    private boolean replaceWindow(View next, WindowManager.LayoutParams params) {
        try {
            if (attached != null) windows.removeViewImmediate(attached);
            attached = null;
            windows.addView(next, params); attached = next;
            return true;
        } catch (RuntimeException unavailable) {
            // Revoked overlay permission must stop the host/session, not strand a live session.
            actions.closeWidget(); return false;
        }
    }

    private void selectTab(boolean useDesign) {
        if (closed || busy()) return;
        design = useDesign; localMessage = null; hideKeyboard(); drawer.requestFocus(); updateUi();
    }

    private void selectPreset(RealtimeEffectPreset value) {
        if (closed || busy() || value == preset) return;
        preset = value; imageEpoch++; cancelReference();
        thumbnail.setImageDrawable(null);
        if (reference != null) reference.close();
        reference = null; prompt.setText("");
        configurePreset(); hideKeyboard(); drawer.requestFocus();
        localMessage = null;
        updateUi();
    }

    private void configurePreset() {
        sceneSelector.setSelected(preset); sceneNote.setText(preset.experimental ? "实验效果 · 表现待验证" : "");
        designHeading.setText("描述" + preset.label + "效果");
        prompt.setHint(preset.hint);
        examples.removeAllViews();
        LinearLayout row = ui.row();
        for (RealtimeEffectPreset.Example example : preset.examples) addExample(row, example.label, example.prompt);
        ui.add(examples, row);
    }

    private String effectPrompt() {
        return preset.buildPrompt(design ? prompt.getText().toString() : "", !design && reference != null);
    }

    private void startPressed() {
        if (closed || busy() || snapshot.active || !validDraft()) return;
        String text = effectPrompt();
        if (text.length() > 2000) { localMessage = "效果描述请控制在 1200 字以内。"; updateUi(); return; }
        hideKeyboard(); drawer.requestFocus(); pendingStart = true; localMessage = null; updateUi();
        try { actions.start(text, design || reference == null ? null : reference.dataUri); }
        catch (RuntimeException failure) { showMessage("无法开启实时效果，请稍后手动重试。"); }
    }

    private void applyPressed() {
        if (closed || busy() || !snapshot.active || !"running".equals(snapshot.state) || !validDraft()) return;
        String text = effectPrompt();
        if (text.length() > 2000) { localMessage = "效果描述请控制在 1200 字以内。"; updateUi(); return; }
        hideKeyboard(); drawer.requestFocus();
        try {
            boolean accepted = actions.update(text, design || reference == null ? null : reference.dataUri);
            localMessage = accepted ? "已提交新效果，等待云端确认；本轮计时继续。" : "当前暂时无法应用新效果，请查看状态提示后重试。";
        } catch (RuntimeException failure) { localMessage = "新效果未提交，请稍后手动重试。"; }
        updateUi();
    }

    private void chooseReference() {
        if (closed || busy() || snapshot.active) return;
        pickerFromInline = inlineHost != null;
        final long epoch = ++imageEpoch;
        imageBusy = true; localMessage = "请选择当前场景的参考图，图片只在本机内存中准备。";
        try {
            pendingReferenceId = WidgetReferenceRequest.put((image, error) -> {
                if (Looper.myLooper() == Looper.getMainLooper()) referencePrepared(epoch, image, error);
                else main.post(() -> referencePrepared(epoch, image, error));
            });
        } catch (RuntimeException failure) {
            imageBusy = false; showMessage("上一张图片仍在准备，请稍后再选择。"); return;
        }
        updateUi(); collapse();
        try {
            context.startActivity(new Intent(context, WidgetReferenceActivity.class)
                    .putExtra("requestId", pendingReferenceId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException failure) {
            cancelReference(); imageBusy = false;
            showMessage("无法打开图片选择器，请稍后手动重试。");
        }
    }

    private void referencePrepared(long epoch, MeetingLegacyRealtimeImage image, String error) {
        if (closed || epoch != imageEpoch) { if (image != null) image.close(); return; }
        pendingReferenceId = null; imageBusy = false;
        if (image != null) {
            thumbnail.setImageDrawable(null);
            if (reference != null) reference.close();
            reference = image; thumbnail.setImageBitmap(image.preview);
            localMessage = null;
        } else localMessage = error == null ? "已取消选择，参考图未改变。" : error;
        updateUi();
        // The picker task returns to the existing camera Activity, which reattaches this draft.
        // Avoid briefly putting an overlay above that Activity while it resumes.
        if (!pickerFromInline) expand();
    }

    private void cancelReference() {
        if (pendingReferenceId != null) WidgetReferenceRequest.cancel(pendingReferenceId);
        pendingReferenceId = null;
    }

    private void clearReference() {
        if (closed || busy()) return;
        thumbnail.setImageDrawable(null);
        if (reference != null) reference.close(); reference = null;
        localMessage = null; updateUi();
    }

    private boolean busy() {
        return imageBusy || pendingStart || snapshot.updatePending || snapshot.active &&
                (!"running".equals(snapshot.state) || MeetingLegacyRealtimeCallConfiguration.load(context).provider == MeetingLegacyRealtimeCallConfiguration.Provider.XMAX);
    }

    private boolean validDraft() { return !design || !prompt.getText().toString().trim().isEmpty(); }

    private void cancelEditing() {
        if (closed || busy()) return;
        hideKeyboard(); prompt.clearFocus(); editing = false; updateUi();
    }

    private boolean handoffReady() {
        return snapshot.active && !snapshot.updatePending && snapshot.previewSession && "preview".equals(snapshot.phase) &&
                "running".equals(snapshot.state) && snapshot.returnedFrames > 0 && snapshot.remainingSeconds > 0;
    }

    private void updateUi() {
        boolean active = snapshot.active;
        boolean onlineUpdates = MeetingLegacyRealtimeCallConfiguration.load(context).provider == MeetingLegacyRealtimeCallConfiguration.Provider.LUCY;
        boolean ready = active && "running".equals(snapshot.state) && snapshot.returnedFrames > 0;
        boolean stopping = active && "stopping".equals(snapshot.state);
        boolean loading = pendingStart || imageBusy || snapshot.updatePending || active && !ready && !stopping;
        boolean editable = !busy() && (!active || onlineUpdates);
        boolean result = active && !editing;
        inputArea.setVisibility(result ? View.GONE : View.VISIBLE);
        providerSelector.setEnabled(editable && !active);
        sceneSelector.setEnabled(editable);
        sceneSelector.setVisibility(design ? View.GONE : View.VISIBLE);
        sceneNote.setVisibility(!design && preset.experimental ? View.VISIBLE : View.GONE);
        styleTab(uploadTab, !design); styleTab(designTab, design);
        uploadTab.setEnabled(editable); designTab.setEnabled(editable);
        cancelEdit.setVisibility(ready && editing ? View.VISIBLE : View.GONE);
        ui.enable(cancelEdit, editable);
        uploadPanel.setVisibility(design ? View.GONE : View.VISIBLE);
        designPanel.setVisibility(design ? View.VISIBLE : View.GONE);
        prompt.setEnabled(editable); examples.setAlpha(editable ? 1f : .45f); enableExamples(examples, editable);
        ui.enable(choose, editable && !active); ui.enable(remove, editable && reference != null);
        thumbnail.setVisibility(reference == null ? View.GONE : View.VISIBLE);
        remove.setVisibility(reference == null ? View.GONE : View.VISIBLE);
        choose.setText(reference == null ? "＋  用自己的参考图" : "更换参考图");
        imageNote.setVisibility(active || reference != null ? View.VISIBLE : View.GONE);
        imageNote.setText(active ? onlineUpdates ? "更换图片请先停止预览" : "XMax 修改描述或参考图需先停止后重开" : "参考图已选择 · 开始后应用");
        progress.setVisibility(loading ? View.VISIBLE : View.GONE);
        boolean failed = "failed".equals(snapshot.state);
        statusCard.setVisibility(active || pendingStart || imageBusy || failed || localMessage != null ? View.VISIBLE : View.GONE);
        String title = snapshot.updatePending ? "正在更新效果" : ready ? "效果准备好了" : stopping ? "正在停止" : imageBusy ? "准备参考图" :
                pendingStart || "starting".equals(snapshot.state) ? "正在准备" :
                active && "handoff_preparing".equals(snapshot.state) ? "正在交接相机" :
                active && "handoff_waiting".equals(snapshot.state) ? "等待通话相机" :
                active && "waiting_camera".equals(snapshot.state) ? "等待相机画面" :
                active ? "正在生成实时效果" : failed ? "这次未能完成" : "提示";
        badge.setText(title); badge.setTextColor(failed ? ORANGE : INK);
        String explanation = ready ? (localPreviewOnly ? "当前角色效果仅在 Taku 预览中显示。" : "preview".equals(snapshot.phase) ? "满意的话，把这个效果带进通话。" : "通话中正在使用当前效果。") :
                active && !stopping ? "请稍候，当前原画面仍会保留。" : snapshot.detail;
        if (active && snapshot.updateDetail != null && !snapshot.updateDetail.isEmpty()) explanation = snapshot.updateDetail;
        if (active && ("handoff_waiting".equals(snapshot.state) || "handoff_preparing".equals(snapshot.state))) explanation = snapshot.detail;
        detail.setText(localMessage == null ? explanation : localMessage);
        edit.setVisibility(onlineUpdates && result && ready && !snapshot.updatePending ? View.VISIBLE : View.GONE);
        start.setVisibility(active ? View.GONE : View.VISIBLE); ui.enable(start, editable && validDraft());
        start.setText(pendingStart ? "正在开启…" : "开始预览  →");
        apply.setVisibility(onlineUpdates && active && "running".equals(snapshot.state) && editing ? View.VISIBLE : View.GONE);
        apply.setText(snapshot.updatePending ? "等待确认…" : "应用新效果  →");
        ui.enable(apply, editable && validDraft() && active && "running".equals(snapshot.state));
        keep.setVisibility(!localPreviewOnly && (result || active && !"running".equals(snapshot.state)) ? View.VISIBLE : View.GONE);
        keep.setText(inlineHost != null ? "带入通话  →" : "收起，查看效果");
        ui.enable(keep, inlineHost == null || handoffReady());
        stop.setVisibility(active ? View.VISIBLE : View.GONE); ui.enable(stop, !stopping);
        String phaseName = "preview".equals(snapshot.phase) ? "预览" : "通话";
        sessionNote.setText(active ? phaseName + "剩余 " + snapshot.phaseRemainingSeconds + " 秒 · 按使用时长计费" +
                (!onlineUpdates ? "\nXMax 修改效果请先停止，再手动开启。" : "") :
                "预览最多 60 秒 · 按使用时长计费");
        pillLabel.setText(snapshot.updatePending ? title : ready ? "实时效果 · " + snapshot.remainingSeconds + " 秒" : active ? title :
                failed ? "效果已停止 · 点按查看" : "AI 实时效果");
        pillLabel.setContentDescription(ready ? "实时效果中，剩余 " + snapshot.remainingSeconds + " 秒，点按展开停止按钮" : title + "，点按展开实时效果面板");
    }

    private void enableExamples(LinearLayout parent, boolean enabled) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            child.setEnabled(enabled);
            if (child instanceof LinearLayout) enableExamples((LinearLayout) child, enabled);
        }
    }

    private void addExample(LinearLayout row, String label, String value) {
        Button chip = button(label, false); chip.setTextSize(11);
        chip.setPadding(ui.dp(8), ui.dp(5), ui.dp(8), ui.dp(5));
        chip.setMinHeight(0); chip.setMinimumHeight(0);
        chip.setOnClickListener(view -> {
            if (busy()) return;
            prompt.setText(value); prompt.setSelection(prompt.length()); localMessage = null; updateUi();
        });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ui.dp(44), 1);
        if (row.getChildCount() > 0) params.leftMargin = ui.dp(7);
        row.addView(chip, params);
    }

    private TextView text(String value, int size, int color) {
        TextView view = ui.text(value, size, color, false);
        view.setTypeface(RealtimeEffectStyle.body(context)); return view;
    }

    private Button tab(String label) {
        Button value = button(label, false); value.setTextSize(13);
        value.setMinHeight(0); value.setMinimumHeight(0); return value;
    }

    private void styleTab(Button value, boolean selected) {
        value.setBackground(ui.rounded(selected ? Color.WHITE : Color.TRANSPARENT, 0, 11));
        value.setTextColor(selected ? INK : MUTED);
        value.setTypeface(RealtimeEffectStyle.body(context));
    }

    private Button button(String label, boolean primary) {
        Button value = ui.button(label, primary);
        value.setTypeface(RealtimeEffectStyle.body(context));
        value.setTextColor(primary ? Color.WHITE : INK);
        value.setBackground(ui.rounded(primary ? INK : Color.WHITE, primary ? 0 : LINE, primary ? 7 : 12));
        return value;
    }

    private Button iconButton(String label, String description) {
        Button value = button(label, false);
        value.setTextSize(22); value.setMinWidth(0); value.setMinimumWidth(0);
        value.setMinHeight(0); value.setMinimumHeight(0); value.setPadding(0, 0, 0, 0);
        value.setBackgroundColor(Color.TRANSPARENT); value.setContentDescription(description); return value;
    }

    private GradientDrawable sheetBackground() {
        GradientDrawable background = new GradientDrawable(); background.setColor(PAPER);
        float radius = ui.dp(20);
        background.setCornerRadii(new float[]{radius, radius, radius, radius, 0, 0, 0, 0});
        background.setStroke(ui.dp(1), LINE); return background;
    }

    private Rect bounds() { return windows.getCurrentWindowMetrics().getBounds(); }
    private int drawerHeight() { return Math.min(ui.dp(470), Math.round(bounds().height() * .67f)); }

    private void scheduleGeometry() {
        if (closed || inlineHost != null || attached == null || layoutScheduled) return;
        layoutScheduled = true; main.post(layoutUpdate);
    }

    private void updateWindowGeometry() {
        if (attached == pill) updatePillGeometry();
        else updateDrawerGeometry();
    }

    private void updatePillGeometry() {
        if (closed || attached != pill) return;
        try {
            Rect area = bounds();
            int x = Math.max(ui.dp(4), Math.min(area.width() - pill.getWidth() - ui.dp(4), pillParams.x));
            int y = Math.max(ui.dp(30), Math.min(area.height() - pill.getHeight() - ui.dp(30), pillParams.y));
            if (x == pillParams.x && y == pillParams.y) return;
            pillParams.x = x; pillParams.y = y; windows.updateViewLayout(pill, pillParams);
        } catch (RuntimeException unavailable) { actions.closeWidget(); }
    }

    private void resetDrawerGeometry() {
        imeBottom = 0; latestInsets = null;
        drawerParams.y = 0; drawerParams.height = drawerHeight();
    }

    /** Computes offsets in display coordinates: WindowManager already fits system bars. */
    private void updateDrawerGeometry() {
        if (closed || attached != drawer) return;
        try {
            android.view.WindowMetrics metrics = windows.getCurrentWindowMetrics();
            Rect area = metrics.getBounds();
            WindowInsets displayInsets = metrics.getWindowInsets();
            android.graphics.Insets bars = displayInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            if (layoutWidth != area.width() || layoutHeight != area.height()) {
                layoutWidth = area.width(); layoutHeight = area.height(); imeBottom = 0;
            }
            int keyboard = displayInsets.getInsets(WindowInsets.Type.ime()).bottom;
            boolean imeVisible = displayInsets.isVisible(WindowInsets.Type.ime());
            WindowInsets observed = latestInsets != null ? latestInsets : drawer.getRootWindowInsets();
            if (observed != null) {
                keyboard = Math.max(keyboard, observed.getInsets(WindowInsets.Type.ime()).bottom);
                imeVisible |= observed.isVisible(WindowInsets.Type.ime());
            }
            // A few IMEs do not dispatch useful overlay insets. The global visible display
            // frame is an independent fallback while the editor owns input focus.
            int frameKeyboard = 0;
            if (prompt.hasFocus()) {
                Rect visible = new Rect(); drawer.getWindowVisibleDisplayFrame(visible);
                int obstruction = area.bottom - visible.bottom;
                boolean displayWide = visible.left <= area.left + bars.left &&
                        visible.right >= area.right - bars.right;
                if (displayWide && visible.height() > 0 && obstruction > bars.bottom + ui.dp(80))
                    frameKeyboard = obstruction;
            }
            if (imeVisible) {
                // Once shifted above the IME, view-relative IME insets can shrink to zero.
                // Retain the observed display obstruction until the IME reports hidden.
                imeBottom = Math.max(imeBottom, Math.max(keyboard, frameKeyboard));
            } else imeBottom = frameKeyboard;
            int bottomObstruction = Math.max(bars.bottom, imeBottom);
            int available = Math.max(1, area.height() - bars.top - bottomObstruction);
            int height = Math.min(Math.min(ui.dp(470), Math.round(area.height() * .67f)), available);
            int offset = Math.max(0, bottomObstruction - bars.bottom);
            if (drawerParams.height == height && drawerParams.y == offset) return;
            drawerParams.height = height; drawerParams.y = offset;
            windows.updateViewLayout(drawer, drawerParams);
            if (prompt.hasFocus()) main.post(() -> {
                if (!closed && expanded && prompt.hasFocus())
                    prompt.requestRectangleOnScreen(new Rect(0, 0, prompt.getWidth(), prompt.getHeight()), true);
            });
        } catch (RuntimeException unavailable) { actions.closeWidget(); }
    }

    private void hideKeyboard() {
        InputMethodManager keyboard = context.getSystemService(InputMethodManager.class);
        if (keyboard != null && (attached != null || inlineHost != null)) {
            try { keyboard.hideSoftInputFromWindow(drawer.getWindowToken() != null ? drawer.getWindowToken() : attached.getWindowToken(), 0); }
            catch (RuntimeException ignored) { /* Window may already have lost its token. */ }
        }
    }

    private void installDrag(View handle) {
        handle.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int initialX, initialY;
            boolean dragged;
            final int slop = ViewConfiguration.get(context).getScaledTouchSlop();
            @Override public boolean onTouch(View view, MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    downX = event.getRawX(); downY = event.getRawY();
                    initialX = pillParams.x; initialY = pillParams.y; dragged = false; return true;
                }
                if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    float dx = event.getRawX() - downX, dy = event.getRawY() - downY;
                    if (Math.abs(dx) > slop || Math.abs(dy) > slop) dragged = true;
                    if (dragged && attached == pill && !closed) {
                        try {
                            Rect area = bounds();
                            pillParams.x = Math.max(ui.dp(4), Math.min(area.width() - pill.getWidth() - ui.dp(4), initialX + Math.round(dx)));
                            pillParams.y = Math.max(ui.dp(30), Math.min(area.height() - pill.getHeight() - ui.dp(30), initialY + Math.round(dy)));
                            windows.updateViewLayout(pill, pillParams);
                        } catch (RuntimeException unavailable) { actions.closeWidget(); }
                    }
                    return true;
                }
                if (event.getActionMasked() == MotionEvent.ACTION_UP) { if (!dragged) view.performClick(); return true; }
                return event.getActionMasked() == MotionEvent.ACTION_CANCEL;
            }
        });
    }

    private final class Sheet extends LinearLayout {
        Sheet(Context context) { super(context); }
        @Override public boolean dispatchKeyEvent(KeyEvent event) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && event.getAction() == KeyEvent.ACTION_UP) {
                if (inlineHost != null) {
                    if (snapshot.active && editing && !busy()) { cancelEditing(); return true; }
                    return super.dispatchKeyEvent(event);
                }
                collapse(); return true;
            }
            return super.dispatchKeyEvent(event);
        }
    }

    /** Local vector-like mark; no camera or bitmap is acquired by the widget. */
    private final class CameraMark extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        CameraMark(Context context) { super(context); setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            canvas.save(); canvas.scale(getWidth() / 24f, getHeight() / 24f);
            paint.setColor(Color.WHITE); paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(1.7f);
            canvas.drawRoundRect(2, 6, 22, 21, 3, 3, paint);
            canvas.drawLine(6, 6, 8, 3, paint); canvas.drawLine(8, 3, 15, 3, paint); canvas.drawLine(15, 3, 17, 6, paint);
            canvas.drawCircle(12, 13.5f, 4, paint);
            paint.setStyle(Paint.Style.FILL); paint.setColor(ORANGE); canvas.drawCircle(20.5f, 4, 3.5f, paint);
            canvas.restore();
        }
    }
}
