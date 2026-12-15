package org.agentos.memory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Model the SQLiteOpenHelper monitor without opening a device database. */
public final class NudgeLinesHostTests {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static <T> FutureTask<T> start(java.util.concurrent.Callable<T> action) {
        FutureTask<T> task = new FutureTask<>(action);
        Thread thread = new Thread(task, "nudge-cache-check");
        thread.setDaemon(true);
        thread.start();
        return task;
    }

    public static void main(String[] args) throws Exception {
        Object store = new Object();
        AtomicInteger reads = new AtomicInteger();
        var first = Map.entry(1L, "old reminder");
        var second = Map.entry(2L, "new reminder");
        CountDownLatch loading = new CountDownLatch(1), saving = new CountDownLatch(1);
        var cache = new MemoryStore.NudgeLines(store, () -> {
            check(Thread.holdsLock(store), "cold load must use the SQLite helper monitor");
            reads.incrementAndGet();
            loading.countDown();
            try {
                check(saving.await(5, TimeUnit.SECONDS), "writer never started");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            synchronized (store) { // getReadableDatabase() reacquires this same monitor.
                return new ArrayList<>(List.of(first));
            }
        });
        var reader = start(cache::get);
        var writer = start(() -> {
            check(loading.await(5, TimeUnit.SECONDS), "cache load never started");
            saving.countDown();
            synchronized (store) { // saveNudge() already holds the store monitor.
                cache.saved(1L, lines -> lines.add(second));
            }
            return null;
        });
        var original = reader.get(6, TimeUnit.SECONDS);
        writer.get(6, TimeUnit.SECONDS);
        check(original.equals(List.of(first)), "an earlier snapshot must not change");
        synchronized (store) {
            var warm = start(cache::get).get(5, TimeUnit.SECONDS);
            check(warm.equals(List.of(first, second)), "warm read must see the concurrent save without locking");
        }
        cache.saved(2L, lines -> {});
        check(cache.get().equals(List.of(second)), "expired lines must be pruned");
        check(reads.get() == 1, "the database must only be scanned once");
        System.out.println("NudgeLinesHostTests passed");
    }
}
