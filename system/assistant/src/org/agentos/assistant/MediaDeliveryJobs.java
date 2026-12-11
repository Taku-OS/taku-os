package org.agentos.assistant;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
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
    private static final long EARLY_CANCEL_NANOS = TimeUnit.SECONDS.toNanos(30);

    interface Work<T> { T run() throws Exception; }
    record Outcome<T>(T result, Exception failure) { }
    record Caller(int uid, String thread) { }
    private record Request(int uid, String id) { }

    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            MAX_ACTIVE, MAX_ACTIVE, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(MAX_ACTIVE),
            work -> {
                Thread thread = new Thread(work, "media-delivery");
                thread.setDaemon(true);
                return thread;
            });
    private final Set<Caller> active = new HashSet<>();
    private final Set<String> targets = new HashSet<>();
    private final LinkedHashMap<String, Job<T>> jobs = new LinkedHashMap<>();
    private final LinkedHashMap<Request, Long> earlyCancels = new LinkedHashMap<>();

    private static final class Job<T> {
        final Caller caller;
        final String target;
        Thread worker;
        boolean canceled;
        Outcome<T> outcome;
        long finishedAt;

        Job(Caller caller, String target) {
            this.caller = caller;
            this.target = target;
        }
    }

    MediaDeliveryJobs() { workers.allowCoreThreadTimeOut(true); }

    synchronized String start(Caller caller, String id, String target, Work<T> work) throws MediaDownload.Rejected {
        expire();
        if (earlyCancels.remove(new Request(caller.uid(), id)) != null)
            throw new MediaDownload.Rejected("MEDIA_CANCELLED");
        if (jobs.containsKey(id)) throw new MediaDownload.Rejected("MEDIA_JOB_ID_IN_USE");
        if (active.contains(caller)) throw new MediaDownload.Rejected("MEDIA_CALLER_BUSY");
        if (targets.contains(target)) throw new MediaDownload.Rejected("MEDIA_TARGET_BUSY");
        if (active.size() >= MAX_ACTIVE) throw new MediaDownload.Rejected("MEDIA_DELIVERY_BUSY");
        evictReceipt(caller);
        Job<T> job = new Job<>(caller, target);
        jobs.put(id, job);
        active.add(caller);
        targets.add(target);
        try {
            workers.execute(() -> run(job, work));
        } catch (RejectedExecutionException rejected) {
            active.remove(caller);
            targets.remove(target);
            jobs.remove(id);
            throw new MediaDownload.Rejected("MEDIA_DELIVERY_BUSY");
        }
        return id;
    }

    synchronized Outcome<T> status(int uid, String id) throws MediaDownload.Rejected {
        return requireJob(uid, id).outcome;
    }

    synchronized boolean cancel(int uid, String id) throws MediaDownload.Rejected {
        return cancel(uid, id, false);
    }

    synchronized boolean cancel(int uid, String id, boolean canPrecedeSubmission) throws MediaDownload.Rejected {
        expire();
        if (canPrecedeSubmission && !jobs.containsKey(id)) {
            // A cancelled submit can reach the provider concurrently with this call.
            earlyCancels.put(new Request(uid, id), System.nanoTime());
            if (earlyCancels.size() > MAX_RECEIPTS) earlyCancels.remove(earlyCancels.keySet().iterator().next());
            return true;
        }
        Job<T> job = requireJob(uid, id);
        if (job.outcome != null) return false;
        job.canceled = true;
        if (job.worker != null) job.worker.interrupt();
        return true;
    }

    private Job<T> requireJob(int uid, String id) throws MediaDownload.Rejected {
        expire();
        Job<T> job = jobs.get(id);
        if (job == null || job.caller.uid() != uid) throw new MediaDownload.Rejected("MEDIA_JOB_NOT_FOUND");
        return job;
    }

    private void run(Job<T> job, Work<T> work) {
        T result = null;
        Exception failure = null;
        try {
            synchronized (this) {
                if (job.canceled) throw new InterruptedException();
                job.worker = Thread.currentThread();
            }
            result = work.run();
        } catch (Exception error) {
            failure = error;
        } finally {
            synchronized (this) {
                if (job.canceled || failure instanceof InterruptedException) {
                    failure = new MediaDownload.Rejected("MEDIA_CANCELLED");
                    result = null;
                } else if (result == null && failure == null) {
                    failure = new MediaDownload.Rejected("MEDIA_DELIVERY_FAILED");
                }
                job.worker = null;
                job.outcome = new Outcome<>(result, failure);
                job.finishedAt = System.nanoTime();
                active.remove(job.caller);
                targets.remove(job.target);
            }
        }
    }

    private void expire() {
        long now = System.nanoTime();
        jobs.values().removeIf(job -> job.outcome != null && now - job.finishedAt > RECEIPT_NANOS);
        earlyCancels.values().removeIf(time -> now - time > EARLY_CANCEL_NANOS);
    }

    private void evictReceipt(Caller caller) {
        String oldest = null;
        String oldestForCaller = null;
        int callerReceipts = 0;
        for (Map.Entry<String, Job<T>> entry : jobs.entrySet()) {
            Job<T> job = entry.getValue();
            if (job.outcome == null) continue;
            if (oldest == null) oldest = entry.getKey();
            if (job.caller.equals(caller)) {
                if (oldestForCaller == null) oldestForCaller = entry.getKey();
                callerReceipts++;
            }
        }
        if (callerReceipts >= MAX_CALLER_RECEIPTS) jobs.remove(oldestForCaller);
        else if (jobs.size() >= MAX_RECEIPTS) jobs.remove(oldest);
    }
}
