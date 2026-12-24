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
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.accessibility.AccessibilityManager;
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

    static TakuFingerprintUi attach(Activity host, Rect sensor) {
        Configuration config = host.getResources().getConfiguration();
        if (!TakuFingerprintGate.enabled(host) || host.isFinishing() || host.isInMultiWindowMode()
                || config.orientation != Configuration.ORIENTATION_PORTRAIT
                || (sensor != null && host.getDisplay().getRotation() != android.view.Surface.ROTATION_0)
                || config.screenWidthDp < 320 || config.screenHeightDp < 640
                || config.fontScale > 1.3f
                || host.getSystemService(AccessibilityManager.class).isTouchExplorationEnabled()
                || (sensor != null && sensor.isEmpty())) {
            return null;
        }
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
        ImageView sky = new ImageView(host);
        sky.setScaleType(ImageView.ScaleType.CENTER_CROP);
        sky.setImageResource(R.drawable.taku_fp_sky);
        sky.setForeground(new android.graphics.drawable.ColorDrawable(TakuLayerColors.MIST));
        addView(sky, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        mArt = new TakuFingerprintArt(host);
        addView(mArt, LayoutParams.MATCH_PARENT, dp(380));
        mSteps = new View(host) {
            private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                c.scale(getWidth() / 72f, getHeight() / 6f);
                for (int i = 0; i < 5; i++) {
                    mPaint.setColor(i < 3 ? TakuLayerColors.STEP_DONE : i == 3 ? TakuLayerColors.LABEL_PRIMARY
                            : TakuLayerColors.BLACK_A16);
                    if (i == 3) c.drawRoundRect(36, 0, 60, 6, 3, 3, mPaint);
                    else c.drawCircle(i == 4 ? 69 : 3 + 12 * i, 3, 3, mPaint);
                }
            }
        };
        addView(mSteps, dp(72), dp(6));
        mBack = new View(host) {
            private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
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
        addView(mBack, dp(44), dp(44));
        mTitle = text(host, 32, R.font.taku_fp_space, TakuLayerColors.LABEL_PRIMARY);
        mTitle.setLetterSpacing(-.02f);
        mTitle.setLineHeight(dp(38));
        mTitle.setMinHeight(dp(38));
        mTitle.setAccessibilityHeading(true);
        mBody = text(host, 16, R.font.taku_fp_regular, TEXT);
        mBody.setLineHeight(dp(24));
        mBody.setLetterSpacing(-.01f);
        mBody.setMinHeight(dp(24));
        mCount = text(host, 16, R.font.taku_fp_regular, TEXT);
        mCount.setGravity(Gravity.CENTER);
        mCount.setMinHeight(dp(22));
        mCount.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        mPrimary = button(host, true, 48);
        mSecondary = button(host, false, 48);
        addRow(mTitle);
        addRow(mBody);
        addRow(mCount);
        addRow(mPrimary);
        addRow(mSecondary);
    }

    private void addRow(View view) {
        LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.leftMargin = lp.rightMargin = dp(24);
        addView(view, lp);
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
        button.setMinHeight(Math.round(height * context.getResources().getDisplayMetrics().density));
        button.setBackground(pill(context, primary ? TakuLayerColors.ACTION_PRIMARY : TakuLayerColors.CONTROL, height / 2));
        button.setFocusable(true);
        button.setAccessibilityDelegate(new AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        return button;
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
        mTitle.setText(title);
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

    private void place(View v, int x, int y) {
        if (v.getVisibility() != GONE) {
            v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
        }
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        int w = r - l;
        int h = b - t;
        int x = dp(24);
        int safeTop = 0;
        int safeBottom = 0;
        WindowInsets insets = getRootWindowInsets();
        getLocationOnScreen(mLocation);
        if (insets != null) {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout());
            safeTop = Math.max(0, bars.top - mLocation[1]);
            safeBottom = Math.max(0, bars.bottom + h + mLocation[1] - getRootView().getHeight());
        }
        int top = Math.max(safeTop + dp(4), Math.min(h / 15, dp(60)));
        place(mBack, dp(16), top);
        place(mSteps, (w - mSteps.getMeasuredWidth()) / 2, top + dp(19));
        int headingY = top + Math.min(dp(90), h / 10);
        place(mTitle, x, headingY);
        place(mBody, x, mTitle.getBottom() + dp(12));
        int contentTop = mBody.getBottom() + dp(8);
        int bottom = h - Math.max(dp(46), safeBottom + dp(8));
        int secondaryY = mSecondary.getVisibility() == VISIBLE
                ? bottom - mSecondary.getMeasuredHeight() : bottom;
        int primaryY = mPrimary.getVisibility() == VISIBLE
                ? secondaryY - mPrimary.getMeasuredHeight()
                        - (mSecondary.getVisibility() == VISIBLE ? dp(8) : 0) : secondaryY;
        int cx = w / 2;
        int cy = Math.round(h * (mMode == Mode.SCAN || mMode == Mode.ADDED ? .505f : .517f));
        int artRadius = mMode == Mode.SCAN || mMode == Mode.ADDED ? dp(98) : dp(182);
        if (mSensor != null) {
            // Bounds already account for the physical display scale in UdfpsEnrollEnrollingView.
            cx = mSensor.centerX() - mLocation[0];
            cy = mSensor.centerY() - mLocation[1];
            if (secondaryY < cy + artRadius + dp(12)) {
                secondaryY = contentTop;
                contentTop += mSecondary.getMeasuredHeight() + dp(8);
                primaryY = bottom;
            }
        } else {
            int area = primaryY - contentTop;
            artRadius = Math.max(dp(32), Math.min(artRadius,
                    (area - (mMode == Mode.SCAN ? dp(44) : 0)) / 2));
            cy = Math.max(contentTop + artRadius, Math.min(cy, primaryY - artRadius
                    - (mMode == Mode.SCAN ? dp(44) : 0)));
            float scale = Math.min(1, artRadius / (float) (mMode == Mode.SCAN
                    || mMode == Mode.ADDED ? dp(98) : dp(182)));
            mArt.setScaleX(scale);
            mArt.setScaleY(scale);
        }
        place(mArt, cx - mArt.getMeasuredWidth() / 2, cy - mArt.getMeasuredHeight() / 2);
        int countY = Math.min(cy + dp(167), primaryY - mCount.getMeasuredHeight() - dp(8));
        if (countY < cy + artRadius + dp(16) || (mSensor != null && secondaryY < cy)) {
            countY = Math.max(contentTop, cy - artRadius - mCount.getMeasuredHeight() - dp(16));
        }
        place(mCount, x, countY);
        place(mPrimary, x, primaryY);
        place(mSecondary, x, secondaryY);
    }
}
