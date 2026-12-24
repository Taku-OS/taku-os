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
import java.util.concurrent.atomic.AtomicLong;

/**
 * Host adapter: a connection to a broker in memory, with Android's limits. The timeout, which only a created
 * socket takes, ends connecting and each write (none waits forever); the answer is waited for with Os.poll.
 */
public final class LocalSocket implements Closeable {
    /** Turns a request, as sent, into the broker's answer. */
    public interface Broker { String answer(String request); }
    public static volatile Broker broker;
    /** How long the broker takes to accept a connection, to take each write, and to answer. */
    public static volatile long acceptMs, takeMs, answerMs;
    /** What happens while a connection waits to be accepted. */
    public static volatile Runnable whileConnecting = () -> {};
    /** Request bytes written on all connections. */
    public static final AtomicLong bytesWritten = new AtomicLong();

    private static final Map<FileDescriptor, LocalSocket> open = new ConcurrentHashMap<>();
    private final FileDescriptor descriptor = new FileDescriptor();
    private final ByteArrayOutputStream sent = new ByteArrayOutputStream();
    private int timeoutMs;
    private long answeredAt;
    private byte[] answer;

    /** Sockets created and not closed yet. */
    public static int openSockets() { return open.size(); }

    public void connect(LocalSocketAddress address) throws IOException {
        open.put(descriptor, this);
        whileConnecting.run();
        await(acceptMs);
    }
    public Credentials getPeerCredentials() { return new Credentials(); }
    public void setSoTimeout(int milliseconds) throws IOException {
        if (!open.containsKey(descriptor)) throw new IOException("socket not created");
        timeoutMs = milliseconds;
    }
    public FileDescriptor getFileDescriptor() { return descriptor; }
    public OutputStream getOutputStream() {
        open.put(descriptor, this);
        return new OutputStream() {
            @Override public void write(int value) { throw new UnsupportedOperationException(); }
            @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                await(takeMs);
                sent.write(bytes, offset, length);
                bytesWritten.addAndGet(length);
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
    private void await(long milliseconds) throws IOException {
        boolean givesUp = timeoutMs > 0 && milliseconds > timeoutMs;
        pause(givesUp ? timeoutMs : milliseconds);
        if (givesUp) throw new IOException("Try again");
    }
    private static void pause(long milliseconds) {
        if (milliseconds <= 0) return;
        try { Thread.sleep(milliseconds); } catch (InterruptedException stopped) { throw new AssertionError(stopped); }
    }
}
