// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import com.android.systemui.taku.island.IslandPayload;

public final class ScreenOutfitStatusTest {
    private static void check(boolean value) { if (!value) throw new AssertionError(); }

    public static void main(String[] args) throws Exception {
        for (String mode : new String[]{"closed", "compact", "preview", "fullscreen"})
            check(ScreenOutfitStatus.label(false, mode, 59) == null);
        check(ScreenOutfitStatus.label(true, "preview", 56) == null);
        check(ScreenOutfitStatus.label(true, "fullscreen", 36) == null);
        check("Live · 1:00".equals(ScreenOutfitStatus.label(true, "compact", 60)));
        check("Live · 0:03".equals(ScreenOutfitStatus.label(true, "compact", 3)));
        // Validate on both the Pixel compatibility signer and the system image.
        for (boolean platform : new boolean[]{false, true}) {
            var publisher = new IslandPayload.Publisher("org.taku.tryon", platform);
            String label = ScreenOutfitStatus.label(true, "compact", 36);
            var result = IslandPayload.parse(ScreenOutfitStatus.payload(label), publisher);
            if (!result.isValid()) throw new AssertionError(result.error);
            var card = result.payload.getJSONObject("expanded");
            var compact = result.payload.getJSONObject("compact");
            check("open".equals(result.payload.getString("tap")));
            check("eyes".equals(compact.getJSONObject("a").getString("pic")));
            check(!compact.getJSONObject("a").optBoolean("animate"));
            check(label.equals(compact.getJSONObject("b").getString("text")));
            check(card.getJSONArray("actions").length() == 2);
            check("stop".equals(card.getJSONArray("actions").getString(0)));
            check("restore".equals(card.getString("primaryAction")));
            for (String state : new String[]{"Waiting…", "Call look"}) {
                var call = IslandPayload.parse(ScreenOutfitStatus.payload(state, true), publisher);
                if (!call.isValid()) throw new AssertionError(call.error);
                var active = call.payload.getJSONObject("expanded");
                check(active.getJSONArray("actions").length() == 1);
                check("stop".equals(active.getJSONArray("actions").getString(0)));
                check(!active.has("tapAction") && "expand".equals(call.payload.getString("tap")));
            }
        }
        System.out.println("Screen outfit SystemUI v2 payloads validated for both signing configurations");
    }
}
