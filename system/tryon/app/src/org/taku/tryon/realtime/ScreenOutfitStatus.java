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

    static String payload(String label) { return payload(label, false); }

    static String payload(String label, boolean call) {
        try {
            JSONObject expanded = new JSONObject().put("template", "basic").put("pic", "eyes");
            if (call) {
                expanded.put("title", "Call outfit")
                        .put("body", "Call look".equals(label) ? "Stop to restore your original camera."
                                : "Waiting for your call camera. Turn on video in your call to continue.")
                        .put("actions", new JSONArray().put("stop"));
            } else {
                expanded.put("title", label.startsWith("Private") ? "Private preview" : "Live try-on")
                        .put("body", "Your camera is on. Return to your floating preview or stop trying on.")
                        .put("actions", new JSONArray().put("stop").put("restore"))
                        .put("primaryAction", "restore").put("tapAction", "restore");
            }
            return new JSONObject().put("version", 2).put("timeoutS", 150)
                    .put("tap", call ? "expand" : "open")
                    .put("compact", new JSONObject()
                            .put("a", new JSONObject().put("type", "icon").put("pic", "eyes"))
                            .put("b", new JSONObject().put("type", "text").put("text", label)))
                    .put("expanded", expanded)
                    .toString();
        } catch (JSONException invalid) {
            throw new IllegalStateException(invalid);
        }
    }
}
