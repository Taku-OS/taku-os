package android.graphics;

public final class Paint {
    public static final int ANTI_ALIAS_FLAG = 1;
    public enum Style { FILL, STROKE }
    private int color;
    private Style style;
    private float strokeWidth;
    public Paint(int flags) {}
    public int getColor() { return color; }
    public void setColor(int color) { this.color = color; }
    public Style getStyle() { return style; }
    public void setStyle(Style style) { this.style = style; }
    public float getStrokeWidth() { return strokeWidth; }
    public void setStrokeWidth(float width) { strokeWidth = width; }
}
