// SPDX-License-Identifier: Apache-2.0
package com.android.settings.password;

/**
 * Column arithmetic of the setup credential pages, in pixels. Pure, so host tests can cover
 * every font scale, display size and inset. One rule for every page: when the measured header,
 * the smallest usable body and the action fit, the Figma positions apply unchanged. Otherwise
 * the page grows past the window and scrolls; nothing is clipped, shrunk below its minimum or
 * replaced by the platform layout.
 */
final class TakuCredentialLayout {
    private final float mDensity;
    int top;
    int titleY;
    int hintY;
    int bodyY;
    int bodyHeight;
    int actionY;
    int height;
    boolean scrolls;

    TakuCredentialLayout(float density) {
        mDensity = density;
    }

    int dp(float n) {
        return Math.round(n * mDensity);
    }

    /**
     * @param viewport height of the page window
     * @param visible bottom of the area the keyboard does not cover
     * @param insetTop status bar or cutout inset
     * @param nav navigation bar inset
     * @param ime whether a keyboard covers the bottom of the window
     * @param title measured title height, wrapped at the current font scale
     * @param hint measured hint height
     * @param bodyMin smallest body height that keeps every control usable
     * @param action measured action height, 0 without an action
     */
    TakuCredentialLayout solve(int viewport, int visible, int insetTop, int nav, boolean ime,
            int title, int hint, int bodyMin, int action) {
        visible = Math.max(0, Math.min(viewport, visible));
        boolean compact = visible < dp(730);
        top = Math.max(dp(compact ? 32 : 60), insetTop + dp(4));
        titleY = top + dp(compact ? 52 : visible < dp(835) ? 62 : 90);
        hintY = titleY + title + dp(compact ? 6 : 12);
        int afterHint = hintY + hint + dp(compact ? 10 : 16);
        int actionGap = ime ? dp(12) : Math.max(dp(46), nav + dp(8));
        int bottomGap = action > 0 ? actionGap : Math.max(nav, dp(24));
        actionY = visible - actionGap - action;
        int end = action > 0 ? actionY : visible - bottomGap;
        bodyY = Math.max(afterHint, Math.min(dp(288), end - dp(compact ? 200 : 482)));
        bodyHeight = end - bodyY - dp(8);
        scrolls = bodyHeight < bodyMin;
        if (!scrolls) {
            height = viewport;
            return this;
        }
        // Flow: header, the body at its minimum, then the action. Keep the bottom inset and the
        // area under the keyboard reachable by scrolling.
        bodyY = afterHint;
        bodyHeight = bodyMin;
        int contentEnd = bodyY + bodyMin + dp(8);
        if (action > 0) {
            actionY = contentEnd;
            contentEnd = actionY + action;
        }
        height = Math.max(viewport, contentEnd + bottomGap + viewport - visible);
        return this;
    }

    /** PIN keys: 72 dp in the reference, never below a 56 dp touch target or the digit height. */
    static int keyHeight(int available, int preferred, int minimum) {
        return Math.max(minimum, Math.min(preferred, available));
    }
}
