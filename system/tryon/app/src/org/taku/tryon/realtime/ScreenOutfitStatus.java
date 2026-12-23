// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Try-On contributes an island only for a minimized live preview. Home owns preparation. */
final class ScreenOutfitStatus {
    private ScreenOutfitStatus() {}

    static String label(boolean resultShown, String presentation, long seconds) {
        if (!resultShown || !"compact".equals(presentation)) return null;
        return String.format(Locale.ROOT, "Live · %d:%02d", seconds / 60, seconds % 60);
    }

    static String payload(String label) {
        try {
            return new JSONObject().put("version", 2).put("timeoutS", 150)
                    .put("tap", "open")
                    .put("compact", new JSONObject()
                            .put("a", new JSONObject().put("type", "icon").put("pic", "eyes"))
                            .put("b", new JSONObject().put("type", "text").put("text", label)))
                    .put("expanded", new JSONObject().put("template", "basic").put("pic", "eyes")
                            .put("title", "Live try-on")
                            .put("body", "Your camera is on. Return to your floating preview or stop trying on.")
                            .put("actions", new JSONArray().put("stop").put("restore"))
                            .put("primaryAction", "restore").put("tapAction", "restore"))
                    .toString();
        } catch (JSONException invalid) {
            throw new IllegalStateException(invalid);
        }
    }
}
