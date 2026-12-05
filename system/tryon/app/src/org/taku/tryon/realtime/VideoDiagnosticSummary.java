// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.Locale;
import org.json.JSONObject;

/** Human-readable view of the exact diagnostic object exposed to the Agent. */
final class VideoDiagnosticSummary {
    static String text(JSONObject diagnostic) {
        JSONObject rtc = diagnostic.optJSONObject("rtc");
        if (rtc == null) return "No measured video yet.";
        return "Camera input: " + size(rtc, "inputWidth", "inputHeight")
                + "\nEncoded upload: " + size(rtc, "sentVideoWidth", "sentVideoHeight")
                + "\nDecoded return: " + size(rtc, "remoteDecodedWidth", "remoteDecodedHeight")
                + "\nLocal return image: " + size(rtc, "outputWidth", "outputHeight")
                + "\nUpload bitrate: " + rate(rtc, "sentVideoBitrateBps")
                + "\nReturn bitrate: " + rate(rtc, "receivedVideoBitrateBps")
                + (rtc.has("videoBitrateIntervalMs") ? String.format(Locale.ROOT,
                    "\nMeasured interval: %.1f seconds", rtc.optDouble("videoBitrateIntervalMs") / 1000d) : "")
                + "\nThese are the latest measured values; cloud output and network quality can vary.";
    }
    private static String size(JSONObject value, String width, String height) {
        return value.optInt(width) > 0 && value.optInt(height) > 0
                ? value.optInt(width) + " × " + value.optInt(height) : "Not measured";
    }
    private static String rate(JSONObject value, String key) {
        return value.has(key) && Double.isFinite(value.optDouble(key))
                ? String.format(Locale.ROOT, "%.0f kbit/s", value.optDouble(key) / 1000d) : "Not measured";
    }
}
