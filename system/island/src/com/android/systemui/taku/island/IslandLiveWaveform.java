/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island;

/** Canvas counterpart of the designer's voice-waveform/waveform.ts. All times are uptime ms. */
final class IslandLiveWaveform {
    private static final int[] REST = {4, 6, 10, 15, 28, 15, 20, 10, 6, 4};
    static final int COUNT = REST.length;

    // The outermost bars look back 63 ms. Retain at most one change per millisecond.
    private final long[] times = new long[64];
    private final float[] levels = new float[times.length];
    private int latest;
    private long start = -1;

    void sample(long now, float level) {
        if (start < 0) start = now;
        if (times[latest] != now) latest = (latest + 1) % times.length;
        times[latest] = now;
        levels[latest] = Float.isFinite(level) ? Math.max(0f, Math.min(1f, level)) : 0f;
    }

    float height(int i, long now, boolean animate) {
        double seconds = animate ? (now - start) / 1000.0 : 0;
        long at = animate ? now - Math.abs(2 * i - 9) * 7L : now;
        int slot = latest;
        while (times[slot] > at) {
            slot = (slot + times.length - 1) % times.length;
            if (slot == latest) break;
        }
        double level = at < start ? 0 : levels[slot];
        double texture = 0.82 + 0.18 * Math.sin(seconds * 11.3 + i * 1.9);
        double idle = 0.06 * Math.sin(seconds * 2.1 + i * 0.8);
        double h = REST[i] * (0.3 + idle + 1.05 * level * texture);
        return (float) Math.max(3, Math.min(28, h));
    }
}
