// SPDX-License-Identifier: Apache-2.0
package com.android.settings.password;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.provider.Settings;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.android.settings.R;
import com.android.settings.biometrics.fingerprint.TakuLayerColors;

/** A keypad for the existing Settings editor. Only the number of filled dots is kept here. */
final class TakuPinPad extends FrameLayout {
    static final PathInterpolator EASE = new PathInterpolator(.2f, .78f, .15f, 1f);
    private static final int INK = TakuLayerColors.LABEL_PRIMARY;
    private final TakuCredentialUi mUi;
    private final EditText mEntry;
    private final TextView mRules;
    private final View[] mKeys = new View[12];
    private final Dots mDots;
    private boolean mCanInput;

    TakuPinPad(TakuCredentialUi ui, EditText entry, TextView rules, CharSequence field) {
        super(ui.getContext());
        mUi = ui;
        mEntry = entry;
        // A number pad keeps its 1-2-3 order and its dots in every language, as the keyguard does.
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        mDots = new Dots();
        mDots.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(mDots);
        // The native editor lies over the dots and draws nothing. Accessibility services focus the
        // real password field: it announces its own length and changes and applies the speak
        // passwords setting, exactly like the platform PIN entry. Only its length is read here.
        mEntry.setShowSoftInputOnFocus(false);
        mEntry.setCursorVisible(false);
        mEntry.setLongClickable(false);
        // Taps on the dots never place a cursor or start a selection; keys are the input.
        mEntry.setOnTouchListener((view, event) -> true);
        mEntry.setBackground(null);
        // Keep keyboard and accessibility focus on the transparent editor over the dots.
        mEntry.setDefaultFocusHighlightEnabled(false);
        mEntry.setTextColor(Color.TRANSPARENT);
        mEntry.setHintTextColor(Color.TRANSPARENT);
        mEntry.setHighlightColor(Color.TRANSPARENT);
        mEntry.setContentDescription(field);
        mEntry.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        addView(entry);
        mRules = rules;
        // Policy text follows the reading direction of the language, unlike the keys.
        rules.setLayoutDirection(LAYOUT_DIRECTION_LOCALE);
        rules.setTextDirection(TEXT_DIRECTION_LOCALE);
        addView(rules);
        for (int digit = 0; digit <= 9; ++digit) {
            TextView key = ui.text(Integer.toString(digit), 24, INK, Gravity.CENTER);
            key.setBackground(ui.round(TakuLayerColors.SURFACE, 36));
            addKey(digit == 0 ? 10 : digit - 1, key, KeyEvent.KEYCODE_0 + digit);
        }
        DeleteKey delete = new DeleteKey();
        delete.setContentDescription(getContext().getText(R.string.taku_password_delete));
        addKey(11, delete, KeyEvent.KEYCODE_DEL);
    }

    private void addKey(int index, View key, int code) {
        mKeys[index] = key;
        key.setFocusable(true);
        key.setFilterTouchesWhenObscured(true);
        TakuCredentialUi.button(key);
        key.setOnClickListener(v -> {
            if (!mCanInput || !isAttachedToWindow() || !hasWindowFocus()) return;
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            // Keep the Settings key listener, input filters and input disabler in the path.
            mEntry.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
            mEntry.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        });
        addView(key);
    }

    void setInputEnabled(boolean enabled) {
        mCanInput = enabled;
        for (View key : mKeys) if (key != null) key.setEnabled(enabled);
        update(mEntry.length(), false);
    }

    void update(int length, boolean animate) {
        mKeys[11].setEnabled(mCanInput && length > 0);
        mKeys[11].setAlpha(length == 0 ? .36f : 1f);
        mDots.setCount(length, animate);
    }

    static boolean motion(View v) {
        return ValueAnimator.areAnimatorsEnabled()
                && Settings.Global.getFloat(v.getContext().getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
    }

    void stopMotion() {
        mDots.end();
    }

    @Override protected void onDetachedFromWindow() {
        stopMotion();
        super.onDetachedFromWindow();
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        // Without a height the pad reports its smallest usable size: the page then scrolls.
        boolean free = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED;
        int gap = mUi.dp(12);
        int dots = mUi.dp(52);
        mRules.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), FREE);
        mKeys[0].measure(FREE, FREE);
        int keyMin = Math.max(mUi.dp(56), mKeys[0].getMeasuredHeight() + mUi.dp(16));
        int rules = Math.max(mUi.dp(36), mRules.getMeasuredHeight());
        int h = free ? 0 : MeasureSpec.getSize(heightSpec);
        // Figma 10.x: the keys start 88 to 110 dp below the dots row.
        int top = free ? dots + rules : Math.max(dots + rules,
                Math.min(mUi.dp(110), Math.max(mUi.dp(88), h - mUi.dp(324))));
        int keyH = free ? keyMin : TakuCredentialLayout.keyHeight((h - top - 3 * gap) / 4,
                Math.max(mUi.dp(72), keyMin), keyMin);
        int keyW = Math.max(mUi.dp(48), Math.min(mUi.dp(100), (w - 2 * mUi.dp(24) - 2 * gap) / 3));
        setMeasuredDimension(w, free ? top + 4 * keyH + 3 * gap : Math.max(h, top + 4 * keyH + 3 * gap));
        measureAt(mDots, w, dots);
        measureAt(mEntry, Math.max(1, w - 2 * mUi.dp(24)), dots);
        measureAt(mRules, w, top - dots);
        for (View key : mKeys) if (key != null) measureAt(key, keyW, keyH);
    }

    private static final int FREE = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);

    private static void measureAt(View child, int w, int h) {
        child.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int w = getWidth();
        int dots = mDots.getMeasuredHeight();
        int top = dots + mRules.getMeasuredHeight();
        int field = mEntry.getMeasuredWidth();
        mEntry.layout((w - field) / 2, 0, (w + field) / 2, dots);
        mDots.layout(0, 0, w, dots);
        mRules.layout(0, dots, w, top);
        int gap = mUi.dp(12);
        int keyW = mKeys[0].getMeasuredWidth(), keyH = mKeys[0].getMeasuredHeight();
        for (int i = 0; i < mKeys.length; ++i) {
            if (mKeys[i] == null) continue;
            int x = (w - keyW) / 2 + (i % 3 - 1) * (keyW + gap);
            int y = top + i / 3 * (keyH + gap);
            mKeys[i].layout(x, y, x + keyW, y + keyH);
        }
    }

    private final class Dots extends View {
        private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int mCount;
        private int mFrom;
        private ValueAnimator mAnimation;

        Dots() {
            super(TakuPinPad.this.getContext());
            mPaint.setColor(INK);
        }

        void setCount(int count, boolean animate) {
            if (count == mCount) return;
            end();
            mFrom = mCount;
            mCount = count;
            if (animate && count > mFrom && motion(this)) {
                mAnimation = ValueAnimator.ofFloat(0, 1);
                mAnimation.setDuration(200 + delayMs(count - 1));
                mAnimation.setInterpolator(null);
                mAnimation.addUpdateListener(a -> invalidate());
                mAnimation.start();
            }
            invalidate();
        }

        // Stagger by absolute position on the fourth input, without ever delaying validation.
        private long delayMs(int index) {
            return mCount == 4 ? 55L * index : 0L;
        }

        void end() {
            if (mAnimation == null) return;
            mAnimation.cancel();
            mAnimation = null;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            // Four placeholders in the reference, then expand to the actual length. The
            // drawable never caps PIN length, advances the stage, or starts a save.
            int n = Math.max(4, mCount);
            float spacing = Math.min(mUi.dp(35), (getWidth() - mUi.dp(48)) / (float) n);
            float radius = Math.min(mUi.dp(15) / 2f, spacing * .4f);
            float center = getWidth() / 2f;
            for (int i = 0; i < n; i++) {
                float fraction = i >= mCount ? 0f : 1f;
                if (i >= mFrom && i < mCount && mAnimation != null && mAnimation.isRunning()) {
                    float ms = mAnimation.getCurrentPlayTime() - delayMs(i);
                    fraction = EASE.getInterpolation(Math.min(1f, Math.max(0f, ms / 200f)));
                }
                mPaint.setAlpha(Math.round(235f * (.14f + .86f * fraction)));
                float scale = i < mCount ? .91f + .09f * fraction : 1f;
                canvas.drawCircle(center + (i - (n - 1) / 2f) * spacing,
                        getHeight() / 2f, radius * scale, mPaint);
            }
        }
    }

    private final class DeleteKey extends View {
        private final Paint mPen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mGlyph = new Path();

        DeleteKey() {
            super(TakuPinPad.this.getContext());
            mPen.setStyle(Paint.Style.STROKE);
            mPen.setStrokeWidth(1.7f);
            mPen.setColor(INK);
            mPen.setStrokeJoin(Paint.Join.ROUND);
            mPen.setStrokeCap(Paint.Cap.ROUND);
            mGlyph.moveTo(2, 12); mGlyph.lineTo(8, 5); mGlyph.lineTo(20, 5);
            mGlyph.quadTo(22, 5, 22, 7); mGlyph.lineTo(22, 17);
            mGlyph.quadTo(22, 19, 20, 19); mGlyph.lineTo(8, 19); mGlyph.close();
            mGlyph.moveTo(11.5f, 9.5f); mGlyph.lineTo(16.5f, 14.5f);
            mGlyph.moveTo(11.5f, 14.5f); mGlyph.lineTo(16.5f, 9.5f);
        }

        @Override protected void onDraw(Canvas canvas) {
            float d = getResources().getDisplayMetrics().density;
            canvas.translate(getWidth() / 2f, getHeight() / 2f);
            canvas.scale(d, d);
            canvas.translate(-12, -12);
            canvas.drawPath(mGlyph, mPen);
        }
    }
}
