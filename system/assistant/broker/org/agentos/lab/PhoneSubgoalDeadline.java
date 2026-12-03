package org.agentos.lab;

import java.io.IOException;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

final class PhoneSubgoalDeadline {
    private static final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(
            1, work -> daemon(work, "phone-subgoal-deadline"));
    static {
        timers.setRemoveOnCancelPolicy(true);
    }

    static Thread daemon(Runnable work, String name) {
        Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        return thread;
    }

    private static final ExecutorService closing = Executors.newFixedThreadPool(10,
            work -> daemon(work, "phone-subgoal-close"));

    private static final class Cancellation {
        boolean cancelled;
        final java.util.Set<Runnable> hooks = new java.util.HashSet<>();
    }

    interface Registration extends AutoCloseable {
        void close();
    }

    private final Cancellation cancellation;
    private final LongSupplier clock;
    private final long start, end;

    PhoneSubgoalDeadline(long received, int timeoutMs) {
        this(System::nanoTime, received, received + TimeUnit.MILLISECONDS.toNanos(timeoutMs));
    }

    PhoneSubgoalDeadline(LongSupplier clock, long start, long end) {
        this(clock, start, end, new Cancellation());
    }

    private PhoneSubgoalDeadline(LongSupplier clock, long start, long end, Cancellation cancellation) {
        this.cancellation = cancellation;
        this.clock = clock;
        this.start = start;
        this.end = end;
    }

    PhoneSubgoalDeadline cap(int millis) {
        long now = clock.getAsLong();
        return new PhoneSubgoalDeadline(clock, start, now + Math.min(end - now, TimeUnit.MILLISECONDS.toNanos(millis)), cancellation);
    }

    long elapsedMs() { return TimeUnit.NANOSECONDS.toMillis(Math.max(0, clock.getAsLong() - start)); }
    boolean expired() { return end - clock.getAsLong() <= 0; }

    void check() throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        synchronized (cancellation) { if (cancellation.cancelled) throw new InterruptedException(); }
        if (expired()) throw new IOException("TIME_LIMIT");
    }

    int remainingMs() throws IOException, InterruptedException {
        check();
        return (int) Math.max(1, TimeUnit.NANOSECONDS.toMillis(end - clock.getAsLong() + 999_999));
    }

    Registration closeOnStop(Runnable close) throws InterruptedException {
        synchronized (cancellation) {
            if (cancellation.cancelled) throw new InterruptedException();
            cancellation.hooks.add(close);
        }
        var timer = onExpiry(() -> closing.execute(close));
        return () -> {
            timer.cancel(false);
            synchronized (cancellation) { cancellation.hooks.remove(close); }
        };
    }

    void cancel() {
        synchronized (cancellation) {
            cancellation.cancelled = true;
            for (Runnable hook : cancellation.hooks) closing.execute(hook);
            cancellation.hooks.clear();
        }
    }

    ScheduledFuture<?> onExpiry(Runnable work) {
        return timers.schedule(work, Math.max(0, end - clock.getAsLong()), TimeUnit.NANOSECONDS);
    }
}
