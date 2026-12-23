// SPDX-License-Identifier: Apache-2.0
import org.agentos.design.glass.SmoothCorners;

/**
 * Figma corner smoothing on the JVM: the outline is one closed, continuous curve whose arcs join
 * their cubics exactly; no smoothing is a plain rounded rectangle; a pill stays round; 60% on a
 * 240 x 168 card with radius 24 reaches 38.4 along each edge.
 */
final class SmoothCornersCheck implements SmoothCorners.Sink {
    private static int checks;
    private float x, y, startX, startY;
    private int arcs;

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }

    private static boolean near(float a, float b) {
        return Math.abs(a - b) < 0.01f;
    }

    public void moveTo(float x, float y) { this.x = startX = x; this.y = startY = y; }
    public void lineTo(float x, float y) { this.x = x; this.y = y; }
    public void cubicTo(float x1, float y1, float x2, float y2, float x3, float y3) { x = x3; y = y3; }

    public void arc(float cx, float cy, float radius, float start, float sweep) {
        double a = Math.toRadians(start), b = Math.toRadians(start + sweep);
        check(near((float) (cx + radius * Math.cos(a)), x) && near((float) (cy + radius * Math.sin(a)), y),
                "arc " + arcs + " starts where the cubic before it ends");
        x = (float) (cx + radius * Math.cos(b));
        y = (float) (cy + radius * Math.sin(b));
        arcs++;
    }

    public void close() {
        check(near(x, startX) && near(y, startY), "the outline closes where it began");
        check(arcs == 4, "four corners");
    }

    private static void outline(float w, float h, float r, float s) {
        SmoothCornersCheck sink = new SmoothCornersCheck();
        SmoothCorners.outline(0f, 0f, w, h, r, s, sink);
    }

    public static void main(String[] args) {
        for (float s : new float[] {0f, 0.3f, 0.6f, 1f})
            for (float[] size : new float[][] {{240, 168}, {40, 40}, {332, 152}, {380, 600}, {96, 48}, {300, 56}})
                for (float r : new float[] {4f, 16f, 24f, 40f, 9999f}) outline(size[0], size[1], r, s);

        SmoothCorners.Corner card = SmoothCorners.corner(240f, 168f, 24f, 0.6f);
        check(near(card.extent, 38.4f) && near(card.arcSweep, 36f) && near(card.smoothing, 0.6f), "60% on a card: extent 38.4, arc 36 degrees");
        SmoothCorners.Corner plain = SmoothCorners.corner(240f, 168f, 24f, 0f);
        check(near(plain.extent, 24f) && near(plain.arcSweep, 90f) && near(plain.a + plain.b + plain.c + plain.d, 0f),
                "no smoothing is a circular corner");
        SmoothCorners.Corner pill = SmoothCorners.corner(120f, 40f, 9999f, 0.6f);
        check(near(pill.radius, 20f) && near(pill.smoothing, 0f) && near(pill.arcSweep, 90f), "a pill has no room to smooth and stays round");
        SmoothCorners.Corner tight = SmoothCorners.corner(100f, 56f, 24f, 0.6f);
        check(near(tight.extent, 28f) && tight.smoothing < 0.6f, "a short side shrinks the smoothing to fit");
        System.out.println("SmoothCornersCheck: " + checks + " checks passed");
    }
}
