// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import java.io.IOException;

/**
 * Moves one lease's frames from its queue to its pipe. The lease owns this writer: cancelling it (lease
 * closed, expired, revoked) stops further writes within one slice and closes the pipe, even when the
 * reader holds the pipe without reading. Whether the reader is alive is judged by the pipe, not by the
 * camera: a reader waiting for frames that are not coming (a consumer stalled the camera, the session
 * is being rebuilt) stays alive, a reader that stopped draining a full pipe does not.
 */
public final class StreamWriter implements Runnable {
    /** Longest a single wait (for a frame or for pipe space) lasts before liveness is checked again. */
    public static final long SLICE_MS = 100;

    /** The lease side of a writer. */
    public interface Owner {
        /** The lease still exists and is not revoked. */
        boolean alive();

        /** The reader is keeping up (took bytes, or is idle with nothing to take). Renews the lease. */
        void healthy();

        /** The writer stopped on its own (reader gone, I/O error); the owner should end the lease. */
        void ended(String reason);
    }

    private final FrameRing ring;
    private final FrameSink sink;
    private final Owner owner;
    private volatile boolean cancelled;
    private volatile boolean finished;

    public StreamWriter(FrameRing ring, FrameSink sink, Owner owner) {
        this.ring = ring;
        this.sink = sink;
        this.owner = owner;
    }

    /** No byte is written after this returns; the pipe closes within one slice. */
    public void cancel() {
        cancelled = true;
        ring.close();
    }

    public boolean finished() {
        return finished;
    }

    @Override public void run() {
        String ended = null;
        try {
            while (running()) {
                if (sink.readerGone()) { ended = "reader closed"; break; }
                FrameRing.Frame frame = ring.poll(SLICE_MS);
                if (!running()) break;
                if (frame == null) {
                    owner.healthy();
                    continue;
                }
                byte[] record = FrameRing.encode(frame);
                int offset = 0;
                while (offset < record.length && running()) {
                    int written = sink.write(record, offset, record.length - offset, SLICE_MS);
                    if (written < 0) { ended = "reader closed"; break; }
                    if (written > 0) owner.healthy();
                    offset += written;
                }
                if (ended != null) break;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            ended = "interrupted";
        } catch (IOException error) {
            ended = "pipe error: " + error.getMessage();
        } finally {
            sink.close();
            finished = true;
        }
        if (ended != null && !cancelled) owner.ended(ended);
    }

    private boolean running() {
        return !cancelled && owner.alive();
    }

    /** One record (a snapshot): written within [deadlineMs] or abandoned; the pipe is closed either way. */
    public static boolean writeOnce(FrameSink sink, byte[] record, long deadlineMs) {
        long end = System.nanoTime() + deadlineMs * 1_000_000L;
        int offset = 0;
        try {
            while (offset < record.length && System.nanoTime() < end) {
                int written = sink.write(record, offset, record.length - offset, SLICE_MS);
                if (written < 0) return false;
                offset += written;
            }
            return offset == record.length;
        } catch (IOException error) {
            return false;
        } finally {
            sink.close();
        }
    }
}
