// SPDX-License-Identifier: Apache-2.0
package com.android.settings.biometrics.fingerprint;

/** Presentation only. BiometricEnrollSidecar reports the first remaining count as "steps". */
final class TakuFingerprintProgress {
    private int mTotal;
    private int mRemaining;

    boolean accept(int steps, int remaining) {
        if (steps < 0 || steps == Integer.MAX_VALUE || remaining < 0 || remaining > steps) {
            return false;
        }
        if (mTotal != 0 && (steps + 1 != mTotal || remaining >= mRemaining)) {
            return false;
        }
        mTotal = steps + 1;
        mRemaining = remaining;
        return true;
    }

    int total() {
        return mTotal;
    }

    int completed() {
        return mTotal - mRemaining;
    }

    float fraction() {
        return mTotal == 0 ? 0f : (float) completed() / mTotal;
    }

    boolean full() {
        return mTotal > 0 && mRemaining == 0;
    }

    // For sensors without native stage hints, change only the coaching text in the last third.
    boolean coachEdges() {
        return mRemaining > 0 && 3L * completed() >= 2L * mTotal;
    }
}
