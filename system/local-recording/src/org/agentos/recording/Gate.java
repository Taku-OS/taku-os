// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/** Evaluate before opening the mic, and on both sides of each blocking read. */
record Gate(boolean policy, boolean visible, boolean unlocked, boolean permission,
            boolean idle, boolean normal, boolean alone) {
    boolean safe() {
        return policy && visible && unlocked && permission && idle && normal && alone;
    }

    static int read(BooleanSupplier safe, IntSupplier input) {
        if (!safe.getAsBoolean()) return 0;
        int count = input.getAsInt();
        return safe.getAsBoolean() ? count : 0;
    }
}
