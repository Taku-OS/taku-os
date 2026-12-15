package org.agentos.assistant;

import static org.agentos.assistant.DiningPollBookingFlow.*;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

public final class DiningBookingRecoveryConcurrencyTest {
    public static void main(String[] args) throws Exception {
        ExecutorService pollLedger = DiningPollExecutors.LEDGER;
        CountDownLatch releaseReceipt = new CountDownLatch(1);
        var receiptEntered = new CompletableFuture<Void>();
        var receiptDone = new CompletableFuture<DiningBookingRecoveryPolicy.Reading>();
        var nextLookup = new CompletableFuture<Void>();
        try {
            DiningPollExecutors.RECEIPTS.execute(() -> {
                try {
                    receiptDone.complete(DiningBookingRecoveryPolicy.read(
                            () -> true, () -> {
                                receiptEntered.complete(null);
                                if (!releaseReceipt.await(10, TimeUnit.SECONDS))
                                    throw new AssertionError("Receipt fixture did not release");
                                return DiningBookingRecoveryPolicy.Reading.VERIFIED;
                            }, () -> { throw new AssertionError("Unexpected second screen"); }));
                } catch (Throwable error) {
                    receiptDone.completeExceptionally(error);
                }
            });
            receiptEntered.get(5, TimeUnit.SECONDS);
            DiningPollExecutors.RECEIPTS.execute(() -> nextLookup.complete(null));

            State updated = pollLedger.submit(DiningBookingRecoveryConcurrencyTest::observeVote)
                    .get(5, TimeUnit.SECONDS);
            check(updated.votes().counts().equals(List.of(2, 0))
                    && updated.phase() == Phase.OFFERED, "Vote and offer did not advance");
            check(!receiptDone.isDone(), "Vote waited for blocked receipt");
            check(!nextLookup.isDone(), "Two recovery reads ran concurrently");
            releaseReceipt.countDown();
            check(receiptDone.get(5, TimeUnit.SECONDS) == DiningBookingRecoveryPolicy.Reading.VERIFIED,
                    "Recovery did not finish after vote");
            nextLookup.get(5, TimeUnit.SECONDS);
        } finally {
            releaseReceipt.countDown();
            pollLedger.shutdownNow();
        }
        System.out.println("DiningBookingRecoveryConcurrencyTest: vote progress and ordered lookups passed");
    }

    private static State observeVote() {
        Instant now = Instant.parse("2026-11-20T17:00:00Z");
        Meal meal = new Meal("meal:other", "thread:other", "group:other", "Dinner", "poll:other",
                "Where should we eat?", ZonedDateTime.parse("2026-11-29T19:15-05:00[America/New_York]"),
                2, List.of(new Restaurant("first", "Harbor Cafe"), new Restaurant("second", "Stone Bistro")));
        Votes votes = new Votes(meal.groupId(), meal.pollId(), meal.pollQuestion(), List.of("first", "second"),
                List.of(2, 0), null, true, 1, new Evidence(Source.WHATSAPP_POLL_UI, "vote:other", now));
        return observe(State.start(meal), votes, now).state();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
