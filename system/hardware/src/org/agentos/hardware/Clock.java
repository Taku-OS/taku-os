// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

/** Monotonic time. On device this is `SystemClock.elapsedRealtimeNanos()`, the same base camera frames and sensor events use. */
public interface Clock {
    long nanos();

    Clock SYSTEM = System::nanoTime;
}
