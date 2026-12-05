package android.net;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Observable transport double: peer credentials are independent of request JSON. */
public final class LocalSocket implements Closeable {
    public static final int SOCKET_STREAM = 2;
    public final int uid;
    public int credentialReads, inputReads, outputOpens, timeout;
    public boolean credentialFailure, nullCredentials, disconnectAfterFlush;
    public final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final InputStream input;
    private final CountDownLatch closed = new CountDownLatch(1);
    private LocalSocketAddress boundAddress;

    public LocalSocket(int type) {
        this.uid = -1;
        this.input = new ByteArrayInputStream(new byte[0]);
    }
    public LocalSocket(int uid, String request) {
        this.uid = uid;
        input = new ByteArrayInputStream(request.getBytes(StandardCharsets.UTF_8));
    }
    public void bind(LocalSocketAddress address) throws IOException { this.boundAddress = address; }
    public FileDescriptor getFileDescriptor() { return new FileDescriptor(); }
    public LocalSocketAddress getBoundAddress() { return boundAddress; }
    public Credentials getPeerCredentials() throws IOException {
        credentialReads++;
        if (credentialFailure) throw new IOException("peer credentials unavailable");
        return nullCredentials ? null : new Credentials(uid);
    }
    public InputStream getInputStream() { inputReads++; return input; }
    public OutputStream getOutputStream() {
        outputOpens++;
        return new FilterOutputStream(output) {
            public void flush() throws IOException {
                if (disconnectAfterFlush) throw new IOException("Subscriber disconnected");
            }
        };
    }
    public void setSoTimeout(int value) { timeout = value; }
    public void close() throws IOException { closed.countDown(); }
    public String response() { return output.toString(StandardCharsets.UTF_8); }
    public void awaitClosed() throws InterruptedException {
        if (!closed.await(5, TimeUnit.SECONDS)) throw new AssertionError("Socket not closed");
    }
    public void assertDenied() throws InterruptedException {
        awaitClosed();
        if (credentialReads != 1 || inputReads != 0 || outputOpens != 0 || output.size() != 0) {
            throw new AssertionError("Denied peer reached I/O: " + uid);
        }
    }
}
