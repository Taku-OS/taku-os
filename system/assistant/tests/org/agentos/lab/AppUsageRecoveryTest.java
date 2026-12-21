package org.agentos.lab;

import static android.app.usage.UsageEvents.Event.*;

/** Replay the order and elapsed times from the Instagram and Settings process-death traces. */
public final class AppUsageRecoveryTest {
    private static final String IG = "com.instagram.android";
    private static final String SETTINGS = "com.android.settings";
    private static final long START = 100_000;
    private static int checks;

    private record Step(long elapsed, String owner, String activity, int type) {}

    private static void check(String label, String pkg, long now, boolean top, long expected, Step... events) {
        AppUsageProbe.Recovery recovery = new AppUsageProbe.Recovery(pkg, START);
        for (Step step : events) {
            if (!recovery.accept(START + step.elapsed, step.owner, step.activity, step.type)) break;
        }
        var until = recovery.until(START + now, top);
        if (until.isPresent() != (expected > 0)) throw new AssertionError(label + ": invalid recovery evidence");
        long actual = until.orElse(START) - START;
        if (actual != expected) throw new AssertionError(label + ": " + actual + " != " + expected);
        checks++;
    }

    public static void main(String[] args) {
        check("two sign-in redirects keep all 22,224 ms and recovery time", IG, 24_257, true, 24_257,
                new Step(305, IG, "InstagramMainActivity", ACTIVITY_PAUSED),
                new Step(321, IG, "BloksSignedOutFragmentActivity", ACTIVITY_RESUMED),
                new Step(690, IG, "InstagramMainActivity", ACTIVITY_STOPPED),
                new Step(821, IG, "BloksSignedOutFragmentActivity", ACTIVITY_PAUSED),
                new Step(836, IG, "ModalActivity", ACTIVITY_RESUMED),
                new Step(990, IG, "BloksSignedOutFragmentActivity", ACTIVITY_STOPPED));
        check("display settings keeps all 22,105 ms and recovery time", SETTINGS, 24_174, true, 24_174,
                new Step(4149, SETTINGS, "SettingsHomepageActivity", ACTIVITY_PAUSED),
                new Step(4162, SETTINGS, "DisplaySettingsActivity", ACTIVITY_RESUMED),
                new Step(4780, SETTINGS, "SettingsHomepageActivity", ACTIVITY_STOPPED));
        Step pause = new Step(2000, IG, "A", ACTIVITY_PAUSED);
        Step resume = new Step(2050, IG, "B", ACTIVITY_RESUMED);
        Step oldStop = new Step(2250, IG, "A", ACTIVITY_STOPPED);
        check("exit after navigation", IG, 5000, false, 4200, pause, resume, oldStop,
                new Step(4200, IG, "B", ACTIVITY_PAUSED), new Step(4400, IG, "B", ACTIVITY_STOPPED));
        check("switch and return", IG, 5000, true, 2000, pause,
                new Step(2010, SETTINGS, "Home", ACTIVITY_RESUMED), resume);
        check("unmatched pause", IG, 5000, true, 2000, pause);
        check("unmatched stop", IG, 5000, true, 2250, oldStop);
        check("late same-package resume", IG, 5000, true, 2000, pause,
                new Step(3300, IG, "B", ACTIVITY_RESUMED));
        check("no evidence of exit, same main display", IG, 5000, true, 5000);
        check("no evidence of exit, no longer top", IG, 5000, false, 0);
        check("backwards wall clock has no verified continuation", IG, -1000, true, 0);
        check("virtual display resume cannot establish main foreground", IG, 5000, false, 0, resume);
        check("unreliable order", IG, 5000, true, 0, resume, pause);
        for (int boundary : new int[]{KEYGUARD_SHOWN, SCREEN_NON_INTERACTIVE, DEVICE_SHUTDOWN,
                DEVICE_STARTUP, 29 /* USER_STOPPED */}) {
            Step end = new Step(2010, "android", null, boundary);
            check("boundary during navigation " + boundary, IG, 5000, true, 2000, pause, end, resume);
            check("boundary before another resume " + boundary, IG, 5000, true, 2010, end, resume);
        }
        System.out.println("AppUsageRecoveryTest: " + checks + " checks passed");
    }
}
