// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package android.os;

/** Explicit host clock double: no wall-clock sleeps or device interaction. */
public final class SystemClock {
    private static volatile long now = 10_000;
    public static long elapsedRealtime() { return now; }
    public static void setElapsedRealtime(long value) { now = value; }
}
