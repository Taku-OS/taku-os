// SPDX-License-Identifier: Apache-2.0
package com.android.settings.biometrics.fingerprint;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.RectF;
import android.provider.Settings;
import android.view.View;
import android.view.animation.PathInterpolator;

import com.android.settings.R;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/** Artwork is deliberately passive. Only the framework enrollment listener can update progress. */
final class TakuFingerprintArt extends View {
    enum Mode { REAR, SIDE, DISPLAY, SCAN, ADDED }

    static final int INK = TakuLayerColors.SOLID;
    static final PathInterpolator EASE = new PathInterpolator(.2f, .78f, .15f, 1);
    static final PathInterpolator OUT = new PathInterpolator(0, 0, .58f, 1);
    private static final PathInterpolator IN_OUT = new PathInterpolator(.42f, 0, .58f, 1);
    private static final int ORANGE = TakuLayerColors.BRAND;
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mCircle = new RectF(-96, -96, 96, 96);
    private final PointF[] mDots;
    private final int[] mDelay;
    private final float mRadius;
    private final float mDensity;
    private final ArrayList<ValueAnimator> mRipples = new ArrayList<>();
    private final PointF mOffset = new PointF();
    private Mode mMode;
    private ValueAnimator mBreath;
    private ValueAnimator mScan;
    private ValueAnimator mRing;
    private float mScale = 1;
    private float mElapsed = 520;
    private float mFraction;
    private float mTarget;
    private boolean mHideGlyph;

    TakuFingerprintArt(Context context) {
        super(context);
        mDensity = getResources().getDisplayMetrics().density;
        try (InputStream stream = getResources().openRawResource(R.raw.taku_fp_dots)) {
            JSONObject data = new JSONObject(
                    new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            JSONArray points = data.getJSONArray("points");
            JSONArray delay = data.getJSONArray("delay");
            mRadius = (float) data.getDouble("radius");
            mDots = new PointF[points.length()];
            mDelay = new int[mDots.length];
            for (int i = 0; i < mDots.length; i++) {
                JSONArray p = points.getJSONArray(i);
                mDots[i] = new PointF((float) p.getDouble(0) - 48, (float) p.getDouble(1) - 48);
                mDelay[i] = delay.getInt(i);
            }
        } catch (IOException | JSONException error) {
            throw new IllegalStateException("Invalid bundled fingerprint artwork", error);
        }
        mPaint.setStrokeCap(Paint.Cap.ROUND);
    }

    static boolean motion(Context context) {
        return ValueAnimator.areAnimatorsEnabled()
                && Settings.Global.getFloat(context.getContentResolver(),
                        Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
    }

    void show(Mode mode) {
        stop();
        mMode = mode;
        mTarget = mFraction = mode == Mode.ADDED ? 1 : 0;
        mHideGlyph = false;
        if (isAttachedToWindow()) startWaiting();
        invalidate();
    }

    void startWaiting() {
        if (mMode != Mode.SCAN || mTarget > 0 || mBreath != null || !motion(getContext())) return;
        scan();
        mBreath = ValueAnimator.ofFloat(1, .915f);
        mBreath.setDuration(1000);
        mBreath.setRepeatMode(ValueAnimator.REVERSE);
        mBreath.setRepeatCount(ValueAnimator.INFINITE);
        mBreath.setInterpolator(IN_OUT);
        mBreath.addUpdateListener(a -> {
            mScale = (float) a.getAnimatedValue();
            invalidate();
        });
        mBreath.start();
    }

    void hideGlyph(boolean hide) {
        mHideGlyph = hide;
        invalidate();
    }

    void sample(float target, PointF guidedPoint, boolean animate) {
        if (mBreath != null) mBreath.cancel();
        mBreath = null;
        mScale = 1;
        mTarget = target;
        if (mRing != null) mRing.cancel();
        if (guidedPoint != null) mOffset.set(guidedPoint.x / mDensity, guidedPoint.y / mDensity);
        if (!animate) {
            stop();
            return;
        }
        scan();
        mRing = ValueAnimator.ofFloat(mFraction, target);
        mRing.setDuration(550);
        mRing.setInterpolator(EASE);
        mRing.addUpdateListener(a -> {
            mFraction = (float) a.getAnimatedValue();
            invalidate();
        });
        mRing.start();

        ValueAnimator ripple = ValueAnimator.ofFloat(0, 1);
        mRipples.add(ripple);
        ripple.setDuration(540);
        ripple.setInterpolator(OUT);
        ripple.addUpdateListener(a -> invalidate());
        ripple.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                mRipples.remove(animation);
                invalidate();
            }
        });
        ripple.start();
    }

    private void scan() {
        if (mScan != null) mScan.cancel();
        mScan = ValueAnimator.ofFloat(0, 520);
        mScan.setInterpolator(null);
        mScan.setDuration(520);
        mScan.addUpdateListener(a -> {
            mElapsed = (float) a.getAnimatedValue();
            invalidate();
        });
        mScan.start();
    }

    void stop() {
        if (mBreath != null) mBreath.cancel();
        if (mRing != null) mRing.cancel();
        if (mScan != null) mScan.cancel();
        mBreath = mRing = mScan = null;
        for (ValueAnimator ripple : new ArrayList<>(mRipples)) ripple.cancel();
        mScale = 1;
        mElapsed = 520;
        mFraction = mTarget;
        invalidate();
    }

    @Override protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        canvas.translate(getWidth() / 2f, getHeight() / 2f);
        float unit = Math.min(mDensity, Math.min(getWidth() / 260f, getHeight() / 380f));
        canvas.scale(unit, unit);
        if (mMode != Mode.SCAN && mMode != Mode.ADDED) {
            drawPhone(canvas);
            return;
        }
        mPaint.setStyle(Paint.Style.STROKE);
        mPaint.setStrokeWidth(4);
        mPaint.setColor(TakuLayerColors.RING_TRACK);
        canvas.drawOval(mCircle, mPaint);
        if (mFraction > 0) {
            mPaint.setColor(ORANGE);
            canvas.drawArc(mCircle, -90, mFraction * 360, false, mPaint);
        }
        if (mMode == Mode.ADDED) {
            mPaint.setColor(INK);
            mPaint.setStrokeWidth(6);
            canvas.drawLine(-37, 0, -12, 26, mPaint);
            canvas.drawLine(-12, 26, 37, -26, mPaint);
            return;
        }
        mPaint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < mRipples.size(); i++) {
            float t = mRipples.get(i).getAnimatedFraction();
            mPaint.setColor(ORANGE);
            mPaint.setAlpha(Math.round(34 * (1 - t)));
            canvas.drawCircle(0, 0, 98 * (.32f + .98f * t), mPaint);
        }
        if (!mHideGlyph) {
            canvas.translate(mOffset.x, mOffset.y);
            canvas.scale(mScale, mScale);
            drawDots(canvas);
        }
    }

    private void drawDots(Canvas canvas) {
        mPaint.setColor(INK);
        for (int i = 0; i < mDots.length; i++) {
            float t = Math.max(0, Math.min(1, (mElapsed - mDelay[i]) / 280f));
            float rise = OUT.getInterpolation(Math.min(1, t / .55f));
            float settle = OUT.getInterpolation(Math.max(0, (t - .55f) / .45f));
            mPaint.setAlpha(Math.round(255 * (.32f + .68f * rise)));
            canvas.drawCircle(mDots[i].x, mDots[i].y,
                    mRadius * (.58f + .54f * rise - .12f * settle), mPaint);
        }
    }

    private void drawPhone(Canvas canvas) {
        mPaint.setStyle(Paint.Style.FILL);
        mPaint.setColor(TakuLayerColors.PHONE_BODY);
        canvas.drawRoundRect(-94, -182, 94, 182, 30, 30, mPaint);
        mPaint.setColor(TakuLayerColors.PHONE_SCREEN);
        canvas.drawRoundRect(-91, -179, 91, 179, 27, 27, mPaint);
        if (mMode == Mode.REAR) {
            mPaint.setColor(TakuLayerColors.PHONE_MODULE);
            canvas.drawRoundRect(-76, -160, -30, -78, 23, 23, mPaint);
            for (int y = -137; y <= -101; y += 36) {
                mPaint.setColor(TakuLayerColors.PHONE_LENS_RIM);
                canvas.drawCircle(-53, y, 16, mPaint);
                mPaint.setColor(TakuLayerColors.PHONE_LENS);
                canvas.drawCircle(-53, y, 12, mPaint);
            }
            canvas.translate(0, -20);
        } else {
            canvas.translate(mMode == Mode.SIDE ? 92 : 0, mMode == Mode.SIDE ? -36 : 76);
        }
        mPaint.setColor(TakuLayerColors.BRAND_A16);
        canvas.drawCircle(0, 0, 42, mPaint);
        canvas.drawCircle(0, 0, 32, mPaint);
        mPaint.setColor(ORANGE);
        canvas.drawCircle(0, 0, 22, mPaint);
        canvas.scale(30 / 96f, 30 / 96f);
        drawDots(canvas);
    }
}
