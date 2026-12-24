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
    static final String NOTICE = "bookingRecoveryNotice";
    private static final String CHANNEL = "codex_tasks";
    private static final String NOTICE_TAG = "taku-dining-recovery:";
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

    private enum Check { SETTLE, LOOKUP, LOCKED }

    private record Attempt(JSONObject watch, Recovery previous, Recovery started) {}

    /** Called on the poll ledger executor during startup. */
    static void settle(Context context) throws Exception {
        prepare(context, Check.SETTLE);
    }

    /** Called on the worker. The broker can take tens of seconds to return. */
    static void run(Context context, boolean checkReceipts, BooleanSupplier connected) throws Exception {
        Check check = checkReceipts ? readyForLookup(context, connected) : Check.SETTLE;
        Attempt attempt = DiningPollBooking.serial(() -> prepare(context, check));
        if (attempt != null) lookup(context, attempt, connected);
    }

    private static Check readyForLookup(Context context, BooleanSupplier connected) {
        if (!unlocked(context)) return Check.LOCKED;
        return connected.getAsBoolean() ? Check.LOOKUP : Check.SETTLE;
    }

    private static Attempt prepare(Context context, Check check) throws Exception {
        Attempt selected = null;
        long now = System.currentTimeMillis();
        for (Candidate row : pending(DiningPollBooking.ledger(context))) {
            JSONObject watch = row.watch();
            Recovery current = row.recovery();
            Recovery settled = check == Check.LOCKED ? current.deferLocked(now) : current.settle(now);
            if (!settled.equals(current) || !watch.has(FIELD)) {
                JSONObject written = DiningPollBooking.updateRecovery(context, watch, current, settled);
                if (written == null) continue;
                watch = written;
            }
            if (check != Check.LOOKUP || selected != null || !settled.due(now, true)) continue;
            Recovery started = settled.start(now);
            watch = DiningPollBooking.updateRecovery(context, watch, settled, started);
            if (watch != null) selected = new Attempt(watch, settled, started);
        }
        return selected;
    }

    private static void lookup(
            Context context, Attempt attempt, BooleanSupplier connected)
            throws Exception {
        JSONObject watch = attempt.watch();
        String watchId = watch.getString("id");
        Recovery result;
        try {
            Reading reading =
                    read(
                            connected,
                            () -> {
                                requireUnlocked(context);
                                DiningBookingRead.reconcile(context, watch, false);
                                return verified(context, watchId);
                            },
                            () -> {
                                requireUnlocked(context);
                                JSONObject returned = DiningBookingRead.forward(watch, "booking-recover");
                                if ("NOT_FOUND".equals(returned.optString("recoveryResult"))
                                        && returned.length() == 1) {
                                    requireUnlocked(context);
                                    if (!connected.getAsBoolean())
                                        throw new IOException("BOOKING_RECOVERY_OFFLINE");
                                    return Reading.NOT_FOUND;
                                }
                                return verified(context, watchId);
                            });
            if (reading == Reading.VERIFIED) return;
            result = attempt.started().absent(System.currentTimeMillis(), attempt.previous());
        } catch (Exception unavailable) {
            String reason = code(unavailable);
            if ("BOOKING_RECEIPT_CANCELLED".equals(reason) && !unlocked(context))
                reason = DEVICE_LOCKED;
            result = attempt.started().failed(System.currentTimeMillis(), reason);
        }
        // The broker can have committed a verified receipt before a response was interrupted.
        // The compare-and-set refuses to replace that receipt or its completed recovery state.
        Recovery outcome = result;
        DiningPollBooking.serial(() -> {
            DiningPollBooking.updateRecovery(context, watch, attempt.started(), outcome);
            if (DEVICE_LOCKED.equals(outcome.lastError())) prepare(context, Check.LOCKED);
            return null;
        });
    }

    private static boolean unlocked(Context context) {
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        return keyguard != null && !keyguard.isKeyguardLocked();
    }

    private static void requireUnlocked(Context context) throws IOException {
        if (!unlocked(context)) throw new IOException(DEVICE_LOCKED);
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

    static boolean shouldNotifyPending(Recovery recovery) {
        return recovery.pending() && shouldNotifyPending(recovery.lastError());
    }

    private static boolean shouldNotifyPending(String error) {
        return switch (error) {
            case "", "BOOKING_RECONCILE_TASK_NOT_ENDED", "BOOKING_RECEIPT_BUSY",
                    "AUTOMATION_CLEANUP_UNVERIFIED", "POLL_AUTOMATION_CLEANUP_UNCONFIRMED" -> false;
            default -> true;
        };
    }

    static String noticeStatus(JSONObject watch) {
        JSONObject recovery = watch == null ? null : watch.optJSONObject(FIELD);
        if (recovery == null || !watch.optBoolean("active", true)) return "";
        return switch (recovery.optString("status")) {
            case "PENDING" -> watch.optBoolean(NOTICE) || shouldNotifyPending(recovery.optString("lastError"))
                    ? "PENDING" : "";
            case "NOT_FOUND", "EXHAUSTED", "EXPIRED" -> recovery.optString("status");
            default -> "";
        };
    }

    static void restoreNotices(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null) return;
        for (var notification : manager.getActiveNotifications()) {
            String tag = notification.getTag();
            if (notification.getId() == NOTIFICATION_ID && tag != null && tag.startsWith(NOTICE_TAG))
                show(context, tag.substring(NOTICE_TAG.length()));
        }
    }

    static void show(Context context, String id) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager == null) return;
            String tag = NOTICE_TAG + id;
            JSONObject watch = DiningPollBooking.ledger(context).optJSONObject(id);
            String visible = noticeStatus(watch);
            Recovery recovery = visible.isEmpty() ? null : status(watch);
            if (recovery == null || !recovery.status().name().equals(visible)) {
                manager.cancel(tag, NOTIFICATION_ID);
                return;
            }
            Status state = Status.valueOf(visible);
            int title = state == Status.PENDING
                    ? R.string.dining_recovery_pending
                    : R.string.dining_recovery_unconfirmed;
            int message = switch (state) {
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
                            .setSmallIcon(R.drawable.ic_stat_taku)
                            .setColor(context.getColor(R.color.taku_brand))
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
