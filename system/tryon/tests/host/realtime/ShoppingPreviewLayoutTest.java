// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import org.taku.tryon.realtime.ShoppingIslandGeometry.Display;
import org.taku.tryon.realtime.ShoppingIslandGeometry.Mode;

/** The toolbar must stay above the video even after dragging to an edge or shrinking the window. */
public final class ShoppingPreviewLayoutTest {
    public static void main(String[] args) {
        int count = 0;
        for (float density : new float[]{1f, 1.5f, 2f, 2.625f, 3.5f})
        for (int width : new int[]{320, 360, 412, 632, 915})
        for (int height : new int[]{320, 480, 640, 923})
        for (boolean lens : new boolean[]{false, true}) {
            int w = Math.round(width * density);
            int h = Math.round(height * density);
            int radius = lens ? Math.round(10 * density) : 0;
            Display screen = new Display(w, h, 0, Math.round(38 * density), 0, Math.round(24 * density),
                    w / 2 - radius, radius, w / 2 + radius, radius * 3);
            var overlay = ShoppingPreviewLayout.shoppingCompact(screen, density, false);
            if (overlay.window().y() < screen.insetTop() || overlay.holeWidth() != 0)
                throw new AssertionError("Fallback action behind status bar " + overlay);
            var island = ShoppingPreviewLayout.shoppingCompact(screen, density, true);
            if (lens && width >= 412 && (island.holeWidth() == 0 || island.window().y() >= screen.insetTop()))
                throw new AssertionError("System island lost its lens anchor " + island);
            for (boolean character : new boolean[]{false, true})
            for (boolean dragged : new boolean[]{false, true})
            for (int requested : new int[]{1, 0, 640, 2400}) {
                var frame = new ShoppingPreviewLayout.FloatingFrame();
                if (dragged) frame.move(w * 4, h * 4);
                if (requested > 0) frame.resize(requested);
                var preview = frame.layout(screen, density, Mode.PREVIEW, character);
                for (Mode mode : Mode.values()) {
                    var layout = frame.layout(screen, density, mode, character);
                    var window = layout.window();
                    if (window.x() < 0 || window.right() > w || window.y() < 0
                            || window.bottom() > h - screen.insetBottom()) throw new AssertionError(layout);
                    if (mode != Mode.COMPACT) {
                        var buttons = ShoppingPreviewLayout.shoppingControls(layout, density);
                        if (mode == Mode.PREVIEW) {
                            if (buttons.y() != 0 || layout.video().y() != buttons.height()
                                    || window.width() - buttons.right() != Math.round(4 * density)
                                    || buttons.x() < Math.round(48 * density))
                                throw new AssertionError("Floating actions must fit in one touch row " + layout);
                            if (character && Math.abs(layout.video().height() - window.width() * 4f / 3f) > 1)
                                throw new AssertionError("Unexpected portrait viewport " + layout);
                        }
                        if (buttons.x() < 0 || buttons.right() > window.width()
                                || window.y() + buttons.y() < screen.insetTop()
                                || buttons.bottom() > layout.video().y()
                                || buttons.height() != Math.round(48 * density)
                                || buttons.width() != 2 * buttons.height()) throw new AssertionError(layout);
                    }
                    count++;
                }
                if (!preview.equals(frame.layout(screen, density, Mode.PREVIEW, character)))
                    throw new AssertionError("Lost floating position or size after restoring " + preview);
            }
        }
        System.out.println("ShoppingPreviewLayoutTest: " + count + " window layouts and restore checks passed");
    }
}
