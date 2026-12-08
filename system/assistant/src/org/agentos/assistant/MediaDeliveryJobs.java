package org.agentos.assistant;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** In-process, caller-owned receipts. Only admission and status lookup take the registry lock. */
final class MediaDeliveryJobs<T> {
    private static final int MAX_ACTIVE = 4;
    private static final int MAX_RECEIPTS = 128;
    private static final int MAX_CALLER_RECEIPTS = 8;
    private static final long RECEIPT_NANOS = TimeUnit.MINUTES.toNanos(10);

    interface Work<T> { T run() throws Exception; }
    record Outcome<T>(T result, Exception failure) { }

    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            MAX_ACTIVE, MAX_ACTIVE, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_ACTIVE),
            work -> {
                Thread thread = new Thread(work, "media-delivery");
                thread.setDaemon(true);
                return thread;
            });
    private final Set<Integer> active = new HashSet<>();
    private final LinkedHashMap<String, Job<T>> jobs = new LinkedHashMap<>();

    private static final class Job<T> {
        final int uid;
        Outcome<T> outcome;
        long finishedAt;

        Job(int uid) { this.uid = uid; }
    }

    MediaDeliveryJobs() { workers.allowCoreThreadTimeOut(true); }

    synchronized String start(int uid, Work<T> work) throws MediaDownload.Rejected {
        if (active.contains(uid)) throw new MediaDownload.Rejected("MEDIA_CALLER_BUSY");
        if (active.size() >= MAX_ACTIVE) throw new MediaDownload.Rejected("MEDIA_DELIVERY_BUSY");
        expire();
        evictReceipt(uid);
        String id = UUID.randomUUID().toString();
        Job<T> job = new Job<>(uid);
        jobs.put(id, job);
        active.add(uid);
        try {
            workers.execute(() -> run(job, work));
        } catch (RejectedExecutionException rejected) {
            active.remove(uid);
            jobs.remove(id);
            throw new MediaDownload.Rejected("MEDIA_DELIVERY_BUSY");
        }
        return id;
    }

    synchronized Outcome<T> status(int uid, String id) throws MediaDownload.Rejected {
        expire();
        Job<T> job = jobs.get(id);
        if (job == null || job.uid != uid) throw new MediaDownload.Rejected("MEDIA_JOB_NOT_FOUND");
        return job.outcome;
    }

    private void run(Job<T> job, Work<T> work) {
        T result = null;
        Exception failure = null;
        try {
            result = work.run();
        } catch (Exception error) {
            failure = error;
        } finally {
            if (result == null && failure == null) failure = new MediaDownload.Rejected("MEDIA_DELIVERY_FAILED");
            synchronized (this) {
                job.outcome = new Outcome<>(result, failure);
                job.finishedAt = System.nanoTime();
                active.remove(job.uid);
            }
        }
    }

    private void expire() {
        long now = System.nanoTime();
        jobs.values().removeIf(job -> job.outcome != null && now - job.finishedAt > RECEIPT_NANOS);
    }

    private void evictReceipt(int uid) {
        String oldest = null;
        String oldestForUid = null;
        int callerReceipts = 0;
        for (Map.Entry<String, Job<T>> entry : jobs.entrySet()) {
            Job<T> job = entry.getValue();
            if (job.outcome == null) continue;
            if (oldest == null) oldest = entry.getKey();
            if (job.uid == uid) {
                if (oldestForUid == null) oldestForUid = entry.getKey();
                callerReceipts++;
            }
        }
        if (callerReceipts >= MAX_CALLER_RECEIPTS) jobs.remove(oldestForUid);
        else if (jobs.size() >= MAX_RECEIPTS) jobs.remove(oldest);
    }
}
