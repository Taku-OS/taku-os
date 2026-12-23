package org.agentos.assistant;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class TaskNotificationDispatchTest {
    private static int checks;

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private static TaskNotificationDispatch createDispatch(int snoozeTimeoutMs) {
        return new TaskNotificationDispatch(
                Executors.newSingleThreadExecutor(),
                Executors.newSingleThreadExecutor(),
                Executors.newSingleThreadExecutor(),
                Executors.newSingleThreadScheduledExecutor(),
                snoozeTimeoutMs);
    }

    private static void stalledSnoozeDoesNotBlockTaskUpdate() throws Exception {
        try (TaskNotificationDispatch dispatch = createDispatch(5_000)) {
            CountDownLatch snoozeStarted = new CountDownLatch(1);
            CountDownLatch releaseSnooze = new CountDownLatch(1);
            CountDownLatch snoozeFinished = new CountDownLatch(1);
            AtomicInteger snoozeFinishCount = new AtomicInteger();
            AtomicInteger snoozeBudgetSeen = new AtomicInteger();
            AtomicReference<Throwable> snoozeError = new AtomicReference<>();

            dispatch.dispatchSnooze(
                    () -> {
                        snoozeFinishCount.incrementAndGet();
                        snoozeFinished.countDown();
                    },
                    remainingMs -> {
                        snoozeBudgetSeen.set(remainingMs);
                        snoozeStarted.countDown();
                        if (!releaseSnooze.await(5, TimeUnit.SECONDS)) {
                            throw new AssertionError("releaseSnooze timed out");
                        }
                    },
                    snoozeError::set);

            check(snoozeStarted.await(2, TimeUnit.SECONDS), "snooze should start on bus worker");
            check(snoozeBudgetSeen.get() > 0 && snoozeBudgetSeen.get() <= 5_000,
                    "snooze budget must be bounded to broadcast lifetime");
            check(snoozeFinishCount.get() == 0, "stalled snooze should still be pending");

            CountDownLatch taskRan = new CountDownLatch(1);
            CountDownLatch taskFinished = new CountDownLatch(1);
            AtomicInteger taskFinishCount = new AtomicInteger();
            AtomicReference<Throwable> taskError = new AtomicReference<>();

            dispatch.dispatchTaskUpdate(
                    () -> {
                        taskFinishCount.incrementAndGet();
                        taskFinished.countDown();
                    },
                    taskRan::countDown,
                    taskError::set);

            check(taskRan.await(2, TimeUnit.SECONDS), "task update must run while snooze is stalled");
            check(taskFinished.await(2, TimeUnit.SECONDS), "task update must finish while snooze is stalled");
            check(taskFinishCount.get() == 1, "task update must call pending.finish() once");
            check(taskError.get() == null, "task update should not error");
            check(snoozeFinishCount.get() == 0, "task update must complete before stalled snooze returns");

            // Notice checks also remain unblocked while snooze is stalled.
            CountDownLatch noticeFinished = new CountDownLatch(1);
            dispatch.dispatchNoticeCheck(noticeFinished::countDown, () -> {}, taskError::set);
            check(noticeFinished.await(2, TimeUnit.SECONDS), "notice check must finish while snooze is stalled");
            check(snoozeFinishCount.get() == 0, "notice check must complete before stalled snooze returns");

            releaseSnooze.countDown();
            check(snoozeFinished.await(2, TimeUnit.SECONDS), "snooze should finish after release");
            check(snoozeFinishCount.get() == 1, "snooze must call pending.finish() exactly once");
            check(snoozeError.get() == null, "released snooze should not error");
        }
    }

    private static void snoozeTimeoutFinishesOnceAndInterrupts() throws Exception {
        try (TaskNotificationDispatch dispatch = createDispatch(500)) {
            CountDownLatch snoozeStarted = new CountDownLatch(1);
            CountDownLatch interruptedLatch = new CountDownLatch(1);
            CountDownLatch allowExit = new CountDownLatch(1);
            CountDownLatch actionExited = new CountDownLatch(1);
            CountDownLatch pendingFinished = new CountDownLatch(1);
            AtomicInteger finishCount = new AtomicInteger();
            AtomicInteger errorCount = new AtomicInteger();
            AtomicReference<Throwable> errorRef = new AtomicReference<>();

            dispatch.dispatchSnooze(
                    () -> {
                        finishCount.incrementAndGet();
                        pendingFinished.countDown();
                    },
                    remainingMs -> {
                        check(remainingMs > 0 && remainingMs <= 500, "bounded snooze timeout passed to IPC");
                        snoozeStarted.countDown();
                        try {
                            new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            interruptedLatch.countDown();
                            // Simulate a slow cleanup after timeout before the worker finally returns.
                            allowExit.await(5, TimeUnit.SECONDS);
                            throw interrupted;
                        } finally {
                            actionExited.countDown();
                        }
                    },
                    failure -> {
                        errorCount.incrementAndGet();
                        errorRef.set(failure);
                    });

            check(snoozeStarted.await(2, TimeUnit.SECONDS), "snooze should start");
            check(pendingFinished.await(2, TimeUnit.SECONDS), "pending.finish() must run at broadcast timeout");
            check(interruptedLatch.await(2, TimeUnit.SECONDS), "stalled snooze worker should be interrupted");
            check(finishCount.get() == 1, "pending.finish() called once on timeout");
            check(errorRef.get() instanceof TimeoutException, "timeout should be reported");

            allowExit.countDown();
            check(actionExited.await(2, TimeUnit.SECONDS), "snooze worker should unwind");
            // The same worker reaches the next action only after the timed-out action's finally block.
            CountDownLatch subsequentFinished = new CountDownLatch(1);
            dispatch.dispatchSnooze(subsequentFinished::countDown, remainingMs -> {}, failure -> {});
            check(subsequentFinished.await(2, TimeUnit.SECONDS), "worker should finish the next action after timeout");
            check(finishCount.get() == 1, "pending.finish() must remain exactly once after late worker exit");
            check(errorCount.get() == 1, "timeout error should not be double-reported on watchdog interrupt");
        }
    }

    private static void queuedSnoozeAfterDeadlineSkipsStaleIpc() throws Exception {
        try (TaskNotificationDispatch dispatch = createDispatch(500)) {
            CountDownLatch firstStarted = new CountDownLatch(1);
            CountDownLatch releaseFirst = new CountDownLatch(1);
            CountDownLatch firstFinished = new CountDownLatch(1);
            CountDownLatch secondFinished = new CountDownLatch(1);
            AtomicBoolean secondRan = new AtomicBoolean(false);
            AtomicInteger secondFinishCount = new AtomicInteger();

            dispatch.dispatchSnooze(
                    firstFinished::countDown,
                    remainingMs -> {
                        firstStarted.countDown();
                        // Ignore interruption until test releases, simulating an uninterruptible syscall.
                        while (true) {
                            try {
                                if (releaseFirst.await(5, TimeUnit.SECONDS)) break;
                            } catch (InterruptedException ignored) {
                            }
                        }
                    },
                    failure -> {});
            check(firstStarted.await(2, TimeUnit.SECONDS), "first snooze should start");

            dispatch.dispatchSnooze(
                    () -> {
                        secondFinishCount.incrementAndGet();
                        secondFinished.countDown();
                    },
                    remainingMs -> secondRan.set(true),
                    failure -> {});

            check(firstFinished.await(2, TimeUnit.SECONDS), "first snooze broadcast should finish at timeout");
            check(secondFinished.await(2, TimeUnit.SECONDS), "queued snooze broadcast should finish at timeout");
            releaseFirst.countDown();

            // Verify a third broadcast still runs cleanly after the worker is freed.
            CountDownLatch thirdFinished = new CountDownLatch(1);
            AtomicBoolean thirdRan = new AtomicBoolean(false);
            dispatch.dispatchSnooze(
                    thirdFinished::countDown,
                    remainingMs -> thirdRan.set(true),
                    failure -> {});
            check(thirdFinished.await(2, TimeUnit.SECONDS), "worker should recover after stalled snooze");
            check(thirdRan.get(), "subsequent snooze should run after worker recovers");
            check(!secondRan.get(), "expired queued snooze must not run stale IPC after broadcast finished");
            check(secondFinishCount.get() == 1, "queued snooze must call pending.finish() once");
        }
    }

    private static void errorAndRejectionPathsPreservePendingFinish() throws Exception {
        try (TaskNotificationDispatch dispatch = createDispatch(2_000)) {
            CountDownLatch snoozeFinished = new CountDownLatch(1);
            AtomicInteger snoozeFinishCount = new AtomicInteger();
            AtomicReference<Throwable> snoozeError = new AtomicReference<>();
            dispatch.dispatchSnooze(
                    () -> {
                        snoozeFinishCount.incrementAndGet();
                        snoozeFinished.countDown();
                    },
                    remainingMs -> {
                        throw new IOException("broker unavailable");
                    },
                    snoozeError::set);
            check(snoozeFinished.await(2, TimeUnit.SECONDS), "failed snooze must finish");
            check(snoozeFinishCount.get() == 1, "failed snooze calls pending.finish() once");
            check(snoozeError.get() instanceof IOException, "snooze IOException forwarded to error handler");

            CountDownLatch taskFinished = new CountDownLatch(1);
            AtomicInteger taskFinishCount = new AtomicInteger();
            AtomicReference<Throwable> taskError = new AtomicReference<>();
            dispatch.dispatchTaskUpdate(
                    () -> {
                        taskFinishCount.incrementAndGet();
                        taskFinished.countDown();
                    },
                    () -> {
                        throw new IllegalStateException("task error");
                    },
                    taskError::set);
            check(taskFinished.await(2, TimeUnit.SECONDS), "failed task update must finish");
            check(taskFinishCount.get() == 1, "failed task update calls pending.finish() once");
            check(taskError.get() instanceof IllegalStateException, "task update error forwarded");
        }

        // Rejected executors must still finish pending broadcasts synchronously without leaking.
        ExecutorService shutNotice = Executors.newSingleThreadExecutor();
        ExecutorService shutTask = Executors.newSingleThreadExecutor();
        ExecutorService shutSnooze = Executors.newSingleThreadExecutor();
        ScheduledExecutorService liveTimeouts = Executors.newSingleThreadScheduledExecutor();
        shutNotice.shutdownNow();
        shutTask.shutdownNow();
        shutSnooze.shutdownNow();
        try (TaskNotificationDispatch rejected =
                new TaskNotificationDispatch(shutNotice, shutTask, shutSnooze, liveTimeouts, 1_000)) {
            AtomicInteger snoozeFinishes = new AtomicInteger();
            AtomicReference<Throwable> snoozeErr = new AtomicReference<>();
            rejected.dispatchSnooze(snoozeFinishes::incrementAndGet, ms -> {}, snoozeErr::set);
            check(snoozeFinishes.get() == 1, "rejected snooze must call pending.finish() once");
            check(snoozeErr.get() instanceof RejectedExecutionException, "rejected snooze error reported");

            AtomicInteger taskFinishes = new AtomicInteger();
            AtomicReference<Throwable> taskErr = new AtomicReference<>();
            rejected.dispatchTaskUpdate(taskFinishes::incrementAndGet, () -> {}, taskErr::set);
            check(taskFinishes.get() == 1, "rejected task update must call pending.finish() once");
            check(taskErr.get() instanceof RejectedExecutionException, "rejected task update error reported");

            AtomicInteger noticeFinishes = new AtomicInteger();
            AtomicReference<Throwable> noticeErr = new AtomicReference<>();
            rejected.dispatchNoticeCheck(noticeFinishes::incrementAndGet, () -> {}, noticeErr::set);
            check(noticeFinishes.get() == 1, "rejected notice check must call pending.finish() once");
            check(noticeErr.get() instanceof RejectedExecutionException, "rejected notice check error reported");
        }
    }

    public static void main(String[] args) throws Exception {
        check(TaskNotificationDispatch.SNOOZE_TIMEOUT_MS > 0
                && TaskNotificationDispatch.SNOOZE_TIMEOUT_MS <= 8_000,
                "default snooze timeout must stay well within broadcast ANR limit");
        stalledSnoozeDoesNotBlockTaskUpdate();
        snoozeTimeoutFinishesOnceAndInterrupts();
        queuedSnoozeAfterDeadlineSkipsStaleIpc();
        errorAndRejectionPathsPreservePendingFinish();
        System.out.println("TaskNotificationDispatchTest: " + checks + " checks passed");
    }
}
