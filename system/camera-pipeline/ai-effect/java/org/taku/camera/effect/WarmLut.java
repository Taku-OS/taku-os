// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import org.taku.camera.lut.CubeLut;

/** The same deterministic 33-cube warm look displayed by the standalone demo. */
final class WarmLut {
    private WarmLut() { }
    private static final class Holder { static final CubeLut CUBE = build(); }
    static CubeLut cube() { return Holder.CUBE; }

    private static CubeLut build() {
        final int size = 33;
        StringBuilder text = new StringBuilder("TITLE \"Taku warm demo\"\nLUT_3D_SIZE 33\n");
        float last = size - 1;
        for (int r = 0; r < size; r++) for (int g = 0; g < size; g++) for (int b = 0; b < size; b++) {
            float red = r / last, green = g / last, blue = b / last;
            float luma = .2126f * red + .7152f * green + .0722f * blue;
            float curve = luma * luma * (3f - 2f * luma) * .35f + luma * .65f;
            float lift = curve - luma;
            text.append(unit(red + lift * .5f + .08f * (1f - luma))).append(' ')
                    .append(unit(green + lift * .5f + .02f * (1f - luma))).append(' ')
                    .append(unit(blue + lift * .5f - .06f * luma)).append('\n');
        }
        return CubeLut.parse(text.toString());
    }

    private static float unit(float value) { return Math.max(0f, Math.min(1f, value)); }
}
