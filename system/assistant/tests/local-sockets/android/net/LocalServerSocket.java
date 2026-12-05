package android.net;

import java.io.FileDescriptor;
import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;

/** In-memory accept queue; only the production AccountBridge listener is started. */
public final class LocalServerSocket {
    private static final ConcurrentHashMap<String, BlockingQueue<LocalSocket>> queues = new ConcurrentHashMap<>();
    private final BlockingQueue<LocalSocket> clients;
    public LocalServerSocket(String name) throws IOException {
        clients = queues.computeIfAbsent(name, ignored -> new LinkedBlockingQueue<>());
    }
    public LocalServerSocket(FileDescriptor fd) throws IOException {
        clients = new LinkedBlockingQueue<>();
    }
    public static void enqueue(String name, LocalSocket client) {
        queues.computeIfAbsent(name, ignored -> new LinkedBlockingQueue<>()).add(client);
    }
    public LocalSocket accept() throws IOException {
        try { return clients.take(); }
        catch (InterruptedException interrupted) { throw new IOException(interrupted); }
    }
}
