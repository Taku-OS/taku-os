// SPDX-License-Identifier: Apache-2.0
import org.agentos.design.TakuMenuRules;
import org.agentos.design.TakuPopupMenu;

/** Runs the Kotlin divider rule (Menu Divider Rules frame) and the menu surface rule on the JVM. */
final class MenuRulesCheck {
    private MenuRulesCheck() {}

    private static void expect(int actual, int expected, String message) {
        if (actual != expected) throw new AssertionError(message + ": expected " + expected + ", got " + actual);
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
        System.out.println("Design-system Android menu rules: 8 checks passed");
    }
}
