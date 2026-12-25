package org.taku.weather;

import java.util.concurrent.Future;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** The cache and the selected location share one monitor. Network I/O never holds it. */
final class RefreshQueue {
    record Location(long version, String city, double latitude, double longitude) {}
    interface Schedule { Future<?> submit(Runnable task, long delayMs); }
    interface Forecast { String fetch(Location location) throws Exception; }

    private final Object lock;
    private final RequestInterval interval;
    private final LongSupplier clock;
    private final Schedule schedule;
    private Location queued, active;
    private Future<?> timer;

    RefreshQueue(Object lock, RequestInterval interval, LongSupplier clock, Schedule schedule) {
        this.lock = lock;
        this.interval = interval;
        this.clock = clock;
        this.schedule = schedule;
    }

    boolean fetching() { synchronized (lock) { return active != null; } }
    boolean scheduled() { synchronized (lock) { return queued != null; } }

    void request(Location target, Supplier<Location> current, Forecast forecast,
                 BiConsumer<String, String> commit, Runnable update) {
        synchronized (lock) {
            if (target.equals(active) || target.equals(queued)) return;
            if (timer != null) timer.cancel(false);
            queued = target;
            timer = schedule.submit(() -> {
                synchronized (lock) {
                    if (target != queued) return; // superseded before this worker acquired the lock
                    queued = null;
                    timer = null;
                    if (!target.equals(current.get())) return;
                    if (!interval.acquire(clock.getAsLong())) {
                        request(target, current, forecast, commit, update);
                        return;
                    }
                    active = target;
                }
                String data = null, error = "";
                try { data = forecast.fetch(target); }
                catch (Exception failure) { error = failure.getMessage() == null ? "NETWORK_ERROR" : failure.getMessage(); }
                synchronized (lock) {
                    active = null;
                    if (!target.equals(current.get())) return;
                    commit.accept(data, error);
                }
                update.run();
            }, interval.remaining(clock.getAsLong()));
        }
    }
}
