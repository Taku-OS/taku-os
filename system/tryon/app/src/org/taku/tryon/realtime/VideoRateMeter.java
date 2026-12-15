// SPDX-License-Identifier: Apache-2.0
package org.taku.tryon.realtime;

import java.util.LinkedHashMap;
import java.util.Map;

/** Rates between actual RTP reports; report identifiers remain private to this instance. */
final class VideoRateMeter {
    private static final long MAX = 9_007_199_254_740_991L;
    private long previousUs = -1;
    private Map<String, Long> previousSent = Map.of(), previousReceived = Map.of();

    synchronized Map<String, Number> sample(long timestampUs, Map<String, Long> sent, Map<String, Long> received) {
        Map<String, Number> result = new LinkedHashMap<>();
        if (timestampUs < 0 || timestampUs > MAX || !valid(sent) || !valid(received)) {
            previousUs = -1; previousSent = previousReceived = Map.of(); return result;
        }
        long interval = timestampUs - previousUs;
        if (previousUs >= 0 && interval >= 500_000 && interval <= 10_000_000) {
            rate(result, "sentVideoBitrateBps", sent, previousSent, interval);
            rate(result, "receivedVideoBitrateBps", received, previousReceived, interval);
            if (!result.isEmpty()) result.put("videoBitrateIntervalMs", interval / 1000d);
        }
        previousUs = timestampUs;
        previousSent = Map.copyOf(sent); previousReceived = Map.copyOf(received);
        return result;
    }
    private static boolean valid(Map<String, Long> values) {
        if (values == null || values.size() > 256) return false;
        for (Map.Entry<String, Long> item : values.entrySet())
            if (item.getKey() == null || item.getKey().length() > 4096 || item.getValue() == null
                    || item.getValue() < 0 || item.getValue() > MAX) return false;
        return true;
    }
    private static void rate(Map<String, Number> result, String key, Map<String, Long> current,
                             Map<String, Long> previous, long interval) {
        // A new/removed stream or reset counter needs a fresh baseline, never a guessed rate.
        if (current.isEmpty() || !current.keySet().equals(previous.keySet())) return;
        long delta = 0;
        for (String id : current.keySet()) {
            long difference = current.get(id) - previous.get(id);
            if (difference < 0 || delta > MAX - difference) return;
            delta += difference;
        }
        double bps = delta * 8_000_000d / interval;
        if (Double.isFinite(bps) && bps <= MAX) result.put(key, bps);
    }
}
