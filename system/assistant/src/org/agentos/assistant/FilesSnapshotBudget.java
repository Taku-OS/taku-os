package org.agentos.assistant;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/** Accounts for copies in progress and descriptors retained by callers after openFile returns. */
final class FilesSnapshotBudget {
    private static final int MAX_HANDLES = 8, MAX_UID_HANDLES = 4;
    private static final long MAX_BYTES = 128L * 1024 * 1024, MAX_UID_BYTES = 64L * 1024 * 1024;

    private static final class Usage {
        int handles;
        long bytes;
    }

    private final Usage total = new Usage();
    private final Map<Integer, Usage> users = new HashMap<>();

    @FunctionalInterface interface Open<T> { T open(Runnable onClose) throws IOException; }

    <T> T open(int uid, long bytes, Open<T> opener) throws IOException {
        Runnable release = reserve(uid, bytes);
        boolean handedOff = false;
        try {
            T result = opener.open(release);
            handedOff = true;
            return result;
        } finally {
            // Opening, copying or cancellation can fail before ownership reaches the caller.
            if (!handedOff) release.run();
        }
    }

    private synchronized Runnable reserve(int uid, long bytes) throws FileNotFoundException {
        if (bytes <= 0 || bytes > FilesLogic.MAX_READ_BYTES) throw new FileNotFoundException("FILE_SIZE_LIMIT");
        if (total.handles >= MAX_HANDLES || total.bytes + bytes > MAX_BYTES) throw new FileNotFoundException("FILE_READ_BUSY");
        Usage user = users.computeIfAbsent(uid, ignored -> new Usage());
        if (user.handles >= MAX_UID_HANDLES || user.bytes + bytes > MAX_UID_BYTES) throw new FileNotFoundException("FILE_READ_BUSY");
        user.handles++; user.bytes += bytes;
        total.handles++; total.bytes += bytes;
        return new Runnable() {
            boolean released;
            @Override public void run() {
                synchronized (FilesSnapshotBudget.this) {
                    // A failed handoff can also post an asynchronous descriptor-close notification.
                    if (released) return;
                    released = true;
                    total.handles--; total.bytes -= bytes;
                    user.bytes -= bytes;
                    if (--user.handles == 0) users.remove(uid);
                }
            }
        };
    }
}
