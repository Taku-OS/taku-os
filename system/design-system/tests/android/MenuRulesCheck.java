// SPDX-License-Identifier: Apache-2.0
import org.agentos.design.TakuMenuRules;
import org.agentos.design.TakuPopupMenu;

/** Runs the Kotlin divider rule (Menu Divider Rules frame), the menu surface rule and menu placement on the JVM. */
final class MenuRulesCheck {
    private MenuRulesCheck() {}

    private static void expect(int actual, int expected, String message) {
        if (actual != expected) throw new AssertionError(message + ": expected " + expected + ", got " + actual);
    }

    private static void expectPlacement(int[] actual, int start, int size, int areaEnd, String message) {
        expect(actual[0], start, message + " (start)");
        expect(actual[1], size, message + " (size)");
        if (actual[0] + actual[1] > areaEnd) throw new AssertionError(message + ": ends past the visible area");
    }

    public static void main(String[] args) {
        expect(TakuMenuRules.dividerBefore(new boolean[] {false, true}), -1, "Two items use no divider");
        expect(TakuMenuRules.dividerBefore(new boolean[] {false, false, true}), 2, "One divider before Delete");
        expect(TakuMenuRules.dividerBefore(new boolean[] {false, false, false, false}), -1, "Ordinary items get no divider");
        expect(TakuMenuRules.dividerBefore(new boolean[] {false, false, true, true}), 2, "One divider before the destructive group");
        // The surface is translucent only where the glass frosts what is behind it.
        expect(TakuPopupMenu.frosted(true, 33, true) ? 1 : 0, 1, "In the host's window, hardware drawing, Android 13: frosted");
        expect(TakuPopupMenu.frosted(false, 37, true) ? 1 : 0, 0, "A separate window: opaque");
        expect(TakuPopupMenu.frosted(true, 32, true) ? 1 : 0, 0, "Before Android 13: opaque");
        expect(TakuPopupMenu.frosted(true, 37, false) ? 1 : 0, 0, "Software drawing: opaque");
        // Placement along one axis: anchor start and end, visible area start and end, menu size, gap, one action.
        expectPlacement(TakuPopupMenu.placement(40, 80, 16, 600, 200, 8, 64), 88, 200, 600, "Fits below: below the anchor");
        expectPlacement(TakuPopupMenu.placement(500, 540, 16, 600, 200, 8, 64), 292, 200, 600, "Fits only above: above it");
        // A 320-tall window, 16 margins: 116 free on each side of a 40-tall anchor at 140; the menu needs 200.
        expectPlacement(TakuPopupMenu.placement(140, 180, 16, 304, 200, 8, 64), 188, 116, 304,
            "Fits neither side: the roomier side, cut to its room, so the last action scrolls into reach");
        expectPlacement(TakuPopupMenu.placement(200, 240, 16, 304, 200, 8, 64), 16, 176, 304, "Roomier above: above, cut to fit");
        expectPlacement(TakuPopupMenu.placement(60, 100, 16, 150, 200, 8, 64), 16, 134, 150,
            "No side holds one action: over the anchor, as tall as the area");
        expectPlacement(TakuPopupMenu.placement(60, 100, 16, 140, 40, 8, 64), 100, 40, 140,
            "A short menu that fits neither side keeps its size and moves back into the area");
        System.out.println("Design-system Android menu rules: 14 checks passed");
    }
}
