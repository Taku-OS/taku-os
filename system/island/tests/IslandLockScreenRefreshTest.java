import com.android.systemui.taku.island.IslandLockScreenRefresh;

/** Pipeline renders on the lock screen: skipped, coalesced, and rendered only on an exposure change. */
public final class IslandLockScreenRefreshTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        IslandLockScreenRefresh gate = new IslandLockScreenRefresh();

        check(!gate.request(false, true), "no recompute while the keyguard is not showing");
        check(!gate.request(true, false), "no recompute without notification-backed activities");
        check(!gate.pending(), "nothing pending after skipped renders");

        check(gate.request(true, true), "the first render posts one recompute");
        for (int i = 0; i < 100; i++) check(!gate.request(true, true), "no repost while one is pending");
        check(gate.run("a=2;"), "an unknown exposure renders");
        gate.rendered("a=2;");
        check(!gate.pending(), "the recompute ran");

        check(gate.request(true, true), "a later render may post again");
        check(!gate.run("a=2;"), "the same exposure does not render again");
        check(gate.request(true, true), "and the gate opens again after a skipped recompute");
        check(gate.run("a=1;"), "a changed exposure renders");
        gate.rendered("a=1;");

        gate.invalidate();
        check(gate.request(true, true), "render after another change");
        check(gate.run("a=1;"), "after another render the next recompute renders what it finds");
        gate.rendered("a=1;");
        check(gate.request(true, true) && !gate.run("a=1;"), "then compares again");

        System.out.println("IslandLockScreenRefreshTest passed");
    }
}
