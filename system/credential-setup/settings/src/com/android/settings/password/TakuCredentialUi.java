// SPDX-License-Identifier: Apache-2.0
package com.android.settings.password;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import com.android.settings.R;
import com.android.settings.biometrics.fingerprint.TakuLayerColors;

/** Initial setup chrome. Hosts keep their original credential controls and own all transitions. */
final class TakuCredentialUi extends FrameLayout {
    private static final int INK = TakuLayerColors.LABEL_PRIMARY;
    private final Activity mHost;
    private final View mOriginal;
    private final int mOriginalAccessibility;
    private final int mOriginalFocus;
    private final int mOriginalVisibility;
    private final int mOriginalBars;
    private final View mBack;
    private final View mSteps;
    private final ImageView mSky;
    private final TextView mTitle;
    private final TextView mHint;
    private final TextView mAction;
    final FrameLayout body;

    static boolean allowed(Activity host) {
        if (!TakuCredentialGate.enabled(host) || host.isFinishing() || host.isInMultiWindowMode()) {
            return false;
        }
        Configuration config = host.getResources().getConfiguration();
        return config.orientation == Configuration.ORIENTATION_PORTRAIT
                && config.screenWidthDp >= 350 && config.screenHeightDp >= 700
                && config.fontScale <= 1.25f
                && config.getLayoutDirection() == LAYOUT_DIRECTION_LTR
                && !host.getSystemService(AccessibilityManager.class).isTouchExplorationEnabled();
    }

    static TakuCredentialUi attach(Activity host, View fragmentRoot) {
        if (!allowed(host) || fragmentRoot == null) return null;
        // Settings applies its own system-bar padding to android.R.id.content.
        // Draw against the full window so that our safe-area insets are applied only once.
        View decor = host.getWindow().getDecorView();
        if (!(decor instanceof FrameLayout)) return null;
        ViewGroup parent = host.findViewById(android.R.id.content);
        if (!(parent instanceof FrameLayout) || parent.getChildCount() != 1) return null;
        // Keep the launcher's security flags, including on the Lineage grid-size page.
        host.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        TakuCredentialUi ui = new TakuCredentialUi(host, parent.getChildAt(0));
        ((FrameLayout) decor).addView(ui, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        return ui;
    }

    private TakuCredentialUi(Activity host, View original) {
        super(host);
        mHost = host;
        mOriginal = original;
        mOriginalVisibility = original.getVisibility();
        mOriginalAccessibility = original.getImportantForAccessibility();
        mOriginalFocus = original instanceof ViewGroup
                ? ((ViewGroup) original).getDescendantFocusability() : 0;
        // The framework still owns the hidden Glif layouts and their validation callbacks.
        setClickable(true);
        setFilterTouchesWhenObscured(true);
        setSaveFromParentEnabled(false);
        setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        setImportantForContentCapture(IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        mSky = new ImageView(host);
        mSky.setScaleType(ImageView.ScaleType.CENTER_CROP);
        mSky.setImageResource(R.drawable.taku_fp_sky);
        mSky.setForeground(new ColorDrawable(TakuLayerColors.MIST));
        addView(mSky);

        mSteps = new View(host) {
            private final Paint mPen = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                c.scale(getWidth() / 72f, getHeight() / 6f);
                mPen.setColor(TakuLayerColors.STEP_DONE);
                for (int i = 0; i < 3; i++) c.drawCircle(3 + 12 * i, 3, 3, mPen);
                mPen.setColor(INK);
                c.drawRoundRect(36, 0, 60, 6, 3, 3, mPen);
                mPen.setColor(TakuLayerColors.BLACK_A16);
                c.drawCircle(69, 3, 3, mPen);
            }
        };
        addView(mSteps);
        mBack = new View(host) {
            private final Paint mPen = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                c.scale(getWidth() / 44f, getHeight() / 44f);
                mPen.setColor(INK);
                mPen.setStrokeWidth(2.25f);
                mPen.setStrokeCap(Paint.Cap.ROUND);
                c.drawLine(25, 16, 19, 22, mPen);
                c.drawLine(19, 22, 25, 28, mPen);
            }
        };
        mBack.setFocusable(true);
        mBack.setContentDescription(host.getText(R.string.taku_fp_back));
        mBack.setBackground(round(TakuLayerColors.SURFACE, 22));
        back(null);
        addView(mBack);
        mTitle = text("", 32, INK, Gravity.START | Gravity.CENTER_VERTICAL);
        mTitle.setLetterSpacing(-2f / 32f);
        mTitle.setAccessibilityHeading(true);
        mTitle.setLineHeight(dp(38));
        mTitle.setMinHeight(dp(38));
        addView(mTitle);
        mHint = text("", 16, TakuLayerColors.LABEL_SECONDARY, Gravity.START | Gravity.CENTER_VERTICAL);
        mHint.setLineHeight(dp(24));
        mHint.setMinHeight(dp(24));
        addView(mHint);
        body = new FrameLayout(host);
        addView(body);
        mAction = text("", 16, TakuLayerColors.ON_ACTION_PRIMARY, Gravity.CENTER);
        mAction.setTypeface(getResources().getFont(R.font.taku_fp_medium));
        mAction.setBackground(round(TakuLayerColors.ACTION_PRIMARY, 24));
        mAction.setVisibility(GONE);
        mAction.setFocusable(true);
        addView(mAction);
        original.setVisibility(INVISIBLE);
        original.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        if (original instanceof ViewGroup) {
            ((ViewGroup) original).setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        }
        WindowInsetsController bars = host.getWindow().getInsetsController();
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        mOriginalBars = bars == null ? 0 : bars.getSystemBarsAppearance() & light;
        if (bars != null) bars.setSystemBarsAppearance(light, light);
    }

    void detach() {
        if (getParent() == null) return;
        ((ViewGroup) getParent()).removeView(this);
        mOriginal.setVisibility(mOriginalVisibility);
        mOriginal.setImportantForAccessibility(mOriginalAccessibility);
        if (mOriginal instanceof ViewGroup) {
            ((ViewGroup) mOriginal).setDescendantFocusability(mOriginalFocus);
        }
        WindowInsetsController bars = mHost.getWindow().getInsetsController();
        if (bars != null) bars.setSystemBarsAppearance(mOriginalBars,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
    }

    int dp(float n) {
        return Math.round(n * getResources().getDisplayMetrics().density);
    }

    GradientDrawable round(int color, float radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(radius));
        bg.setColor(color);
        return bg;
    }

    TextView text(CharSequence value, int sp, int color, int gravity) {
        TextView label = new TextView(mHost);
        label.setIncludeFontPadding(false);
        label.setTextSize(sp);
        label.setTextColor(color);
        label.setTypeface(getResources().getFont(sp >= 24 ? R.font.taku_fp_space
                : sp == 18 ? R.font.taku_fp_medium : R.font.taku_fp_regular));
        label.setLetterSpacing(-.01f);
        label.setText(value);
        label.setGravity(gravity);
        return label;
    }

    void back(OnClickListener click) {
        mBack.setOnClickListener(click == null ? v -> mHost.onBackPressed() : click);
    }

    void heading(CharSequence title, CharSequence subtitle) {
        mTitle.setText(title);
        mHint.setText(subtitle);
    }

    void action(CharSequence label, boolean enabled, OnClickListener click) {
        mAction.setText(label);
        mAction.setVisibility(label == null ? GONE : VISIBLE);
        mAction.setEnabled(enabled);
        mAction.setAlpha(enabled ? 1f : .36f);
        mAction.setOnClickListener(click);
    }

    @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        requestLayout();
        return insets;
    }

    private int mTop, mHeadingY, mHintY, mBodyY, mButtonY;

    private static int exact(int n) {
        return MeasureSpec.makeMeasureSpec(Math.max(n, 0), MeasureSpec.EXACTLY);
    }

    @Override protected void onMeasure(int ws, int hs) {
        int width = MeasureSpec.getSize(ws), height = MeasureSpec.getSize(hs);
        setMeasuredDimension(width, height);
        mSky.measure(exact(width), exact(height));
        WindowInsets insets = getRootWindowInsets();
        int top = insets == null ? 0 : insets.getInsets(WindowInsets.Type.systemBars()
                | WindowInsets.Type.displayCutout()).top;
        int nav = insets == null ? 0 : insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
        int ime = insets == null ? 0 : insets.getInsets(WindowInsets.Type.ime()).bottom;
        // adjustResize can already have deducted the keyboard from this window.
        int bottom = Math.min(height, getRootView().getHeight() > 0
                ? getRootView().getHeight() - ime : height);
        boolean compact = bottom < dp(730);
        mTop = Math.max(dp(compact ? 32 : 60), top + dp(4));
        mBack.measure(exact(dp(44)), exact(dp(44)));
        mSteps.measure(exact(dp(72)), exact(dp(6)));
        int line = exact(width - dp(48));
        mTitle.measure(line, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        mHint.measure(line, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        mAction.measure(line, exact(dp(48)));
        mButtonY = bottom - (ime > 0 ? dp(12) : Math.max(dp(46), nav + dp(8))) - dp(48);
        mHeadingY = mTop + dp(compact ? 52 : bottom < dp(835) ? 62 : 90);
        mHintY = mHeadingY + mTitle.getMeasuredHeight() + dp(compact ? 6 : 12);
        int end = mAction.getVisibility() == GONE ? bottom - Math.max(nav, dp(24)) : mButtonY;
        int afterHint = mHintY + mHint.getMeasuredHeight() + dp(compact ? 10 : 16);
        mBodyY = Math.max(afterHint, Math.min(dp(288), end - dp(compact ? 200 : 482)));
        int space = end - mBodyY - dp(8);
        body.measure(exact(width), exact(space));
    }

    private void place(View view, int x, int y) {
        view.layout(x, y, x + view.getMeasuredWidth(), y + view.getMeasuredHeight());
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        place(mSky, 0, 0);
        place(mBack, dp(16), mTop);
        place(mSteps, (getWidth() - mSteps.getMeasuredWidth()) / 2, mTop + dp(19));
        place(mTitle, dp(24), mHeadingY);
        place(mHint, dp(24), mHintY);
        place(body, 0, mBodyY);
        if (mAction.getVisibility() != GONE) place(mAction, dp(24), mButtonY);
    }
}
