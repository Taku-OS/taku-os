package org.agentos.assistant;

import static org.agentos.assistant.DiningBookingRecoveryPolicy.*;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;

public final class DiningBookingRecoveryPolicyTest {
    public static void main(String[] args) throws Exception {
        offlineClaimPersistsWithoutAttempt();
        retainedReceiptDoesNotOpenAnotherScreen();
        lostReceiptUsesBackgroundLookup();
        blockedOrDisconnectedLookupDoesNotOpenAnotherScreen();
        absenceAndFailureDoNotConfirm();
        absenceRequiresIndependentRecheck();
        readinessDeferralsDoNotConsumeLookupAttempts();
        lockedClaimsShareOneDeferredWakeup();
        lockingDuringLookupDoesNotConsumeAttempt();
        confirmedClaimIgnoresRepeatingReconnects();
        System.out.println("DiningBookingRecoveryPolicyTest: 10 passed");
    }

    private static void offlineClaimPersistsWithoutAttempt() {
        Recovery pending = pending(1_000, 12_000);
        check(pending.status() == Status.PENDING && pending.attempts() == 0);
        check(!pending.due(9_000, false));
        check(!pending.due(4_999, true));
        check(pending.due(9_000, true));
        check(pending.settle(12_000).status() == Status.EXPIRED);
    }

    private static void retainedReceiptDoesNotOpenAnotherScreen() throws Exception {
        Reading result = read(() -> true, () -> Reading.VERIFIED, DiningBookingRecoveryPolicyTest::unexpected);
        check(result == Reading.VERIFIED);
    }

    private static void lostReceiptUsesBackgroundLookup() throws Exception {
        AtomicInteger background = new AtomicInteger();
        Reading result =
                read(
                        () -> true,
                        () -> { throw new IOException("BOOKING_RECEIPT_NOT_VISIBLE"); },
                        () -> {
                            background.incrementAndGet();
                            return Reading.VERIFIED;
                        });
        check(result == Reading.VERIFIED && background.get() == 1);
    }

    private static void blockedOrDisconnectedLookupDoesNotOpenAnotherScreen() throws Exception {
        try {
            read(
                    () -> true,
                    () -> { throw new IOException("BOOKING_RECEIPT_BUSY"); },
                    DiningBookingRecoveryPolicyTest::unexpected);
            throw new AssertionError("Expected busy read to defer");
        } catch (IOException expected) {
            check("BOOKING_RECEIPT_BUSY".equals(expected.getMessage()));
        }
        try {
            read(() -> false, DiningBookingRecoveryPolicyTest::unexpected, DiningBookingRecoveryPolicyTest::unexpected);
            throw new AssertionError("Expected offline read to defer");
        } catch (IOException expected) {
            check("BOOKING_RECOVERY_OFFLINE".equals(expected.getMessage()));
        }
        AtomicInteger validations = new AtomicInteger();
        try {
            read(
                    () -> validations.getAndIncrement() == 0,
                    () -> { throw new IOException("POLL_SOURCE_NOT_VISIBLE"); },
                    DiningBookingRecoveryPolicyTest::unexpected);
            throw new AssertionError("A disconnect between probes must defer");
        } catch (IOException expected) {
            check("BOOKING_RECOVERY_OFFLINE".equals(expected.getMessage()));
        }
    }

    private static void absenceAndFailureDoNotConfirm() throws Exception {
        Reading result =
                read(
                        () -> true,
                        () -> { throw new IOException("RECEIPT_FULL_DATE_REQUIRED"); },
                        () -> Reading.NOT_FOUND);
        Recovery pending = pending(1_000, 1_800_000);
        check(result == Reading.NOT_FOUND);
        check(!pending.close(Status.NOT_FOUND, "").due(20_000, true));
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            long now = pending.nextAttemptAt();
            check(pending.due(now, true));
            pending = pending.start(now).failed(now, "OPENTABLE_RECOVERY_TIMEOUT");
            check(pending.attempts() == attempt && pending.status() != Status.CONFIRMED);
            check(!pending.due(now, true));
        }
        check(pending.status() == Status.EXHAUSTED);
    }

    private static void absenceRequiresIndependentRecheck() {
        Recovery pending = pending(1_000, 120_000);
        Recovery first = pending.start(6_000).absent(7_000, pending);
        check(first.status() == Status.PENDING && !first.due(7_000, true));
        Recovery repeated = first.start(first.nextAttemptAt()).absent(first.nextAttemptAt(), first);
        check(repeated.status() == Status.NOT_FOUND);
        Recovery interrupted = first.start(first.nextAttemptAt()).failed(23_000, "BOOKING_RECOVERY_OFFLINE");
        Recovery firstAfterTimeout = interrupted.start(interrupted.nextAttemptAt()).absent(interrupted.nextAttemptAt(), interrupted);
        check(firstAfterTimeout.status() == Status.PENDING);
        Recovery inFlight = first.start(first.nextAttemptAt());
        Recovery firstAfterProcessDeath =
                inFlight.start(inFlight.nextAttemptAt()).absent(inFlight.nextAttemptAt(), inFlight);
        check(firstAfterProcessDeath.status() == Status.PENDING);
        check(first.start(first.nextAttemptAt()).absent(121_000, first).status() == Status.EXPIRED);
    }

    private static void readinessDeferralsDoNotConsumeLookupAttempts() {
        Recovery pending = pending(1_000, 90_000);
        for (String blocked : new String[] {"BOOKING_RECONCILE_TASK_NOT_ENDED", "BOOKING_RECEIPT_BUSY"}) {
            long now = pending.nextAttemptAt();
            pending = pending.start(now).failed(now, blocked);
            check(pending.status() == Status.PENDING && pending.attempts() == 0);
            check(pending.nextAttemptAt() > now && !pending.due(now, true));
        }
        check(pending.settle(90_000).status() == Status.EXPIRED);
    }

    private static void lockedClaimsShareOneDeferredWakeup() {
        long now = 80_000;
        Recovery due = pending(1_000, 3_600_000).deferLocked(now);
        Recovery shortlyDue = pending(90_000, 3_600_000).deferLocked(now);
        for (Recovery deferred : new Recovery[] {due, shortlyDue}) {
            check(deferred.attempts() == 0 && DEVICE_LOCKED.equals(deferred.lastError()));
            check(deferred.nextAttemptAt() == now + LOCKED_BACKOFF_MS);
            check(!deferred.due(now + 30_000, true));
            check(deferred.due(deferred.nextAttemptAt(), true));
        }
        Recovery afterBackoff = pending(now + LOCKED_BACKOFF_MS, 3_600_000);
        check(afterBackoff.equals(afterBackoff.deferLocked(now)));
        Recovery expiresWhileLocked = pending(1_000, 90_000).deferLocked(now);
        check(expiresWhileLocked.nextAttemptAt() == expiresWhileLocked.expiresAt());
        check(expiresWhileLocked.settle(90_000).status() == Status.EXPIRED);
    }

    private static void lockingDuringLookupDoesNotConsumeAttempt() {
        long now = 80_000;
        Recovery original = pending(1_000, 3_600_000);
        Recovery deferred = original.start(now).failed(now + 1_000, DEVICE_LOCKED);
        check(deferred.attempts() == original.attempts());
        check(DEVICE_LOCKED.equals(deferred.lastError()));
        check(deferred.nextAttemptAt() == now + 1_000 + LOCKED_BACKOFF_MS);
        check(!deferred.due(now + 31_000, true));
    }

    private static void confirmedClaimIgnoresRepeatingReconnects() {
        Recovery verified = pending(1_000, 12_000).start(6_000).close(Status.CONFIRMED, "");
        for (long now : new long[] {6_000, 8_000, 20_000}) {
            check(!verified.due(now, true));
            check(verified.settle(now).status() == Status.CONFIRMED);
        }
    }

    private static Reading unexpected() {
        throw new AssertionError("Unexpected OpenTable lookup");
    }

    private static void check(boolean yes) {
        if (!yes) throw new AssertionError("Recovery policy assertion failed");
    }
}
