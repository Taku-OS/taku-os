// SPDX-License-Identifier: Apache-2.0
package com.android.settings.biometrics.fingerprint;

import static com.android.settings.biometrics.fingerprint.TakuFingerprintArt.INK;
import static com.android.settings.biometrics.fingerprint.TakuFingerprintArt.Mode;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.ScrollView;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import com.android.settings.R;

/** Setup-only renderer. The host still owns the sidecar, challenge, navigation and all results. */
public final class TakuFingerprintUi extends FrameLayout {
    private static final int TEXT = TakuLayerColors.LABEL_SECONDARY;
    private final Activity mHost;
    private final TextView mTitle;
    private final TextView mBody;
    private final TextView mCount;
    private final TextView mPrimary;
    private final TextView mSecondary;
    private final View mBack;
    private final View mSteps;
    private final ScrollView mScroll;
    private final Page mPage;
    private final ScrollView mHeader;
    private final TakuFingerprintArt mArt;
    private final TakuFingerprintProgress mProgress = new TakuFingerprintProgress();
    private final int[] mLocation = new int[2];
    private final Rect mSensor;
    private Mode mMode;
    private TakuFingerprintPrompt mPrompt;
    private ValueAnimator mFinish;
    private boolean mStopped;

    private final ValueAnimator.DurationScaleChangeListener mMotionListener = scale -> {
        if (scale == 0 && !mStopped && isAttachedToWindow()) {
            stopMotion();
            if (mFinish != null) mFinish.end();
        }
    };

    /**
     * Font scale, display size, layout direction and accessibility services never opt out: the
     * page wraps and scrolls. Only states the platform itself treats specially keep its layout:
     * split screen (Settings asks to leave it before enrolling) and landscape, where the sensor
     * guidance and the on-screen sensor position depend on the rotation.
     */
    static boolean supported(Activity host, Rect sensor) {
        Configuration config = host.getResources().getConfiguration();
        return TakuFingerprintGate.enabled(host) && !host.isFinishing()
                && !host.isInMultiWindowMode()
                && config.orientation == Configuration.ORIENTATION_PORTRAIT
                && (sensor == null || (!sensor.isEmpty()
                        && host.getDisplay().getRotation() == android.view.Surface.ROTATION_0));
    }

    static TakuFingerprintUi attach(Activity host, Rect sensor) {
        if (!supported(host, sensor)) return null;
        ViewGroup parent = host.findViewById(android.R.id.content);
        if (!(parent instanceof FrameLayout) || parent.getChildCount() != 1) return null;
        // Keep the Glif layout attached and measured for native callbacks and UDFPS geometry.
        // Its controls must not remain reachable by touch, keyboard or accessibility.
        View original = parent.getChildAt(0);
        TakuFingerprintUi ui = new TakuFingerprintUi(host, sensor);
        original.setAlpha(0);
        original.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        if (original instanceof ViewGroup) {
            ((ViewGroup) original).setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        }
        parent.addView(ui, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        return ui;
    }

    /**
     * BiometricEnrollActivity has no layout of its own. For the verified setup flow, draw the
     * setup sky behind confirm-lock and enrollment hand-overs instead of its window background.
     */
    public static void backdrop(Activity host) {
        if (host.isFinishing() || !TakuFingerprintGate.setupCaller(host)) return;
        host.addContentView(sky(host), new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.MATCH_PARENT));
        WindowInsetsController bars = host.getWindow().getInsetsController();
        int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        if (bars != null) bars.setSystemBarsAppearance(light, light);
    }

    static TakuFingerprintUi current(Activity host) {
        return host.getWindow().getDecorView().findViewWithTag(TakuFingerprintUi.class);
    }

    private TakuFingerprintUi(Activity host, Rect sensor) {
        super(host);
        mHost = host;
        mSensor = sensor;
        setTag(TakuFingerprintUi.class);
        setClickable(true);
        setFilterTouchesWhenObscured(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(sky(host), LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        mScroll = new ScrollView(host);
        mScroll.setFillViewport(true);
        mScroll.setSaveEnabled(false);
        addView(mScroll, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        mPage = new Page(host);
        mScroll.addView(mPage, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        mArt = new TakuFingerprintArt(host);
        mArt.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        mPage.addView(mArt, LayoutParams.MATCH_PARENT, dp(380));
        mSteps = new View(host) {
            private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) c.scale(-1, 1, getWidth() / 2f, 0);
                c.scale(getWidth() / 72f, getHeight() / 6f);
                for (int i = 0; i < 5; i++) {
                    mPaint.setColor(i < 3 ? TakuLayerColors.STEP_DONE : i == 3 ? TakuLayerColors.LABEL_PRIMARY
                            : TakuLayerColors.BLACK_A16);
                    if (i == 3) c.drawRoundRect(36, 0, 60, 6, 3, 3, mPaint);
                    else c.drawCircle(i == 4 ? 69 : 3 + 12 * i, 3, 3, mPaint);
                }
            }
        };
        mSteps.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        mPage.addView(mSteps, dp(72), dp(6));
        mBack = new View(host) {
            private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) c.scale(-1, 1, getWidth() / 2f, 0);
                c.scale(getWidth() / 44f, getHeight() / 44f);
                mPaint.setColor(INK);
                mPaint.setStrokeCap(Paint.Cap.ROUND);
                mPaint.setStrokeWidth(2.25f);
                c.drawLine(25, 16, 19, 22, mPaint);
                c.drawLine(19, 22, 25, 28, mPaint);
            }
        };
        mBack.setContentDescription(host.getText(R.string.taku_fp_back));
        mBack.setBackground(pill(host, TakuLayerColors.SURFACE, 22));
        mBack.setFocusable(true);
        mBack.setOnClickListener(v -> host.onBackPressed());
        accessibleButton(mBack);
        mPage.addView(mBack, dp(44), dp(44));
        mTitle = text(host, 32, R.font.taku_fp_space, TakuLayerColors.LABEL_PRIMARY);
        mTitle.setLetterSpacing(-.02f);
        mTitle.setLineHeight(dp(38));
        mTitle.setMinHeight(dp(38));
        mTitle.setAccessibilityHeading(true);
        // Each new instruction is announced once (heading() never repeats unchanged text).
        mTitle.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        mBody = text(host, 16, R.font.taku_fp_regular, TEXT);
        mBody.setLineHeight(dp(24));
        mBody.setLetterSpacing(-.01f);
        mBody.setMinHeight(dp(24));
        // Title and body scroll on their own above an on-screen sensor at large font sizes.
        android.widget.LinearLayout header = new android.widget.LinearLayout(host);
        header.setOrientation(android.widget.LinearLayout.VERTICAL);
        header.addView(mTitle, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        android.widget.LinearLayout.LayoutParams gap = new android.widget.LinearLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        gap.topMargin = dp(12);
        header.addView(mBody, gap);
        mHeader = new ScrollView(host);
        mHeader.setSaveEnabled(false);
        mHeader.addView(header, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        mPage.addView(mHeader);
        mCount = text(host, 16, R.font.taku_fp_regular, TEXT);
        mCount.setGravity(Gravity.CENTER);
        mCount.setMinHeight(dp(22));
        mCount.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        mPrimary = button(host, true, 48);
        mSecondary = button(host, false, 48);
        mPage.addView(mCount);
        mPage.addView(mPrimary);
        mPage.addView(mSecondary);
    }

    static ImageView sky(Context host) {
        ImageView sky = new ImageView(host);
        sky.setScaleType(ImageView.ScaleType.CENTER_CROP);
        sky.setImageResource(R.drawable.taku_fp_sky);
        sky.setForeground(new android.graphics.drawable.ColorDrawable(TakuLayerColors.MIST));
        sky.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        return sky;
    }

    /** Shared by setup credentials, fingerprint and face. Keep keyboard focus visible on the pill. */
    public static void accessibleButton(View view) {
        view.setDefaultFocusHighlightEnabled(false);
        float density = view.getResources().getDisplayMetrics().density;
        GradientDrawable ring = new GradientDrawable();
        ring.setColor(Color.TRANSPARENT);
        ring.setCornerRadius(view.getBackground() instanceof GradientDrawable
                ? ((GradientDrawable) view.getBackground()).getCornerRadius() : 24 * density);
        ring.setStroke(Math.max(1, Math.round(2 * density)), TakuLayerColors.BRAND);
        StateListDrawable focus = new StateListDrawable();
        focus.addState(new int[]{android.R.attr.state_focused}, ring);
        view.setForeground(focus);

        view.setAccessibilityDelegate(new AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
    }

    /**
     * Settings itself announces UDFPS and side-sensor progress to accessibility services.
     * Keep the visible count silent there, so every sample is announced once.
     */
    void nativeProgressAnnouncements(boolean announced) {
        mCount.setAccessibilityLiveRegion(announced ? ACCESSIBILITY_LIVE_REGION_NONE
                : ACCESSIBILITY_LIVE_REGION_POLITE);
    }

    public static TextView text(Context context, int size, int font, int color) {
        TextView label = new TextView(context);
        label.setIncludeFontPadding(false);
        label.setTextSize(size);
        label.setTextColor(color);
        label.setTypeface(context.getResources().getFont(font));
        label.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        return label;
    }

    public static TextView button(Context context, boolean primary, int height) {
        TextView button = text(context, 16, R.font.taku_fp_medium, primary ? TakuLayerColors.ON_ACTION_PRIMARY : INK);
        button.setGravity(Gravity.CENTER);
        float density = context.getResources().getDisplayMetrics().density;
        button.setMinHeight(Math.round(height * density));
        // Labels wrap inside the pill at large font sizes instead of touching its edges.
        button.setPadding(Math.round(16 * density), Math.round(8 * density),
                Math.round(16 * density), Math.round(8 * density));
        button.setBackground(pill(context, primary ? TakuLayerColors.ACTION_PRIMARY : TakuLayerColors.CONTROL, height / 2));
        button.setFocusable(true);
        accessibleButton(button);
        return button;
    }

    /**
     * Two dialog actions side by side, as in the handoff, or stacked full width once either
     * label needs more than half the row (large fonts, long translations). The primary action
     * then comes first.
     */
    public static final class Actions extends android.widget.LinearLayout {
        private final View mSecondary;
        private final View mPrimary;
        private final int mGap;
        private Boolean mRow;

        public Actions(Context context, View secondary, View primary) {
            super(context);
            mSecondary = secondary;
            mPrimary = primary;
            mGap = Math.round(8 * context.getResources().getDisplayMetrics().density);
            addView(secondary);
            addView(primary);
        }

        private boolean fits(View button, int half) {
            button.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            return button.getMeasuredWidth() <= half;
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int half = (MeasureSpec.getSize(widthSpec) - mGap) / 2;
            boolean row = fits(mSecondary, half) && fits(mPrimary, half);
            if (Boolean.valueOf(row).equals(mRow)) {
                super.onMeasure(widthSpec, heightSpec);
                return;
            }
            mRow = row;
            removeAllViewsInLayout();
            setOrientation(row ? HORIZONTAL : VERTICAL);
            LayoutParams first = row ? new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1)
                    : new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            LayoutParams second = row ? new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1)
                    : new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            if (row) {
                second.setMarginStart(mGap);
                addViewInLayout(mSecondary, -1, first, true);
                addViewInLayout(mPrimary, -1, second, true);
            } else {
                second.topMargin = mGap;
                addViewInLayout(mPrimary, -1, first, true);
                addViewInLayout(mSecondary, -1, second, true);
            }
            super.onMeasure(widthSpec, heightSpec);
        }
    }

    public static GradientDrawable pill(Context context, int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(context.getResources().getDisplayMetrics().density * radius);
        return shape;
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private void heading(int title, int body) {
        CharSequence text = getResources().getText(title);
        if (!text.toString().contentEquals(mTitle.getText())) mTitle.setText(text);
        mBody.setText(body);
        mHost.setTitle(title);
    }

    /** Only the setup background while a deferred introduction hands over to FindSensor. */
    void cover() {
        mArt.setVisibility(INVISIBLE);
        mCount.setVisibility(GONE);
        mPrimary.setVisibility(GONE);
        mSecondary.setVisibility(GONE);
    }

    void find(Mode location, OnClickListener next, OnClickListener skip) {
        mMode = location;
        mArt.show(location);
        heading(R.string.taku_fp_find_title, location == Mode.DISPLAY ? R.string.taku_fp_find_display
                : location == Mode.SIDE ? R.string.taku_fp_find_side : R.string.taku_fp_find_rear);
        mCount.setVisibility(GONE);
        mPrimary.setText(R.string.taku_fp_continue);
        mPrimary.setOnClickListener(next);
        mSecondary.setText(R.string.taku_fp_later);
        mSecondary.setOnClickListener(skip);
    }

    void scan(OnClickListener skip) {
        mMode = Mode.SCAN;
        mArt.show(mMode);
        heading(R.string.taku_fp_touch_title, R.string.taku_fp_touch_body);
        mCount.setVisibility(VISIBLE);
        mCount.setText(R.string.taku_fp_begin);
        mPrimary.setVisibility(GONE);
        mSecondary.setText(R.string.taku_fp_later);
        mSecondary.setOnClickListener(skip);
    }

    void added(OnClickListener next, OnClickListener another) {
        mMode = Mode.ADDED;
        mArt.show(mMode);
        heading(R.string.taku_fp_added_title, R.string.taku_fp_added_body);
        mCount.setVisibility(GONE);
        mPrimary.setText(R.string.taku_fp_continue);
        mPrimary.setOnClickListener(next);
        mSecondary.setBackgroundColor(Color.TRANSPARENT);
        mSecondary.setText(R.string.taku_fp_another);
        mSecondary.setOnClickListener(another);
        allowAnother(false);
    }

    void enableContinue(boolean enabled) {
        mPrimary.setEnabled(enabled);
        mPrimary.setAlpha(enabled ? 1 : .4f);
    }

    void allowAnother(boolean allowed) {
        mSecondary.setVisibility(allowed ? VISIBLE : GONE);
    }

    void setSensorReady(boolean ready) {
        if (mSensor != null) mArt.setVisibility(ready ? VISIBLE : INVISIBLE);
    }

    void pointer(boolean opticalDown) {
        mArt.hideGlyph(opticalDown);
    }

    void progress(int steps, int remaining, boolean animate, PointF guided, boolean edgeStage,
            Runnable nativeFinish) {
        if (mStopped || mHost.isFinishing() || !mProgress.accept(steps, remaining)) return;
        dismissHelp();
        if (mProgress.full()) {
            heading(R.string.taku_fp_added_title, R.string.taku_fp_ready_body);
            mSecondary.setVisibility(GONE);
        } else if (guided == null ? mProgress.coachEdges() : edgeStage) {
            heading(R.string.taku_fp_adjust_title, R.string.taku_fp_adjust_body);
        } else {
            heading(R.string.taku_fp_lift_title, R.string.taku_fp_lift_body);
        }
        mCount.setText(getResources().getString(R.string.taku_fp_count,
                mProgress.completed(), mProgress.total()));
        boolean play = animate && isAttachedToWindow() && TakuFingerprintArt.motion(mHost);
        mArt.sample(mProgress.fraction(), guided, play);
        resetTitle();
        if (play) {
            mTitle.setTranslationY(dp(8));
            mTitle.setAlpha(0);
            mTitle.animate().translationY(0).alpha(1).setDuration(350)
                    .setInterpolator(TakuFingerprintArt.EASE).start();
        }
        if (!mProgress.full()) return;
        // This only paces the transition after HAL success. Never infer success from animation.
        if (!play) {
            nativeFinish.run();
            return;
        }
        mFinish = ValueAnimator.ofFloat(0, 1);
        mFinish.setDuration(590);
        mFinish.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                if (animation != mFinish || mStopped || !isAttachedToWindow()) return;
                mFinish = null;
                nativeFinish.run();
            }
        });
        mFinish.start();
    }

    void help(CharSequence message) {
        if (mStopped || mProgress.full() || mHost.isFinishing() || mPrompt != null) return;
        mPrompt = new TakuFingerprintPrompt(mHost, R.string.taku_fp_help_title, message,
                () -> {
                    dismissHelp();
                    mSecondary.performClick();
                }, this::dismissHelp);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        blur(true);
        ((ViewGroup) getParent()).addView(mPrompt, LayoutParams.MATCH_PARENT,
                LayoutParams.MATCH_PARENT);
    }

    void blur(boolean enabled) {
        setRenderEffect(enabled ? RenderEffect.createBlurEffect(dp(8), dp(8),
                Shader.TileMode.CLAMP) : null);
    }

    boolean dismissHelp() {
        if (mPrompt == null) return false;
        ((ViewGroup) getParent()).removeView(mPrompt);
        mPrompt = null;
        blur(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setDescendantFocusability(FOCUS_AFTER_DESCENDANTS);
        return true;
    }

    private void resetTitle() {
        mTitle.animate().cancel();
        mTitle.setAlpha(1);
        mTitle.setTranslationY(0);
    }

    private void stopMotion() {
        resetTitle();
        mArt.stop();
    }

    void resume() {
        mStopped = false;
        if (isAttachedToWindow()) mArt.startWaiting();
    }

    void stop() {
        mStopped = true;
        dismissHelp();
        stopMotion();
        if (mFinish != null) {
            mFinish.removeAllListeners();
            mFinish.cancel();
            mFinish = null;
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        ValueAnimator.registerDurationScaleChangeListener(mMotionListener);
        WindowInsetsController controller = getWindowInsetsController();
        if (controller != null) {
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(light, light);
        }
        if (!mStopped) mArt.startWaiting();
    }

    @Override protected void onDetachedFromWindow() {
        ValueAnimator.unregisterDurationScaleChangeListener(mMotionListener);
        // The parent is dispatching detach to all children, including the prompt. Never remove a
        // sibling synchronously from this callback.
        mPrompt = null;
        stop();
        super.onDetachedFromWindow();
    }


    @Override public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        mPage.requestLayout();
        return insets;
    }

    private int mViewport;

    @Override protected void onMeasure(int ws, int hs) {
        mViewport = MeasureSpec.getSize(hs);
        super.onMeasure(ws, hs);
    }

    private static int exact(int n) {
        return MeasureSpec.makeMeasureSpec(Math.max(0, n), MeasureSpec.EXACTLY);
    }

    private static final int FREE = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);

    /**
     * The handoff column. Without an on-screen sensor it grows past the window and scrolls when
     * wrapped text leaves too little room (the art never shrinks below half size). With one, the
     * art stays on the sensor and the title and body scroll above it.
     */
    private final class Page extends FrameLayout {
        private int mTop;
        private int mHeadingY;
        private int mHeaderHeight;
        private int mCx;
        private int mCy;
        private int mCountY;
        private int mPrimaryY;
        private int mSecondaryY;
        private float mScale = 1;

        Page(Context context) {
            super(context);
        }

        @Override protected void onMeasure(int ws, int hs) {
            int w = MeasureSpec.getSize(ws);
            int h = mViewport > 0 ? mViewport : MeasureSpec.getSize(hs);
            int line = exact(w - dp(48));
            mBack.measure(exact(dp(44)), exact(dp(44)));
            mSteps.measure(exact(dp(72)), exact(dp(6)));
            mArt.measure(exact(w), exact(dp(380)));
            mHeader.measure(line, FREE);
            for (View view : new View[] {mCount, mPrimary, mSecondary}) view.measure(line, FREE);
            int height = solve(w, h, mHeader.getMeasuredHeight());
            mHeader.measure(line, exact(mHeaderHeight));
            setMeasuredDimension(w, height);
        }

        private int solve(int w, int h, int header) {
            int safeTop = 0;
            int bottomInset = 0;
            WindowInsets insets = getRootWindowInsets();
            TakuFingerprintUi.this.getLocationOnScreen(mLocation);
            if (insets != null) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                safeTop = Math.max(0, bars.top - mLocation[1]);
                bottomInset = bars.bottom;
            }
            int bottomGap = TakuFingerprintLayout.bottomGap(getResources().getDisplayMetrics().density,
                    bottomInset, getRootView().getHeight(), mLocation[1] + h);
            mTop = Math.max(safeTop + dp(4), Math.min(h / 15, dp(60)));
            mHeadingY = mTop + Math.min(dp(90), h / 10);
            mHeaderHeight = header;
            boolean primary = mPrimary.getVisibility() == VISIBLE;
            boolean secondary = mSecondary.getVisibility() == VISIBLE;
            boolean count = mCount.getVisibility() == VISIBLE;
            int primaryH = mPrimary.getMeasuredHeight();
            int secondaryH = mSecondary.getMeasuredHeight();
            int countH = mCount.getMeasuredHeight();
            int bottom = h - bottomGap;
            mSecondaryY = secondary ? bottom - secondaryH : bottom;
            mPrimaryY = primary ? mSecondaryY - primaryH - (secondary ? dp(8) : 0) : mSecondaryY;
            boolean small = mMode == Mode.SCAN || mMode == Mode.ADDED;
            int nominal = dp(small ? 98 : 182);
            int countSpace = mMode == Mode.SCAN ? dp(44) : 0;
            mCx = w / 2;
            mCy = Math.round(h * (small ? .505f : .517f));
            mScale = 1;
            if (mSensor != null) {
                // Bounds already account for the physical display scale in UdfpsEnrollEnrollingView.
                mCx = mSensor.centerX() - mLocation[0];
                mCy = mSensor.centerY() - mLocation[1];
                boolean moved = mSecondaryY < mCy + nominal + dp(12);
                if (moved) mPrimaryY = bottom;
                int below = Math.min(mCy + dp(167), mPrimaryY - countH - dp(8));
                boolean above = below < mCy + nominal + dp(16) || moved;
                int ceiling = above ? mCy - nominal - countH - dp(16) : mCy - nominal - dp(8);
                int buttons = moved ? secondaryH + dp(8) : 0;
                // Never let wrapped text run under the art: the header scrolls instead.
                mHeaderHeight = Math.max(Math.min(header, dp(38)),
                        Math.min(header, ceiling - buttons - dp(8) - mHeadingY));
                int contentTop = mHeadingY + mHeaderHeight + dp(8);
                if (moved) {
                    mSecondaryY = contentTop;
                    contentTop += buttons;
                }
                mCountY = above ? Math.max(contentTop, mCy - nominal - countH - dp(16)) : below;
                return h;
            }
            int contentTop = mHeadingY + header + dp(8);
            int radius = Math.max(dp(32), Math.min(nominal, (mPrimaryY - contentTop - countSpace) / 2));
            if (radius >= nominal / 2) {
                mCy = Math.max(contentTop + radius, Math.min(mCy, mPrimaryY - radius - countSpace));
                mScale = Math.min(1, radius / (float) nominal);
                mCountY = Math.min(mCy + dp(167), mPrimaryY - countH - dp(8));
                if (mCountY < mCy + radius + dp(16)) {
                    mCountY = Math.max(contentTop, mCy - radius - countH - dp(16));
                }
                return h;
            }
            // Large text on a short window: stack everything and scroll.
            radius = nominal / 2;
            mScale = .5f;
            mCy = contentTop + radius;
            int y = mCy + radius + dp(16);
            if (count) {
                mCountY = y;
                y += countH + dp(16);
            }
            if (primary) {
                mPrimaryY = y;
                y += primaryH + dp(8);
            }
            if (secondary) {
                mSecondaryY = y;
                y += secondaryH + dp(8);
            }
            return Math.max(h, y - dp(8) + bottomGap);
        }

        private void place(View v, int start, int y) {
            if (v.getVisibility() == GONE) return;
            int w = v.getMeasuredWidth();
            int x = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? getWidth() - start - w : start;
            v.layout(x, y, x + w, y + v.getMeasuredHeight());
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int x = dp(24);
            place(mBack, dp(16), mTop);
            place(mSteps, (getWidth() - mSteps.getMeasuredWidth()) / 2, mTop + dp(19));
            place(mHeader, x, mHeadingY);
            mArt.setScaleX(mScale);
            mArt.setScaleY(mScale);
            mArt.layout(mCx - mArt.getMeasuredWidth() / 2, mCy - mArt.getMeasuredHeight() / 2,
                    mCx + (mArt.getMeasuredWidth() + 1) / 2, mCy + (mArt.getMeasuredHeight() + 1) / 2);
            place(mCount, x, mCountY);
            place(mPrimary, x, mPrimaryY);
            place(mSecondary, x, mSecondaryY);
        }
    }
}
