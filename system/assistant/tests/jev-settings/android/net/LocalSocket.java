package android.net;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Host adapter: a connection to a broker in memory, with Android's limits. Connecting has none, sending
 * gives up after the socket timeout, and the answer is waited for with Os.poll.
 */
public final class LocalSocket implements Closeable {
    /** Turns a request, as sent, into the broker's answer. */
    public interface Broker { String answer(String request); }
    public static volatile Broker broker;
    /** How long the broker takes to accept a connection, to take the request, and to answer it. */
    public static volatile long acceptMs, takeMs, answerMs;

    private static final Map<FileDescriptor, LocalSocket> open = new ConcurrentHashMap<>();
    private final FileDescriptor descriptor = new FileDescriptor();
    private final ByteArrayOutputStream sent = new ByteArrayOutputStream();
    private int timeoutMs;
    private long answeredAt;
    private byte[] answer;

    public void connect(LocalSocketAddress address) {
        pause(acceptMs);
        open.put(descriptor, this);
    }
    public Credentials getPeerCredentials() { return new Credentials(); }
    public void setSoTimeout(int milliseconds) { timeoutMs = milliseconds; }
    public FileDescriptor getFileDescriptor() { return descriptor; }
    public OutputStream getOutputStream() {
        return new OutputStream() {
            @Override public void write(int value) { throw new UnsupportedOperationException(); }
            @Override public void write(byte[] bytes) throws IOException {
                pause(Math.min(takeMs, timeoutMs));
                if (takeMs > timeoutMs) throw new IOException("Try again");
                sent.write(bytes);
            }
        };
    }
    public void shutdownOutput() {
        answer = broker.answer(sent.toString(StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
        answeredAt = System.nanoTime() + answerMs * 1_000_000;
    }
    public InputStream getInputStream() { return new ByteArrayInputStream(answer); }
    @Override public void close() { open.remove(descriptor); }

    /** Os.poll on [descriptor]: whether the answer is there within [milliseconds]. */
    public static boolean awaitAnswer(FileDescriptor descriptor, int milliseconds) {
        long left = (open.get(descriptor).answeredAt - System.nanoTime() + 999_999) / 1_000_000;
        pause(Math.min(left, milliseconds));
        return left <= milliseconds;
    }
    private static void pause(long milliseconds) {
        if (milliseconds <= 0) return;
        try { Thread.sleep(milliseconds); } catch (InterruptedException stopped) { throw new AssertionError(stopped); }
    }
}
