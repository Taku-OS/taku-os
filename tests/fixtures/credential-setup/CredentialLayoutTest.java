// SPDX-License-Identifier: Apache-2.0
package com.android.settings.password;

/**
 * Layout rule of the setup credential pages at every font scale, window height and inset:
 * nothing overlaps, no control shrinks below its minimum, the page scrolls instead.
 */
public class CredentialLayoutTest {
    static final float DENSITY = 2.625f;

    static int px(double dp) {
        return (int) Math.round(dp * DENSITY);
    }

    // Worst case: linear font scaling (Android 14+ scales large text less than this).
    static int lines(int chars, double sp, double scale, int widthDp) {
        double perLine = Math.max(1, Math.floor((widthDp - 48) / (0.55 * sp * scale)));
        return (int) Math.ceil(chars / perLine);
    }

    static int text(int chars, double sp, double lineDp, double scale, int widthDp) {
        return px(lines(chars, sp, scale, widthDp) * Math.max(lineDp, sp * scale * 1.25));
    }

    /** The PIN pad's minimum: dots, policy text, four rows of keys of at least 56 dp. */
    static int pinPad(double scale, int widthDp) {
        int key = Math.max(px(56), px(24 * scale * 1.2) + px(16));
        int rules = Math.max(px(36), text(40, 14, 20, scale, widthDp));
        return px(52) + rules + 4 * key + 3 * px(12);
    }

    static void check(int viewportDp, int widthDp, double scale, boolean pattern, boolean ime,
            boolean action) {
        int viewport = px(viewportDp);
        int visible = ime ? viewport - px(300) : viewport;
        int title = text(22, 32, 38, scale, widthDp);
        int hint = text(52, 16, 24, scale, widthDp);
        int body = pattern ? px(Math.min(240, widthDp - 32)) : pinPad(scale, widthDp);
        int button = action ? Math.max(px(48), px(16 * scale * 1.25) + px(24)) : 0;
        TakuCredentialLayout at = new TakuCredentialLayout(DENSITY).solve(viewport, visible,
                px(24), px(24), ime, title, hint, body, button);
        String where = viewportDp + "dp x" + scale + (pattern ? " pattern" : " pin")
                + (ime ? " ime" : "") + (action ? " action" : "");
        assert at.top >= px(24) : where;
        assert at.titleY >= at.top + px(44) : where;
        assert at.titleY + title <= at.hintY : where;
        assert at.hintY + hint <= at.bodyY : where;
        assert at.bodyHeight >= body : where + " body " + at.bodyHeight + " < " + body;
        assert at.height >= viewport : where;
        int end = at.bodyY + at.bodyHeight;
        if (action) {
            assert end + px(8) <= at.actionY : where;
            assert at.actionY + button <= at.height - (viewport - visible) - px(12) : where;
        } else {
            assert end <= at.height : where;
        }
        // Flowing never moves the body above the header, and only flowing grows the page.
        assert at.scrolls || at.height == viewport : where;
        if (!at.scrolls && action) {
            // Everything stays above the keyboard and the navigation bar without scrolling.
            assert at.actionY + button <= visible - px(12) : where;
        }
    }

    public static void main(String[] args) {
        for (int viewport : new int[] {480, 560, 640, 700, 732, 800, 915, 1000}) {
            for (int width : new int[] {300, 320, 360, 412}) {
                for (double scale : new double[] {0.85, 1.0, 1.15, 1.3, 1.5, 1.8, 2.0}) {
                    for (boolean pattern : new boolean[] {false, true}) {
                        check(viewport, width, scale, pattern, false, true);
                        check(viewport, width, scale, pattern, false, false);
                        check(viewport, width, scale, pattern, true, true);
                    }
                }
            }
        }
        // Figma 10.x on a Pixel 9 portrait window at the default font: unchanged positions.
        TakuCredentialLayout figma = new TakuCredentialLayout(DENSITY).solve(px(915), px(915),
                px(24), px(24), false, px(38), px(48), pinPad(1.0, 412), px(48));
        assert !figma.scrolls;
        assert figma.top == px(60) && figma.titleY == px(150) && figma.bodyY == px(288);
        assert figma.actionY == px(915 - 46 - 48);
        assert figma.height == px(915);
        // Short screens (below the former 700 dp fallback) scroll instead.
        TakuCredentialLayout small = new TakuCredentialLayout(DENSITY).solve(px(600), px(600),
                px(24), px(24), false, px(76), px(72), pinPad(1.3, 360), px(48));
        assert small.scrolls && small.height > px(600);
        // Keys: never below a 56 dp touch target, never above the 72 dp reference.
        assert TakuCredentialLayout.keyHeight(px(20), px(72), px(56)) == px(56);
        assert TakuCredentialLayout.keyHeight(px(100), px(72), px(56)) == px(72);
        assert TakuCredentialLayout.keyHeight(px(64), px(72), px(56)) == px(64);
    }
}
