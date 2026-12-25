// SPDX-License-Identifier: Apache-2.0
package com.android.settings.password;

import android.app.Activity;
import android.content.Context;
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
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;

import com.android.settings.R;
import com.android.settings.biometrics.fingerprint.TakuLayerColors;

/**
 * Initial setup chrome. Hosts keep their original credential controls and own all transitions.
 * Every font scale, display size, orientation, layout direction and accessibility service uses
 * this layout: the page wraps and scrolls instead of handing the screen back to the platform.
 */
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
    private final ScrollView mScroll;
    private final Page mPage;
    private final TextView mTitle;
    private final TextView mHint;
    private final TextView mAction;
    private final TakuCredentialLayout mLayout;
    final FrameLayout body;

    /** The verified setup marker. Display, font and accessibility settings never opt out. */
    static boolean allowed(Activity host) {
        return !host.isFinishing()
                && (TakuCredentialGate.enabled(host) || TakuCredentialGate.confirming(host));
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

    /**
     * SetupChooseLockGeneric only forwards to the requested PIN, password or pattern screen.
     * Show the setup sky behind that hand-over, never the stock picker frame.
     */
    static void backdrop(Activity host) {
        if (host.isFinishing() || !TakuCredentialGate.trampoline(host)) return;
        View decor = host.getWindow().getDecorView();
        ViewGroup content = host.findViewById(android.R.id.content);
        if (!(decor instanceof FrameLayout) || content == null) return;
        ImageView sky = sky(host);
        sky.setClickable(true);
        content.setVisibility(INVISIBLE);
        content.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        ((FrameLayout) decor).addView(sky, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        WindowInsetsController bars = host.getWindow().getInsetsController();
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if (bars != null) bars.setSystemBarsAppearance(light, light);
    }

    private static ImageView sky(Context context) {
        ImageView sky = new ImageView(context);
        sky.setScaleType(ImageView.ScaleType.CENTER_CROP);
        sky.setImageResource(R.drawable.taku_fp_sky);
        sky.setForeground(new ColorDrawable(TakuLayerColors.MIST));
        sky.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        return sky;
    }

    /** Announce the platform's button role for drawn and text controls. */
    static void button(View view) {
        view.setAccessibilityDelegate(new AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
    }

    private TakuCredentialUi(Activity host, View original) {
        super(host);
        mHost = host;
        mOriginal = original;
        mLayout = new TakuCredentialLayout(getResources().getDisplayMetrics().density);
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
        mSky = sky(host);
        addView(mSky);
        mScroll = new ScrollView(host);
        mScroll.setFillViewport(true);
        mScroll.setClipToPadding(false);
        mScroll.setVerticalScrollBarEnabled(true);
        mScroll.setSaveEnabled(false);
        addView(mScroll, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        mPage = new Page(host);
        mScroll.addView(mPage, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        mBack = new View(host) {
            private final Paint mPen = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                // The chevron points to the start edge, mirrored for right-to-left languages.
                if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) c.scale(-1, 1, getWidth() / 2f, 0);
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
        button(mBack);
        back(null);
        mSteps = new View(host) {
            private final Paint mPen = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) c.scale(-1, 1, getWidth() / 2f, 0);
                c.scale(getWidth() / 72f, getHeight() / 6f);
                mPen.setColor(TakuLayerColors.STEP_DONE);
                for (int i = 0; i < 3; i++) c.drawCircle(3 + 12 * i, 3, 3, mPen);
                mPen.setColor(INK);
                c.drawRoundRect(36, 0, 60, 6, 3, 3, mPen);
                mPen.setColor(TakuLayerColors.BLACK_A16);
                c.drawCircle(69, 3, 3, mPen);
            }
        };
        mSteps.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        mTitle = text("", 32, INK, Gravity.START | Gravity.CENTER_VERTICAL);
        mTitle.setLetterSpacing(-2f / 32f);
        mTitle.setAccessibilityHeading(true);
        mTitle.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        mTitle.setLineHeight(dp(38));
        mTitle.setMinHeight(dp(38));
        mHint = text("", 16, TakuLayerColors.LABEL_SECONDARY, Gravity.START | Gravity.CENTER_VERTICAL);
        mHint.setLineHeight(dp(24));
        mHint.setMinHeight(dp(24));
        body = new FrameLayout(host);
        mAction = text("", 16, TakuLayerColors.ON_ACTION_PRIMARY, Gravity.CENTER);
        mAction.setTypeface(getResources().getFont(R.font.taku_fp_medium));
        mAction.setBackground(round(TakuLayerColors.ACTION_PRIMARY, 24));
        mAction.setMinHeight(dp(48));
        mAction.setPadding(dp(16), dp(12), dp(16), dp(12));
        mAction.setVisibility(GONE);
        mAction.setFocusable(true);
        button(mAction);
        // Traversal follows the visual order: back, heading, hint, controls, action.
        for (View child : new View[] {mBack, mSteps, mTitle, mHint, body, mAction}) {
            mPage.addView(child);
        }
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
        // Wrap at any font size; the page scrolls instead of clipping.
        label.setTextAlignment(TEXT_ALIGNMENT_GRAVITY);
        return label;
    }

    void back(OnClickListener click) {
        mBack.setOnClickListener(click == null ? v -> mHost.onBackPressed() : click);
    }

    void heading(CharSequence title, CharSequence subtitle) {
        // A live region announces each new stage once; never repeat unchanged text.
        if (!title.toString().contentEquals(mTitle.getText())) mTitle.setText(title);
        if (!subtitle.toString().contentEquals(mHint.getText())) mHint.setText(subtitle);
        mHost.setTitle(title);
    }

    void action(CharSequence label, boolean enabled, OnClickListener click) {
        mAction.setText(label);
        mAction.setVisibility(label == null ? GONE : VISIBLE);
        mAction.setEnabled(enabled);
        mAction.setAlpha(enabled ? 1f : .36f);
        mAction.setOnClickListener(click);
    }

    @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        mPage.requestLayout();
        return insets;
    }

    private static int exact(int n) {
        return MeasureSpec.makeMeasureSpec(Math.max(n, 0), MeasureSpec.EXACTLY);
    }

    private static final int FREE = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);

    private int mViewport;

    @Override protected void onMeasure(int ws, int hs) {
        mViewport = MeasureSpec.getSize(hs);
        super.onMeasure(ws, hs);
    }

    /** Header, controls and action in one column that scrolls once it exceeds the window. */
    private final class Page extends ViewGroup {
        private int mStart;
        private int mEnd;

        Page(Context context) {
            super(context);
        }

        @Override protected void onMeasure(int ws, int hs) {
            int width = MeasureSpec.getSize(ws);
            int viewport = mViewport > 0 ? mViewport : MeasureSpec.getSize(hs);
            WindowInsets insets = getRootWindowInsets();
            android.graphics.Insets safe = insets == null ? android.graphics.Insets.NONE
                    : insets.getInsets(WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout());
            int nav = insets == null ? 0
                    : insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
            int ime = insets == null ? 0 : insets.getInsets(WindowInsets.Type.ime()).bottom;
            // adjustResize can already have deducted the keyboard from this window.
            int rootHeight = getRootView().getHeight();
            int visible = Math.min(viewport, rootHeight > 0 ? rootHeight - ime : viewport);
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            mStart = rtl ? safe.right : safe.left;
            mEnd = rtl ? safe.left : safe.right;
            int line = exact(width - mStart - mEnd - dp(48));
            mBack.measure(exact(dp(44)), exact(dp(44)));
            mSteps.measure(exact(dp(72)), exact(dp(6)));
            mTitle.measure(line, FREE);
            mHint.measure(line, FREE);
            int action = 0;
            if (mAction.getVisibility() != GONE) {
                mAction.measure(line, FREE);
                action = mAction.getMeasuredHeight();
            }
            int bodyWidth = exact(width - mStart - mEnd);
            body.measure(bodyWidth, FREE);
            mLayout.solve(viewport, visible, safe.top, nav, ime > 0, mTitle.getMeasuredHeight(),
                    mHint.getMeasuredHeight(), body.getMeasuredHeight(), action);
            body.measure(bodyWidth, exact(mLayout.bodyHeight));
            setMeasuredDimension(width, mLayout.height);
        }

        private void place(View view, int start, int y) {
            int w = view.getMeasuredWidth();
            int x = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? getWidth() - start - w : start;
            view.layout(x, y, x + w, y + view.getMeasuredHeight());
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            TakuCredentialLayout at = mLayout;
            place(mBack, mStart + dp(16), at.top);
            mSteps.layout((getWidth() - mSteps.getMeasuredWidth()) / 2, at.top + dp(19),
                    (getWidth() + mSteps.getMeasuredWidth()) / 2, at.top + dp(25));
            place(mTitle, mStart + dp(24), at.titleY);
            place(mHint, mStart + dp(24), at.hintY);
            place(body, mStart, at.bodyY);
            if (mAction.getVisibility() != GONE) place(mAction, mStart + dp(24), at.actionY);
        }
    }
}
