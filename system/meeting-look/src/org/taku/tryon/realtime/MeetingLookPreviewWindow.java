// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;

/** Shapes the existing camera window in place. Its camera and result Views are never reparented. */
final class MeetingLookPreviewWindow extends FrameLayout {
    private static final long PEEL_MS = 520, EXPAND_MS = 460, COLLAPSE_MS = 400;
    private static final int EDGE_COLOR = 0xff080a0a;
    private static final PathInterpolator EASE = new PathInterpolator(.22f, .68f, .20f, 1f);
    private final RectF clip = new RectF();
    private final Path outline = new Path();
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Neck neck = new Neck();
    private final int[] location = new int[2];
    private final float density;
    private View island;
    private java.util.function.Supplier<RectF> systemAnchor;
    private ViewGroup neckHost;
    private RectF lastIsland;
    private Bitmap islandSnapshot;
    private ViewTreeObserver observer;
    private ViewTreeObserver.OnPreDrawListener pending;
    private ValueAnimator animator;
    private Frame current, target;
    private boolean shown, expanded, waitForFirstFrame, applyingFrame, fadingIsland;
    private long generation;

    private record Frame(RectF bounds, float radius, float edge, float neck) { }

    MeetingLookPreviewWindow(Context context) {
        super(context);
        density = getResources().getDisplayMetrics().density;
        setClipToOutline(false);
    }

    void bindIsland(View view) {
        island = view;
        refreshNeck();
    }

    void bindSystemAnchor(java.util.function.Supplier<RectF> anchor) {
        island = null; systemAnchor = anchor; lastIsland = null;
        refreshNeck();
    }

    void show(boolean visible) {
        if (shown == visible) return;
        shown = visible;
        interruptMotion();
        if (!shown) {
            expanded = false;
            waitForFirstFrame = false;
            current = null;
            lastIsland = null;
            clearIslandFade();
            requestLayout();
            refreshNeck();
            invalidate();
            return;
        }
        waitForFirstFrame = true;
        waitForLayout(null, PEEL_MS);
    }

    void transition(boolean fullscreen, Runnable relayout) {
        Frame from = shown && getWidth() > 0 && getHeight() > 0 && !waitForFirstFrame
                ? visibleFrame() : null;
        rememberIsland();
        interruptMotion();
        clearIslandFade();
        if (shown && from != null && ValueAnimator.areAnimatorsEnabled()) {
            if (fullscreen) captureIsland();
            else fadingIsland = true;
        }
        expanded = fullscreen;
        relayout.run();
        if (shown) waitForLayout(from, fullscreen ? EXPAND_MS : COLLAPSE_MS);
    }

    /** Direct manipulation owns presentation from this point, without touching the camera. */
    void settle() {
        Frame end = target;
        interruptMotion();
        if (end != null) apply(end);
        waitForFirstFrame = false;
        current = target = null;
        clearIslandFade();
        requestLayout();
        refreshNeck();
        invalidate();
    }

    private void waitForLayout(Frame from, long duration) {
        if (!isAttachedToWindow() || !ValueAnimator.areAnimatorsEnabled()) {
            waitForFirstFrame = false;
            current = null;
            clearIslandFade();
            refreshNeck();
            invalidate();
            return;
        }
        long token = generation;
        observer = getViewTreeObserver();
        pending = () -> {
            removePending();
            if (token != generation || !shown || !isAttachedToWindow()) return true;
            waitForFirstFrame = false;
            if (getWidth() <= 0 || getHeight() <= 0) {
                current = null;
                clearIslandFade();
                refreshNeck();
                return true;
            }
            target = resting(windowBounds(this));
            Frame start = from == null ? peelFrame(target) : from;
            begin(token, start, duration);
            return true;
        };
        observer.addOnPreDrawListener(pending);
        requestLayout();
        invalidate();
    }

    private Frame resting(RectF bounds) {
        return new Frame(bounds, expanded ? 0 : dp(24), expanded ? 0 : 1, expanded ? 0 : 1);
    }

    private Frame visibleFrame() {
        Frame frame = current;
        return frame == null ? resting(windowBounds(this)) : frame;
    }

    private Frame peelFrame(Frame end) {
        rememberIsland();
        RectF bounds = end.bounds;
        float x = lastIsland == null ? bounds.centerX() : lastIsland.centerX();
        float y = lastIsland == null ? bounds.top : lastIsland.bottom;
        float half = Math.min(dp(24), bounds.width() / 2);
        return new Frame(new RectF(x - half, y, x + half, y + dp(6)), dp(3), .55f, 0);
    }

    private void begin(long token, Frame start, long duration) {
        ValueAnimator next = ValueAnimator.ofFloat(0f, 1f);
        animator = next;
        next.setDuration(duration);
        next.setInterpolator(EASE);
        next.addUpdateListener(value -> {
            if (token != generation) return;
            apply(interpolate(start, target, (float) value.getAnimatedValue()));
        });
        next.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator ignored) {
                if (token != generation || animator != next) return;
                apply(target);
                animator = null;
                current = null;
                target = null;
                clearIslandFade();
                requestLayout();
                refreshNeck();
                invalidate();
            }
        });
        apply(start);
        next.start();
    }

    private void apply(Frame frame) {
        if (!(getParent() instanceof View parent)) return;
        current = frame;
        parent.getLocationInWindow(location);
        int x = Math.round(frame.bounds.left) - location[0] + parent.getScrollX();
        int y = Math.round(frame.bounds.top) - location[1] + parent.getScrollY();
        int width = Math.max(1, Math.round(frame.bounds.width()));
        int height = Math.max(1, Math.round(frame.bounds.height()));
        applyingFrame = true;
        try {
            // Match-parent video children are measured to the moving bounds.
            // Their content maintains aspect ratio and their Surface stays attached.
            if (getMeasuredWidth() != width || getMeasuredHeight() != height) {
                measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
            }
            layout(x, y, x + width, y + height);
        } finally {
            applyingFrame = false;
        }
        if (fadingIsland && island != null) island.setAlpha(frame.neck);
        refreshNeck();
        invalidate();
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (!applyingFrame && animator != null && changed && getWidth() > 0 && getHeight() > 0) {
            target = resting(windowBounds(this));
        }
        refreshNeck();
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        if (waitForFirstFrame) return;
        Frame frame = current;
        float radius = frame == null ? expanded ? 0 : dp(24) : frame.radius;
        float edge = frame == null ? expanded ? 0 : 1 : frame.edge;
        radius = Math.min(radius, Math.min(getWidth(), getHeight()) / 2f);
        clip.set(0, 0, getWidth(), getHeight());
        outline.rewind();
        outline.addRoundRect(clip, radius, radius, Path.Direction.CW);
        int save = canvas.save();
        canvas.clipPath(outline);
        canvas.drawColor(Color.BLACK);
        super.dispatchDraw(canvas);
        if (edge > 0f) {
            float stroke = dp(1.6f);
            paint.setColor(EDGE_COLOR);
            paint.setAlpha(Math.round(235 * edge));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            clip.inset(stroke / 2, stroke / 2);
            float insideRadius = Math.max(0, radius - stroke / 2);
            canvas.drawRoundRect(clip, insideRadius, insideRadius, paint);
        }
        canvas.restoreToCount(save);
    }

    private void rememberIsland() {
        if (systemAnchor != null) {
            RectF bounds = systemAnchor.get();
            lastIsland = bounds == null || bounds.isEmpty() ? null : new RectF(bounds);
            return;
        }
        if (island != null && island.isShown() && island.getWidth() > 0 && island.getHeight() > 0)
            lastIsland = windowBounds(island);
    }

    private void captureIsland() {
        if (island == null || !island.isShown() || lastIsland == null) return;
        // Only snapshot the small chrome that leaves layout, never the video.
        islandSnapshot = Bitmap.createBitmap(island.getWidth(), island.getHeight(), Bitmap.Config.ARGB_8888);
        island.draw(new Canvas(islandSnapshot));
    }

    private void clearIslandFade() {
        islandSnapshot = null;
        if (fadingIsland && island != null) island.setAlpha(1f);
        fadingIsland = false;
    }

    private RectF windowBounds(View view) {
        view.getLocationInWindow(location);
        return new RectF(location[0], location[1], location[0] + view.getWidth(), location[1] + view.getHeight());
    }

    private void refreshNeck() {
        if (!shown || !isAttachedToWindow() || !(getRootView() instanceof ViewGroup host)) {
            clearNeck();
            return;
        }
        if (neckHost != host) {
            clearNeck();
            neckHost = host;
            host.getOverlay().add(neck);
        }
        neck.setBounds(0, 0, host.getWidth(), host.getHeight());
        neck.invalidateSelf();
    }

    private void clearNeck() {
        if (neckHost != null) neckHost.getOverlay().remove(neck);
        neckHost = null;
    }

    private boolean hasVisibleAncestors() {
        for (View view = this; view != null; view = view.getParent() instanceof View parent ? parent : null) {
            if (view.getVisibility() != VISIBLE || view.getAlpha() <= 0f) return false;
        }
        return true;
    }

    private void interruptMotion() {
        generation++;
        removePending();
        if (animator != null) {
            ValueAnimator old = animator;
            animator = null;
            old.cancel();
        }
    }

    private void removePending() {
        if (pending != null && observer != null && observer.isAlive()) observer.removeOnPreDrawListener(pending);
        pending = null;
        observer = null;
    }

    @Override protected void onDetachedFromWindow() {
        interruptMotion();
        clearNeck();
        waitForFirstFrame = false;
        current = null;
        target = null;
        lastIsland = null;
        clearIslandFade();
        super.onDetachedFromWindow();
    }

    private float dp(float value) { return density * value; }

    private static Frame interpolate(Frame a, Frame b, float t) {
        RectF x = a.bounds, y = b.bounds;
        return new Frame(new RectF(mix(x.left, y.left, t), mix(x.top, y.top, t),
                mix(x.right, y.right, t), mix(x.bottom, y.bottom, t)),
                mix(a.radius, b.radius, t), mix(a.edge, b.edge, t), mix(a.neck, b.neck, t));
    }

    private static float mix(float a, float b, float fraction) { return a + (b - a) * fraction; }

    private final class Neck extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path shape = new Path();

        @Override public void draw(Canvas canvas) {
            if (neckHost == null || waitForFirstFrame || !hasVisibleAncestors() || animator == null) return;
            Frame frame = visibleFrame();
            if (frame.neck <= 0f) return;
            rememberIsland();
            if (lastIsland == null) return;
            neckHost.getLocationInWindow(location);
            if (islandSnapshot != null) {
                fill.setAlpha(Math.round(255 * frame.neck));
                canvas.drawBitmap(islandSnapshot, lastIsland.left - location[0], lastIsland.top - location[1], fill);
            }
            float gap = frame.bounds.top - lastIsland.bottom;
            if (gap <= 0 || gap > dp(64)) return;
            float top = lastIsland.bottom - location[1] - dp(.35f);
            float bottom = frame.bounds.top - location[1] + dp(.8f);
            float start = lastIsland.centerX() - location[0];
            float end = frame.bounds.centerX() - location[0];
            float throat = dp(2), mouth = dp(5);
            float mid = (top + bottom) / 2;
            shape.rewind();
            shape.moveTo(start - mouth, top);
            shape.cubicTo(start - throat, top, end - throat, mid, end - mouth, bottom);
            shape.lineTo(end + mouth, bottom);
            shape.cubicTo(end + throat, mid, start + throat, top, start + mouth, top);
            shape.close();
            fill.setColor(EDGE_COLOR);
            fill.setAlpha(Math.round(242 * frame.neck));
            canvas.drawPath(shape, fill);
        }

        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(ColorFilter filter) { }
        @SuppressWarnings("deprecation")
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
