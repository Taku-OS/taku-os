// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.Locale;
import org.json.JSONObject;

/** Human-readable view of the exact diagnostic object exposed to the Agent. */
final class VideoDiagnosticSummary {
    static String text(JSONObject diagnostic) {
        JSONObject rtc = diagnostic.optJSONObject("rtc");
        if (rtc == null) return "No measured video yet.";
        boolean xmax = "xmax".equals(diagnostic.opt("provider"));
        double interval = metric(rtc, "videoBitrateIntervalMs");
        double decoderFps = metric(rtc, "agoraDecoderFps");
        return "Camera input: " + size(rtc, "inputWidth", "inputHeight")
                + (xmax && !rtc.has("sentVideoWidth") ? "" : "\nEncoded upload: " + size(rtc, "sentVideoWidth", "sentVideoHeight"))
                + "\nDecoded return: " + size(rtc, "remoteDecodedWidth", "remoteDecodedHeight")
                + (xmax && !rtc.has("outputWidth") ? "" : "\nLocal return image: " + size(rtc, "outputWidth", "outputHeight"))
                + "\nUpload bitrate: " + rate(rtc, "sentVideoBitrateBps", "agoraSentBitrateKbps")
                + "\nReturn bitrate: " + rate(rtc, "receivedVideoBitrateBps", "agoraReceivedBitrateKbps")
                + fps("Upload frame rate", metric(rtc, "agoraSentFps"))
                + fps("Decoder frame rate", decoderFps)
                + (interval > 0 ? String.format(Locale.ROOT, "\nMeasured interval: %.1f seconds", interval / 1000d) : "")
                // The preview uses the frame observer, so Agora renderer FPS cannot measure screen refreshes.
                + (Double.isFinite(decoderFps) ? "\nOn-screen frame rate may differ from decoder output."
                        : "\nThese are the latest measured values. Cloud output and network quality can vary.");
    }

    private static String size(JSONObject value, String width, String height) {
        return value.optInt(width) > 0 && value.optInt(height) > 0
                ? value.optInt(width) + " × " + value.optInt(height) : "Not measured";
    }

    private static double metric(JSONObject value, String key) {
        if (!(value.opt(key) instanceof Number number)) return Double.NaN;
        double sample = number.doubleValue();
        return Double.isFinite(sample) && sample >= 0 ? sample : Double.NaN;
    }

    private static String rate(JSONObject value, String bpsKey, String kbpsKey) {
        double bps = metric(value, bpsKey);
        double kbps = Double.isFinite(bps) ? bps / 1000d : metric(value, kbpsKey);
        return Double.isFinite(kbps) ? String.format(Locale.ROOT, "%.0f kbit/s", kbps) : "Not measured";
    }

    private static String fps(String label, double fps) {
        return Double.isFinite(fps) ? String.format(Locale.ROOT, "\n%s: %.0f fps", label, fps) : "";
    }
}
