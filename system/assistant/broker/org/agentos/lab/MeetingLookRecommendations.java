package org.agentos.lab;

import org.json.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** A bounded, tool-free structured turn on the user's existing Taku Agent runtime. */
final class MeetingLookRecommendations {
    private static final long LIMIT_MS = 40_000L, RETAIN_MS = 120_000L, CANCEL_GRACE_MS = 5_000L;
    private static final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private static final Map<String, Job> threads = new ConcurrentHashMap<>();
    private static final LinkedHashMap<String, Retired> retired = new LinkedHashMap<>();
    private static final LinkedHashMap<String, Long> cancelledRequests = new LinkedHashMap<>();
    private static final ScheduledThreadPoolExecutor cleanup = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "meeting-look-agent-cleanup"); t.setDaemon(true); return t;
    });
    private static final ExecutorService cleanupIo = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "meeting-look-agent-unsubscribe"); t.setDaemon(true); return t;
    });
    static { cleanup.setRemoveOnCancelPolicy(true); }

    private static final class Retired {
        final Job job; final long until;
        Retired(Job job, long until) { this.job = job; this.until = until; }
    }

    static final class Job {
        final String id; final long deadline;
        final CompletableFuture<String> done = new CompletableFuture<>();
        volatile String thread = "", turn = "", text = "";
        volatile boolean cancelled, terminal, unsubscribing, turnSubmitted;
        volatile String interruptTurn = "";
        ScheduledFuture<?> cancelCleanup;
        Job(String id, long deadline) { this.id = id; this.deadline = deadline; }
        boolean active() { return !cancelled && System.nanoTime() < deadline; }
        synchronized void cancel(String code) {
            if (!cancelled) {
                cancelled = true; done.completeExceptionally(new IOException(code));
                // Lost terminal events must not permanently occupy a recommendation slot. Keep exact
                // ownership through a bounded unsubscribe, then retain it as a late-event tombstone.
                cancelCleanup = cleanup.schedule(() -> {
                    interruptTurn = ""; interrupt(this); unsubscribe(this);
                }, CANCEL_GRACE_MS, TimeUnit.MILLISECONDS);
            }
            interrupt(this);
        }
    }

    static JSONObject control(JSONObject input) throws Exception {
        String action = input.optString("action");
        if (action.equals("route")) return route();
        String id = input.optString("requestId");
        if (!id.matches("[a-f0-9]{32}")) throw new IOException("invalid_request");
        if (action.equals("cancel")) {
            synchronized (jobs) {
                cancelledRequests.put(id, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RETAIN_MS));
                while (cancelledRequests.size() > 64) cancelledRequests.remove(cancelledRequests.keySet().iterator().next());
            }
            Job job = jobs.get(id); if (job != null) job.cancel("cancelled");
            return new JSONObject().put("cancelled", true);
        }
        if (!action.equals("run")) throw new IOException("invalid_request");
        String prompt = input.optString("prompt");
        if (prompt.isBlank() || prompt.length() > 7000) throw new IOException("invalid_request");
        Job job;
        synchronized (jobs) {
            cancelledRequests.entrySet().removeIf(e -> e.getValue() <= System.nanoTime());
            if (cancelledRequests.containsKey(id)) throw new IOException("cancelled");
            if (jobs.size() >= 8 || jobs.containsKey(id)
                    || jobs.values().stream().filter(j -> !j.done.isDone()).count() >= 2) throw new IOException("busy");
            job = new Job(id, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LIMIT_MS)); jobs.put(id, job);
        }
        ScheduledFuture<?> timer = cleanup.schedule(() -> job.cancel("timeout"), LIMIT_MS, TimeUnit.MILLISECONDS);
        try {
            JSONObject selected = route(); requireActive(job);
            JSONObject start = new JSONObject().put("cwd", "/data/local/agentos/work")
                    .put("baseInstructions", "You are Taku's clothing recommendation assistant. Return only the requested structured JSON. You cannot use tools or perform actions.")
                    .put("ephemeral", true).put("dynamicTools", new JSONArray()).put("config", MemoryGen.lean())
                    .put("approvalPolicy", "never").put("sandbox", "read-only");
            // Deliberately omit model: CodexAppServer applies the same selection as normal Taku conversations.
            JSONObject started = call(job, "thread/start", start);
            requireActive(job);
            String used = started.optString("model");
            if (used.isBlank() || !used.equals(selected.getString("model"))) throw new IOException("route_changed");
            JSONObject turn = call(job, "turn/start", new JSONObject().put("threadId", job.thread)
                    .put("input", new JSONArray().put(new JSONObject().put("type", "text").put("text", prompt)))
                    .put("outputSchema", schema()).put("effort", "low").put("approvalPolicy", "never")
                    .put("sandboxPolicy", new JSONObject().put("type", "readOnly")));
            JSONObject actualTurn = turn.optJSONObject("turn");
            if (actualTurn != null) setTurn(job, actualTurn.optString("id"));
            String text = job.done.get(remaining(job), TimeUnit.MILLISECONDS);
            requireActive(job);
            JSONObject current = route();
            if (!selected.getString("id").equals(current.getString("id"))
                    || selected.getLong("revision") != current.getLong("revision")) throw new IOException("route_changed");
            return new JSONObject().put("text", text).put("model", selected.getString("id"))
                    .put("revision", selected.getLong("revision"));
        } catch (Exception failure) {
            job.cancel(failure instanceof TimeoutException ? "timeout" : "generation_failed"); throw failure;
        } finally {
            timer.cancel(false);
            if (job.terminal || !job.turnSubmitted) unsubscribe(job);
            else job.cancel("cancelled");
            // Cancellation retains ownership until terminal or the bounded unsubscribe fallback.
            if (job.thread.isEmpty()) cleanup.schedule(() -> { if (!threads.containsValue(job)) jobs.remove(id, job); }, RETAIN_MS, TimeUnit.MILLISECONDS);
        }
    }

    private static long remaining(Job job) throws IOException {
        long ms = TimeUnit.NANOSECONDS.toMillis(job.deadline - System.nanoTime());
        if (ms <= 0) throw new IOException("timeout"); return Math.max(1, ms);
    }
    private static void requireActive(Job job) throws IOException {
        if (!job.active()) throw new IOException(job.cancelled ? "cancelled" : "timeout");
    }
    static JSONObject route() throws Exception {
        NativeBridge.Call call = new NativeBridge.Call("taku/meetingLookRoute", new JSONObject());
        if (!NativeBridge.enqueue(call)) throw new IOException("busy");
        return call.result.get(8, TimeUnit.SECONDS);
    }
    private static JSONObject call(Job job, String method, JSONObject params) throws Exception {
        requireActive(job);
        NativeBridge.Call call = new NativeBridge.Call(method, params);
        if(method.equals("thread/start"))MeetingLookBridge.bind(call, job.id);
        if (method.equals("thread/start") || method.equals("turn/start")) call.workspaceGuard = () -> requireActive(job);
        if (method.equals("turn/start")) {
            job.turnSubmitted = true;
            call.result.whenComplete((value, failure) -> {
                if (failure != null && !call.nativeSent) {
                    job.turnSubmitted = false;
                    if (job.cancelled) unsubscribe(job);
                }
            });
        }
        try {
            if (!NativeBridge.enqueue(call)) throw new IOException("busy");
        } catch (Exception failure) {
            if (method.equals("turn/start") && !call.nativeSent) job.turnSubmitted = false;
            throw failure;
        }
        return call.result.get(Math.min(8_000L, remaining(job)), TimeUnit.MILLISECONDS);
    }

    /** Called before the normal response observer can project a new thread. No user input has been sent yet. */
    static void created(NativeBridge.Call call, JSONObject result) throws Exception {
        String requestId = MeetingLookBridge.requestId(call);
        if (!call.method.equals("thread/start") || requestId.isEmpty()) return;
        Job job = jobs.get(requestId); JSONObject thread = result.optJSONObject("thread");
        if (job == null || thread == null) return;
        job.thread = thread.getString("id"); threads.put(job.thread, job);
        // A thread/started notification can precede its RPC response. Remove only this empty owned projection,
        // before the first user text is submitted; subsequent events are excluded by exact thread identity.
        try { MeetingLookBridge.forgetProjection(job.thread); }
        catch (Exception unavailable) { job.cancel("unavailable"); }
        if (!job.active()) { job.cancel("cancelled"); unsubscribe(job); }
    }
    static boolean owns(String thread) {
        if (thread == null || thread.isEmpty()) return false;
        if (threads.containsKey(thread)) return true;
        synchronized (retired) {
            long now = System.nanoTime(); retired.entrySet().removeIf(e -> e.getValue().until <= now);
            return retired.containsKey(thread);
        }
    }
    private static Job ownedJob(String thread) {
        Job job = threads.get(thread); if (job != null) return job;
        synchronized (retired) {
            Retired previous = retired.get(thread);
            return previous != null && previous.until > System.nanoTime() ? previous.job : null;
        }
    }
    static void event(JSONObject event) throws Exception {
        JSONObject params = event.optJSONObject("params"); if (params == null) return;
        Job job = ownedJob(params.optString("threadId")); if (job == null) return;
        String method = event.optString("method");
        JSONObject turn = params.optJSONObject("turn");
        String turnId = turn == null ? params.optString("turnId") : turn.optString("id");
        if (method.equals("turn/started")) {
            setTurn(job, turnId);
            if (NativeBridge.admissions.turnStarted(job.thread) == WorkspaceAdmissions.TurnStart.REJECTED)
                job.cancel("cancelled");
            return;
        }
        if (!job.turn.isEmpty() && !turnId.isEmpty() && !job.turn.equals(turnId)) return;
        if (method.equals("item/completed")) {
            JSONObject item = params.optJSONObject("item");
            if (item != null && "agentMessage".equals(item.optString("type"))
                    && !"commentary".equals(item.optString("phase"))) {
                String text = item.optString("text");
                if (text.length() > 4096) job.cancel("invalid_model_response"); else job.text = text;
            }
        } else if (method.equals("turn/completed")) {
            job.terminal = true;
            if (turn != null && "completed".equals(turn.optString("status")) && job.active()) job.done.complete(job.text);
            else job.cancel("generation_failed");
            if (job.cancelled) unsubscribe(job);
        }
    }
    private static void setTurn(Job job, String turn) {
        if (turn.isEmpty()) return;
        if (!job.turn.isEmpty() && !job.turn.equals(turn)) { job.cancel("generation_failed"); return; }
        job.turn = turn; if (!job.active()) job.cancel("cancelled");
    }
    static void reject(String thread) { Job job = ownedJob(thread); if (job != null) job.cancel("invalid_model_response"); }
    private static synchronized void interrupt(Job job) {
        if (job.thread.isEmpty() || job.turn.isEmpty() || job.terminal) return;
        if (job.turn.equals(job.interruptTurn)) return;
        try {
            String turn = job.turn;
            NativeBridge.Call call = new NativeBridge.Call("turn/interrupt", new JSONObject().put("threadId", job.thread).put("turnId", turn));
            if (NativeBridge.enqueue(call)) {
                job.interruptTurn = turn;
                call.result.whenComplete((value, failure) -> { if (failure != null && job.interruptTurn.equals(turn)) job.interruptTurn = ""; });
            }
        }
        catch (Exception ignored) { }
    }
    private static void unsubscribe(Job job) {
        synchronized (job) { if (job.thread.isEmpty() || job.unsubscribing) return; job.unsubscribing = true; }
        cleanupIo.execute(() -> {
            try {
                NativeBridge.Call call = new NativeBridge.Call("thread/unsubscribe", new JSONObject().put("threadId", job.thread));
                if (NativeBridge.enqueue(call)) call.result.get(8, TimeUnit.SECONDS);
            } catch (Exception ignored) { }
            finally {
                synchronized (retired) {
                    retired.put(job.thread, new Retired(job, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RETAIN_MS)));
                    while (retired.size() > 64) retired.remove(retired.keySet().iterator().next());
                }
                threads.remove(job.thread, job); NativeBridge.forgetMeetingLook(job.thread);
                synchronized (job) { if (job.cancelCleanup != null) job.cancelCleanup.cancel(false); }
                synchronized (jobs) {
                    jobs.remove(job.id, job);
                    cancelledRequests.put(job.id, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(RETAIN_MS));
                    while (cancelledRequests.size() > 64) cancelledRequests.remove(cancelledRequests.keySet().iterator().next());
                }
            }
        });
    }
    static void closed() {
        for (Job job : jobs.values()) { job.cancelled = true; job.done.completeExceptionally(new IOException("unavailable")); }
        synchronized (jobs) { jobs.clear(); cancelledRequests.clear(); }
        threads.clear(); synchronized (retired) { retired.clear(); }
    }
    static JSONObject schema() throws Exception {
        JSONObject fields = new JSONObject(); JSONArray required = new JSONArray();
        for (String key : new String[]{"intent", "title", "reason", "garmentPrompt", "question"}) {
            fields.put(key, new JSONObject().put("type", "string")); required.put(key);
        }
        fields.put("intent", new JSONObject().put("type", "string").put("enum", new JSONArray().put("meeting_look").put("general").put("clarify").put("cancel")));
        return new JSONObject().put("type", "object").put("properties", fields).put("required", required).put("additionalProperties", false);
    }
}
