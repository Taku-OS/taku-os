package org.agentos.notebook;

import android.accessibilityservice.AccessibilityService;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Insets;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.util.Log;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import org.agentos.design.TakuButton;
import org.agentos.design.TakuButtonHierarchy;
import org.agentos.design.TakuButtonSize;
import org.agentos.design.TakuColors;
import org.agentos.design.TakuListGroup;
import org.agentos.design.TakuListRow;
import org.agentos.design.TakuListRowType;
import org.agentos.design.TakuRadius;
import org.agentos.design.TakuShapes;
import org.agentos.design.TakuSize;
import org.agentos.design.TakuSpace;
import org.agentos.design.TakuText;
import org.agentos.design.TakuTextStyle;
import org.agentos.design.TakuTheme;
import org.json.JSONException;
import org.json.JSONObject;

final class NotebookScreenshotOverlay {
    record Action(String id, String label) {}
    record ListChoice(String id, String label, boolean selected) {}

    private enum Mode { HIDDEN, READING, STATUS, CARD, COLLAPSED, LISTS, NOTE }

    private record Geometry(int x, int y, int width, int maxHeight, int headerHeight,
                            int eyesLeft, int labelLeft, Rect camera) {}
    private record Frame(int x, int y, int width, int height, float radius) {}

    /** The overlay grows out of the camera like the Dynamic Island, which stays dark in both appearances. */
    private static final TakuColors COLORS = TakuColors.DARK;
    // Eye sizes have no token; these are the island specification's (design-system/spec/overlays-menus.md).
    private static final float EYE_WIDTH = 6;
    private static final float EYE_HEIGHT = 12;
    private static final float EYES_WIDTH = 2 * EYE_WIDTH + TakuSpace.TIGHT;
    /**
     * Taller than the compact token (32): the capsule is centered on the cutout's exclusion box, which is
     * larger than the camera hole and need not share its center.
     */
    private static final float COMPACT_HEIGHT = 36;
    /** From the compact island's edge to that box: padding, eyes and gap. */
    private static final float CAMERA_SIDE = TakuSpace.REGULAR + EYES_WIDTH + TakuSpace.REGULAR;
    /** The expanded island's padding and the box that centers its eyes. */
    private static final float EYES_BOX = TakuSpace.LARGE;
    private static final float EXPANDED_HEADER = TakuSpace.STANDARD + EYES_BOX;
    /** The half row shows that a longer list goes on. */
    private static final float VISIBLE_LISTS = 4.5f;
    private static final long CARD_IDLE_MS = 5_000;
    private static final long CAPSULE_LIFETIME_MS = 20_000;
    private static final long MORPH_MS = 190;

    private final Context context;
    private final WindowManager windows;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable cardTimeout = this::advanceCardLifetime;
    private final OnBackInvokedCallback cancelNote = this::cancelEditor;
    private final Runnable blink = this::blink;
    // Not TakuShapes: the corner radius changes with every frame of the morph.
    private final GradientDrawable background = new GradientDrawable();
    private Mode mode = Mode.HIDDEN;
    private OverlayView root;
    private WindowManager.LayoutParams params;
    private Frame displayed;
    private Frame target;
    private Geometry geometry;
    private ValueAnimator morph;
    private FrameLayout eyes;
    private LinearLayout content;
    private EditText editor;
    private OnBackInvokedDispatcher backDispatcher;
    private boolean requestKeyboard;
    private String postTitle = "";
    private String message = "";
    private boolean showTitleWithStatus;
    private List<Action> actions = List.of();
    private Consumer<String> onAction;
    private Runnable onExpire;
    private List<ListChoice> choices = List.of();
    private String selectedList;
    private Consumer<String> onSelect;
    private Consumer<String> onSubmit;
    private Runnable onCancel;

    NotebookScreenshotOverlay(AccessibilityService service) {
        Display display = service.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        context = NotebookAppearance.themed(service.createWindowContext(display,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null), true);
        windows = context.getSystemService(WindowManager.class);
        background.setColor(COLORS.dynamicIslandSurface);
    }

    void reading() {
        clearEditors();
        postTitle = "";
        actions = List.of();
        onAction = null;
        onExpire = null;
        message = "Reading image";
        show(Mode.READING);
    }

    void status(String text) {
        showTitleWithStatus = mode == Mode.CARD || (mode == Mode.STATUS && showTitleWithStatus);
        message = text;
        clearEditors();
        show(Mode.STATUS);
    }

    void card(String title, List<Action> actions, Consumer<String> onAction, Runnable onExpire) {
        clearEditors();
        postTitle = title;
        this.actions = List.copyOf(actions);
        this.onAction = onAction;
        this.onExpire = onExpire;
        show(Mode.CARD);
    }

    private void collapseCard() {
        if (mode == Mode.CARD) show(Mode.COLLAPSED);
    }

    void lists(List<ListChoice> choices, Consumer<String> onSelect, Runnable onCancel) {
        this.choices = List.copyOf(choices);
        selectedList = choices.stream().filter(ListChoice::selected).map(ListChoice::id).findFirst()
                .orElse(choices.isEmpty() ? null : choices.get(0).id());
        this.onSelect = onSelect;
        this.onCancel = onCancel;
        show(Mode.LISTS);
    }

    void note(Consumer<String> onSubmit, Runnable onCancel) {
        this.onSubmit = onSubmit;
        this.onCancel = onCancel;
        requestKeyboard = true;
        show(Mode.NOTE);
    }

    void hide() {
        main.removeCallbacks(cardTimeout);
        main.removeCallbacks(blink);
        closeKeyboard();
        stopMorph();
        mode = Mode.HIDDEN;
        if (root != null) {
            windows.removeViewImmediate(root);
            root = null;
        }
        displayed = null;
        target = null;
        geometry = null;
        eyes = null;
        content = null;
        editor = null;
        postTitle = "";
        actions = List.of();
        onAction = null;
        onExpire = null;
        clearEditors();
    }

    void configurationChanged() {
        if (root != null) render(false);
    }

    JSONObject snapshot() throws JSONException {
        boolean attached = root != null && root.isAttachedToWindow();
        WindowInsets insets = attached ? root.getRootWindowInsets() : null;
        var result = new JSONObject().put("attached", attached)
                .put("mode", mode.name().toLowerCase(Locale.ROOT))
                .put("keyboard", insets != null && insets.isVisible(WindowInsets.Type.ime()));
        if (displayed != null) {
            result.put("x", displayed.x()).put("y", displayed.y())
                    .put("width", displayed.width()).put("height", displayed.height());
        }
        if (geometry != null && !geometry.camera().isEmpty()) {
            result.put("camera", geometry.camera().flattenToString());
        }
        return result;
    }

    private void clearEditors() {
        choices = List.of();
        selectedList = null;
        onSelect = null;
        onSubmit = null;
        onCancel = null;
    }

    private void show(Mode next) {
        main.removeCallbacks(cardTimeout);
        if (mode == Mode.NOTE && next != Mode.NOTE) closeKeyboard();
        mode = next;
        render(true);
        scheduleCardTimeout();
    }

    private void scheduleCardTimeout() {
        main.removeCallbacks(cardTimeout);
        switch (mode) {
            case CARD -> main.postDelayed(cardTimeout, CARD_IDLE_MS);
            case COLLAPSED -> main.postDelayed(cardTimeout, CAPSULE_LIFETIME_MS);
            default -> {}
        }
    }

    private void advanceCardLifetime() {
        if (mode == Mode.CARD) {
            collapseCard();
        } else if (mode == Mode.COLLAPSED && onExpire != null) {
            Runnable expire = onExpire;
            onExpire = null;
            expire.run();
        }
    }

    private boolean compact() {
        return mode == Mode.READING || mode == Mode.COLLAPSED
                || (mode == Mode.STATUS && !showTitleWithStatus);
    }

    private Geometry position() {
        var metrics = windows.getCurrentWindowMetrics();
        var insets = metrics.getWindowInsets();
        Insets bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars()
                | WindowInsets.Type.displayCutout());
        Rect camera = insets.getDisplayCutout() == null ? new Rect()
                : insets.getDisplayCutout().getBoundingRectTop();
        int displayWidth = metrics.getBounds().width();
        int center = camera.isEmpty() ? displayWidth / 2 : camera.centerX();
        int leftEdge = bars.left + dp(TakuSpace.SMALL);
        int rightEdge = displayWidth - bars.right - dp(TakuSpace.SMALL);
        int insetTop = Math.max(bars.top, camera.bottom);
        int top = camera.isEmpty() ? insetTop + dp(TakuSpace.TIGHT)
                : Math.max(dp(TakuSpace.EXTRA_TIGHT), camera.centerY() - dp(COMPACT_HEIGHT / 2));
        if (mode == Mode.NOTE) top = insetTop + dp(TakuSpace.TIGHT);
        int headerHeight = compact() ? dp(COMPACT_HEIGHT)
                : Math.max(dp(EXPANDED_HEADER), camera.bottom + dp(TakuSpace.TIGHT) - top);
        int width = Math.min(dp(TakuSize.DYNAMIC_ISLAND_EXPANDED_WIDTH), rightEdge - leftEdge);
        int left = center - width / 2;
        if (compact()) {
            int leading = (camera.isEmpty() ? center : camera.left) - dp(CAMERA_SIDE);
            int trailing;
            if (mode == Mode.COLLAPSED) {
                trailing = (camera.isEmpty() ? center : camera.right) + dp(CAMERA_SIDE);
            } else {
                int textWidth = (int) Math.ceil(statusLabel().getPaint().measureText(message));
                trailing = (camera.isEmpty() ? leading + dp(CAMERA_SIDE) : camera.right + dp(TakuSpace.SMALL))
                        + textWidth + dp(TakuSpace.STANDARD);
            }
            width = Math.min(trailing - leading, rightEdge - leftEdge);
            left = leading;
        }
        left = Math.max(leftEdge, Math.min(left, rightEdge - width));
        int eyesLeft = dp(compact() ? TakuSpace.REGULAR : TakuSpace.SECTION);
        int labelLeft = camera.isEmpty() ? dp(CAMERA_SIDE) : camera.right - left + dp(TakuSpace.SMALL);
        int keyboard = mode == Mode.NOTE ? insets.getInsets(WindowInsets.Type.ime()).bottom : 0;
        int availableHeight = metrics.getBounds().height() - top - Math.max(bars.bottom, keyboard) - dp(TakuSpace.SMALL);
        return new Geometry(left, top, Math.max(1, width), Math.max(1, availableHeight),
                headerHeight, eyesLeft, labelLeft, camera);
    }

    private void render(boolean animate) {
        String draft = mode == Mode.NOTE && editor != null ? editor.getText().toString() : "";
        int selectionStart = mode == Mode.NOTE && editor != null ? editor.getSelectionStart() : -1;
        int selectionEnd = mode == Mode.NOTE && editor != null ? editor.getSelectionEnd() : -1;
        boolean preserveKeyboard = mode == Mode.NOTE && editor != null && snapshotKeyboard();
        geometry = position();
        stopMorph();
        main.removeCallbacks(blink);
        editor = null;
        OverlayView view = root == null ? new OverlayView() : root;
        view.removeAllViews();
        view.setOnClickListener(mode == Mode.COLLAPSED ? unused -> show(Mode.CARD) : null);
        view.setClickable(mode == Mode.COLLAPSED);
        view.setContentDescription(mode == Mode.COLLAPSED ? "Open screenshot actions" : null);
        view.setImportantForAccessibility(mode == Mode.COLLAPSED
                ? View.IMPORTANT_FOR_ACCESSIBILITY_YES : View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        content = column();
        content.addView(header(), new LinearLayout.LayoutParams(-1, geometry.headerHeight()));
        if (!compact()) {
            View body = switch (mode) {
                case CARD -> actionCard();
                case STATUS -> statusCard();
                case LISTS -> listEditor();
                case NOTE -> noteEditor(draft, selectionStart, selectionEnd);
                default -> throw new IllegalStateException(mode.name());
            };
            if (mode == Mode.NOTE) {
                var scroll = new ScrollView(context);
                scroll.addView(body);
                content.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
            } else {
                content.addView(body, new LinearLayout.LayoutParams(-1, -2));
            }
            if (animate && displayed != null) {
                body.setAlpha(0f);
                body.animate().alpha(1f).setStartDelay(45).setDuration(135).start();
            }
        }
        view.addView(content, new FrameLayout.LayoutParams(geometry.width(), -2));
        target = measureFrame();
        int flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
        if (mode != Mode.NOTE) flags |= WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
        if (mode == Mode.READING || mode == Mode.STATUS) {
            flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        } else if (mode == Mode.CARD) {
            flags |= WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
        }
        if (params == null || root == null) {
            params = new WindowManager.LayoutParams(target.width(), target.height(),
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, flags, PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.TOP | Gravity.LEFT;
            params.setFitInsetsTypes(0);
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            params.setTitle("Notebook screenshot overlay");
        }
        params.flags = flags;
        params.softInputMode = mode == Mode.NOTE
                ? WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                : WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING;
        try {
            if (root == null) {
                setFrame(target);
                windows.addView(view, params);
                root = view;
            } else if (animate && !target.equals(displayed) && ValueAnimator.areAnimatorsEnabled()) {
                Frame from = displayed;
                setFrame(from);
                windows.updateViewLayout(root, params);
                morph = ValueAnimator.ofFloat(0f, 1f);
                morph.setDuration(MORPH_MS);
                morph.setInterpolator(new DecelerateInterpolator());
                morph.addUpdateListener(value -> {
                    float progress = (float) value.getAnimatedValue();
                    updateFrame(new Frame(
                            interpolate(from.x(), target.x(), progress),
                            interpolate(from.y(), target.y(), progress),
                            interpolate(from.width(), target.width(), progress),
                            interpolate(from.height(), target.height(), progress),
                            from.radius() + (target.radius() - from.radius()) * progress));
                });
                morph.start();
            } else {
                updateFrame(target);
            }
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException failure) {
            if (root != null) hide();
            throw failure;
        }
        main.postDelayed(blink, mode == Mode.READING ? 160 : 1_500);
        if (mode == Mode.NOTE) {
            requestKeyboard |= preserveKeyboard;
            editor.requestFocus();
            root.post(this::openKeyboard);
        }
    }

    private Frame measureFrame() {
        content.measure(View.MeasureSpec.makeMeasureSpec(geometry.width(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(geometry.maxHeight(), View.MeasureSpec.AT_MOST));
        int height = content.getMeasuredHeight();
        return new Frame(geometry.x(), geometry.y(), geometry.width(), height,
                compact() ? height / 2f : dp(TakuRadius.SHEETS));
    }

    private FrameLayout header() {
        var header = new FrameLayout(context);
        eyes = new FrameLayout(context);
        eyes.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        for (float offset : new float[] {0, EYES_WIDTH - EYE_WIDTH}) {
            View eye = new View(context);
            eye.setBackground(TakuShapes.fill(context, COLORS.dynamicIslandForeground, TakuRadius.FULL));
            var eyeParams = new FrameLayout.LayoutParams(dp(EYE_WIDTH), dp(EYE_HEIGHT), Gravity.TOP | Gravity.LEFT);
            eyeParams.leftMargin = dp(offset);
            eyes.addView(eye, eyeParams);
        }
        var eyePosition = new FrameLayout.LayoutParams(dp(EYES_WIDTH), dp(EYE_HEIGHT),
                (compact() ? Gravity.CENTER_VERTICAL : Gravity.BOTTOM) | Gravity.LEFT);
        eyePosition.leftMargin = geometry.eyesLeft();
        if (!compact()) eyePosition.bottomMargin = dp((EYES_BOX - EYE_HEIGHT) / 2);
        header.addView(eyes, eyePosition);
        if (compact() && mode != Mode.COLLAPSED) {
            var labelPosition = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL | Gravity.LEFT);
            labelPosition.leftMargin = geometry.labelLeft();
            labelPosition.rightMargin = dp(TakuSpace.REGULAR);
            header.addView(statusLabel(), labelPosition);
        }
        return header;
    }

    private LinearLayout actionCard() {
        var body = body(postTitle);
        var row = new LinearLayout(context);
        for (var action : actions) {
            var button = button(action.label(), TakuButtonHierarchy.SECONDARY);
            button.setOnClickListener(unused -> onAction.accept(action.id()));
            var buttonSize = new LinearLayout.LayoutParams(-2, -2);
            if (row.getChildCount() != 0) buttonSize.leftMargin = dp(TakuSpace.SMALL);
            row.addView(button, buttonSize);
        }
        // Labels keep their size on a narrow screen or at a large font; the row scrolls to the island's edge.
        var scroll = new HorizontalScrollView(context);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setPadding(dp(TakuSpace.STANDARD), 0, dp(TakuSpace.STANDARD), 0);
        scroll.addView(row);
        body.addView(scroll, rowParams(0));
        return body;
    }

    private LinearLayout statusCard() {
        var body = body(postTitle);
        var status = line(message, TakuText.BODY_16_24, COLORS.labelsSecondary);
        status.setMinimumHeight(dp(TakuSize.BUTTON_COMFORTABLE));
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(status, rowParams(TakuSpace.STANDARD));
        return body;
    }

    private LinearLayout listEditor() {
        var body = body("Change List");
        var move = button("Move", TakuButtonHierarchy.PRIMARY);
        var group = new TakuListGroup(context);
        var rows = new ArrayList<TakuListRow>();
        for (var choice : choices) {
            var row = new TakuListRow(context);
            row.setType(TakuListRowType.SELECT);
            row.setLabel(choice.label());
            row.setChecked(choice.id().equals(selectedList));
            row.setOnClickListener(unused -> {
                selectedList = choice.id();
                rows.forEach(other -> other.setChecked(other == row));
            });
            rows.add(row);
            group.addRow(row);
        }
        var scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(group);
        // Rounds the visible part of a list longer than the viewport as well.
        scroll.setBackground(TakuShapes.fill(context, 0, TakuRadius.CARDS_AND_MENUS));
        scroll.setClipToOutline(true);
        float rowHeight = TakuSize.LIST_ROW_MIN_HEIGHT + TakuSize.DIVIDER;
        // The title, buttons, gaps and padding around the list.
        int otherContent = dp(TakuSize.BUTTON_COMFORTABLE + 5 * TakuSpace.STANDARD);
        int available = Math.max(dp(rowHeight), geometry.maxHeight() - geometry.headerHeight() - otherContent);
        var listSize = rowParams(TakuSpace.STANDARD);
        listSize.height = Math.min(dp(Math.min(choices.size(), VISIBLE_LISTS) * rowHeight), available);
        body.addView(scroll, listSize);
        move.setEnabled(selectedList != null);
        move.setOnClickListener(unused -> runEditor(() -> onSelect.accept(selectedList)));
        body.addView(editorButtons(move), rowParams(TakuSpace.STANDARD));
        return body;
    }

    private LinearLayout noteEditor(String text, int selectionStart, int selectionEnd) {
        var body = body("Add note");
        // The shared text field is one line; a note is a plain field with the same type, colors and fill.
        var input = new EditText(context);
        input.setHint("Write a note…");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setText(text);
        TakuTheme.text(input, TakuText.BODY_16_24, COLORS.labelsPrimary);
        input.setHintTextColor(COLORS.labelsPlaceholder);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setBackground(TakuShapes.fill(context, COLORS.fillsControlBackground, TakuRadius.CARDS_AND_MENUS));
        input.setPadding(dp(TakuSpace.STANDARD), dp(TakuSpace.REGULAR), dp(TakuSpace.STANDARD), dp(TakuSpace.REGULAR));
        input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        input.setMinLines(2);
        input.setMaxLines(3);
        if (selectionStart >= 0 && selectionEnd >= 0) {
            input.setSelection(Math.min(selectionStart, text.length()), Math.min(selectionEnd, text.length()));
        }
        body.addView(input, rowParams(TakuSpace.STANDARD));
        var save = button("Save note", TakuButtonHierarchy.PRIMARY);
        save.setOnClickListener(unused -> runEditor(() -> onSubmit.accept(input.getText().toString())));
        input.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            save.performClick();
            return true;
        });
        body.addView(editorButtons(save), rowParams(TakuSpace.STANDARD));
        editor = input;
        return body;
    }

    private LinearLayout editorButtons(TakuButton confirm) {
        var cancel = button("Cancel", TakuButtonHierarchy.SECONDARY);
        cancel.setOnClickListener(unused -> cancelEditor());
        var row = new LinearLayout(context);
        row.addView(cancel, new LinearLayout.LayoutParams(0, -2, 1));
        var confirmSize = new LinearLayout.LayoutParams(0, -2, 1);
        confirmSize.leftMargin = dp(TakuSpace.SMALL);
        row.addView(confirm, confirmSize);
        return row;
    }

    private void cancelEditor() {
        if (mode == Mode.LISTS || mode == Mode.NOTE) runEditor(onCancel);
    }

    private void runEditor(Runnable operation) {
        try {
            operation.run();
        } catch (RuntimeException failure) {
            Log.w("NotebookOverlay", "Screenshot action could not finish: " + LibraryAccess.code(failure));
            Toast.makeText(context, "Couldn't finish. Try again.", Toast.LENGTH_SHORT).show();
        }
    }

    private boolean snapshotKeyboard() {
        WindowInsets insets = root == null ? null : root.getRootWindowInsets();
        return insets != null && insets.isVisible(WindowInsets.Type.ime());
    }

    private void openKeyboard() {
        if (mode != Mode.NOTE || root == null || !root.hasWindowFocus() || editor == null) return;
        if (backDispatcher == null) {
            backDispatcher = root.findOnBackInvokedDispatcher();
            if (backDispatcher != null) backDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY, cancelNote);
        }
        if (!requestKeyboard) return;
        requestKeyboard = false;
        editor.requestFocus();
        var controller = editor.getWindowInsetsController();
        if (controller != null) {
            controller.show(WindowInsets.Type.ime());
        } else {
            context.getSystemService(InputMethodManager.class).showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    private void closeKeyboard() {
        requestKeyboard = false;
        if (backDispatcher != null) {
            backDispatcher.unregisterOnBackInvokedCallback(cancelNote);
            backDispatcher = null;
        }
        if (editor != null) {
            var controller = editor.getWindowInsetsController();
            if (controller != null) controller.hide(WindowInsets.Type.ime());
            if (editor.getWindowToken() != null) context.getSystemService(InputMethodManager.class)
                    .hideSoftInputFromWindow(editor.getWindowToken(), 0);
        }
    }

    private void blink() {
        FrameLayout pair = eyes;
        if (pair == null || root == null || !ValueAnimator.areAnimatorsEnabled()) return;
        pair.animate().scaleY(.14f).setDuration(85).withEndAction(() ->
                pair.animate().scaleY(1f).setDuration(125).start()).start();
        main.postDelayed(blink, mode == Mode.READING ? 1_650 : 4_200);
    }

    private void stopMorph() {
        if (morph != null) {
            morph.cancel();
            morph = null;
        }
    }

    private void updateFrame(Frame frame) {
        setFrame(frame);
        windows.updateViewLayout(root, params);
    }

    private void setFrame(Frame frame) {
        displayed = frame;
        params.x = frame.x();
        params.y = frame.y();
        params.width = frame.width();
        params.height = frame.height();
        background.setCornerRadius(frame.radius());
        if (root != null) root.invalidateOutline();
    }

    private static int interpolate(int from, int to, float progress) {
        return from + Math.round((to - from) * progress);
    }

    private LinearLayout column() {
        var column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private LinearLayout body(String title) {
        var body = column();
        body.setPadding(0, 0, 0, dp(TakuSpace.STANDARD));
        var titleSize = rowParams(TakuSpace.STANDARD);
        titleSize.topMargin = dp(TakuSpace.TIGHT);
        body.addView(line(title, TakuText.BODY_18_TALL, COLORS.labelsPrimary), titleSize);
        return body;
    }

    private LinearLayout.LayoutParams rowParams(float sideMargin) {
        var result = new LinearLayout.LayoutParams(-1, -2);
        result.setMargins(dp(sideMargin), dp(TakuSpace.STANDARD), dp(sideMargin), 0);
        return result;
    }

    private TextView statusLabel() {
        var label = line(message, TakuText.CAPTION_12_COMPACT, COLORS.labelsPrimary);
        label.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        return label;
    }

    private TextView line(String text, TakuTextStyle style, int color) {
        var line = new TextView(context);
        line.setText(text);
        line.setSingleLine();
        line.setEllipsize(TextUtils.TruncateAt.END);
        TakuTheme.text(line, style, color);
        return line;
    }

    private TakuButton button(String title, TakuButtonHierarchy hierarchy) {
        var button = new TakuButton(context);
        button.setHierarchy(hierarchy);
        // 48dp tall: buttons in one row can't each extend a smaller touch area to 48.
        button.setSize(TakuButtonSize.COMFORTABLE);
        button.setText(title);
        return button;
    }

    private int dp(float amount) {
        return TakuTheme.dpInt(context, amount);
    }

    private final class OverlayView extends FrameLayout {
        OverlayView() {
            super(context);
            setBackground(background);
            setClipToOutline(true);
        }

        @Override public void onWindowFocusChanged(boolean focused) {
            super.onWindowFocusChanged(focused);
            if (focused) post(NotebookScreenshotOverlay.this::openKeyboard);
        }

        @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
            post(() -> {
                if (root != this) return;
                Geometry current = position();
                if (current.equals(geometry)) return;
                if (mode == Mode.NOTE && current.equals(new Geometry(geometry.x(), geometry.y(),
                        geometry.width(), current.maxHeight(), geometry.headerHeight(), geometry.eyesLeft(),
                        geometry.labelLeft(), geometry.camera()))) {
                    geometry = current;
                    stopMorph();
                    target = measureFrame();
                    updateFrame(target);
                } else {
                    render(false);
                }
            });
            return super.onApplyWindowInsets(insets);
        }

        @Override public boolean dispatchKeyEvent(KeyEvent event) {
            if (mode == Mode.NOTE && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) cancelEditor();
                return true;
            }
            return super.dispatchKeyEvent(event);
        }

        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            if (mode != Mode.CARD) return super.dispatchTouchEvent(event);

            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_OUTSIDE) {
                collapseCard();
                return true;
            }
            if (action == MotionEvent.ACTION_DOWN) main.removeCallbacks(cardTimeout);
            boolean handled = super.dispatchTouchEvent(event);
            if (mode == Mode.CARD && (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL || !handled)) {
                scheduleCardTimeout();
            }
            return handled;
        }
    }
}
