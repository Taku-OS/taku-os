/* Copyright 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.systemui.taku.island;

public final class IslandLiveWaveformTest {
    public static void main(String[] args) {
        IslandLiveWaveform wave = new IslandLiveWaveform();
        // Golden heights from waveAt(t, x => x >= 1000 ? 0.8 : 0) in the designer handoff.
        for (int t = 0; t <= 1100; t++) {
            wave.sample(t, t >= 1000 ? 0.8f : 0f);
            if (t == 0) check(wave, t, 3, 3, 3.59974, 5.10792, 8.30193, 3.81888, 4.80460, 3, 3, 3);
            if (t == 1021) check(wave, t, 3, 3, 3, 11.67866, 27.53206, 16.55712, 18.05963, 3.59638, 3, 3);
        }
        check(wave, 1100, 4.05034, 6.83456, 8.71705, 12.43728, 28, 14.99473, 17.74293, 11.33737, 6.71369, 3.35975);
        if (wave.height(4, 1100, false) != wave.height(4, 1600, false)) throw new AssertionError("Reduced motion");
        System.out.println("IslandLiveWaveformTest passed");
    }

    private static void check(IslandLiveWaveform wave, long time, double... expected) {
        if (expected.length != IslandLiveWaveform.COUNT) throw new AssertionError("Bar count");
        for (int i = 0; i < expected.length; i++) {
            float actual = wave.height(i, time, true);
            if (!(Math.abs(actual - expected[i]) < 0.0001)) throw new AssertionError(time + " ms, bar " + i + ": " + actual);
        }
    }
}
