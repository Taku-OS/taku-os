package org.agentos.assistant;

import java.io.IOException;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Decisions for a durable checkout claim whose OpenTable receipt is still unknown. */
final class DiningBookingRecoveryPolicy {
    static final long START_DELAY_MS = 5_000;
    private static final long MAX_AGE_MS = 12 * 60 * 60 * 1_000L;
    private static final long BASE_BACKOFF_MS = 15_000;
    private static final long MAX_BACKOFF_MS = 5 * 60 * 1_000L;
    private static final long READINESS_BACKOFF_MS = 30_000;
    static final long LOCKED_BACKOFF_MS = 15 * 60 * 1_000L;
    static final int MAX_ATTEMPTS = 9;
    static final String DEVICE_LOCKED = "BOOKING_RECOVERY_DEVICE_LOCKED";
    private static final String FIRST_ABSENCE = "OPENTABLE_ABSENCE_UNCORROBORATED";

    private static final Set<String> MISSING_RECEIPT =
            Set.of(
                    "BOOKING_RECEIPT_NOT_VISIBLE",
                    "POLL_SOURCE_NOT_VISIBLE",
                    "DINING_RESERVATION_RECEIPT_WINDOW_UNVERIFIED",
                    "DINING_RESERVATION_RECEIPT_NOT_CONFIRMED",
                    "DINING_RESERVATION_RECEIPT_DETAILS_UNAVAILABLE",
                    "DINING_RESERVATION_RECEIPT_DETAILS_AMBIGUOUS",
                    "DINING_RESERVATION_RECEIPT_RESTAURANT_INVALID",
                    "DINING_RESERVATION_RECEIPT_ADDRESS_INVALID",
                    "DINING_RESERVATION_RECEIPT_FIELDS_INVALID",
                    "DINING_RESERVATION_RECEIPT_CHANGED",
                    "RECEIPT_FULL_DATE_REQUIRED",
                    "RECEIPT_TARGET_CHANGED",
                    "RESERVATION_DATE_CONTEXT_CHANGED",
                    "RESTAURANT_STREET_ADDRESS_REQUIRED");

    private static final Set<String> NOT_READY =
            Set.of(
                    "BOOKING_RECONCILE_TASK_NOT_ENDED",
                    "BOOKING_RECEIPT_BUSY",
                    "BOOKING_RECOVERY_OFFLINE",
                    "AUTOMATION_CLEANUP_UNVERIFIED",
                    "POLL_AUTOMATION_CLEANUP_UNCONFIRMED");

    enum Status {
        PENDING,
        CONFIRMED,
        NOT_FOUND,
        EXHAUSTED,
        EXPIRED
    }

    enum Reading {
        VERIFIED,
        NOT_FOUND
    }

    record Recovery(Status status, int attempts, long nextAttemptAt, long expiresAt, String lastError) {
        boolean pending() {
            return status == Status.PENDING;
        }

        boolean due(long now, boolean connected) {
            return pending()
                    && connected
                    && attempts < MAX_ATTEMPTS
                    && now >= nextAttemptAt
                    && now < expiresAt;
        }

        Recovery close(Status outcome, String code) {
            return new Recovery(outcome, attempts, 0, expiresAt, code);
        }

        Recovery settle(long now) {
            if (!pending()) return this;
            if (now >= expiresAt) return close(Status.EXPIRED, "BOOKING_RECOVERY_EXPIRED");
            // An interrupted final attempt is also bounded across process restarts.
            if (attempts >= MAX_ATTEMPTS && now >= nextAttemptAt)
                return close(Status.EXHAUSTED, lastError);
            return this;
        }

        Recovery start(long now) {
            long retryAt = now + Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS << attempts);
            // A process interruption has no evidence of absence; only the live result can
            // corroborate the previous check.
            return new Recovery(Status.PENDING, attempts + 1, retryAt, expiresAt, "");
        }

        Recovery absent(long now, Recovery previous) {
            if (now < expiresAt && FIRST_ABSENCE.equals(previous.lastError()))
                return close(Status.NOT_FOUND, "OPENTABLE_RESERVATION_NOT_FOUND");
            return failed(now, FIRST_ABSENCE);
        }

        Recovery deferLocked(long now) {
            Recovery settled = settle(now);
            long retryAt = Math.min(expiresAt, now + LOCKED_BACKOFF_MS);
            if (!settled.pending() || attempts >= MAX_ATTEMPTS || nextAttemptAt >= retryAt)
                return settled;
            return new Recovery(Status.PENDING, attempts, retryAt, expiresAt, DEVICE_LOCKED);
        }

        Recovery failed(long now, String code) {
            if (DEVICE_LOCKED.equals(code))
                return new Recovery(Status.PENDING, attempts - 1, nextAttemptAt, expiresAt, lastError)
                        .deferLocked(now);
            if (now >= expiresAt) return close(Status.EXPIRED, "BOOKING_RECOVERY_EXPIRED");
            // No lookup happened while the task, device or connection was unavailable.
            if (NOT_READY.contains(code))
                return new Recovery(Status.PENDING, attempts - 1, now + READINESS_BACKOFF_MS, expiresAt, code);
            if (attempts >= MAX_ATTEMPTS) return close(Status.EXHAUSTED, code);
            // The durable pre-attempt delay guards process death. A completed attempt backs off
            // from completion so a slow probe does not immediately start a second one.
            long delay = Math.min(MAX_BACKOFF_MS, BASE_BACKOFF_MS << (attempts - 1));
            return new Recovery(Status.PENDING, attempts, now + delay, expiresAt, code);
        }
    }

    @FunctionalInterface
    interface Read {
        Reading get() throws Exception;
    }

    private DiningBookingRecoveryPolicy() {}

    static Recovery pending(long claimedAt, long reservationAt) {
        return new Recovery(
                Status.PENDING,
                0,
                claimedAt + START_DELAY_MS,
                Math.min(reservationAt, claimedAt + MAX_AGE_MS),
                "");
    }

    static Reading read(BooleanSupplier canContinue, Read visible, Read background)
            throws Exception {
        requireConnection(canContinue);
        try {
            return visible.get();
        } catch (IOException unavailable) {
            String reason = unavailable.getMessage();
            if (reason == null || !MISSING_RECEIPT.contains(reason)) throw unavailable;
        }
        requireConnection(canContinue);
        return background.get();
    }

    private static void requireConnection(BooleanSupplier condition) throws IOException {
        if (!condition.getAsBoolean()) throw new IOException("BOOKING_RECOVERY_OFFLINE");
    }
}
