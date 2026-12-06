// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;
import org.json.JSONObject;
public final class VideoDiagnosticSummaryTest {
    public static void main(String[] args) throws Exception {
        if (!VideoDiagnosticSummary.text(new JSONObject()).equals("No measured video yet.")) throw new AssertionError("missing RTC");
        JSONObject rtc = new JSONObject().put("inputWidth", 480).put("inputHeight", 640)
                .put("remoteDecodedWidth", 704).put("remoteDecodedHeight", 1280)
                .put("sentVideoBitrateBps", 0).put("receivedVideoBitrateBps", 750000).put("videoBitrateIntervalMs", 2000);
        String text = VideoDiagnosticSummary.text(new JSONObject().put("rtc", rtc).put("ignoredSecret", "must-not-display"));
        if (!text.contains("Camera input: 480 × 640") || !text.contains("Encoded upload: Not measured")) throw new AssertionError("source is not an encoded-resolution substitute");
        if (!text.contains("Decoded return: 704 × 1280") || !text.contains("Return bitrate: 750 kbit/s")) throw new AssertionError("source of truth");
        if (!text.contains("Upload bitrate: 0 kbit/s") || !text.contains("Measured interval: 2.0 seconds")) throw new AssertionError("real zero vs unknown");
        if (text.contains("must-not-display")) throw new AssertionError("non-metric data");
        System.out.println("VideoDiagnosticSummaryTest: 5 GUI/Agent source-of-truth checks passed");
    }
}
