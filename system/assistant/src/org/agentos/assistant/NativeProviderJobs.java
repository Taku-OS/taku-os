package org.agentos.assistant;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Short-lived provider tickets. Only the authorizing UID can poll or cancel its operation.
 * Never wait for the worker, or run provider code, while holding the bookkeeping lock. */
public final class NativeProviderJobs {
    private static final long RETAIN_NS = TimeUnit.MINUTES.toNanos(2);
    private static final int RETAIN_COUNT = 16;
    private static final ThreadLocal<Job> CURRENT = new ThreadLocal<>();
    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final Executor workers;
    private final int capacity, perCaller;

    private static final class Job {
        final int uid;
        final String resource;
        final boolean cancellable;
        final String id = UUID.randomUUID().toString();
        Thread runner;
        volatile boolean cancelled;
        long finished;
        JSONObject result;
        Exception failure;
        Job(int uid, String resource, boolean cancellable) {
            this.uid = uid; this.resource = resource; this.cancellable = cancellable;
        }
    }

    public NativeProviderJobs(String name, int capacity, int perCaller) {
        this(pool(name, capacity), capacity, perCaller);
    }

    /** Runs its work on {@code workers}, which must not run it on the thread that hands it over. */
    public NativeProviderJobs(Executor workers, int capacity, int perCaller) {
        this.workers = workers;
        this.capacity = capacity;
        this.perCaller = perCaller;
    }

    private static Executor pool(String name, int capacity) {
        ThreadPoolExecutor workers = new ThreadPoolExecutor(capacity, capacity, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(capacity), work -> {
                    Thread thread = new Thread(work, name);
                    thread.setDaemon(true);
                    return thread;
                });
        workers.allowCoreThreadTimeOut(true);
        return workers;
    }

    /** Link a broker callback to its submitting worker without exposing results across UIDs. */
    static String currentOperationId() {
        Job current = CURRENT.get();
        return current == null ? null : current.id;
    }

    synchronized void checkParent(String id, String resource) throws java.io.IOException {
        Job parent = jobs.get(id);
        if (parent == null || !resource.equals(parent.resource) || parent.cancelled || parent.finished != 0)
            throw new java.io.IOException("OPERATION_CANCELLED");
    }

    public static boolean handles(String method) {
        return "operation/status".equals(method) || "operation/cancel".equals(method);
    }

    /** A non-null resource is exclusive across callers until execution actually ends. */
    public synchronized JSONObject call(int uid, String method, JSONObject input, String resource,
                                        boolean cancellable, Callable<JSONObject> operation) throws Exception {
        long now = System.nanoTime();
        jobs.values().removeIf(job -> job.finished != 0 && now - job.finished >= RETAIN_NS);
        if (handles(method)) {
            Job job = jobs.get(input.optString("operationId"));
            if (job == null || job.uid != uid) throw new IllegalArgumentException("OPERATION_NOT_FOUND");
            if (job.finished != 0) {
                if (job.failure != null) throw job.failure;
                return job.result;
            }
            if ("operation/cancel".equals(method)) {
                if (!job.cancellable) throw new IllegalArgumentException("OPERATION_NOT_CANCELLABLE");
                job.cancelled = true;
                if (job.runner != null) job.runner.interrupt();
            }
            return pending(job);
        }
        int active = 0, owned = 0;
        for (Job job : jobs.values()) {
            if (job.finished != 0) continue;
            if (++active >= capacity || (job.uid == uid && ++owned >= perCaller)
                    || (resource != null && resource.equals(job.resource)))
                throw new IllegalStateException("OPERATION_BUSY");
        }
        Job job = new Job(uid, resource, cancellable);
        jobs.put(job.id, job);
        try { workers.execute(() -> run(job, operation)); }
        catch (RuntimeException rejected) {
            jobs.remove(job.id);
            throw new IllegalStateException("OPERATION_BUSY");
        }
        return pending(job);
    }

    private static JSONObject pending(Job job) throws Exception {
        return new JSONObject().put("pending", true).put("operationId", job.id);
    }

    /** A stream or platform callback may have consumed the worker's interrupt. */
    static void checkCancelled() throws java.io.IOException {
        Job job = CURRENT.get();
        if (Thread.currentThread().isInterrupted() || job != null && job.cancelled)
            throw new java.io.IOException("OPERATION_CANCELLED");
    }

    private void run(Job job, Callable<JSONObject> operation) {
        JSONObject result = null;
        Exception failure = null;
        try {
            synchronized (this) {
                if (job.cancelled) throw new InterruptedException();
                job.runner = Thread.currentThread();
            }
            CURRENT.set(job);
            result = operation.call();
            if (result.toString().getBytes(StandardCharsets.UTF_8).length > 450_000)
                throw new IllegalArgumentException("RESULT_TOO_LARGE_NARROW_QUERY");
        } catch (Exception error) {
            failure = error;
        } finally {
            synchronized (this) {
                CURRENT.remove();
                job.runner = null;
                job.finished = System.nanoTime();
                if (failure != null && job.cancelled) job.failure = new IllegalStateException("OPERATION_CANCELLED");
                else if (failure != null) job.failure = failure;
                else if (result == null) job.failure = new IllegalStateException("OPERATION_FAILED");
                else job.result = result;
                // Limit cached results independently of the number of live reservations.
                int finished = 0;
                Job oldest = null;
                for (Job entry : jobs.values()) if (entry.finished != 0) {
                    finished++;
                    if (oldest == null || entry.finished < oldest.finished) oldest = entry;
                }
                if (finished > RETAIN_COUNT) jobs.remove(oldest.id);
            }
        }
    }
}
