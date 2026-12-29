// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

/** A dedicated handle gesture never becomes a stop, resize, or paid-start action. */
final class ShoppingIslandGesture {
    private ShoppingIslandGesture() {}
    static boolean collapse(float dx, float dy, float threshold) {
        return dy <= -Math.max(1, threshold) && Math.abs(dy) > Math.abs(dx) * 1.2f;
    }
    static boolean expand(float dx, float dy, float threshold) {
        return dy >= Math.max(1, threshold) && Math.abs(dy) > Math.abs(dx) * 1.2f;
    }

    /** Raw display coordinates keep the drag stable as the window moves underneath
     * the pointer. Once taken, the gesture cannot turn back into a button click. */
    static final class WindowDrag {
        private float downX, downY;
        private int left, top;
        private boolean tracking, dragging;

        void begin(float rawX, float rawY, int windowX, int windowY) {
            downX = rawX; downY = rawY; left = windowX; top = windowY;
            tracking = true; dragging = false;
        }
        boolean dragging() { return dragging; }
        boolean update(float rawX, float rawY, int slop) {
            float dx = rawX - downX, dy = rawY - downY;
            if (tracking && dx * dx + dy * dy > (float) slop * slop) dragging = true;
            return dragging;
        }
        int x(float rawX) { return left + Math.round(rawX - downX); }
        int y(float rawY) { return top + Math.round(rawY - downY); }
        void cancel() { tracking = dragging = false; }
    }
}
