package org.agentos.assistant;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.OptionalLong;

import org.agentos.lab.AppBudgetStore;
import org.agentos.lab.AppUsageProbe;
import org.json.JSONObject;

public final class AppBudgetClockTest {
    static final String IG = "com.instagram.android", YT = "com.google.android.youtube";
    static final ZoneId ZONE = ZoneId.of("America/Los_Angeles");
    static final long NOW = Instant.parse("2026-03-08T06:00:00Z").toEpochMilli();
    static int checks;

    static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    static AppBudgetClock tick(AppBudgetStore store, long offset, int boot, String top, long gap) throws Exception {
        var snapshot = store.snapshot();
        AppBudgetClock clock = new AppBudgetClock(snapshot.rules(), snapshot.clock(), NOW + offset, ZONE);
        if (gap == 0) clock.advance(NOW + offset, offset, boot, top);
        else clock.advance(NOW + offset, offset, boot, top, OptionalLong.of(NOW + offset - gap));
        store.checkpoint(snapshot);
        return clock;
    }

    static void set(AppBudgetStore store, String pkg, int limit) throws Exception {
        store.change(new JSONObject().put("action", "set_budget").put("packageName", pkg)
                .put("dailyLimitMinutes", limit), "full", true, NOW);
    }

    static AppBudgetClock travel(AppBudgetStore store, int seconds, ZoneId zone) throws Exception {
        long elapsed = seconds * 1000L;
        long now = Instant.parse("2026-12-18T15:05:00Z").toEpochMilli() + elapsed; // Shanghai 23:05
        var snapshot = store.snapshot();
        var clock = new AppBudgetClock(snapshot.rules(), snapshot.clock(), now, zone);
        clock.advance(now, elapsed, 1, IG);
        store.checkpoint(snapshot);
        return clock;
    }

    static void dateRoundTrip(AppBudgetStore store) throws Exception {
        var sh = ZoneId.of("Asia/Shanghai");
        var jp = ZoneId.of("Asia/Tokyo");
        set(store, IG, 30);
        travel(store, 0, sh);
        travel(store, 1500, sh);
        var clock = travel(store, 1501, jp);
        check(!clock.sent(IG) && !clock.due(IG), "new date has no reminder");
        clock = travel(store, 1502, sh);
        check(clock.used(IG) == 1501000 && clock.remaining(IG) == 299000, "restore usage on date return");
        clock = travel(store, 1802, sh);
        check(clock.used(IG) == 1801000 && clock.due(IG), "25 minutes plus five minutes after zone change");
        var snapshot = store.snapshot();
        new AppBudgetClock(snapshot.rules(), snapshot.clock(), snapshot.clock().getLong("wall"), sh).markSent(IG);
        store.checkpoint(snapshot);
        clock = travel(store, 1803, jp);
        check(clock.used(IG) == 1000 && !clock.sent(IG), "only the second spent in Tokyo counts for tomorrow");
        clock = travel(store, 1804, sh);
        check(clock.sent(IG) && !clock.due(IG) && clock.used(IG) == 1802000, "restore receipt and usage together");
        travel(store, 1805, jp);
        store.change(new JSONObject().put("packageName", IG).put("action", "clear_budget"), "ask", true, NOW);
        set(store, IG, 30);
        clock = travel(store, 1806, sh);
        check(clock.used(IG) == 0 && clock.sent(IG), "clearing erases both counters but preserves receipts");

        // No checkpoint for the 20 minutes before a time-zone event. Do not move that interval
        // into the new calendar date just because Tokyo's midnight was earlier than the start.
        clock = travel(store, 3006, jp);
        check(clock.used(IG) == 0, "time before the zone change stays on the old date");
        clock = travel(store, 3007, sh);
        check(clock.used(IG) == 1200000, "pending interval saved before changing dates");
        clock = travel(store, 32100, ZoneId.of("UTC")); // Dec 19 at midnight
        check(clock.used(IG) == 1000 && !clock.sent(IG), "restore only the second spent in Tokyo after clearing");
        travel(store, 35700, ZoneId.of("UTC"));
        clock = travel(store, 35701, ZoneId.of("-01:00")); // Dec 19 at 00:00:01
        check(clock.used(IG) == 3602000, "same-date zone change preserves elapsed progress");

        snapshot = store.snapshot();
        snapshot.clock().remove("previousUsed"); // Previous version only stored receipts.
        store.checkpoint(snapshot);
        clock = travel(store, 35702, ZoneId.of("America/Los_Angeles"));
        check(clock.used(IG) == 0 && clock.sent(IG), "previous-day receipts migrate without usage");
    }

    static void legacyOptIn(AppBudgetStore store, Path file) throws Exception {
        JSONObject legacy = new JSONObject().put("packageName", IG).put("revision", "old")
                .put("dailyLimitMinutes", 30).put("warnAtPercent", 80).put("updatedAt", NOW - 500000);
        Files.writeString(file, new JSONObject().put(IG, legacy).toString());

        tick(store, 0, 1, IG, 0);
        var clock = tick(store, 1_800_000, 1, IG, 0);
        check(!clock.monitors(IG) && clock.used(IG) == 0 && !clock.due(IG), "upgrade leaves on-demand rule inactive");
        check(clock.delay(NOW + 1_800_000) == Long.MAX_VALUE && legacy.similar(store.get(IG)),
                "upgrade keeps the old rule and schedules no reminder");

        var request = new JSONObject().put("action", "set_budget").put("packageName", IG)
                .put("dailyLimitMinutes", 1).put("expectedRevision", "old");
        long activation = 1_860_000;
        try {
            store.change(request, "ask", false, NOW + activation);
            throw new AssertionError("an unconfirmed edit must not activate monitoring");
        } catch (SecurityException expected) {
            check("CONTENT_BUDGET_CONFIRMATION_REQUIRED".equals(expected.getMessage()), "decline requires confirmation");
        }
        clock = tick(store, activation, 1, IG, 0);
        check(!clock.monitors(IG) && clock.used(IG) == 0 && legacy.similar(store.get(IG)),
                "declining leaves settings and observations unchanged");

        // A build predating the opt-in fix may have persisted this package as active.
        var snapshot = store.snapshot();
        snapshot.clock().put("active", IG).put("sessionMs", 60_000);
        snapshot.clock().getJSONObject("used").put(IG, 60_000);
        snapshot.clock().getJSONObject("sent").put(IG, true);
        store.checkpoint(snapshot);
        activation += 1_000;
        clock = tick(store, activation, 1, IG, 0);
        check(clock.used(IG) == 60_000 && clock.session(IG) == 0 && !clock.due(IG),
                "legacy active interval is closed without adding more usage or prompting");

        store.change(request, "ask", true, NOW + activation);
        clock = tick(store, activation, 1, IG, 0);
        check(clock.monitors(IG) && clock.since(IG) == NOW + activation && clock.used(IG) == 0 && !clock.sent(IG),
                "confirmed activation starts a fresh observation at consent time");
        clock = tick(store, activation + 59_999, 1, IG, 0);
        check(!clock.due(IG) && clock.remaining(IG) == 1, "old usage cannot trigger a new reminder");
        clock = tick(store, activation + 60_000, 1, IG, 0);
        check(clock.used(IG) == 60_000 && clock.due(IG), "opted-in foreground use reaches the new deadline");
    }

    static void rollbackRecovery(AppBudgetStore store) throws Exception {
        set(store, IG, 1);
        long checkpointOffset = 120_000;
        tick(store, checkpointOffset, 1, IG, 0);
        long checkpoint = NOW + checkpointOffset;
        long rolledBack = checkpoint - 60_000;
        long elapsedAfterRestart = checkpointOffset + 120_000;

        // No Android context is needed because the production probe rejects the reversed window.
        var recoveredUntil = AppUsageProbe.continuousUntil(null, IG, checkpoint, rolledBack, false);
        check(recoveredUntil.isEmpty(), "rollback has no verified continuation");
        var snapshot = store.snapshot();
        var clock = new AppBudgetClock(snapshot.rules(), snapshot.clock(), rolledBack, ZONE);
        clock.advance(rolledBack, elapsedAfterRestart, 1, null, recoveredUntil);
        check(clock.used(IG) == 0 && !clock.due(IG), "no false one-minute reminder after process death and rollback");

        long partialRollback = checkpoint + 30_000;
        snapshot = store.snapshot();
        clock = new AppBudgetClock(snapshot.rules(), snapshot.clock(), partialRollback, ZONE);
        clock.advance(partialRollback, elapsedAfterRestart, 1, IG, OptionalLong.of(partialRollback));
        check(clock.used(IG) == 30_000 && !clock.due(IG), "only the verified 30 seconds are counted after a partial rollback");

        snapshot = store.snapshot();
        clock = new AppBudgetClock(snapshot.rules(), snapshot.clock(), rolledBack, ZONE);
        clock.advance(rolledBack, elapsedAfterRestart, 1, IG);
        check(clock.used(IG) == 120_000, "a live observer still uses monotonic elapsed time when the clock changes");
    }

    public static void main(String[] args) throws Exception {
        var dir = Files.createTempDirectory("budget-clock");
        var file = dir.resolve("app-budgets.json");
        try {
            var store = new AppBudgetStore(dir.toFile());
            legacyOptIn(store, file);
            Files.delete(file);
            rollbackRecovery(store);
            Files.delete(file);
            set(store, IG, 30);
            set(store, YT, 5);
            var clock = tick(store, 0, 1, IG, 0);
            check(clock.delay(NOW) == 1800000, "one deadline for current app");
            clock = tick(store, 600000, 1, YT, 0);
            check(clock.used(IG) == 600000 && clock.used(YT) == 0, "switch");
            clock = tick(store, 660000, 1, null, 0);
            check(clock.delay(NOW + 660000) == Long.MAX_VALUE, "idle without polling");
            clock = tick(store, 960000, 1, IG, 0);
            check(clock.used(YT) == 60000 && clock.delay(NOW + 960000) == 1200000, "locked time excluded");
            clock = tick(store, 2159999, 1, IG, 0);
            check(!clock.due(IG) && clock.remaining(IG) == 1, "one millisecond short");
            clock = tick(store, 2160000, 1, IG, 0);
            check(clock.due(IG) && !clock.due(YT), "30 minutes across two sessions");
            var snapshot = store.snapshot();
            clock = new AppBudgetClock(snapshot.rules(), snapshot.clock(), NOW + 2160000, ZONE);
            clock.markSent(IG);
            store.checkpoint(snapshot);
            store = new AppBudgetStore(dir.toFile());
            set(store, IG, 1);
            clock = tick(store, 2220000, 1, null, 40000);
            check(clock.sent(IG) && !clock.due(IG) && clock.used(IG) == 1820000, "edit, process gap clipped by pause");
            store.change(new JSONObject().put("packageName", IG).put("action", "clear_budget"), "ask", true, NOW);
            set(store, IG, 1);
            clock = tick(store, 2230000, 1, YT, 0);
            check(clock.sent(IG) && clock.used(IG) == 0, "recreate preserves receipt only");
            clock = tick(store, 2300000, 2, IG, 0);
            check(clock.used(YT) == 60000, "no stale interval across boots");
            long next = clock.nextMidnight - NOW;
            clock = tick(store, next + 1500, 2, IG, 0);
            check(!clock.sent(IG) && clock.used(IG) == 1500 && clock.used(YT) == 0, "midnight resets apps independently");
            check(clock.nextMidnight - clock.midnight == 23 * 3600000L, "local DST boundary");
            check(clock.delay(NOW + next + 1500) == 58500, "reschedule at midnight");
            clock = tick(store, next + 60000, 2, "other.package", 0);
            check(clock.due(IG) && clock.delay(NOW + next + 60000) == Long.MAX_VALUE, "exit exactly at limit");
            check(!store.snapshot().clock().toString().contains("other.package"), "no unconfigured history");
            clock = tick(store, 3000000, 2, null, 0);
            check(clock.sent(IG), "return to a previous local date does not replay the alert");
            for (int i = 0; i < 30; i++) set(store, "test.p" + i, 10);
            check(store.snapshot().rules().length() == 32, "clock does not consume a rule slot");
            try {
                set(store, "test.extra", 10);
                throw new AssertionError("more than 32 rules");
            } catch (IllegalArgumentException expected) {
                check("BUDGET_LIMIT".equals(expected.getMessage()), "rule limit retained");
            }
            var travelDir = Files.createDirectory(dir.resolve("travel"));
            try {
                dateRoundTrip(new AppBudgetStore(travelDir.toFile()));
            } finally {
                Files.deleteIfExists(travelDir.resolve("app-budgets.json"));
                Files.delete(travelDir);
            }
            System.out.println("AppBudgetClockTest: " + checks + " checks passed");
        } finally {
            Files.deleteIfExists(file);
            Files.delete(dir);
        }
    }
}
