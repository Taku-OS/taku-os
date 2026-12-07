// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;

/**
 * Per-lease frame queue with drop-oldest back pressure: a slow consumer always gets the newest frames
 * and never stalls the camera or other consumers. Frames leave the broker on a pipe (the read end of
 * `openFile`) as length-prefixed records, readable with `content read` from any language.
 */
public final class FrameRing {
    /** "TKF1" */
    public static final int MAGIC = 0x544B4631;
    public static final int HEADER_BYTES = 4 + 8 + 8 + 4 + 4 + 4 + 4;
    public static final int FORMAT_YUV_420_888 = 0x23;
    public static final int FORMAT_JPEG = 0x100;
    public static final int MAX_PAYLOAD = 16 * 1024 * 1024;

    public static final class Frame {
        public final long sequence;
        public final long timestampNanos;
        public final int width;
        public final int height;
        public final int format;
        public final byte[] payload;

        public Frame(long sequence, long timestampNanos, int width, int height, int format, byte[] payload) {
            this.sequence = sequence;
            this.timestampNanos = timestampNanos;
            this.width = width;
            this.height = height;
            this.format = format;
            this.payload = payload;
        }
    }

    private final int capacity;
    private final ArrayDeque<Frame> frames = new ArrayDeque<>();
    private long dropped;
    private boolean closed;

    public FrameRing(int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity");
        this.capacity = capacity;
    }

    public synchronized void offer(Frame frame) {
        if (closed) return;
        while (frames.size() >= capacity) {
            frames.removeFirst();
            dropped++;
        }
        frames.addLast(frame);
        notifyAll();
    }

    /** Null on timeout, or at once (and from then on) after {@link #close()}. */
    public synchronized Frame poll(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (frames.isEmpty() || closed) {
            if (closed) return null;
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) return null;
            wait(left);
        }
        return frames.removeFirst();
    }

    /** Drops queued frames, refuses new ones and wakes every waiting poll. */
    public synchronized void close() {
        closed = true;
        frames.clear();
        notifyAll();
    }

    public synchronized boolean closed() {
        return closed;
    }

    public synchronized long dropped() {
        return dropped;
    }

    /** Record: magic, sequence, timestampNanos (elapsedRealtimeNanos), width, height, format, length, payload. Big-endian. */
    public static void write(OutputStream out, Frame frame) throws IOException {
        DataOutputStream data = new DataOutputStream(out);
        data.writeInt(MAGIC);
        data.writeLong(frame.sequence);
        data.writeLong(frame.timestampNanos);
        data.writeInt(frame.width);
        data.writeInt(frame.height);
        data.writeInt(frame.format);
        data.writeInt(frame.payload.length);
        data.write(frame.payload);
        data.flush();
    }

    /** Returns null at a clean end of stream. */
    public static Frame read(InputStream in) throws IOException {
        DataInputStream data = new DataInputStream(in);
        int magic;
        try {
            magic = data.readInt();
        } catch (EOFException end) {
            return null;
        }
        if (magic != MAGIC) throw new IOException("bad frame magic");
        long sequence = data.readLong();
        long timestamp = data.readLong();
        int width = data.readInt();
        int height = data.readInt();
        int format = data.readInt();
        int length = data.readInt();
        if (length < 0 || length > MAX_PAYLOAD) throw new IOException("bad frame length " + length);
        byte[] payload = new byte[length];
        data.readFully(payload);
        return new Frame(sequence, timestamp, width, height, format, payload);
    }

    public static byte[] encode(Frame frame) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(HEADER_BYTES + frame.payload.length);
        try {
            write(out, frame);
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
        return out.toByteArray();
    }
}
