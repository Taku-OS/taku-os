package android.graphics;

public final class Canvas {
    private final Bitmap bitmap;
    public Canvas(Bitmap bitmap) { this.bitmap = bitmap; }
    public void drawRoundRect(RectF rect, float rx, float ry, Paint paint) {
        bitmap.drawn.append(' ').append((int) rect.left).append(',').append((int) rect.top);
    }
}
