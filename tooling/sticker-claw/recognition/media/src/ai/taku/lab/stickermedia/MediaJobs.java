package ai.taku.lab.stickermedia;

import java.io.Closeable;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.*;

/** A listing and a render can run together. One spare thread tolerates a stuck, cancelled provider. */
final class MediaJobs<T> {
    private static final int THREADS = 3;
    private static final ThreadFactory FACTORY = runnable -> {
        Thread thread = new Thread(runnable, "StickerMedia");
        thread.setDaemon(true);
        return thread;
    };
    private static final ExecutorService WORKERS = new ThreadPoolExecutor(0, THREADS, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), FACTORY);
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, FACTORY);
    static { TIMER.setRemoveOnCancelPolicy(true); }
    // Closing a remote cursor or cancelling a provider can itself block. Reserve room before admission
    // so neither the timer nor a Binder caller has to wait, even if cancellation is uncooperative.
    private static final Semaphore CLEANUP_SLOTS = new Semaphore(THREADS);
    private static final ExecutorService CLEANUP = Executors.newFixedThreadPool(THREADS, FACTORY);
    private static final long RESULT_MS = 30_000;

    interface Work<T> { T run(Deadline deadline) throws IOException; }

    static final class Deadline {
        private final long until;
        private volatile boolean cancelled;
        private volatile Closeable current;

        Deadline(long timeoutMs) {
            until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        }

        private boolean expired() { return System.nanoTime() - until >= 0; }

        void check() throws IOException {
            if (cancelled || Thread.currentThread().isInterrupted()) throw new IOException("MEDIA_CANCELLED");
            if (expired()) throw new IOException("MEDIA_TIMEOUT");
        }

        // Call inside try-with-resources. If cancellation raced the open, check() fails and the
        // owner closes the resource. If a read is already blocked, cancellation closes it for us.
        void watch(Closeable source) throws IOException {
            current = source;
            check();
        }

        void unwatch() { current = null; }
    }

    private final class Job {
        final int uid;
        final String kind, key;
        final String id = UUID.randomUUID().toString();
        final Deadline deadline = new Deadline(timeoutMs);
        Runnable abort;
        Thread worker;
        ScheduledFuture<?> timer;
        T value;
        String error;

        Job(int uid, String kind, String key, Runnable abort) {
            this.uid = uid;
            this.kind = kind;
            this.key = key;
            this.abort = abort;
        }
    }

    private final String busy;
    private final long timeoutMs;
    private final LinkedHashMap<String, Job> jobs = new LinkedHashMap<>();
    private Job running;

    MediaJobs(String busy, long timeoutMs) {
        this.busy = busy;
        this.timeoutMs = timeoutMs;
    }

    synchronized String start(int uid, String kind, String key, Runnable abort, Work<T> work)
            throws FileNotFoundException {
        if (running != null || !CLEANUP_SLOTS.tryAcquire()) throw new FileNotFoundException(busy);
        Job job = new Job(uid, kind, key, abort);
        try {
            WORKERS.execute(() -> run(job, work));
        } catch (RejectedExecutionException full) {
            CLEANUP_SLOTS.release();
            throw new FileNotFoundException(busy);
        }
        // Keep at most two older results when admitting a new request.
        while (jobs.size() > 2) remove(jobs.values().iterator().next());
        jobs.put(job.id, job);
        running = job;
        job.timer = TIMER.schedule(() -> timeout(job), timeoutMs, TimeUnit.MILLISECONDS);
        return job.id;
    }

    private void run(Job job, Work<T> work) {
        synchronized (this) {
            if (running != job) return;
            job.worker = Thread.currentThread();
        }
        T value = null;
        String failure = null;
        try {
            job.deadline.check();
            value = work.run(job.deadline);
            job.deadline.check();
        } catch (IOException | RuntimeException error) {
            failure = message(error);
        } finally {
            synchronized (this) {
                if (running == job) {
                    if (job.deadline.expired()) timeout(job);
                    else {
                        CLEANUP_SLOTS.release();
                        finish(job, value, failure);
                    }
                }
            }
        }
    }

    static String message(Exception error) {
        String detail = error.getMessage();
        return detail != null && detail.matches("[A-Z_]{3,60}") ? detail : "MEDIA_READ_FAILED";
    }

    private void finish(Job job, T value, String error) {
        running = null;
        job.worker = null;
        job.abort = null;
        job.deadline.unwatch();
        job.timer.cancel(false);
        job.value = value;
        job.error = error;
        if (value == null && error == null) jobs.remove(job.id); // streamed, no result to collect
        else job.timer = TIMER.schedule(() -> cancel(job.uid, job.id), RESULT_MS, TimeUnit.MILLISECONDS);
    }

    private synchronized void timeout(Job job) {
        if (running != job) return;
        abort(job);
        finish(job, null, "MEDIA_TIMEOUT");
    }

    private void abort(Job job) {
        job.deadline.cancelled = true;
        Closeable source = job.deadline.current;
        Runnable cancel = job.abort;
        if (job.worker != null) job.worker.interrupt();
        CLEANUP.execute(() -> {
            try {
                try { cancel.run(); } catch (RuntimeException ignored) {}
                if (source != null) try { source.close(); } catch (IOException | RuntimeException ignored) {}
            } finally { CLEANUP_SLOTS.release(); }
        });
    }

    private void remove(Job job) {
        jobs.remove(job.id);
        job.timer.cancel(false);
        if (running == job) {
            abort(job);
            running = null;
        }
    }

    synchronized boolean cancel(int uid, String id) {
        Job job = jobs.get(id);
        if (job == null || uid != job.uid) return false;
        remove(job);
        return true;
    }

    synchronized void forget(String kind) {
        for (Job job : new java.util.ArrayList<>(jobs.values())) if (job.kind.equals(kind)) remove(job);
    }

    /** Pending is null. The owner consumes metadata once and takes PNG bytes in validated chunks. */
    synchronized T poll(int uid, String id, String key) throws FileNotFoundException {
        Job job = jobs.get(id);
        if (job == null || uid != job.uid || !Objects.equals(job.key, key))
            throw new FileNotFoundException("MEDIA_JOB_EXPIRED");
        if (running == job) return null;
        if (job.error != null) {
            remove(job);
            if ("STICKER_GRANT_REQUIRED".equals(job.error)) throw new SecurityException(job.error);
            throw new FileNotFoundException(job.error);
        }
        return job.value;
    }
}
