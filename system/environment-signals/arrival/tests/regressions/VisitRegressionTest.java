// SPDX-License-Identifier: Apache-2.0
package org.agentos.environment.arrival;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.database.DatabaseUtils;
import android.location.Location;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;
import android.view.inspector.WindowInspector;
import android.widget.TextView;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.json.JSONObject;

/** Run only on a fresh disposable AVD. The provider and the alarm receiver use the same runtime. */
public final class VisitRegressionTest extends Instrumentation {
    private ArrivalRuntime runtime;
    private VisitHistory history;
    private final AtomicInteger lookups = new AtomicInteger();
    private final AtomicInteger failedRegistrations = new AtomicInteger();
    private final CountDownLatch recovered = new CountDownLatch(1);
    private volatile boolean failRegistration;
    private volatile boolean recovering;

    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            Context app = getTargetContext().getApplicationContext();
            VisitHistory.Geocode count = (lat, lon, listener) -> {
                check(!Thread.holdsLock(runtime), "geocoder called under runtime lock");
                lookups.incrementAndGet();
            };
            runtime = new ArrivalRuntime(app, (provider, request, target) -> {
                if (failRegistration) {
                    failedRegistrations.incrementAndGet();
                    throw new IllegalArgumentException("simulated registration failure");
                }
                if (recovering) recovered.countDown();
            }, count);
            // Keep dependency substitution in the instrumentation APK, never in an exported API.
            var instance = ArrivalRuntime.class.getDeclaredField("instance");
            instance.setAccessible(true);
            instance.set(null, runtime);
            history = new VisitHistory(app, count);
            var db = history.getWritableDatabase();
            check(DatabaseUtils.queryNumEntries(db, "visits") == 0 && DatabaseUtils.queryNumEntries(db, "track") == 0
                    && !visits("status").getBoolean("enabled"), "requires a fresh, disabled host");
            try {
                rangeDeletion(true);
                visits("configure", Map.of("enabled", false));
                rangeDeletion(false);
                readsAndDaySwitch();
                registrationRecovery();
            } finally {
                visits("configure", Map.of("enabled", false, "lookup", false));
                visits("delete", Map.of("all", true, "confirm", true));
                history.close();
            }
            result.putString("stream", "PASS visit regressions");
            finish(Activity.RESULT_OK, result);
        } catch (Throwable failure) {
            result.putString("stream", android.util.Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private JSONObject request(String authority, String method, JSONObject args) throws Exception {
        Bundle response = getTargetContext().getContentResolver().call(
                Uri.parse("content://" + authority), method, args.toString(), null);
        JSONObject reply = new JSONObject(response.getString("result"));
        check(reply.getBoolean("ok"), method + ": " + reply.optString("code"));
        return reply.getJSONObject("result");
    }

    private JSONObject visits(String action, Map<String, ?> args) throws Exception {
        return request("org.agentos.environment.arrival", "visits/" + action, new JSONObject(args));
    }

    private JSONObject visits(String action) throws Exception { return visits(action, Map.of()); }

    private static Location fix(long ageMs) {
        Location fix = new Location("gps");
        fix.setLatitude(37.7931);
        fix.setLongitude(-122.3932);
        fix.setAccuracy(8);
        fix.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos() - ageMs * 1_000_000);
        return fix;
    }

    private void rangeDeletion(boolean availableAtDeletion) throws Exception {
        long start = System.currentTimeMillis() - 650_000;
        history.call("visits/configure", new JSONObject().put("enabled", true), start - 100, true);
        history.reconcile(start, true, false, fix(0));
        history.reconcile(start + 160_000, true, false, fix(0));
        long deletedAt = start + 300_000;
        history.call("visits/delete", new JSONObject().put("from", start - 100).put("to", start + 200_000)
                .put("confirm", true), deletedAt, availableAtDeletion);
        history.reconcile(deletedAt + 100, true, false, fix(500));
        check(DatabaseUtils.queryNumEntries(history.getReadableDatabase(), "track") == 0, "delayed fix survived deletion");
        history.reconcile(deletedAt + 1000, true, false, fix(0));
        check(history.call("visits/list", new JSONObject(), deletedAt + 2000, true).getInt("total") == 0,
                "third fix recreated the deleted candidate");
        history.reconcile(deletedAt + 120_000, true, false, fix(0));
        history.call("visits/delete", new JSONObject().put("from", start).put("to", deletedAt)
                .put("confirm", true), deletedAt + 125_000, true);
        history.reconcile(deletedAt + 310_000, true, false, fix(0));
        check(history.call("visits/list", new JSONObject(), deletedAt + 311_000, true).getInt("total") == 1,
                "unrelated deletion removed a candidate");
        visits("delete", Map.of("all", true, "confirm", true));
    }

    private void readsAndDaySwitch() throws Exception {
        LocalDate yesterday = LocalDate.now().minusDays(1);
        long midnight = yesterday.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
        var db = history.getWritableDatabase();
        db.execSQL("INSERT INTO places(id,lat,lon) VALUES('due',37.793,-122.393)");
        for (int i : new int[]{-1, 1}) {
            long from = midnight + i * 3_600_000L;
            db.execSQL("INSERT INTO visits(id,place,start,last,state) VALUES(?,'due',?,?,'complete')",
                    new Object[]{String.valueOf(i), from, from + 360_000});
        }
        visits("configure", Map.of("lookup", true));
        visits("status");
        check(visits("list").getInt("total") == 2 && visits("events").getJSONArray("items").length() == 4, "fixture");
        String timeline = "org.agentos.assistant.activity-history";
        JSONObject page = request(timeline, "list", new JSONObject("{\"types\":[\"visit\"],\"preset\":\"last_7_days\"}"));
        check(page.optBoolean("pending"), "expected an asynchronous timeline query");
        for (int i = 0; i < 100 && page.optBoolean("pending"); i++) {
            Thread.sleep(100);
            page = request(timeline, "operation/status", new JSONObject().put("operationId", page.getString("operationId")));
        }
        check(page.getJSONArray("items").length() == 2 && lookups.get() == 0, "read initiated geocoding");
        runtime.onWake(ArrivalRuntime.LOCATION_UPDATE, fix(0));
        check(lookups.get() == 1, "opted-in worker did not resolve the due place");
        visits("configure", Map.of("lookup", false));

        Activity screen = startActivitySync(new Intent().setClassName(getTargetContext(),
                "org.agentos.environment.arrival.VisitActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        try {
            String label = getTargetContext().getString(getTargetContext().getResources().getIdentifier(
                    "day_delete", "string", getTargetContext().getPackageName()));
            click(awaitText("‹"));
            View stale = awaitText(label);
            View back = awaitText("‹");
            synchronized (runtime) { // Delay the new day's provider response while the old page is visible.
                click(back);
                runOnMainSync(() -> {
                    check(!stale.isEnabled(), "old day is still interactive");
                    stale.performClick();
                    check(findText(getTargetContext().getString(android.R.string.ok)) == null, "stale confirmation");
                });
            }
            String day = yesterday.minusDays(1).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM));
            awaitText(day);
            click(awaitText(label));
            View confirm = awaitText(getTargetContext().getString(android.R.string.ok));
            runOnMainSync(() -> check(findText(day, true) != null, "missing date in confirmation"));
            click(confirm);
            for (int i = 0; i < 50 && visits("list").getInt("total") != 1; i++) Thread.sleep(100);
            JSONObject remaining = visits("list");
            check(remaining.getInt("total") == 1 && "1".equals(remaining.getJSONArray("items")
                    .getJSONObject(0).getString("id")), "deleted the wrong day");
        } finally {
            runOnMainSync(screen::finish);
        }
        visits("configure", Map.of("enabled", false));
        visits("delete", Map.of("all", true, "confirm", true));
    }

    private void click(View view) { runOnMainSync(view::performClick); }

    private View awaitText(String text) throws Exception {
        View[] result = new View[1];
        for (int i = 0; i < 100; i++) {
            runOnMainSync(() -> {
                View found = findText(text);
                if (found != null && found.isEnabled()) result[0] = found;
            });
            if (result[0] != null) return result[0];
            Thread.sleep(100);
        }
        throw new AssertionError("missing control: " + text);
    }

    private View findText(String text) { return findText(text, false); }

    private View findText(String text, boolean message) {
        for (View window : WindowInspector.getGlobalWindowViews()) {
            var found = new java.util.ArrayList<View>();
            window.findViewsWithText(found, text, View.FIND_VIEWS_WITH_TEXT);
            for (View view : found) {
                if (view instanceof TextView tv && (message ? tv.getId() == android.R.id.message
                        : text.contentEquals(tv.getText()))) return tv;
            }
        }
        return null;
    }

    private void registrationRecovery() throws Exception {
        failRegistration = true;
        visits("configure", Map.of("enabled", true));
        check(failedRegistrations.get() > 0, "no initial registration attempts");
        failRegistration = false;
        recovering = true;
        // No reads, manual wake or injected locations: only the real maintenance alarm can recover.
        check(recovered.await(120, TimeUnit.SECONDS), "sampling failed to recover after registration failure");
    }
}
