// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.IOException;
import java.io.InterruptedIOException;

/**
 * The write end of an anonymous pipe, switched to non-blocking: every write waits at most its timeout
 * for space ({@code poll(POLLOUT)}), so a reader that holds the pipe without reading can never pin a
 * broker thread, and the reader closing its end shows as POLLERR without any write.
 */
final class PipeSink implements FrameSink {
    private final ParcelFileDescriptor write;
    private volatile boolean closed;

    private PipeSink(ParcelFileDescriptor write) throws IOException {
        this.write = write;
        try {
            int flags = Os.fcntlInt(write.getFileDescriptor(), OsConstants.F_GETFL, 0);
            Os.fcntlInt(write.getFileDescriptor(), OsConstants.F_SETFL, flags | OsConstants.O_NONBLOCK);
        } catch (ErrnoException error) {
            throw new IOException("pipe setup: " + error.getMessage(), error);
        }
    }

    static HardwareBroker.Pipe create() throws IOException {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        try {
            return new HardwareBroker.Pipe(pipe[0], new PipeSink(pipe[1]));
        } catch (IOException error) {
            pipe[0].close();
            pipe[1].close();
            throw error;
        }
    }

    @Override public int write(byte[] data, int offset, int length, long timeoutMs) throws IOException {
        if (closed) return -1;
        int ready = poll(OsConstants.POLLOUT, (int) timeoutMs);
        if ((ready & (OsConstants.POLLERR | OsConstants.POLLHUP)) != 0) return -1;
        if ((ready & OsConstants.POLLOUT) == 0) return 0;
        try {
            return Os.write(write.getFileDescriptor(), data, offset, length);
        } catch (ErrnoException error) {
            if (error.errno == OsConstants.EAGAIN) return 0;
            if (error.errno == OsConstants.EPIPE) return -1;
            throw new IOException("pipe write: " + error.getMessage(), error);
        } catch (InterruptedIOException interrupted) {
            return 0;
        }
    }

    @Override public boolean readerGone() {
        if (closed) return true;
        try {
            return (poll(0, 0) & (OsConstants.POLLERR | OsConstants.POLLHUP)) != 0;
        } catch (IOException error) {
            return true;
        }
    }

    @Override public void close() {
        closed = true;
        try { write.close(); } catch (IOException ignored) {}
    }

    private int poll(int events, int timeoutMs) throws IOException {
        StructPollfd fd = new StructPollfd();
        fd.fd = write.getFileDescriptor();
        fd.events = (short) events;
        try {
            Os.poll(new StructPollfd[] {fd}, timeoutMs);
        } catch (ErrnoException error) {
            if (error.errno == OsConstants.EINTR) return 0;
            throw new IOException("pipe poll: " + error.getMessage(), error);
        }
        return fd.revents;
    }
}
