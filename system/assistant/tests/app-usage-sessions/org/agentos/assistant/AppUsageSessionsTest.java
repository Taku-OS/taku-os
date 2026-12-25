package org.agentos.assistant;

import android.app.usage.UsageEvents.Event;
import java.util.List;
import java.util.Set;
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
        System.out.println("AppUsageSessionsTest: " + checks + " checks passed");
    }
}
