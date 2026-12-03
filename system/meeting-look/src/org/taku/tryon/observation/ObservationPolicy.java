// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.observation;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/** Pure monotonic-time admission policy. Invalidating context never pretends an HTTP call ended. */
public final class ObservationPolicy {
    public static final long LATE_MS = 750, WINDOW_MS = 900_000, COOLDOWN_MS = 60_000;
    public static final int MAX_BATCHES = 12;
    private static final long[] SAMPLE_MS = {6000, 8000, 10000};
    private final ArrayDeque<Long> batches = new ArrayDeque<>();
    private final Map<String, Long> attempted = new HashMap<>(), offered = new HashMap<>();
    private String contentKey, dedupKey;
    private long generation, enteredAt, analysisGeneration = -1, lastOfferAt = Long.MIN_VALUE;
    private long analysisStartedGeneration = -1, offeredGeneration = -1;
    private int reserved, completed;
    private boolean aborted, analysisBusy;

    public static final class Sample {
        public final long generation;
        public final int index;
        public final String contentKey;
        private Sample(long generation, int index, String key) { this.generation = generation; this.index = index; contentKey = key; }
    }

    public synchronized long observe(String key, long nowMs) {
        return observe(key, key, nowMs);
    }
    public synchronized long observe(String key, String stableKey, long nowMs) {
        if (key == null || key.isBlank() || stableKey == null || stableKey.isBlank()) { invalidate(); return generation; }
        if (key.equals(contentKey) && stableKey.equals(dedupKey)) return generation;
        generation++; contentKey = key; dedupKey = stableKey; enteredAt = nowMs; reserved = completed = 0; aborted = false;
        prune(nowMs);
        if (attempted.containsKey(stableKey)) aborted = true;
        return generation;
    }
    public synchronized void invalidate() {
        generation++; contentKey = dedupKey = null; reserved = completed = 0; aborted = true;
    }
    public synchronized Sample nextSample(long nowMs) {
        prune(nowMs);
        if (contentKey == null || aborted || reserved >= 3) return null;
        long due = enteredAt + SAMPLE_MS[reserved];
        if (nowMs > due + LATE_MS) { aborted = true; return null; }
        if (nowMs < due || analysisBusy) return null;
        if (reserved != completed) { aborted = true; return null; }
        if (reserved == 0) {
            if (attempted.containsKey(dedupKey) || batches.size() >= MAX_BATCHES) { aborted = true; return null; }
            batches.addLast(nowMs); attempted.put(dedupKey, nowMs);
        }
        return new Sample(generation, reserved++, contentKey);
    }
    public synchronized boolean recordFrame(Sample sample, long nowMs) {
        if (sample == null || !isCurrent(sample.generation, sample.contentKey) || aborted
                || sample.index != completed || reserved != completed + 1) return false;
        // A slow prior capture must not be inserted after the next scheduled frame's window.
        long deadline = enteredAt + (sample.index < 2 ? SAMPLE_MS[sample.index + 1] : 12000);
        if (nowMs >= deadline) { aborted = true; return false; }
        completed++; return true;
    }
    public synchronized boolean beginAnalysis(long epoch) {
        if (epoch != generation || contentKey == null || aborted || completed != 3 || analysisBusy) return false;
        analysisBusy = true; analysisGeneration = analysisStartedGeneration = epoch; aborted = true; return true;
    }
    /** Call exactly from the actual worker's finally; cancellation alone cannot release this lock. */
    public synchronized void finishAnalysis(long epoch) {
        if (analysisBusy && analysisGeneration == epoch) { analysisBusy = false; analysisGeneration = -1; }
    }
    public synchronized boolean reserveOffer(long epoch, String itemKey, long nowMs) {
        prune(nowMs);
        if (epoch != generation || epoch != analysisStartedGeneration || epoch == offeredGeneration
                || contentKey == null || itemKey == null || itemKey.isBlank()
                || offered.containsKey(itemKey) || lastOfferAt != Long.MIN_VALUE && nowMs - lastOfferAt < COOLDOWN_MS) return false;
        offered.put(itemKey, nowMs); lastOfferAt = nowMs; offeredGeneration = epoch; return true;
    }
    public synchronized void dismiss(String itemKey, long nowMs) {
        if (itemKey != null && !itemKey.isBlank()) offered.put(itemKey, nowMs);
        lastOfferAt = nowMs; prune(nowMs);
    }
    public synchronized boolean isCurrent(long epoch, String key) {
        return contentKey != null && epoch == generation && contentKey.equals(key);
    }
    public synchronized boolean analysisInFlight() { return analysisBusy; }
    public synchronized boolean batchAborted() { return aborted; }
    public synchronized int batchesUsed(long nowMs) { prune(nowMs); return batches.size(); }
    private void prune(long nowMs) {
        while (!batches.isEmpty() && nowMs - batches.peekFirst() >= WINDOW_MS) batches.removeFirst();
        expire(attempted, nowMs); expire(offered, nowMs);
    }
    private static void expire(Map<String, Long> entries, long nowMs) {
        Iterator<Map.Entry<String, Long>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) if (nowMs - iterator.next().getValue() >= WINDOW_MS) iterator.remove();
    }
}
