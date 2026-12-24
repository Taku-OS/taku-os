// SPDX-License-Identifier: Apache-2.0
package com.android.settings.biometrics.fingerprint;

public final class TakuFingerprintProgressTest {
    public static void main(String[] args) {
        TakuFingerprintProgress p = new TakuFingerprintProgress();
        assert !p.full() && p.fraction() == 0;
        assert !p.accept(-1, 0) && !p.accept(4, -1) && !p.accept(4, 5);
        assert !p.accept(Integer.MAX_VALUE, 0);
        assert p.accept(8, 8) && p.completed() == 1 && p.total() == 9;
        assert !p.accept(8, 8) && !p.accept(7, 3);
        assert p.accept(8, 6) && !p.coachEdges() && !p.full();
        assert !p.accept(8, 7) && p.completed() == 3;
        assert p.accept(8, 3) && p.coachEdges() && p.fraction() == 6f / 9;
        assert p.accept(8, 0) && p.full() && p.fraction() == 1;
        assert !p.accept(8, 0) && !p.accept(8, 1);
        TakuFingerprintProgress restored = new TakuFingerprintProgress();
        assert restored.accept(16, 2) && restored.completed() == 15;
        assert !restored.accept(16, 2);
        assert restored.accept(16, 0) && restored.full();
        TakuFingerprintProgress single = new TakuFingerprintProgress();
        assert single.accept(0, 0) && single.full() && single.total() == 1;
        System.out.println("Fingerprint progress checks passed");
    }
}
