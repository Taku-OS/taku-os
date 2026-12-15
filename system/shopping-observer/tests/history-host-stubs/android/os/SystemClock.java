// SPDX-License-Identifier: Apache-2.0
package android.os;

public final class SystemClock {
    public static long now = 100_000;
    public static long elapsedRealtime() { return now; }
}
