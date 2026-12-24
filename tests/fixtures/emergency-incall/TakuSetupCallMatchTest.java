// SPDX-License-Identifier: Apache-2.0
package com.android.incallui;

/** Host harness for the production matcher (run with java -ea by tests/emergency-incall.test.py). */
public final class TakuSetupCallMatchTest {
    private static int setupChecks;

    private static boolean setup() {
        setupChecks++;
        return true;
    }

    private static void check(boolean condition, String what) {
        if (!condition) throw new AssertionError(what);
    }

    public static void main(String[] args) {
        TakuSetupCallMatch match = new TakuSetupCallMatch();
        check(!match.pending(), "nothing announced");
        check(!match.matches("1", true, "112", 0, TakuSetupCallMatchTest::setup), "no announcement");
        check(setupChecks == 0, "ordinary calls never read setup state");

        match.announce("", 100);
        check(!match.pending(), "empty digits are ignored");
        match.announce("1-1-2", 100);
        check(match.pending(), "announced");
        check(!match.matches("1", false, "112", 200, TakuSetupCallMatchTest::setup), "not an emergency call");
        check(!match.matches("1", true, "911", 200, TakuSetupCallMatchTest::setup), "other number");
        check(!match.matches(null, true, "112", 200, TakuSetupCallMatchTest::setup), "no call id");
        check(!match.matches("1", true, "112", 50, TakuSetupCallMatchTest::setup), "clock before announcement");
        check(!match.matches("1", true, "112", 100 + TakuSetupCallMatch.WINDOW_MS + 1,
                TakuSetupCallMatchTest::setup), "announcement expired");
        check(setupChecks == 0, "setup state only read for a matching call");
        check(!match.matches("1", true, "112", 200, () -> false), "setup already complete");
        check(match.matches("7", true, "tel:112", 300, TakuSetupCallMatchTest::setup), "binds the call");
        check(setupChecks == 1, "setup checked once at binding");
        check(match.matches("7", true, "112", 10_000_000, () -> false), "bound call stays for its life");
        check(!match.matches("8", true, "112", 400, TakuSetupCallMatchTest::setup), "one announcement, one call");

        match.announce("911", 500);
        check(!match.matches("7", true, "112", 600, TakuSetupCallMatchTest::setup), "new announcement unbinds");
        check(match.matches("9", true, "9 1 1", 600, TakuSetupCallMatchTest::setup), "binds the new call");
        check("+44*#12".equals(TakuSetupCallMatch.digitsOf("tel:+44 (*#) 1-2")), "digit normalisation");
        check("".equals(TakuSetupCallMatch.digitsOf(null)), "null number");
        System.out.println("TakuSetupCallMatch ok");
    }
}
