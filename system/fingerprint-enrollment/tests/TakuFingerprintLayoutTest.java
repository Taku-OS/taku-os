// SPDX-License-Identifier: Apache-2.0
package com.android.settings.biometrics.fingerprint;

import static com.android.settings.biometrics.fingerprint.TakuFingerprintLayout.bottomGap;

public final class TakuFingerprintLayoutTest {
    public static void main(String[] args) {
        // 11.6, 412 x 917. First measure, stable decor and an old shorter decor after resize.
        for (int root : new int[]{0, 917, 700}) {
            int gap = bottomGap(1f, 24, root, 917);
            assert gap == 46;
            int later = 917 - gap - 48;
            assert later == 823 && later - 8 - 48 == 767;
        }
        // A tall navigation bar overlaps all, some, or none of the page.
        assert bottomGap(1f, 64, 0, 917) == 72;
        assert bottomGap(1f, 64, 917, 917) == 72;
        assert bottomGap(1f, 64, 917, 901) == 56;
        assert bottomGap(1f, 64, 917, 853) == 46;
        assert bottomGap(2.625f, 63, 0, 2408) == 121;
    }
}
