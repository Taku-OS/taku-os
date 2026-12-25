package org.taku.weather;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import org.agentos.assistant.NativeProviderJobs;
import org.json.JSONObject;

public final class WeatherJobsTest {
    private static int checks;
    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }
    private static final class Connection extends HttpURLConnection {
        final byte[] bytes;
        boolean disconnected;
        Connection(int status, byte[] bytes) throws Exception {
            super(new URL("https://example.invalid"));
            responseCode = status;
            this.bytes = bytes;
        }
        public void connect() {}
        public void disconnect() { disconnected = true; }
        public boolean usingProxy() { return false; }
        public int getResponseCode() { return responseCode; }
        public long getContentLengthLong() { return -1; }
        public InputStream getInputStream() { return new ByteArrayInputStream(bytes); }
    }

    private static final class Harness {
        RefreshQueue.Location location = new RefreshQueue.Location(1, "A", 10, 20);
        long now;
        final List<Runnable> workers = new ArrayList<>();
        final List<Long> delays = new ArrayList<>();
        final List<Long> fetched = new ArrayList<>();
        final List<String> committed = new ArrayList<>();
        final RefreshQueue queue = new RefreshQueue(this, new RequestInterval(30), () -> now,
                (task, delay) -> { workers.add(task); delays.add(delay); return new CompletableFuture<>(); });
        void request(Runnable duringFetch) {
            queue.request(location, () -> location, target -> {
                fetched.add(target.version());
                duringFetch.run();
                return target.city();
            }, (value, error) -> committed.add(value), () -> {});
        }
        void run() { workers.remove(0).run(); }
    }

    public static void main(String[] args) throws Exception {
        Harness h = new Harness();
        h.request(() -> {});
        h.location = new RefreshQueue.Location(2,"B",30,40);
        h.run();
        check(h.fetched.isEmpty(), "An obsolete selection cannot start a fetch");
        h.request(() -> {});
        h.run();
        check(h.committed.equals(List.of("B")), "Current result cached");
        h.now = 10;
        h.request(() -> {});
        check(h.delays.get(2) == 20, "Throttled by the remaining interval");
        h.location = new RefreshQueue.Location(3,"A",10,20);
        h.request(() -> {
            h.location = new RefreshQueue.Location(4,"B",30,40);
            h.location = new RefreshQueue.Location(5,"A",10,20);
            h.request(() -> {});
        });
        h.now = 30;
        h.run(); // The cancelled timer was already dequeued.
        check(h.fetched.equals(List.of(2L)), "A delayed refresh cannot borrow another selection");
        h.run();
        check(h.fetched.equals(List.of(2L,3L)) && h.committed.equals(List.of("B")), "A/B/A rejects stale publication");
        h.now = 60;
        h.run();
        check(h.committed.equals(List.of("B","A")) && h.fetched.get(2)==5L, "New widget refresh is independent");

        for (int code : new int[]{302,200}) {
            Connection connection = new Connection(code,new byte[256 * 1024 + 1]);
            try { WeatherHttp.fetch(connection); throw new AssertionError("Bad response accepted"); }
            catch (IOException expected) { check(expected.getMessage().equals(code == 302 ? "HTTP_302" : "RESPONSE_TOO_LARGE"), "Response rejected"); }
            check(!connection.getInstanceFollowRedirects() && connection.disconnected, "Redirect disabled and connection closed");
        }
        NativeProviderJobs jobs = new NativeProviderJobs("test-weather",2,1);
        CountDownLatch start = new CountDownLatch(1), release = new CountDownLatch(1);
        try {
            JSONObject pending = jobs.call(11,"cities/search",new JSONObject(),null,true,()->{
                start.countDown(); release.await(3,TimeUnit.SECONDS); return new JSONObject();
            });
            check(pending.getBoolean("pending") && start.await(1,TimeUnit.SECONDS), "Slow lookup returns a ticket");
            try { jobs.call(11,"cities/search",new JSONObject(),null,true,JSONObject::new); throw new AssertionError(); }
            catch (IllegalStateException expected) { check("OPERATION_BUSY".equals(expected.getMessage()),"Per caller bound"); }
            try { jobs.call(12,"operation/status",pending,null,true,JSONObject::new); throw new AssertionError(); }
            catch (IllegalArgumentException expected) { check("OPERATION_NOT_FOUND".equals(expected.getMessage()),"Owner only"); }
            jobs.call(11,"operation/cancel",pending,null,true,JSONObject::new);
            for (int i=0;;i++) {
                try {
                    check(jobs.call(11,"operation/status",pending,null,true,JSONObject::new).optBoolean("pending"),"Cancelling");
                    if (i>100) throw new AssertionError("Cancel timed out");
                    Thread.sleep(5);
                } catch (IllegalStateException expected) {
                    check("OPERATION_CANCELLED".equals(expected.getMessage()),"Cancellation reaches worker"); break;
                }
            }
        } finally { release.countDown(); }
        System.out.println("WeatherJobsTest: " + checks + " checks passed");
    }
}
