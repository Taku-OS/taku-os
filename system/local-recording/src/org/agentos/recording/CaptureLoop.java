// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import java.io.IOException;
import java.util.Arrays;
import java.util.function.BooleanSupplier;

final class CaptureLoop {
    interface Source {
        int read(byte[] pcm, int offset, int length);
    }

    static void collect(Run run, Clips store, BooleanSupplier safe, Source input) throws IOException {
        byte[] pcm = new byte[Clips.SEGMENT];
        int count = 0;
        long start = System.currentTimeMillis();
        try {
            while (run.active()) {
                int offset = count;
                int n = Gate.read(safe, () -> input.read(pcm, offset, Math.min(3200, pcm.length - offset)));
                if (n <= 0) {
                    if (run.active()) run.end(Run.End.GAP);
                    break;
                }
                count += n;
                if (count == pcm.length) {
                    store.append(pcm, count, start);
                    count = 0;
                    start = System.currentTimeMillis();
                }
            }
            // Preserve only previously checked blocks on an explicit pause/stop.
            if (!run.interrupted() && count > 0) store.append(pcm, count, start);
        } finally {
            Arrays.fill(pcm, (byte) 0);
        }
    }
}
