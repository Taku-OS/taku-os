package org.agentos.assistant;

import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Isolates notification broadcast queues so broker bus IPC (snooze, periodic reconciliation)
 * never blocks task-completion broadcasts, bounds snooze to the broadcast lifetime, and
 * guarantees {@code PendingResult.finish()} runs exactly once on every exit path.
 */
public final class TaskNotificationDispatch implements AutoCloseable {
    /** Well inside Android's 10-second foreground BroadcastReceiver ANR window. */
    public static final int SNOOZE_TIMEOUT_MS = 5_000;

    @FunctionalInterface
    public interface SnoozeAction {
        void run(int remainingTimeoutMs) throws Exception;
    }

    @FunctionalInterface
    public interface ErrorHandler {
        void onError(Throwable failure);
    }

    private final ExecutorService noticeChecks;
    private final ExecutorService taskCompletions;
    private final ExecutorService snoozeBus;
    private final ScheduledExecutorService timeouts;
    private final int snoozeTimeoutMs;

    public TaskNotificationDispatch(
            ExecutorService noticeChecks,
            ExecutorService taskCompletions,
            ExecutorService snoozeBus,
            ScheduledExecutorService timeouts,
            int snoozeTimeoutMs) {
        this.noticeChecks = Objects.requireNonNull(noticeChecks, "noticeChecks");
        this.taskCompletions = Objects.requireNonNull(taskCompletions, "taskCompletions");
        this.snoozeBus = Objects.requireNonNull(snoozeBus, "snoozeBus");
        this.timeouts = Objects.requireNonNull(timeouts, "timeouts");
        if (snoozeTimeoutMs <= 0) {
            throw new IllegalArgumentException("snoozeTimeoutMs must be positive");
        }
        this.snoozeTimeoutMs = snoozeTimeoutMs;
    }

    public static TaskNotificationDispatch createDefault() {
        return new TaskNotificationDispatch(
                Executors.newSingleThreadExecutor(namedThread("taku-notify-check")),
                Executors.newSingleThreadExecutor(namedThread("taku-notify-task")),
                Executors.newSingleThreadExecutor(namedThread("taku-notify-snooze")),
                Executors.newSingleThreadScheduledExecutor(namedThread("taku-notify-timeout")),
                SNOOZE_TIMEOUT_MS);
    }

    public void dispatchNoticeCheck(Runnable finish, Runnable work, ErrorHandler onError) {
        dispatchSimple(noticeChecks, finish, work, onError);
    }

    public void dispatchTaskUpdate(Runnable finish, Runnable work, ErrorHandler onError) {
        dispatchSimple(taskCompletions, finish, work, onError);
    }

    public void dispatchSnooze(Runnable finish, SnoozeAction action, ErrorHandler onError) {
        Objects.requireNonNull(finish, "finish");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(onError, "onError");

        AtomicBoolean finished = new AtomicBoolean(false);
        AtomicBoolean timedOut = new AtomicBoolean(false);
        Runnable finishOnce = () -> {
            if (finished.compareAndSet(false, true)) {
                finish.run();
            }
        };

        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(snoozeTimeoutMs);
        AtomicReference<Future<?>> taskRef = new AtomicReference<>();
        ScheduledFuture<?> watchdog;
        try {
            watchdog = timeouts.schedule(() -> {
                timedOut.set(true);
                Future<?> running = taskRef.get();
                if (running != null) {
                    running.cancel(true);
                }
                if (finished.compareAndSet(false, true)) {
                    try {
                        onError.onError(new TimeoutException("Snooze broadcast exceeded " + snoozeTimeoutMs + "ms"));
                    } finally {
                        finish.run();
                    }
                }
            }, snoozeTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (Throwable rejected) {
            try {
                onError.onError(rejected);
            } finally {
                finishOnce.run();
            }
            return;
        }

        try {
            Future<?> submitted = snoozeBus.submit(() -> {
                try {
                    int remainingMs = remainingMillis(deadlineNanos);
                    if (finished.get() || remainingMs <= 0) {
                        return;
                    }
                    action.run(remainingMs);
                } catch (Throwable failure) {
                    boolean cancelledByTimeout = failure instanceof InterruptedException && timedOut.get();
                    if (failure instanceof InterruptedException && !timedOut.get()) {
                        Thread.currentThread().interrupt();
                    }
                    if (!cancelledByTimeout) {
                        onError.onError(failure);
                    }
                } finally {
                    watchdog.cancel(false);
                    finishOnce.run();
                }
            });
            taskRef.set(submitted);
            if (finished.get()) {
                submitted.cancel(true);
            }
        } catch (Throwable rejected) {
            watchdog.cancel(false);
            try {
                onError.onError(rejected);
            } finally {
                finishOnce.run();
            }
        }
    }

    private static void dispatchSimple(ExecutorService worker, Runnable finish, Runnable work, ErrorHandler onError) {
        Objects.requireNonNull(finish, "finish");
        Objects.requireNonNull(work, "work");
        Objects.requireNonNull(onError, "onError");

        AtomicBoolean finished = new AtomicBoolean(false);
        Runnable finishOnce = () -> {
            if (finished.compareAndSet(false, true)) {
                finish.run();
            }
        };
        try {
            worker.execute(() -> {
                try {
                    work.run();
                } catch (Throwable failure) {
                    onError.onError(failure);
                } finally {
                    finishOnce.run();
                }
            });
        } catch (Throwable rejected) {
            try {
                onError.onError(rejected);
            } finally {
                finishOnce.run();
            }
        }
    }

    private static int remainingMillis(long deadlineNanos) {
        long leftNanos = deadlineNanos - System.nanoTime();
        if (leftNanos <= 0L) return 0;
        long millis = (leftNanos + 999_999L) / 1_000_000L;
        return (int) Math.min(millis, Integer.MAX_VALUE);
    }

    private static ThreadFactory namedThread(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    @Override
    public void close() {
        noticeChecks.shutdownNow();
        taskCompletions.shutdownNow();
        snoozeBus.shutdownNow();
        timeouts.shutdownNow();
    }
}
