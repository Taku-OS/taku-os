// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;

/** Shared visual tokens for the mobile realtime editor and its local camera. */
public final class RealtimeEffectStyle {
    public static final int WALL = Color.rgb(240, 240, 242);
    public static final int INK = Color.rgb(23, 24, 23);
    public static final int MUTED = Color.rgb(119, 122, 119);
    public static final int LINE = Color.argb(12, 0, 0, 0);
    public static final int SAGE = Color.rgb(196, 223, 203);
    public static final int PEACH = Color.rgb(243, 206, 185);
    public static final int SAND = Color.rgb(236, 229, 207);
    public static final int MIST = Color.rgb(197, 220, 239);
    private static Typeface body, display;

    private RealtimeEffectStyle() { }

    public static synchronized Typeface body(Context context) {
        if (body == null) body = load(context, "fonts/hanken-grotesk.ttf");
        return body;
    }

    public static synchronized Typeface display(Context context) {
        if (display == null) display = load(context, "fonts/space-grotesk.ttf");
        return display;
    }

    private static Typeface load(Context context, String asset) {
        try { return Typeface.createFromAsset(context.getAssets(), asset); }
        catch (RuntimeException missing) { return Typeface.create("sans-serif", Typeface.NORMAL); }
    }
}
