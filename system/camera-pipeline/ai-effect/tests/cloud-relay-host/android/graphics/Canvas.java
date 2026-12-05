// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package android.graphics;

import java.awt.geom.AffineTransform;

/** Minimal host adapter for the actual relay's contain/draw calls. */
public final class Canvas {
    private final Bitmap target;
    private final AffineTransform transform = new AffineTransform();
    public Canvas(Bitmap bitmap) { target = bitmap; }
    public void drawColor(int color) {
        java.awt.Graphics2D canvas = target.image.createGraphics();
        try {
            canvas.setColor(new java.awt.Color(color, true));
            canvas.fillRect(0, 0, target.getWidth(), target.getHeight());
        } finally { canvas.dispose(); }
    }
    public void translate(float x, float y) { transform.translate(x, y); }
    public void scale(float x, float y) { transform.scale(x, y); }
    public void rotate(float degrees) { transform.rotate(Math.toRadians(degrees)); }
    public void drawBitmap(Bitmap bitmap, float x, float y, Paint paint) {
        java.awt.Graphics2D canvas = target.image.createGraphics();
        try {
            canvas.setTransform(transform);
            canvas.drawImage(bitmap.image, Math.round(x), Math.round(y), null);
        } finally { canvas.dispose(); }
    }
}
