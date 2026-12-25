// SPDX-License-Identifier: Apache-2.0
package com.android.settings.biometrics.face;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;

import com.android.settings.R;
import com.android.settings.biometrics.fingerprint.TakuFingerprintGate;
import com.android.settings.biometrics.fingerprint.TakuFingerprintLayout;
import com.android.settings.biometrics.fingerprint.TakuFingerprintUi;
import com.android.settings.biometrics.fingerprint.TakuLayerColors;

/**
 * Setup-only face screens D.8 to D.11 over the native face activities. The host keeps the
 * camera preview, FaceManager session, challenge, token and every result. This view only shows
 * the state the host reports and forwards taps to the host's own handlers.
 */
public final class TakuFaceUi extends FrameLayout {
    /** Result extra of D.11 Try again. The education page then starts a new capture session. */
    static final String RETRY = "com.android.settings.face.TAKU_RETRY";
    private final Activity mHost;
    private final TextView mTitle;
    private final TextView mBody;
    private final TextView mNote;
    private final TextView mPrimary;
    private final TextView mSecondary;
    private final View mBack;
    private final Page mPage;
    private final android.widget.Switch mOption;
    private final Portrait mArt;
    private final Runnable mRestoreBody = this::restoreBody;
    private int mBodyText;
    private boolean mStopped;

    private final ValueAnimator.DurationScaleChangeListener mMotionListener = scale -> {
        if (scale == 0) stopScan();
    };

    /**
     * Null keeps the platform layout: no verified setup marker, split screen (Settings asks to
     * leave it before enrolling) or landscape (the camera framing is portrait). Font scale,
     * display size, layout direction and accessibility services use this layout; it scrolls.
     */
    static TakuFaceUi attach(Activity host) {
        Configuration config = host.getResources().getConfiguration();
        if (!TakuFingerprintGate.enabled(host) || host.isFinishing() || host.isInMultiWindowMode()
                || config.orientation != Configuration.ORIENTATION_PORTRAIT) {
            return null;
        }
        TakuFaceUi existing = current(host);
        if (existing != null) return existing;
        ViewGroup parent = host.findViewById(android.R.id.content);
        if (!(parent instanceof FrameLayout) || parent.getChildCount() != 1) return null;
        // The native layout stays attached and drawn underneath (the camera preview needs its
        // surface). Only its controls are removed from touch, focus and accessibility.
        View original = parent.getChildAt(0);
        original.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        if (original instanceof ViewGroup) {
            ((ViewGroup) original).setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        }
        TakuFaceUi ui = new TakuFaceUi(host);
        parent.addView(ui, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        return ui;
    }

    static TakuFaceUi current(Activity host) {
        return host.getWindow().getDecorView().findViewWithTag(TakuFaceUi.class);
    }

    private TakuFaceUi(Activity host) {
        super(host);
        mHost = host;
        setTag(TakuFaceUi.class);
        setClickable(true);
        setFilterTouchesWhenObscured(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        ImageView sky = new ImageView(host);
        sky.setScaleType(ImageView.ScaleType.CENTER_CROP);
        sky.setImageResource(R.drawable.taku_fp_sky);
        sky.setForeground(new ColorDrawable(TakuLayerColors.MIST));
        sky.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(sky, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        ScrollView scroll = new ScrollView(host);
        scroll.setFillViewport(true);
        scroll.setSaveEnabled(false);
        addView(scroll, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT);
        mPage = new Page(host);
        scroll.addView(mPage, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        mArt = new Portrait(host);
        mPage.addView(mArt, dp(246), dp(246));
        mBack = new View(host) {
            private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) c.scale(-1, 1, getWidth() / 2f, 0);
                c.scale(getWidth() / 44f, getHeight() / 44f);
                mPaint.setColor(TakuLayerColors.SOLID);
                mPaint.setStrokeCap(Paint.Cap.ROUND);
                mPaint.setStrokeWidth(2.25f);
                c.drawLine(25, 16, 19, 22, mPaint);
                c.drawLine(19, 22, 25, 28, mPaint);
            }
        };
        mBack.setContentDescription(host.getText(R.string.taku_fp_back));
        mBack.setBackground(TakuFingerprintUi.pill(host, TakuLayerColors.SURFACE, 22));
        mBack.setFocusable(true);
        mBack.setOnClickListener(v -> host.onBackPressed());
        TakuFingerprintUi.accessibleButton(mBack);
        mPage.addView(mBack, dp(44), dp(44));
        mTitle = TakuFingerprintUi.text(host, 32, R.font.taku_fp_space, TakuLayerColors.LABEL_PRIMARY);
        mTitle.setLetterSpacing(-.02f);
        mTitle.setLineHeight(dp(38));
        mTitle.setAccessibilityHeading(true);
        mTitle.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        mBody = TakuFingerprintUi.text(host, 16, R.font.taku_fp_regular, TakuLayerColors.LABEL_SECONDARY);
        mBody.setLineHeight(dp(24));
        mBody.setLetterSpacing(-.01f);
        mBody.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        mNote = TakuFingerprintUi.text(host, 14, R.font.taku_fp_regular, TakuLayerColors.LABEL_SECONDARY);
        mNote.setLineHeight(dp(20));
        // The native accessibility-setup option of the education page, for TalkBack users.
        mOption = new android.widget.Switch(host);
        mOption.setTextSize(16);
        mOption.setTextColor(TakuLayerColors.LABEL_PRIMARY);
        mOption.setTypeface(getResources().getFont(R.font.taku_fp_regular));
        mOption.setMinHeight(dp(56));
        mOption.setPadding(dp(16), dp(8), dp(16), dp(8));
        mOption.setBackground(TakuFingerprintUi.pill(host, TakuLayerColors.SURFACE, 24));
        int[][] states = {{android.R.attr.state_checked}, {}};
        mOption.setThumbTintList(new android.content.res.ColorStateList(states,
                new int[] {TakuLayerColors.ON_ACTION_PRIMARY, TakuLayerColors.ON_ACTION_PRIMARY}));
        mOption.setTrackTintList(new android.content.res.ColorStateList(states,
                new int[] {TakuLayerColors.ACTION_PRIMARY, TakuLayerColors.BLACK_A16}));
        mOption.setVisibility(GONE);
        mPrimary = TakuFingerprintUi.button(host, true, 48);
        mSecondary = TakuFingerprintUi.button(host, false, 48);
        for (View row : new View[] {mTitle, mBody, mNote, mOption, mPrimary, mSecondary}) {
            mPage.addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        }
        cover();
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }

    private void heading(int title, int body) {
        removeCallbacks(mRestoreBody);
        mOption.setVisibility(GONE);
        CharSequence text = getResources().getText(title);
        if (!text.toString().contentEquals(mTitle.getText())) mTitle.setText(text);
        mBodyText = body;
        mBody.setText(body);
        mHost.setTitle(title);
    }

    private void actions(int primary, OnClickListener onPrimary, int secondary,
            OnClickListener onSecondary) {
        mPrimary.setText(primary);
        mPrimary.setOnClickListener(onPrimary);
        mPrimary.setVisibility(VISIBLE);
        enableContinue(true);
        mSecondary.setVisibility(secondary == 0 ? GONE : VISIBLE);
        if (secondary != 0) {
            mSecondary.setText(secondary);
            mSecondary.setOnClickListener(onSecondary);
        }
        requestLayout();
    }

    /** The setup background only, while a covered native screen hands over to the next one. */
    void cover() {
        removeCallbacks(mRestoreBody);
        mTitle.setText(null);
        mBody.setText(null);
        mNote.setVisibility(GONE);
        mOption.setVisibility(GONE);
        mPrimary.setVisibility(GONE);
        mSecondary.setVisibility(GONE);
        mArt.setVisibility(INVISIBLE);
    }

    /** D.8. Consent for face enrollment when the wizard has not already shown it. */
    void intro(OnClickListener agree, OnClickListener decline) {
        mArt.setVisibility(VISIBLE);
        mArt.show(Portrait.READY, 0);
        heading(R.string.taku_face_intro_title, R.string.taku_face_intro_body);
        mNote.setText(R.string.taku_face_privacy);
        mNote.setVisibility(VISIBLE);
        actions(R.string.taku_face_setup, agree, R.string.taku_face_no_thanks, decline);
    }

    /**
     * The native education page for TalkBack users: its accessibility-setup option stays
     * available and reflects the native switch. Start and skip are the page's own handlers.
     */
    void education(CharSequence title, CharSequence strictBody, CharSequence accessibleBody,
            CharSequence option, CharSequence start, java.util.function.BooleanSupplier checked,
            Runnable toggle, OnClickListener next, OnClickListener skip) {
        removeCallbacks(mRestoreBody);
        mBodyText = 0;
        mArt.setVisibility(VISIBLE);
        mArt.show(Portrait.READY, 0);
        mTitle.setText(title);
        mHost.setTitle(title);
        mNote.setVisibility(GONE);
        mOption.setText(option);
        mOption.setVisibility(VISIBLE);
        Runnable sync = () -> {
            mOption.setChecked(checked.getAsBoolean());
            mBody.setText(checked.getAsBoolean() ? accessibleBody : strictBody);
        };
        mOption.setOnClickListener(v -> {
            toggle.run();
            sync.run();
        });
        sync.run();
        mPrimary.setText(start);
        mPrimary.setOnClickListener(next);
        mPrimary.setVisibility(VISIBLE);
        enableContinue(true);
        mSecondary.setText(R.string.taku_face_later);
        mSecondary.setOnClickListener(skip);
        mSecondary.setVisibility(VISIBLE);
        requestLayout();
    }

    void enableContinue(boolean enabled) {
        mPrimary.setEnabled(enabled);
        mPrimary.setAlpha(enabled ? 1 : .4f);
    }

    /** D.9. Progress and success come only from the host's enrollment callbacks. */
    void capture(OnClickListener cancel) {
        mArt.setVisibility(VISIBLE);
        mArt.show(Portrait.SCAN, 0);
        heading(R.string.taku_face_capture_title, R.string.taku_face_capture_body);
        mNote.setVisibility(GONE);
        actions(R.string.taku_face_cancel, cancel, 0, null);
        if (!mStopped && isAttachedToWindow() && motion(mHost)) mArt.startScan();
    }

    void progress(int steps, int remaining) {
        if (mStopped || steps <= 0 || remaining < 0) return;
        mArt.show(Portrait.SCAN, Math.max(0f, Math.min(1f, (steps - remaining) / (float) steps)));
    }

    /** A recoverable hint from FaceManager replaces the body for a moment, as the stock text does. */
    void help(CharSequence message) {
        if (mStopped || android.text.TextUtils.isEmpty(message)) return;
        mBody.setText(message);
        removeCallbacks(mRestoreBody);
        postDelayed(mRestoreBody, 1800);
    }

    private void restoreBody() {
        if (mBodyText != 0) mBody.setText(mBodyText);
    }

    /** D.11. The host has already ended the session. Retry starts a new one. */
    void notDetected(OnClickListener retry, OnClickListener later) {
        mArt.stopScan();
        mArt.setVisibility(VISIBLE);
        mArt.show(Portrait.RETRY, 0);
        heading(R.string.taku_face_retry_title, R.string.taku_face_retry_body);
        mNote.setVisibility(GONE);
        actions(R.string.taku_face_retry, retry, R.string.taku_face_later, later);
    }

    /** D.10, shown by the native finish activity after the framework reported completion. */
    void added(OnClickListener next) {
        mArt.stopScan();
        mArt.setVisibility(VISIBLE);
        mArt.show(Portrait.DONE, 1);
        heading(R.string.taku_face_added_title, R.string.taku_face_added_body);
        mNote.setVisibility(GONE);
        actions(R.string.taku_face_continue, next, 0, null);
    }

    private void stopScan() {
        mArt.stopScan();
    }

    void stop() {
        mStopped = true;
        removeCallbacks(mRestoreBody);
        mArt.stopScan();
    }

    void resume() {
        mStopped = false;
        if (isAttachedToWindow() && motion(mHost)) mArt.startScan();
    }

    static boolean motion(Context context) {
        return ValueAnimator.areAnimatorsEnabled()
                && Settings.Global.getFloat(context.getContentResolver(),
                        Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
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
        if (!mStopped && motion(mHost)) mArt.startScan();
    }

    @Override protected void onDetachedFromWindow() {
        ValueAnimator.unregisterDurationScaleChangeListener(mMotionListener);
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

    /**
     * face.json column. The portrait shrinks to half size at most; with less room the column
     * grows past the window and scrolls, so wrapped text and buttons are never covered.
     */
    private final class Page extends FrameLayout {
        private final int[] mLocation = new int[2];
        private int mTop;
        private int mTitleY;
        private int mArtY;
        private int mFooterY;
        private int mPrimaryY;
        private int mSecondaryY;
        private float mScale = 1;

        Page(Context context) {
            super(context);
        }

        private View footer() {
            return mOption.getVisibility() == VISIBLE ? mOption : mNote;
        }

        @Override protected void onMeasure(int ws, int hs) {
            int w = MeasureSpec.getSize(ws);
            int h = mViewport > 0 ? mViewport : MeasureSpec.getSize(hs);
            int line = exact(w - dp(48));
            int free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
            mBack.measure(exact(dp(44)), exact(dp(44)));
            mArt.measure(exact(dp(246)), exact(dp(246)));
            for (View row : new View[] {mTitle, mBody, mNote, mOption, mPrimary, mSecondary}) {
                row.measure(line, free);
            }
            int safeTop = 0;
            int bottomInset = 0;
            WindowInsets insets = getRootWindowInsets();
            TakuFaceUi.this.getLocationOnScreen(mLocation);
            if (insets != null) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                safeTop = Math.max(0, bars.top - mLocation[1]);
                bottomInset = bars.bottom;
            }
            int bottomGap = TakuFingerprintLayout.bottomGap(getResources().getDisplayMetrics().density,
                    bottomInset, getRootView().getHeight(), mLocation[1] + h);
            mTop = Math.max(safeTop + dp(4), Math.min(h / 15, dp(60)));
            mTitleY = mTop + Math.min(dp(90), h / 10);
            int contentTop = mTitleY + mTitle.getMeasuredHeight() + dp(12)
                    + mBody.getMeasuredHeight() + dp(16);
            View footer = footer();
            boolean primary = mPrimary.getVisibility() == VISIBLE;
            boolean secondary = mSecondary.getVisibility() == VISIBLE;
            boolean hasFooter = footer.getVisibility() == VISIBLE;
            int bottom = h - bottomGap;
            mSecondaryY = secondary ? bottom - mSecondary.getMeasuredHeight() : bottom;
            mPrimaryY = primary ? mSecondaryY - mPrimary.getMeasuredHeight()
                    - (secondary ? dp(8) : 0) : mSecondaryY;
            mFooterY = hasFooter ? mPrimaryY - footer.getMeasuredHeight() - dp(16) : mPrimaryY;
            int art = mArt.getMeasuredHeight();
            int area = mFooterY - contentTop;
            int height = h;
            if (area >= art / 2) {
                mScale = Math.min(1f, area / (float) art);
                int cy = Math.max(contentTop + area / 2, Math.min(Math.round(h * .5f),
                        mFooterY - Math.round(art * mScale / 2)));
                mArtY = cy - art / 2;
            } else {
                // Large text on a short window: stack at half size and scroll.
                mScale = .5f;
                mArtY = contentTop - art / 4;
                int y = contentTop + art / 2 + dp(16);
                if (hasFooter) {
                    mFooterY = y;
                    y += footer.getMeasuredHeight() + dp(16);
                }
                if (primary) {
                    mPrimaryY = y;
                    y += mPrimary.getMeasuredHeight() + dp(8);
                }
                if (secondary) {
                    mSecondaryY = y;
                    y += mSecondary.getMeasuredHeight() + dp(8);
                }
                height = Math.max(h, y - dp(8) + bottomGap);
            }
            setMeasuredDimension(w, height);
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
            place(mTitle, x, mTitleY);
            place(mBody, x, mTitleY + mTitle.getMeasuredHeight() + dp(12));
            mArt.setScaleX(mScale);
            mArt.setScaleY(mScale);
            place(mArt, (getWidth() - mArt.getMeasuredWidth()) / 2, mArtY);
            place(footer(), x, mFooterY);
            place(mPrimary, x, mPrimaryY);
            place(mSecondary, x, mSecondaryY);
        }
    }

    /**
     * The handoff dot portrait (face.json): 17 centered rows on a 7-unit grid in a 180 unit box,
     * a 121.5 unit track and a 121 unit progress arc from 12 o'clock in a 246 unit frame.
     */
    static final class Portrait extends View {
        static final int READY = 0;
        static final int SCAN = 1;
        static final int DONE = 2;
        static final int RETRY = 3;
        static final int[] COUNTS = {5, 7, 9, 9, 9, 9, 9, 7, 7, 3, 9, 13, 15, 17, 17, 17, 17};
        private static final float[] LOWER_RADII = {2.94f, 2.94f, 2.59f, 2.19f, 1.79f, 1.38f, .98f};
        // Row pulse: 44 ms + 64 ms per row, 240 ms ink to accent to ink, linear.
        static final long PULSE_START = 44;
        static final long PULSE_STEP = 64;
        static final long PULSE = 240;
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mArc = new RectF(2, 2, 244, 244);
        private int mState = READY;
        private float mFraction;
        private ValueAnimator mScan;
        private long mElapsed = -1;

        Portrait(Context context) {
            super(context);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            mPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        void show(int state, float fraction) {
            mState = state;
            mFraction = fraction;
            if (state != SCAN) stopScan();
            invalidate();
        }

        void startScan() {
            if (mState != SCAN || mScan != null) return;
            long cycle = PULSE_START + PULSE_STEP * (COUNTS.length - 1) + PULSE + 400;
            mScan = ValueAnimator.ofFloat(0, 1);
            mScan.setDuration(cycle);
            mScan.setRepeatCount(ValueAnimator.INFINITE);
            mScan.setInterpolator(null);
            mScan.addUpdateListener(a -> {
                mElapsed = a.getCurrentPlayTime() % cycle;
                invalidate();
            });
            mScan.start();
        }

        void stopScan() {
            if (mScan != null) {
                mScan.cancel();
                mScan = null;
            }
            mElapsed = -1;
            invalidate();
        }

        static int rowColor(long elapsed, int row) {
            if (elapsed < 0) return TakuLayerColors.SOLID;
            float t = (elapsed - PULSE_START - PULSE_STEP * row) / (float) PULSE;
            if (t <= 0 || t >= 1) return TakuLayerColors.SOLID;
            return mix(TakuLayerColors.SOLID, TakuLayerColors.BRAND, t < .5f ? t * 2 : (1 - t) * 2);
        }

        private static int mix(int from, int to, float t) {
            int result = 0;
            for (int shift = 0; shift <= 24; shift += 8) {
                int a = from >>> shift & 0xff;
                int b = to >>> shift & 0xff;
                result |= Math.round(a + (b - a) * t) << shift;
            }
            return result;
        }

        @Override protected void onDraw(Canvas canvas) {
            canvas.scale(getWidth() / 246f, getHeight() / 246f);
            mPaint.setStyle(Paint.Style.STROKE);
            mPaint.setStrokeWidth(3);
            mPaint.setColor(TakuLayerColors.FACE_TRACK);
            canvas.drawCircle(123, 123, 121.5f, mPaint);
            if ((mState == SCAN || mState == DONE) && mFraction > 0) {
                mPaint.setStrokeWidth(4);
                mPaint.setColor(TakuLayerColors.BRAND);
                canvas.drawArc(mArc, -90, mFraction * 360, false, mPaint);
            }
            mPaint.setStyle(Paint.Style.FILL);
            canvas.translate(33, 33);
            for (int row = 0; row < COUNTS.length; row++) {
                float y = (row < 10 ? 27 : 41) + 7 * row;
                float radius = row < 10 ? 2.88f : LOWER_RADII[row - 10];
                mPaint.setColor(mState == SCAN ? rowColor(mElapsed, row) : TakuLayerColors.SOLID);
                if (mState == RETRY) mPaint.setAlpha(Math.round(255 * .48f));
                for (int i = 0; i < COUNTS[row]; i++) {
                    canvas.drawCircle(90 + (i - COUNTS[row] / 2) * 7, y, radius, mPaint);
                }
            }
        }
    }
}
