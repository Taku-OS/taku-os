package org.agentos.assistant;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup.LayoutParams;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/** Top-island confirmation matching TopIslandFrame + OptionShareIsland ("Send group poll"). */
public final class DiningPhoneConfirmActivity extends Activity {
    static final String EXTRA_KEY = "questionKey";
    static final String EXTRA_THREAD = "threadId";
    static final String EXTRA_CARD = "cardJson";

    private static final int CARD_FILL = 0xFF121212;
    private static final int ISLAND_CHIP = 0x14FFFFFF;
    private static final int ISLAND_TEXT = 0xCCFFFFFF;
    private static final int ISLAND_TEXT_STRONG = 0xEBFFFFFF;
    private static final int ISLAND_TEXT_MUTED = 0xA3FFFFFF;
    private static final int ISLAND_INK = 0xFFFFFFFF;
    private static final int ISLAND_INK_TEXT = 0xEB000000;

    private static final Set<String> DISMISSED_KEYS = ConcurrentHashMap.newKeySet();
    private static volatile DiningPhoneConfirmActivity active;

    private String questionKey = "";
    private String threadId = "";
    private boolean responding;
    private boolean answered;

    static boolean shouldLaunch(String key) {
        return active == null && key != null && !key.isEmpty() && !DISMISSED_KEYS.contains(key);
    }

    static void dismissIfNotIn(Set<String> liveKeys) {
        DISMISSED_KEYS.removeIf(k -> !liveKeys.contains(k));
        DiningPhoneConfirmActivity current = active;
        if (current != null && !liveKeys.contains(current.questionKey)) {
            current.runOnUiThread(() -> {
                if (!current.isFinishing() && !current.isDestroyed()) current.finish();
            });
        }
    }

    static void launch(Context context, String key, String threadId, JSONObject card) {
        Intent intent = new Intent(context, DiningPhoneConfirmActivity.class)
                .putExtra(EXTRA_KEY, key)
                .putExtra(EXTRA_THREAD, threadId == null ? "" : threadId)
                .putExtra(EXTRA_CARD, card.toString())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        context.startActivity(intent);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarContrastEnforced(false);
        getWindow().setNavigationBarContrastEnforced(false);
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        getWindow().setAttributes(lp);

        questionKey = getIntent().getStringExtra(EXTRA_KEY);
        if (questionKey == null) questionKey = "";
        threadId = getIntent().getStringExtra(EXTRA_THREAD);
        if (threadId == null) threadId = "";

        JSONObject card;
        try {
            String raw = getIntent().getStringExtra(EXTRA_CARD);
            if (raw == null || questionKey.isEmpty()) {
                finish();
                return;
            }
            card = new JSONObject(raw);
        } catch (Exception invalid) {
            finish();
            return;
        }

        active = this;
        collapseSystemIsland();
        setContentView(buildContent(card));
        hideStatusBar();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideStatusBar();
    }

    @Override
    protected void onDestroy() {
        if (active == this) {
            active = null;
        }
        if (!isChangingConfigurations() && !answered && !questionKey.isEmpty()) {
            DISMISSED_KEYS.add(questionKey);
        }
        super.onDestroy();
    }

    private void hideStatusBar() {
        WindowInsetsController controller = getWindow().getInsetsController();
        if (controller != null) {
            controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            controller.hide(WindowInsets.Type.statusBars());
        }
    }

    private void collapseSystemIsland() {
        try {
            getContentResolver().call(Uri.parse("content://com.android.systemui.island"), "collapse", null, null);
        } catch (RuntimeException ignored) {}
    }

    private View buildContent(JSONObject card) {
        FrameLayout root = new FrameLayout(this);
        root.setOnClickListener(v -> {
            if (!responding) finish();
        });

        int margin = dp(8);
        int pad = dp(16);
        int screenWidth = getWindowManager().getCurrentWindowMetrics().getBounds().width();
        int width = Math.max(dp(240), screenWidth - 2 * margin);

        LinearLayout shell = column();
        shell.setBackground(rounded(CARD_FILL, dp(40)));
        shell.setClipToOutline(true);
        shell.setPadding(pad, pad, pad, pad);
        shell.setClickable(true);

        // Top chrome row: exact TopIslandFrame eyes (left) + expand glyph (right)
        LinearLayout chrome = new LinearLayout(this);
        chrome.setOrientation(LinearLayout.HORIZONTAL);
        chrome.setGravity(Gravity.CENTER_VERTICAL);
        chrome.addView(new IslandEyesView(this), new LinearLayout.LayoutParams(dp(32), dp(32)));
        chrome.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        chrome.addView(expandButton(), new LinearLayout.LayoutParams(dp(32), dp(32)));
        shell.addView(chrome, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(32)));

        // Scrollable content body matching OptionShareIsland (4dp after chrome, 12dp between blocks)
        LinearLayout body = column();
        String title = card.optString("title", "Call restaurant");
        body.addView(text(title, 18f, ISLAND_TEXT, false), new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        JSONArray fields = card.optJSONArray("fields");
        int start = 0;
        if (fields != null && fields.length() >= 3) {
            JSONObject first = fields.optJSONObject(0);
            JSONObject second = fields.optJSONObject(1);
            if (first != null && second != null
                    && "field".equals(first.optString("style"))
                    && "field".equals(second.optString("style"))) {
                LinearLayout venueCard = column();
                venueCard.setBackground(rounded(ISLAND_CHIP, dp(20)));
                venueCard.setPadding(pad, pad, pad, pad);
                venueCard.addView(text(first.optString("value"), 18f, ISLAND_TEXT, false),
                        new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
                TextView addr = text(second.optString("value"), 12f, ISLAND_TEXT_MUTED, false);
                addWithTop(venueCard, addr, dp(4));
                addWithTop(body, venueCard, dp(12));
                start = 2;
            }
        }

        if (fields != null && start < fields.length()) {
            LinearLayout detailsCard = column();
            detailsCard.setBackground(rounded(ISLAND_CHIP, dp(20)));
            detailsCard.setPadding(pad, dp(10), pad, dp(10));
            for (int i = start; i < fields.length(); i++) {
                JSONObject item = fields.optJSONObject(i);
                if (item == null) continue;
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, dp(6), 0, dp(6));
                TextView label = text(item.optString("label"), 13.5f, ISLAND_TEXT_MUTED, false);
                TextView value = text(item.optString("value"), 15f, ISLAND_TEXT_STRONG, true);
                value.setFontFeatureSettings("kern, tnum");
                value.setGravity(Gravity.END);
                row.addView(label, new LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
                LinearLayout.LayoutParams vp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1);
                vp.setMarginStart(dp(16));
                row.addView(value, vp);
                detailsCard.addView(row, new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            }
            if (detailsCard.getChildCount() > 0) addWithTop(body, detailsCard, dp(12));
        }

        String summary = card.optString("summary", "");
        if (!summary.isBlank()) {
            TextView note = text(summary, 12f, ISLAND_TEXT_MUTED, false);
            note.setLineSpacing(dp(3), 1f);
            addWithTop(body, note, dp(12));
        }

        String confirmLabel = card.optString("confirmLabel", "Call restaurant");
        Button confirmBtn = shareButton(confirmLabel, true, () -> submit("confirm"));
        addWithTop(body, confirmBtn, dp(12));

        Button cancelBtn = shareButton(isChinese() ? "暂不拨打" : "Not now", false, () -> submit("cancel"));
        addWithTop(body, cancelBtn, dp(12));

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.addView(body);
        addWithTop(shell, scroll, dp(4));

        FrameLayout.LayoutParams shellParams = new FrameLayout.LayoutParams(
                width, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        shellParams.topMargin = margin;
        shellParams.bottomMargin = margin;
        root.addView(shell, shellParams);

        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int bottom = Math.max(
                    insets.getInsets(WindowInsets.Type.navigationBars()).bottom,
                    insets.getInsets(WindowInsets.Type.ime()).bottom);
            root.setPadding(0, 0, 0, bottom);
            return insets;
        });
        return root;
    }

    private void submit(String decision) {
        if (responding) return;
        responding = true;
        try {
            JSONObject response = new JSONObject().put("decision", decision);
            NativeClient.respond(questionKey, response, new NativeClient.Callback() {
                @Override public void ready(JSONObject value) {
                    runOnUiThread(() -> {
                        answered = true;
                        if (!isFinishing() && !isDestroyed()) finish();
                    });
                }

                @Override public void failed(String message) {
                    runOnUiThread(DiningPhoneConfirmActivity.this::showResponseFailure);
                }
            });
        } catch (Exception invalid) {
            showResponseFailure();
        }
    }

    private void showResponseFailure() {
        responding = false;
        if (!isFinishing() && !isDestroyed()) {
            Toast.makeText(this, isChinese() ? "操作未完成，请重试。" : "Could not respond. Try again.", Toast.LENGTH_SHORT).show();
        }
    }

    private ImageButton expandButton() {
        ImageButton button = new ImageButton(this);
        button.setImageResource(R.drawable.ic_taku_island_expand);
        button.setScaleType(ImageView.ScaleType.FIT_CENTER);
        button.setImageTintList(ColorStateList.valueOf(ISLAND_INK));
        button.setContentDescription(isChinese() ? "打开对话" : "Open conversation");
        button.setPadding(dp(6), dp(6), dp(6), dp(6));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x24FFFFFF), null, rounded(Color.WHITE, dp(999))));
        button.setStateListAnimator(null);
        button.setElevation(0);
        button.setOnClickListener(v -> {
            if (!responding && AgentFrontendLauncher.openThread(this, threadId)) finish();
        });
        return button;
    }

    private Button shareButton(String label, boolean primary, Runnable click) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(16f);
        button.setTypeface(TakuText.body(this, false));
        button.setLetterSpacing(-0.01f);
        button.setIncludeFontPadding(false);
        button.setTextColor(primary ? ISLAND_INK_TEXT : ISLAND_TEXT_MUTED);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(16), dp(11), dp(16), dp(11));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(44));
        button.setMinimumHeight(dp(44));
        button.setStateListAnimator(null);
        button.setElevation(0);
        int fill = primary ? ISLAND_INK : ISLAND_CHIP;
        int ripple = primary ? 0x1F000000 : 0x24FFFFFF;
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), rounded(fill, dp(999)), null));
        button.setOnClickListener(v -> click.run());
        return button;
    }

    private TextView text(String value, float sizeSp, int color, boolean medium) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        view.setLetterSpacing(-0.01f);
        Typeface face = TakuText.body(this, medium);
        view.setTypeface(face);
        return view;
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private void addWithTop(LinearLayout parent, View child, int topPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.topMargin = topPx;
        parent.addView(child, lp);
    }

    private GradientDrawable rounded(int color, int radiusPx) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(radiusPx);
        return shape;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private boolean isChinese() {
        Locale locale = getResources().getConfiguration().getLocales().get(0);
        return "zh".equals((locale == null ? Locale.getDefault() : locale).getLanguage());
    }

    private static final class IslandEyesView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        IslandEyesView(Context context) {
            super(context);
            paint.setColor(ISLAND_INK);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float d = getResources().getDisplayMetrics().density;
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float w = 6f * d, h = 12f * d, r = 3f * d;
            canvas.drawRoundRect(cx - 8f * d, cy - h / 2f, cx - 8f * d + w, cy + h / 2f, r, r, paint);
            canvas.drawRoundRect(cx + 2f * d, cy - h / 2f, cx + 2f * d + w, cy + h / 2f, r, r, paint);
        }
    }
}
