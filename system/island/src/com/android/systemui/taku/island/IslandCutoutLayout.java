/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island;

/**
 * Where the compact capsule anchors for each status-bar cutout shape. All coordinates are in the
 * status bar's own pixel space. Pure Java so every shape is covered by host tests.
 */
public final class IslandCutoutLayout {
    private IslandCutoutLayout() {}

    /** No top cutout: the capsule centers on the bar and draws the design camera. */
    public static final String NONE = "none";
    /** A punch hole in the middle third: the capsule wraps the real camera. */
    public static final String CENTER_HOLE = "center-hole";
    /** A hole (or any cutout) outside the middle third: the capsule centers and leaves it alone. */
    public static final String CORNER_HOLE = "corner-hole";
    /**
     * A wide or edge-connected center cutout: a cameraless capsule (disc and pill, no drawn
     * camera) starts to the right of it.
     */
    public static final String NOTCH = "notch";
    /** Landscape: the cutout is on a side edge, cards never open, the capsule centers. */
    public static final String LANDSCAPE = "landscape";

    /**
     * Classifies the top cutout. {@code cameraCircle} is true when the cutout path contains a
     * visible round camera ({@link IslandCameraGeometry}); {@code maxHole} is the largest
     * exclusion box still treated as a hole when that path is missing.
     */
    public static String kind(int barWidth, int left, int top, int right, int bottom,
            boolean cameraCircle, int maxHole, boolean landscape) {
        if (landscape) return LANDSCAPE;
        if (barWidth <= 0 || right <= left || bottom <= top) return NONE;
        int center = left + (right - left) / 2;
        if (center < barWidth / 3 || center > barWidth * 2 / 3) return CORNER_HOLE;
        if (cameraCircle) return CENTER_HOLE;
        // Without a camera path, only a box no larger than a hole is a hole. Anything wider
        // (or touching the top edge across a wide span) is a notch the capsule cannot wrap.
        int width = right - left;
        return width <= maxHole && width <= (bottom - top) * 3 / 2 ? CENTER_HOLE : NOTCH;
    }

    /**
     * The x of the capsule's anchor ({@code cameraLeftWidth} right of its left edge). For a notch
     * the whole cameraless capsule starts {@code gap} to the right of the notch so nothing is drawn
     * under it.
     */
    public static int cameraX(String kind, int barWidth, int left, int right, float cameraCenterX,
            int cameraLeftWidth, int gap) {
        switch (kind) {
            case CENTER_HOLE:
                return Float.isNaN(cameraCenterX) ? left + (right - left) / 2 : Math.round(cameraCenterX);
            case NOTCH:
                return right + Math.max(0, gap) + Math.max(0, cameraLeftWidth);
            default:
                return barWidth / 2;
        }
    }

    /** True when the drawn capsule [start, end) overlaps the cutout box [left, right). */
    public static boolean overlaps(int start, int end, int left, int right) {
        return right > left && end > start && start < right && left < end;
    }

    /**
     * Bounds {@code maxWidth} so a capsule starting at {@code start} never overlaps a corner hole
     * on either side of the bar. Center holes are wrapped intentionally; notches already start to
     * the right of the notch via {@link #cameraX}.
     */
    public static int clampWidth(String kind, int start, int maxWidth, int cutLeft, int cutRight, int gap) {
        if (maxWidth <= 0) return 0;
        if (!CORNER_HOLE.equals(kind) || cutRight <= cutLeft) return maxWidth;
        int pad = Math.max(0, gap);
        if (cutLeft < start) {
            return start < cutRight + pad ? 0 : maxWidth;
        }
        int limit = cutLeft - pad - start;
        return Math.max(0, Math.min(maxWidth, limit));
    }
}
