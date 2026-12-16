// SPDX-License-Identifier: Apache-2.0
import org.agentos.design.TakuMenuRules;

/** Runs the Kotlin divider rule on the JVM against the Menu Divider Rules frame. */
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
        System.out.println("Design-system Android menu rules: 4 checks passed");
    }
}
