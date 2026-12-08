// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.Map;

public final class VideoRateMeterTest {
    private static int checks;
    public static void main(String[] args) {
        VideoRateMeter meter = new VideoRateMeter();
        check(meter.sample(1_000_000, bytes("private-uplink", 1000), bytes("private-downlink", 2000)).isEmpty(), "first report is a baseline");
        Map<String, Number> sample = meter.sample(3_000_000, bytes("private-uplink", 251000), bytes("private-downlink", 502000));
        check(sample.get("sentVideoBitrateBps").doubleValue() == 1_000_000, "uplink uses the two-second delta");
        check(sample.get("receivedVideoBitrateBps").doubleValue() == 2_000_000, "downlink uses the two-second delta");
        check(sample.get("videoBitrateIntervalMs").doubleValue() == 2000, "reported interval is measured");
        check(!sample.toString().contains("private-"), "report identifiers cannot escape");
        sample = meter.sample(5_000_000, bytes("replacement", 501000), bytes("private-downlink", 1));
        check(sample.isEmpty(), "stream replacement and counter reset both remain unknown");
        sample = meter.sample(7_000_000, bytes("replacement", 751000), Map.of());
        check(sample.containsKey("sentVideoBitrateBps") && !sample.containsKey("receivedVideoBitrateBps"), "missing direction is unknown");
        sample = meter.sample(6_000_000, bytes("replacement", 801000), Map.of());
        check(sample.isEmpty(), "backwards timestamp cannot produce a rate");
        sample = meter.sample(30_000_000, bytes("replacement", 901000), Map.of());
        check(sample.isEmpty(), "stale report cannot masquerade as current bitrate");
        sample = meter.sample(30_010_000, bytes("replacement", 902000), Map.of());
        check(sample.isEmpty(), "very short interval is not comparable");
        check(meter.sample(-1, Map.of(), Map.of()).isEmpty(), "invalid timestamp clears the baseline");
        check(meter.sample(32_000_000, bytes("replacement", 1), Map.of()).isEmpty(), "reset baseline needs another observation");
        sample = meter.sample(34_000_000, bytes("replacement", 1), Map.of());
        check(sample.get("sentVideoBitrateBps").doubleValue() == 0, "observed zero traffic differs from missing data");
        System.out.println("VideoRateMeterTest: " + checks + " interval/reset/missing/privacy assertions passed");
    }
    private static Map<String, Long> bytes(String id, long value) { return Map.of(id, value); }
    private static void check(boolean condition, String message) { checks++; if (!condition) throw new AssertionError(message); }
}
