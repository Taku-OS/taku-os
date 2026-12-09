// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import java.io.IOException;

/**
 * The broker's end of a data pipe. Writes never block longer than their timeout, so a reader that holds
 * the pipe but stops reading can never pin a broker thread. On device: a non-blocking pipe write end.
 */
public interface FrameSink {
    /** Bytes written (possibly 0 when the pipe stayed full for [timeoutMs]); -1 once the reader is gone. */
    int write(byte[] data, int offset, int length, long timeoutMs) throws IOException;

    /** True once the reader closed its end. Never blocks. */
    boolean readerGone();

    /** Idempotent. The reader then sees end of stream. */
    void close();
}
