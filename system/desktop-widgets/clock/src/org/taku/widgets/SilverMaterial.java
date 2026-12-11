package org.taku.widgets;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;

/** Static ribbed silver material used by the primary shelf bitmap. */
public final class SilverMaterial {
    private SilverMaterial() { }

    public static void drawSilver(Canvas canvas, RectF bounds, float density) {
        drawSilver(canvas, bounds, 24 * density, density);
    }

    public static void drawSilver(Canvas canvas, RectF bounds, float radius, float density) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        Path shape = new Path(); shape.addRoundRect(bounds, radius, radius, Path.Direction.CW);
        int save = canvas.save(); canvas.clipPath(shape);
        float pitch = Math.max(2, 5.5f * density);
        paint.setShader(new LinearGradient(bounds.left, 0, bounds.left + pitch, 0,
            new int[]{0xffbababa, 0xfff2f2f2, 0xffb5b5b5, 0xffd0d0d0}, new float[]{0, .30f, .62f, 1}, Shader.TileMode.REPEAT));
        canvas.drawRect(bounds, paint);
        paint.setShader(new LinearGradient(bounds.left, bounds.top, bounds.right, bounds.bottom,
            new int[]{0xa8ffffff, 0x00ffffff, 0x45000000}, new float[]{0, .47f, 1}, Shader.TileMode.CLAMP));
        canvas.drawRect(bounds, paint);
        paint.setShader(new LinearGradient(0, bounds.top, 0, bounds.bottom,
            new int[]{0x22fafafa, 0x8cdddddd}, null, Shader.TileMode.CLAMP));
        canvas.drawRect(bounds, paint);
        canvas.restoreToCount(save);
    }

}
