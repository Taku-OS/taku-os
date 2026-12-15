package org.agentos.assistant;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.json.JSONException;
import org.json.JSONObject;

/** Runs Google API work outside Binder and retains bounded, caller-owned results. */
final class CalendarJobs {
    private static final int MAX_RESULTS = 32;
    private static final long RESULT_TTL = TimeUnit.MINUTES.toNanos(5);

    enum Kind { FREE_BUSY, RESPOND, OAUTH_COMPLETE }

    private static final class Job {
        final int uid;
        JSONObject result;
        long completedAt;

        Job(int uid) { this.uid = uid; }
    }

    private final Map<String, Job> jobs = new LinkedHashMap<>();
    private final EnumSet<Kind> active = EnumSet.noneOf(Kind.class);
    private final ExecutorService workers = Executors.newFixedThreadPool(Kind.values().length, task -> {
        Thread worker = new Thread(task, "taku-calendar-network");
        worker.setDaemon(true);
        return worker;
    });

    static Kind kind(String method, JSONObject input) {
        return switch (method) {
            case "find_free_slots" -> input.has("emails") ? Kind.FREE_BUSY : null;
            case "respond" -> Kind.RESPOND;
            case "oauth_complete" -> Kind.OAUTH_COMPLETE;
            default -> null;
        };
    }

    synchronized JSONObject submit(int uid, Kind kind, Supplier<JSONObject> operation) throws JSONException {
        if (active.contains(kind)) throw new IllegalStateException("CALENDAR_JOB_BUSY");
        pruneExpired();
        if (jobs.size() == MAX_RESULTS) {
            // Evict the oldest unread result. Active entries are never evicted.
            String oldest = jobs.entrySet().stream().filter(entry -> entry.getValue().result != null)
                    .findFirst().orElseThrow().getKey();
            jobs.remove(oldest);
        }
        String id = UUID.randomUUID().toString();
        JSONObject pending = pending(id);
        Job job = new Job(uid);
        jobs.put(id, job);
        active.add(kind);
        workers.execute(() -> {
            JSONObject result = null;
            try {
                result = operation.get();
            } finally {
                synchronized (this) {
                    if (result == null) jobs.remove(id);
                    else {
                        job.result = result;
                        job.completedAt = System.nanoTime();
                    }
                    active.remove(kind);
                }
            }
        });
        return pending;
    }

    synchronized JSONObject status(int uid, JSONObject input) throws JSONException {
        Object value = input.opt("jobId");
        if (input.length() != 1 || !(value instanceof String id) || id.length() != 36)
            throw new IllegalArgumentException("CALENDAR_JOB_ID_INVALID");
        pruneExpired();
        Job job = jobs.get(id);
        if (job == null || job.uid != uid) throw new IllegalArgumentException("CALENDAR_JOB_NOT_FOUND");
        return job.result == null ? pending(id) : job.result;
    }

    private void pruneExpired() {
        long now = System.nanoTime();
        jobs.values().removeIf(job -> job.result != null && now - job.completedAt >= RESULT_TTL);
    }

    private static JSONObject pending(String id) throws JSONException {
        return new JSONObject().put("ok", true).put("pending", true).put("jobId", id);
    }
}
