// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.ui;

import android.content.Context;
import android.graphics.*;
import android.view.MotionEvent;
import android.view.View;
import org.taku.tryon.importing.ImportMetadata;

/** A movable and resizable normalized crop, in the preview's EXIF-corrected coordinates. */
public final class GarmentCropView extends View {
    private final Bitmap image;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF display = new RectF();
    private final RectF selection = new RectF();
    private float lastX, lastY, startX, startY;
    private int drag = -1;

    public GarmentCropView(Context context, Bitmap image, double[] region) {
        super(context); this.image = image; setRegion(region);
        setContentDescription("Clothing crop area. Drag the edges or corners to adjust.");
        setFocusable(true);
    }

    public void setRegion(double[] region) {
        double[] safe = ImportMetadata.validateRegion(region);
        selection.set((float) safe[0], (float) safe[1], (float) safe[2], (float) safe[3]); invalidate();
    }
    public double[] region() { return new double[]{selection.left, selection.top, selection.right, selection.bottom}; }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (image.isRecycled()) return;
        float scale = Math.min((float) getWidth() / image.getWidth(), (float) getHeight() / image.getHeight());
        float width = image.getWidth() * scale, height = image.getHeight() * scale;
        display.set((getWidth() - width) / 2, (getHeight() - height) / 2, (getWidth() + width) / 2, (getHeight() + height) / 2);
        canvas.drawColor(Color.rgb(230, 234, 228));
        canvas.drawBitmap(image, null, display, paint);
        RectF crop = pixels();
        paint.setStyle(Paint.Style.FILL); paint.setColor(0x88000000);
        canvas.drawRect(display.left, display.top, display.right, crop.top, paint);
        canvas.drawRect(display.left, crop.bottom, display.right, display.bottom, paint);
        canvas.drawRect(display.left, crop.top, crop.left, crop.bottom, paint);
        canvas.drawRect(crop.right, crop.top, display.right, crop.bottom, paint);
        paint.setStyle(Paint.Style.STROKE); paint.setColor(Color.WHITE); paint.setStrokeWidth(dp(2));
        canvas.drawRect(crop, paint);
        paint.setStyle(Paint.Style.FILL); paint.setColor(MeetingLegacyUi.ACCENT);
        for (float x : new float[]{crop.left, crop.right}) for (float y : new float[]{crop.top, crop.bottom})
            canvas.drawCircle(x, y, dp(7), paint);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled() || display.width() <= 0 || display.height() <= 0) return false;
        float x = clamp((event.getX() - display.left) / display.width(), 0, 1);
        float y = clamp((event.getY() - display.top) / display.height(), 0, 1);
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            if (!display.contains(event.getX(), event.getY())) return false;
            getParent().requestDisallowInterceptTouchEvent(true);
            lastX = startX = x; lastY = startY = y; drag = cornerAt(event.getX(), event.getY());
            if (drag < 0) {
                if (selection.contains(x, y)) drag = 4;
                else { drag = 5; selection.set(x, y, x, y); }
            }
            return true;
        }
        if (event.getActionMasked() == MotionEvent.ACTION_MOVE && drag >= 0) {
            float minX = Math.min(.15f, dp(28) / display.width()), minY = Math.min(.15f, dp(28) / display.height());
            if (drag == 4) {
                float dx = clamp(x - lastX, -selection.left, 1 - selection.right);
                float dy = clamp(y - lastY, -selection.top, 1 - selection.bottom);
                selection.offset(dx, dy);
            } else if (drag == 5) {
                selection.set(Math.min(startX, x), Math.min(startY, y), Math.max(startX, x), Math.max(startY, y));
            } else {
                if (drag == 0 || drag == 2) selection.left = clamp(x, 0, Math.max(0, selection.right - minX));
                else selection.right = clamp(x, Math.min(1, selection.left + minX), 1);
                if (drag == 0 || drag == 1) selection.top = clamp(y, 0, Math.max(0, selection.bottom - minY));
                else selection.bottom = clamp(y, Math.min(1, selection.top + minY), 1);
            }
            lastX = x; lastY = y; invalidate(); return true;
        }
        if (event.getActionMasked() == MotionEvent.ACTION_UP || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            if (selection.width() < .01f || selection.height() < .01f) selection.set(0, 0, 1, 1);
            drag = -1; getParent().requestDisallowInterceptTouchEvent(false); invalidate(); performClick(); return true;
        }
        return drag >= 0;
    }

    @Override public boolean performClick() { super.performClick(); return true; }
    private RectF pixels() { return new RectF(display.left + selection.left * display.width(), display.top + selection.top * display.height(), display.left + selection.right * display.width(), display.top + selection.bottom * display.height()); }
    private int cornerAt(float x, float y) {
        RectF box = pixels(); float radius = dp(30);
        float[] xs = {box.left, box.right, box.left, box.right}, ys = {box.top, box.top, box.bottom, box.bottom};
        for (int i = 0; i < 4; i++) if (Math.abs(x - xs[i]) < radius && Math.abs(y - ys[i]) < radius) return i;
        return -1;
    }
    private float dp(float value) { return value * getResources().getDisplayMetrics().density; }
    private static float clamp(float value, float min, float max) { return Math.max(min, Math.min(max, value)); }
}
