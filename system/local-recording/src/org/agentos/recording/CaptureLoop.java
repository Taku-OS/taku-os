// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import java.io.IOException;
import java.util.Arrays;

/** One writer, one AudioRecord for the entire consent. Never reopen it on a call transition. */
final class CaptureLoop {
    static final int TIMEOUT = 2000;
    enum Input { READY, MISSING, STOP }
    interface Source {
        Input check();
        int read(byte[] pcm);
        long elapsed();
        void waitForData();
        void publish(boolean missing);
    }

    private final Run run;
    private final Clips store;
    private final Source source;
    private final byte[] pcm = new byte[Clips.SEGMENT];
    private int count;
    private long start;
    private String lastClip;
    private long leadingGap;
    private boolean emptyGap;

    boolean emptyGap() { return emptyGap; }
    private volatile long lastSignal;
    private volatile int epoch;

    CaptureLoop(Run run, Clips store, Source source) {
        this.run = run;
        this.store = store;
        this.source = source;
        lastSignal = source.elapsed();
    }

    // Called independently of read(). Invalidate any in-flight block, even if the route
    // changes back before read returns. Only the writer can report recovery.
    synchronized void invalidate() {
        epoch++;
        if (run.state() == Run.State.RECORDING) source.publish(true);
    }

    synchronized void watchdog() {
        if (run.state() == Run.State.RECORDING && source.elapsed() - lastSignal >= TIMEOUT) invalidate();
    }

    private void flush() throws IOException {
        if (count > 0) {
            int verified = count;
            count = 0; // never retry a failed publication from the cleanup path
            lastClip = store.append(pcm, verified, start, leadingGap);
            leadingGap = 0;
        }
    }

    private void append(byte[] block, int n) throws IOException {
        int offset = 0;
        while (offset < n) {
            if (count == 0) start = System.currentTimeMillis();
            int size = Math.min(n - offset, pcm.length - count);
            System.arraycopy(block, offset, pcm, count, size);
            count += size;
            offset += size;
            if (count == pcm.length) flush();
        }
    }

    void collect() throws IOException {
        byte[] block = new byte[3200];
        byte[] candidate = new byte[block.length];
        byte[] zeros = new byte[Clips.RATE * 2 * TIMEOUT / 1000];
        int held = 0, silent = 0, observed = 0;
        boolean draining = false;
        long gap = -1;
        try {
            while (run.active()) {
                Input before = source.check();
                if (before == Input.STOP) break;
                if (before == Input.MISSING && run.state() == Run.State.RECORDING) invalidate();
                watchdog();
                int version = epoch;
                if (version != observed) {
                    observed = version;
                    held = silent = 0;
                    draining = true;
                    if (gap < 0) {
                        gap = lastSignal;
                        flush();
                    }
                }
                int n = source.read(block);
                if (!run.active()) break;
                Input after = source.check();
                if (n < 0 || after == Input.STOP) break;
                watchdog();
                if (before == Input.MISSING || after == Input.MISSING || version != epoch) {
                    if (version == epoch) invalidate();
                    if (n == 0) source.waitForData();
                    continue;
                }
                if (n == 0) {
                    draining = false;
                    source.waitForData();
                    continue;
                }
                if (draining) continue; // discard queued input up to the first empty nonblocking read
                boolean signal = false;
                for (int i = 0; i < n; i++) if (block[i] != 0) { signal = true; break; }
                if (!signal) {
                    held = 0;
                    if (gap < 0 && (silent += n) >= zeros.length) invalidate();
                    continue;
                }
                if (gap >= 0 && held == 0) {
                    System.arraycopy(block, 0, candidate, 0, n);
                    held = n;
                    continue;
                }
                synchronized (this) {
                    if (!run.active() || epoch != version) continue;
                    lastSignal = source.elapsed();
                    if (gap >= 0) source.publish(false);
                }
                if (gap >= 0) {
                    long lost = Math.max(1, lastSignal - gap);
                    if (lastClip == null) leadingGap = lost;
                    else store.gapAfter(lastClip, lost);
                    gap = -1;
                    append(candidate, held);
                    held = 0;
                }
                if (silent > 0) append(zeros, silent);
                silent = 0;
                append(block, n);
            }
        } finally {
            if (run.active()) run.end(Run.End.GAP);
            try {
                // Only pcm has passed both checks. Never append block, candidate or
                // unresolved silence when stop, privacy or a read failure wins the race.
                flush();
                if (gap < 0 && (observed != epoch || silent > 0)) gap = lastSignal;
                emptyGap = gap >= 0 && lastClip == null;
                if (gap >= 0) store.gapAfter(lastClip, Math.max(1, source.elapsed() - gap));
            } finally {
                Arrays.fill(candidate, (byte) 0);
                Arrays.fill(block, (byte) 0);
                Arrays.fill(pcm, (byte) 0);
            }
        }
    }
}
