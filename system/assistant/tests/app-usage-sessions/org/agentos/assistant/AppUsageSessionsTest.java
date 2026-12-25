package org.agentos.assistant;

import android.app.usage.UsageEvents.Event;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.agentos.assistant.AppUsageSessionsLogic.Kind;
import org.agentos.assistant.AppUsageSessionsLogic.Session;
import org.json.JSONObject;

public final class AppUsageSessionsTest {
    private static final String A = "org.example.mail", B = "org.example.reader", HIDDEN = "org.hidden.app";
    private static int checks;
    private static void check(boolean condition) {
        checks++;
        if (!condition) throw new AssertionError("Check " + checks);
    }
    interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException e) { check(code.equals(e.getMessage())); }
    }

    private static final class Fixture implements AppUsageSessions.Source {
        long revision = 1;
        int scans, labels;
        public long now() { return 10_000; }
        public AppBudgetAccess access() { return new AppBudgetAccess(revision, Set.of(HIDDEN)); }
        public String label(String pkg) { check(!HIDDEN.equals(pkg)); labels++; return pkg; }
        public void scan(long from, long to, AppUsageSessionsLogic stream) {
            scans++;
            check(from == 1 && to == 10_000);
            stream.accept(100, Kind.RESUME, A, "First");
            stream.accept(2000, Kind.PAUSE, A, "First");
            stream.accept(2100, Kind.RESUME, A, "Second");
            stream.accept(2200, Kind.STOP, A, "First");
            stream.accept(3000, Kind.RESUME, HIDDEN, "Hidden");
            stream.accept(4000, Kind.RESUME, B, "Page");
            stream.accept(4500, Kind.RESUME, B, "Page");
            stream.accept(5000, Kind.SCREEN_OFF, null, null);
            stream.accept(5100, Kind.RESUME, A, "Ignored");
            stream.accept(5500, Kind.SCREEN_ON, null, null);
            stream.accept(6000, Kind.RESUME, A, "Chat");
            stream.accept(6500, Kind.LOCK, null, null);
            stream.accept(7000, Kind.RESUME, A, "BehindLock");
            stream.accept(7500, Kind.UNLOCK, null, null);
            stream.accept(8000, Kind.RESUME, B, "Page");
            stream.accept(10_000, Kind.RESUME, A, "NextWindow");
        }
    }

    public static void main(String[] args) throws Exception {
        check(AppUsageSessions.kind(Event.ACTIVITY_RESUMED) == Kind.RESUME);
        check(AppUsageSessions.kind(Event.ACTIVITY_PAUSED) == Kind.PAUSE);
        check(AppUsageSessions.kind(Event.SCREEN_NON_INTERACTIVE) == Kind.SCREEN_OFF);
        check(AppUsageSessions.kind(Event.KEYGUARD_SHOWN) == Kind.LOCK);
        check(AppUsageSessions.kind(Event.DEVICE_SHUTDOWN) == Kind.SHUTDOWN);
        Fixture source = new Fixture();
        JSONObject request = new JSONObject().put("from", 1000).put("to", 10_000).put("limit", 2);
        var snapshot = AppUsageSessions.snapshot(source, request);
        JSONObject first = snapshot.page(), second = snapshot.page(2, 2);
        check(first.getInt("total") == 4 && first.getInt("nextOffset") == 2);
        check(second.isNull("nextOffset") && second.getString("coverage").equals("lower_bound"));
        check(first.getJSONArray("items").getJSONObject(0).getLong("durationMs") == 2000);
        check(first.getJSONArray("items").getJSONObject(1).getLong("durationMs") == 500);
        check(second.getJSONArray("items").getJSONObject(0).getLong("durationMs") == 1000);
        check(second.getJSONArray("items").getJSONObject(1).getLong("durationMs") == 2000);
        check(!first.toString().contains(HIDDEN) && !second.toString().contains(HIDDEN));
        check(snapshot.page(50, Integer.MAX_VALUE).getJSONArray("items").length() == 0);
        check(source.scans == 1 && source.labels == 2);
        check(AppUsageSessions.snapshot(source, request.put("packageName", A)).page().getInt("total") == 2);
        fails("APP_NOT_ALLOWED", () -> AppUsageSessions.snapshot(source, request.put("packageName", HIDDEN)));
        check(source.scans == 2);
        source.revision++;
        fails("APP_NOT_ALLOWED", snapshot::page);
        fails("INVALID_APP_PACKAGE", () -> AppUsageSessions.snapshot(source, request.put("packageName", "broken/")));
        request.remove("packageName");
        fails("INVALID_OFFSET", () -> AppUsageSessions.snapshot(source, request.put("offset", -1)));
        request.remove("offset");
        fails("INVALID_LIMIT", () -> AppUsageSessions.snapshot(source, request.put("limit", 51)));
        request.remove("limit");
        fails("INVALID_USAGE_WINDOW", () -> AppUsageSessions.snapshot(source, request.put("to", 10_001)));
        fails("INVALID_USAGE_WINDOW", () -> AppUsageSessions.snapshot(source, request.put("to", 1000)));
        fails("INVALID_ARGUMENT", () -> AppUsageSessions.snapshot(source, request.put("write", true)));

        var stream = new AppUsageSessionsLogic(1000, 9000, ignored -> true);
        stream.accept(1100, Kind.PAUSE, A, "MissingStart");
        stream.accept(1200, Kind.RESUME, A, "Page");
        stream.accept(1400, Kind.PAUSE, A, "Page");
        stream.accept(3400, Kind.RESUME, A, "Page");
        stream.accept(3600, Kind.SHUTDOWN, null, null);
        stream.accept(5500, Kind.RESUME, B, "NoBootYet");
        stream.accept(6000, Kind.STARTUP, null, null);
        stream.accept(6400, Kind.RESUME, B, "Page");
        stream.accept(6600, Kind.OTHER, null, null);
        stream.accept(8000, Kind.STARTUP, null, null);
        check(stream.finish().equals(List.of(new Session(A,1200,1400), new Session(A,3400,3600), new Session(B,6400,6600))));
        fails("USAGE_EVENTS_OUT_OF_ORDER", () -> stream.accept(1, Kind.OTHER, null, null));

        // Same-class delayed STOP from an older paused instance must not truncate the newer instance.
        var sameClass = new AppUsageSessionsLogic(1, 10_000, ignored -> true);
        sameClass.accept(100, Kind.RESUME, A, "Page");
        sameClass.accept(200, Kind.PAUSE, A, "Page");
        sameClass.accept(300, Kind.RESUME, A, "Page");
        sameClass.accept(600, Kind.STOP, A, "Page");
        sameClass.accept(5000, Kind.PAUSE, A, "Page");
        check(sameClass.finish().equals(List.of(new Session(A, 100, 5000))));

        // Multiple stacked same-class instances followed by delayed STOPs and a normal stop.
        var multiSameClass = new AppUsageSessionsLogic(1, 10_000, ignored -> true);
        multiSameClass.accept(100, Kind.RESUME, A, "Page");
        multiSameClass.accept(200, Kind.PAUSE, A, "Page");
        multiSameClass.accept(300, Kind.RESUME, A, "Page");
        multiSameClass.accept(400, Kind.PAUSE, A, "Page");
        multiSameClass.accept(500, Kind.RESUME, A, "Page");
        multiSameClass.accept(600, Kind.STOP, A, "Page");
        multiSameClass.accept(700, Kind.STOP, A, "Page");
        multiSameClass.accept(5000, Kind.PAUSE, A, "Page");
        multiSameClass.accept(5200, Kind.STOP, A, "Page");
        check(multiSameClass.finish().equals(List.of(new Session(A, 100, 5000))));

        // Instance-ID pairing ignores delayed PAUSE/STOP from older instance and honors current stop.
        var byInstance = new AppUsageSessionsLogic(1, 10_000, ignored -> true);
        byInstance.accept(100, Kind.RESUME, A, "Page", 1);
        byInstance.accept(200, Kind.PAUSE, A, "Page", 1);
        byInstance.accept(300, Kind.RESUME, A, "Page", 2);
        byInstance.accept(600, Kind.STOP, A, "Page", 1);
        byInstance.accept(5000, Kind.PAUSE, A, "Page", 2);
        byInstance.accept(5200, Kind.STOP, A, "Page", 2);
        check(byInstance.finish().equals(List.of(new Session(A, 100, 5000))));

        // Normal single-instance stops (paused->stop and direct stop without pause) still close cleanly.
        var normalStops = new AppUsageSessionsLogic(1, 10_000, ignored -> true);
        normalStops.accept(100, Kind.RESUME, A, "Page");
        normalStops.accept(200, Kind.PAUSE, A, "Page");
        normalStops.accept(250, Kind.STOP, A, "Page");
        normalStops.accept(1000, Kind.RESUME, B, "Direct");
        normalStops.accept(1500, Kind.STOP, B, "Direct");
        check(normalStops.finish().equals(List.of(new Session(A, 100, 200), new Session(B, 1000, 1500))));

        // Real NativeProviderJobs ticket cancellation aborts mid-scan and releases the slot.
        NativeProviderJobs jobs = new NativeProviderJobs("AppUsageCancelTest", 1, 1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        AtomicInteger scannedCount = new AtomicInteger();
        AppUsageSessions.Source slow = new AppUsageSessions.Source() {
            public long now() { return 500_000; }
            public AppBudgetAccess access() { return new AppBudgetAccess(1, Set.of()); }
            public String label(String pkg) { return pkg; }
            public void scan(long begin, long end, AppUsageSessionsLogic s) {
                for (int i = 0; i < 199_998; i++) {
                    if (i == 10) {
                        entered.countDown();
                        try { cancelled.await(5, TimeUnit.SECONDS); }
                        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                    }
                    scannedCount.incrementAndGet();
                    s.accept(1000L + i, Kind.OTHER, A, "Page");
                }
            }
        };
        JSONObject cancelReq = new JSONObject().put("from", 1000).put("to", 500_000);
        JSONObject ticket = jobs.call(2000, "sessions", cancelReq, null, true,
                () -> AppUsageSessions.snapshot(slow, cancelReq).page());
        check(ticket.getBoolean("pending"));
        String opId = ticket.getString("operationId");
        check(entered.await(5, TimeUnit.SECONDS));
        JSONObject cancelAck = jobs.call(2000, "operation/cancel", new JSONObject().put("operationId", opId), null, true, null);
        check(cancelAck.getBoolean("pending"));
        cancelled.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        boolean gotCancelled = false;
        while (System.nanoTime() < deadline) {
            try {
                JSONObject status = jobs.call(2000, "operation/status", new JSONObject().put("operationId", opId), null, true, null);
                if (!status.optBoolean("pending")) throw new AssertionError("Expected OPERATION_CANCELLED, got " + status);
                Thread.sleep(10);
            } catch (IllegalStateException error) {
                check("OPERATION_CANCELLED".equals(error.getMessage()));
                gotCancelled = true;
                break;
            }
        }
        check(gotCancelled);
        check(scannedCount.get() < 100);
        // Slot and per-caller quota (1) must now be free for a fresh query.
        JSONObject followupReq = new JSONObject().put("from", 1000).put("to", 10_000);
        Fixture fresh = new Fixture();
        JSONObject nextTicket = jobs.call(2000, "sessions", followupReq, null, true,
                () -> AppUsageSessions.snapshot(fresh, followupReq).page());
        String nextOp = nextTicket.getString("operationId");
        JSONObject nextResult = null;
        deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            JSONObject status = jobs.call(2000, "operation/status", new JSONObject().put("operationId", nextOp), null, true, null);
            if (!status.optBoolean("pending")) { nextResult = status; break; }
            Thread.sleep(10);
        }
        check(nextResult != null && nextResult.getInt("total") == 4);
        System.out.println("AppUsageSessionsTest: " + checks + " checks passed");
    }
}
