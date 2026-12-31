// SPDX-License-Identifier: Apache-2.0
package org.agentos.environment.arrival;

/** Retry failed history registrations on the existing RTC maintenance alarm. */
final class SamplingRetry {
    private static final long INITIAL = 30_000;
    private static final long MAX = 5 * 60_000;
    private long delay = INITIAL;
    private long deadline = Long.MAX_VALUE;

    void reset() {
        delay = INITIAL;
        deadline = Long.MAX_VALUE;
    }

    long update(long now, boolean needed) {
        if (!needed) {
            reset();
        } else if (deadline == Long.MAX_VALUE || now >= deadline) {
            deadline = now + delay;
            delay = Math.min(MAX, delay * 2);
        }
        return deadline;
    }
}
