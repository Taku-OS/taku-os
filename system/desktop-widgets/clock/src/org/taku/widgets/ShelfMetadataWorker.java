package org.taku.widgets;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Reconcile the current slots on a serial worker. At most one follow-up can be queued. */
final class ShelfMetadataWorker {
    interface Timer { Runnable schedule(Runnable work, long delayMs); }

    private final Timer timer;
    private Runnable cancel;
    private long generation;

    ShelfMetadataWorker(Timer timer) { this.timer = timer; }

    static ShelfMetadataWorker create() {
        ScheduledThreadPoolExecutor network = new ScheduledThreadPoolExecutor(1);
        network.setRemoveOnCancelPolicy(true);
        return new ShelfMetadataWorker((work, delay) -> {
            ScheduledFuture<?> next = network.schedule(work, delay, TimeUnit.MILLISECONDS);
            return () -> next.cancel(false);
        });
    }

    synchronized void wake(LongSupplier reconcile) {
        if (cancel != null) cancel.run();
        schedule(reconcile, 0);
    }

    private void schedule(LongSupplier reconcile, long delayMs) {
        long ticket = ++generation;
        cancel = timer.schedule(() -> {
            synchronized (this) {
                if (ticket != generation) return;
                cancel = null;
            }
            long delay = reconcile.getAsLong();
            synchronized (this) {
                if (ticket == generation && delay != Long.MAX_VALUE) schedule(reconcile, delay);
            }
        }, delayMs);
    }
}
