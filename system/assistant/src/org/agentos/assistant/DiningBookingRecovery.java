package org.agentos.assistant;

import static org.agentos.assistant.DiningBookingRecoveryPolicy.*;
import static org.agentos.assistant.DiningPollBookingFlow.Phase;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;

import org.json.JSONObject;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.function.BooleanSupplier;

/** Recovers the existing receipt only. Checkout authorization stays in the original task. */
final class DiningBookingRecovery {
    static final String FIELD = "bookingRecovery";
    private static final String CHANNEL = "codex_tasks";
    private static final int NOTIFICATION_ID = 2806;

    private DiningBookingRecovery() {}

    static Recovery status(JSONObject watch) throws Exception {
        JSONObject claim = watch.optJSONObject("openTableSubmission");
        if (claim == null || claim.optLong("attemptedAt") <= 0 || !watch.optBoolean("active", true))
            return null;
        var state = DiningPollBooking.state(watch);
        if (state.booking() == null || state.booking().taskId() == null || !state.meal().hasSchedule())
            return null;
        JSONObject saved = watch.optJSONObject(FIELD);
        Recovery current =
                saved == null
                        ? DiningBookingRecoveryPolicy.pending(
                                claim.getLong("attemptedAt"),
                                state.meal().when().toInstant().toEpochMilli())
                        : new Recovery(
                                Status.valueOf(saved.getString("status")),
                                saved.getInt("attempts"),
                                saved.getLong("nextAttemptAt"),
                                saved.getLong("expiresAt"),
                                saved.optString("lastError"));
        if (state.phase() == Phase.CONFIRMED)
            return current.close(Status.CONFIRMED, "");
        if (state.phase() != Phase.WORKING && state.phase() != Phase.UNKNOWN)
            return null;
        return current;
    }

    static void store(JSONObject watch, Recovery status) throws Exception {
        watch.put(
                FIELD,
                new JSONObject()
                        .put("status", status.status().name())
                        .put("attempts", status.attempts())
                        .put("nextAttemptAt", status.nextAttemptAt())
                        .put("expiresAt", status.expiresAt())
                        .put("lastError", status.lastError()));
    }

    record Candidate(JSONObject watch, Recovery recovery) {}

    private static ArrayList<Candidate> pending(JSONObject ledger) {
        var result = new ArrayList<Candidate>();
        for (Iterator<String> keys = ledger.keys(); keys.hasNext(); ) {
            JSONObject watch = ledger.optJSONObject(keys.next());
            if (watch == null) continue;
            try {
                Recovery recovery = status(watch);
                if (recovery != null && recovery.pending()) result.add(new Candidate(watch, recovery));
            } catch (Exception invalid) {
                android.util.Log.w("TakuDining", "Stored booking recovery state unavailable");
            }
        }
        result.sort(Comparator.comparingLong(row -> row.recovery().nextAttemptAt()));
        return result;
    }

    record Wakeup(long connectedAt, long settleAt) {}

    static Wakeup wakeup(JSONObject ledger) {
        long connectedAt = Long.MAX_VALUE, settleAt = Long.MAX_VALUE;
        for (Candidate row : pending(ledger)) {
            Recovery state = row.recovery();
            if (state.attempts() < MAX_ATTEMPTS && state.nextAttemptAt() < state.expiresAt())
                connectedAt = Math.min(connectedAt, state.nextAttemptAt());
            long cutoff = state.attempts() >= MAX_ATTEMPTS
                    ? Math.min(state.expiresAt(), state.nextAttemptAt())
                    : state.expiresAt();
            settleAt = Math.min(settleAt, cutoff);
        }
        return new Wakeup(connectedAt, settleAt);
    }

    static void run(Context context, boolean checkReceipts, BooleanSupplier connected) throws Exception {
        boolean attempted = false;
        for (Candidate row : pending(DiningPollBooking.ledger(context))) {
            JSONObject watch = row.watch();
            Recovery current = row.recovery();
            long now = System.currentTimeMillis();
            Recovery settled = current.settle(now);
            if (!settled.equals(current) || !watch.has(FIELD)) {
                JSONObject written = DiningPollBooking.updateRecovery(context, watch, current, settled);
                if (written == null) continue;
                watch = written;
            }
            if (!checkReceipts || attempted || !settled.due(now, connected.getAsBoolean())) continue;
            Recovery started = settled.start(now);
            watch = DiningPollBooking.updateRecovery(context, watch, settled, started);
            if (watch == null) continue;
            attempted = true;
            lookup(context, watch, settled, started, connected);
        }
    }

    private static void lookup(
            Context context,
            JSONObject watch,
            Recovery previous,
            Recovery started,
            BooleanSupplier connected)
            throws Exception {
        String watchId = watch.getString("id");
        Recovery result;
        try {
            KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
            if (keyguard == null || keyguard.isKeyguardLocked())
                throw new IOException("BOOKING_RECOVERY_DEVICE_LOCKED");
            Reading reading =
                    read(
                            connected,
                            () -> {
                                DiningBookingRead.reconcile(context, watch, false);
                                return verified(context, watchId);
                            },
                            () -> {
                                JSONObject returned = DiningBookingRead.forward(watch, "booking-recover");
                                if ("NOT_FOUND".equals(returned.optString("recoveryResult"))
                                        && returned.length() == 1
                                        && connected.getAsBoolean()) return Reading.NOT_FOUND;
                                return verified(context, watchId);
                            });
            if (reading == Reading.VERIFIED) return;
            result = started.absent(System.currentTimeMillis(), previous);
        } catch (Exception unavailable) {
            result = started.failed(System.currentTimeMillis(), code(unavailable));
        }
        // The broker can have committed a verified receipt before a response was interrupted.
        // The compare-and-set refuses to replace that receipt or its completed recovery state.
        DiningPollBooking.updateRecovery(context, watch, started, result);
    }

    private static Reading verified(Context context, String id) throws Exception {
        if (DiningPollBooking.state(DiningPollBooking.require(context, id)).phase() != Phase.CONFIRMED)
            throw new IOException("BOOKING_RECEIPT_UNVERIFIED");
        return Reading.VERIFIED;
    }

    private static String code(Exception unavailable) {
        if (unavailable instanceof SocketTimeoutException) return "BOOKING_RECOVERY_TIMEOUT";
        String code = unavailable.getMessage();
        return code != null && code.matches("[A-Z][A-Z0-9_]{1,100}") ? code : "BOOKING_RECOVERY_UNVERIFIED";
    }

    static void show(Context context, String id) {
        try {
            JSONObject watch = DiningPollBooking.require(context, id);
            Recovery state = status(watch);
            if (state == null) return;
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) return;
            String tag = "taku-dining-recovery:" + id;
            if (state.status() == Status.CONFIRMED) {
                manager.cancel(tag, NOTIFICATION_ID);
                return;
            }
            int title = state.pending()
                    ? R.string.dining_recovery_pending
                    : R.string.dining_recovery_unconfirmed;
            int message = switch (state.status()) {
                case PENDING -> R.string.dining_recovery_pending_detail;
                case NOT_FOUND -> R.string.dining_recovery_not_found_detail;
                case EXHAUSTED -> R.string.dining_recovery_exhausted_detail;
                case EXPIRED -> R.string.dining_recovery_expired_detail;
                case CONFIRMED -> throw new AssertionError("Confirmed notices are cancelled");
            };
            manager.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "Taku phone task", NotificationManager.IMPORTANCE_LOW));
            manager.notify(
                    tag,
                    NOTIFICATION_ID,
                    new Notification.Builder(context, CHANNEL)
                            .setSmallIcon(android.R.drawable.ic_dialog_info)
                            .setContentTitle(context.getString(title))
                            .setContentText(context.getString(message))
                            .setStyle(new Notification.BigTextStyle().bigText(context.getString(message)))
                            .setOnlyAlertOnce(true)
                            .setVisibility(Notification.VISIBILITY_PRIVATE)
                            .setCategory(Notification.CATEGORY_STATUS)
                            .build());
        } catch (Exception unavailable) {
            android.util.Log.w("TakuDining", "Booking recovery notice unavailable");
        }
    }
}
