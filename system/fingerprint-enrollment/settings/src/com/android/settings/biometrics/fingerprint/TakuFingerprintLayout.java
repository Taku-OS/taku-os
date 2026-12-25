// SPDX-License-Identifier: Apache-2.0
package com.android.settings.biometrics.fingerprint;

/** Shared setup biometric footer geometry, in pixels. */
public final class TakuFingerprintLayout {
    private TakuFingerprintLayout() {}

    public static int bottomGap(float density, int inset, int rootHeight, int pageBottom) {
        // The first measure can precede decor layout (rootHeight == 0). Only deduct space
        // already reserved below the page, never count the viewport itself as a system bar.
        int reserved = Math.max(0, rootHeight - pageBottom);
        int overlap = Math.max(0, inset - reserved);
        return Math.max(Math.round(46 * density), overlap + Math.round(8 * density));
    }
}
