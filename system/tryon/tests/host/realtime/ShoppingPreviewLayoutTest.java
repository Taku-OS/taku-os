// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import org.taku.tryon.realtime.ShoppingIslandGeometry.Display;
import org.taku.tryon.realtime.ShoppingIslandGeometry.Mode;
import org.taku.tryon.realtime.ShoppingPreviewLayout.OutfitLayer;

/** The toolbar must stay above the video even after dragging to an edge or shrinking the window. */
public final class ShoppingPreviewLayoutTest {
    public static void main(String[] args) {
        screenOutfit();
        windowDrag();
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
            for (int request : new int[]{0, 1, w * 4}) {
                var card = new ShoppingPreviewLayout.FloatingFrame(true);
                if (request != 0) { card.resize(request); card.move(request, request); }
                var preview = card.layout(screen, density, Mode.PREVIEW);
                var full = card.layout(screen, density, Mode.FULLSCREEN);
                for (var layout : new ShoppingIslandGeometry.Layout[]{preview, full}) {
                    var window = layout.window();
                    int target = Math.round(48 * density);
                    if (window.x() < 0 || window.right() > w || window.width() < 3 * target
                            || window.y() + layout.headerContentTop() < screen.insetTop()
                            || window.bottom() > (layout == full ? h : h - screen.insetBottom())
                            || layout.headerContentTop() + target > layout.video().y()
                            || layout.video().bottom() > layout.footerTop()
                            || window.y() + layout.footerTop() + Math.round(44 * density) > h - screen.insetBottom())
                        throw new AssertionError("Overlapping controls in screen try-on " + layout);
                    count++;
                }
                card.layout(screen, density, Mode.COMPACT);
                if (!preview.equals(card.layout(screen, density, Mode.PREVIEW)))
                    throw new AssertionError("Could not restore floating outfit after fullscreen and minimize");
            }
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

    private static void screenOutfit() {
        var screen = new Display(412, 920, 0, 48, 0, 24, 194, 20, 218, 44);
        var frame = new ShoppingPreviewLayout.FloatingFrame(true);
        var mini = frame.layout(screen, 1f, Mode.PREVIEW);
        if (!mini.window().equals(new ShoppingIslandGeometry.Box(172, 72, 224, 391))
                || !mini.video().equals(new ShoppingIslandGeometry.Box(0, 48, 224, 299))
                || mini.footerTop() != 347) throw new AssertionError("Unexpected V2 card " + mini);
        var full = frame.layout(screen, 1f, Mode.FULLSCREEN);
        if (full.headerContentTop() != 72 || full.footerTop() != 802 || full.window().bottom() != 920
                || !full.video().equals(new ShoppingIslandGeometry.Box(0, 185, 412, 549)))
            throw new AssertionError("Unexpected fullscreen card " + full);
        if (!"1:00".equals(ShoppingPreviewLayout.countdown(60))
                || !"0:09".equals(ShoppingPreviewLayout.countdown(9))
                || !"0:00".equals(ShoppingPreviewLayout.countdown(-1)))
            throw new AssertionError("Timer must use m:ss");
        if (ShoppingPreviewLayout.outfitLayer(false, false, false, 1, 0) != OutfitLayer.HIDDEN
                || ShoppingPreviewLayout.outfitLayer(true, true, true, 0, 1) != OutfitLayer.HIDDEN
                || ShoppingPreviewLayout.outfitLayer(true, true, false, 0, 1) != OutfitLayer.FALLBACK
                || ShoppingPreviewLayout.outfitLayer(true, false, false, 0, .6f) != OutfitLayer.HIDDEN
                || ShoppingPreviewLayout.outfitLayer(true, false, true, 1, 0) != OutfitLayer.VIDEO)
            throw new AssertionError("The app overlay must yield to the system island and reopen on a result");
        if (!frame.layout(screen, 1f, Mode.PREVIEW, true).equals(
                new ShoppingPreviewLayout.FloatingFrame().layout(screen, 1f, Mode.PREVIEW, true)))
            throw new AssertionError("Cosplay must keep its previous frame");
    }

    private static void windowDrag() {
        var drag = new ShoppingIslandGesture.WindowDrag();
        drag.begin(386, 96, 172, 72); // close-button hit area
        if (drag.update(389, 98, 8)) throw new AssertionError("Normal click consumed by drag");
        if (!drag.update(324, 420, 8) || drag.x(324) != 110 || drag.y(420) != 396)
            throw new AssertionError("Window failed to follow raw pointer coordinates");
        if (!drag.update(386, 96, 8)) throw new AssertionError("Drag re-armed close on return");
        drag.cancel();
        if (drag.update(0, 0, 8)) throw new AssertionError("Drag survived a pinch or cancellation");
    }
}
