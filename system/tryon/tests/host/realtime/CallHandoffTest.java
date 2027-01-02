// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

public final class CallHandoffTest {
    private static int checks;
    private static void check(boolean value) {
        if (!value) throw new AssertionError("handoff check " + checks);
        ++checks;
    }

    public static void main(String[] ignored) {
        for (int mask = 0; mask < 16; ++mask) {
            CallHandoff h = new CallHandoff();
            check(!h.cameraClosed() && !h.connected() && !h.delivered());
            check(h.apply((mask & 1) != 0, (mask & 2) != 0, (mask & 4) != 0, (mask & 8) != 0) == (mask == 15));
            check(h.phase() == (mask == 15 ? CallHandoff.Phase.RELEASING_CAMERA : CallHandoff.Phase.PRIVATE));
        }
        for (int stopAfter = 0; stopAfter <= 4; stopAfter++) {
            for (boolean restored : new boolean[]{true, false}) {
                CallHandoff h = new CallHandoff();
                if (stopAfter > 0) check(h.apply(true, true, true, true) && !h.apply(true, true, true, true));
                if (stopAfter > 1) check(h.cameraClosed() && !h.delivered());
                if (stopAfter > 2) check(h.connected() && h.phase() == CallHandoff.Phase.WAITING_FOR_VIDEO);
                if (stopAfter > 3) check(h.delivered() && !h.delivered() && h.phase() == CallHandoff.Phase.APPLIED);
                h.stop();
                check(!h.apply(true, true, true, true) && !h.cameraClosed() && !h.connected() && !h.delivered());
                h.restored(restored);
                h.stop();
                h.restored(!restored);
                check(h.phase() == (restored ? CallHandoff.Phase.RESTORED : CallHandoff.Phase.RESTORE_FAILED));
            }
        }
        System.out.println("CallHandoff: " + checks + " consent, ordering and teardown checks passed");
    }
}
