// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.LinkedHashMap;
import java.util.Map;

public final class VideoGeometryTest {
    private static int checks;
    public static void main(String[] args) throws Exception {
        Map<String, Number> stats = new LinkedHashMap<>();
        CallTryOnRtcDiagnostics.collectVideoGeometry(stats, "outbound-rtp", video(720, 960, 14.5));
        CallTryOnRtcDiagnostics.collectVideoGeometry(stats, "inbound-rtp", video(704, 1280, 12d));
        CallTryOnRtcDiagnostics d = complete(stats);
        check(number(d, "sentVideoWidth") == 720 && number(d, "sentVideoHeight") == 960, "actual encoded axes");
        check(number(d, "receivedVideoWidth") == 704 && number(d, "receivedVideoHeight") == 1280, "actual remote axes");
        check(number(d, "sentVideoFramesPerSecond") == 14.5, "fractional sender fps");
        org.json.JSONObject stored = CallTryOnDiagnosticStore.sanitize(
                new org.json.JSONObject().put("rtc", d.snapshot())).getJSONObject("rtc");
        check(stored.getInt("sentVideoWidth") == 720 && stored.getInt("receivedVideoHeight") == 1280,
                "real geometry survives the persistent/API whitelist");
        CallTryOnRtcDiagnostics.collectVideoGeometry(stats, "outbound-rtp", video(360, 480, 15d));
        d = complete(stats);
        check(!d.snapshot().containsKey("sentVideoWidth") && !d.snapshot().containsKey("sentVideoHeight")
                && !d.snapshot().containsKey("sentVideoFramesPerSecond"), "multiple encodings have no invented shared geometry");
        check(number(d, "receivedVideoWidth") == 704, "ambiguity is per direction");
        stats.clear();
        CallTryOnRtcDiagnostics.collectVideoGeometry(stats, "outbound-rtp", Map.of("kind", "audio", "frameWidth", 720, "frameHeight", 960));
        CallTryOnRtcDiagnostics.collectVideoGeometry(stats, "remote-inbound-rtp", video(720, 960, 15d));
        check(stats.isEmpty(), "audio and report-only remote feedback cannot claim geometry");
        CallTryOnRtcDiagnostics.collectVideoGeometry(stats, "outbound-rtp", video(0, 960, 15d));
        check(stats.isEmpty(), "incomplete geometry is unknown");
        CallTryOnRtcDiagnostics.collectVideoGeometry(stats, "outbound-rtp", video(720, 960, Double.NaN));
        d = complete(stats);
        check(!d.snapshot().containsKey("sentVideoFramesPerSecond"), "invalid fps is omitted");
        check(d.beginStats(3000), "second sample admitted"); d.completeStats(Map.of());
        check(!d.snapshot().containsKey("sentVideoWidth"), "missing sample cannot retain stale geometry");
        System.out.println("VideoGeometryTest: " + checks + " geometry/fps/missing/multistream checks passed");
    }
    private static Map<String, Object> video(int width, int height, double fps) {
        return Map.of("kind", "video", "frameWidth", width, "frameHeight", height, "framesPerSecond", fps);
    }
    private static CallTryOnRtcDiagnostics complete(Map<String, Number> stats) {
        CallTryOnRtcDiagnostics d = new CallTryOnRtcDiagnostics(); d.beginStats(0); d.completeStats(stats); return d;
    }
    private static double number(CallTryOnRtcDiagnostics d, String key) {return ((Number)d.snapshot().get(key)).doubleValue();}
    private static void check(boolean ok, String message) {checks++; if (!ok) throw new AssertionError(message);}
}
