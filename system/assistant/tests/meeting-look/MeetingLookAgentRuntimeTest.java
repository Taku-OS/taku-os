package org.agentos.lab;

import org.json.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs production orchestration against a controlled RPC transport, never a model or device. */
public final class MeetingLookAgentRuntimeTest {
    static int checks; static final ExecutorService caller = Executors.newSingleThreadExecutor();
    static final String TEXT = "{\"intent\":\"general\",\"title\":\"\",\"reason\":\"\",\"garmentPrompt\":\"\",\"question\":\"\"}";
    static JSONObject run(String id) throws Exception {
        return MeetingLookRecommendations.control(new JSONObject().put("action", "run").put("requestId", id).put("prompt", "Quoted real user request"));
    }
    static void cancel(String id) throws Exception {
        MeetingLookRecommendations.control(new JSONObject().put("action", "cancel").put("requestId", id));
    }
    static String id(int n) { return String.format("%032x", n); }
    public static void main(String[] args) throws Exception {
        try {
            NativeBridge.reset(); JSONObject result = run(id(1));
            check(result.getString("text").equals(TEXT), "only terminal final message becomes proposal data");
            check(result.getString("model").equals("openai/current-taku-model"), "actual ordinary runtime model identity returned");
            JSONObject start = NativeBridge.lastStart;
            check(start.getBoolean("ephemeral") && start.getJSONArray("dynamicTools").length() == 0, "ephemeral thread has no dynamic tools");
            check(!start.has("model") && start.getString("sandbox").equals("read-only"), "uses Taku selection and read-only sandbox");
            check(NativeBridge.claimedBeforeText, "exact thread ownership established before submitting user text");
            JSONObject turn = NativeBridge.lastTurn;
            check(turn.getJSONObject("sandboxPolicy").getString("type").equals("readOnly"), "turn remains read-only");
            check(turn.getJSONObject("outputSchema").getJSONArray("required").length() == 5
                    && !turn.getJSONObject("outputSchema").getBoolean("additionalProperties"), "strict five-field output schema");
            String firstThread = NativeBridge.thread;
            waitFor(() -> NativeBridge.unsubscribed.contains(firstThread));
            check(MeetingLookRecommendations.owns(firstThread), "late events remain excluded after unsubscribe");
            check(AgentViews.forgotten.contains(firstThread), "early empty projection removed before input");

            NativeBridge.reset(); cancel(id(2)); fails(() -> run(id(2)), "cancelled");
            check(NativeBridge.starts.get() == 0, "cancel preceding run prevents inference entirely");

            NativeBridge.reset(); NativeBridge.holdCreation = true;
            Future<JSONObject> pending = caller.submit(() -> run(id(3)));
            waitFor(() -> NativeBridge.creation != null); cancel(id(3)); NativeBridge.releaseCreation();
            failsFuture(pending, "cancelled");
            check(NativeBridge.lastTurn == null, "cancellation during thread creation never submits text");

            NativeBridge.reset(); NativeBridge.holdTurn = true;
            Future<JSONObject> late = caller.submit(() -> run(id(4)));
            waitFor(() -> NativeBridge.turnCall != null); String cancelledThread = NativeBridge.thread;
            cancel(id(4)); NativeBridge.beginTurn("actual-late-turn");
            waitFor(() -> !NativeBridge.interrupts.isEmpty());
            JSONObject interrupted = NativeBridge.interrupts.get(0);
            check(interrupted.getString("threadId").equals(cancelledThread)
                    && interrupted.getString("turnId").equals("actual-late-turn"), "late start is interrupted by exact thread and turn");
            NativeBridge.endTurn("actual-late-turn", "interrupted"); NativeBridge.releaseTurn("actual-late-turn");
            failsFuture(late, "cancelled");

            NativeBridge.reset(); NativeBridge.holdTurn = true;
            Future<JSONObject> wrongTurn = caller.submit(() -> run(id(5)));
            waitFor(() -> NativeBridge.turnCall != null); NativeBridge.beginTurn("expected-turn"); NativeBridge.releaseTurn("expected-turn");
            NativeBridge.message("other-turn", "incorrect", "final_answer");
            NativeBridge.message("expected-turn", "commentary must not become an answer", "commentary");
            NativeBridge.message("expected-turn", TEXT, "final_answer"); NativeBridge.endTurn("expected-turn", "completed");
            check(wrongTurn.get(2, TimeUnit.SECONDS).getString("text").equals(TEXT), "different turns and commentary cannot replace final JSON");

            NativeBridge.reset(); NativeBridge.changeRoute = true;
            fails(() -> run(id(6)), "route_changed");

            NativeBridge.reset(); NativeBridge.admissions.outcome = WorkspaceAdmissions.TurnStart.REJECTED;
            fails(() -> run(id(11)), "cancelled");

            NativeBridge.reset(); NativeBridge.failTurnBeforeSend = true;
            fails(() -> run(id(9)), "busy");
            String neverSent = NativeBridge.thread;
            waitFor(() -> NativeBridge.unsubscribed.contains(neverSent));
            check(NativeBridge.interrupts.isEmpty(), "rejected enqueue does not invent an active turn to interrupt");

            NativeBridge.reset(); NativeBridge.holdTurn = true;
            Future<JSONObject> rejected = caller.submit(() -> run(id(7)));
            waitFor(() -> NativeBridge.turnCall != null); NativeBridge.beginTurn("no-tools-turn"); NativeBridge.releaseTurn("no-tools-turn");
            MeetingLookRecommendations.reject(NativeBridge.thread);
            failsFuture(rejected, "invalid_model_response");
            NativeBridge.endTurn("no-tools-turn", "interrupted");

            NativeBridge.reset(); NativeBridge.holdTurn = true;
            Future<JSONObject> noTerminal = caller.submit(() -> run(id(10)));
            waitFor(() -> NativeBridge.turnCall != null); NativeBridge.beginTurn("missing-terminal"); NativeBridge.releaseTurn("missing-terminal");
            String missingTerminalThread = NativeBridge.thread;
            cancel(id(10)); failsFuture(noTerminal, "cancelled");
            waitFor(() -> NativeBridge.unsubscribed.contains(missingTerminalThread), 8_000);
            check(MeetingLookRecommendations.owns(missingTerminalThread), "lost terminal fallback preserves private late-event ownership");
            check(NativeBridge.interrupts.size() >= 2, "bounded cleanup retries exact interruption before unsubscribe");
            java.lang.reflect.Field jobField = MeetingLookRecommendations.class.getDeclaredField("jobs"); jobField.setAccessible(true);
            waitFor(() -> !((Map<?,?>)get(jobField)).containsKey(id(10)));
            check(!((Map<?,?>)jobField.get(null)).containsKey(id(10)), "lost terminal cannot permanently occupy a job slot");
            NativeBridge.message("missing-terminal", "late content", "final_answer");
            check(MeetingLookRecommendations.owns(missingTerminalThread), "late content remains private after slot release");

            MeetingLookRecommendations.Job expired = new MeetingLookRecommendations.Job(id(8), System.nanoTime() - 1);
            check(!expired.active(), "absolute deadline cannot be extended by callbacks");
            System.out.println("MeetingLookAgentRuntimeTest: " + checks + " checks passed (controlled transport; no model or device)");
        } finally { MeetingLookRecommendations.closed(); caller.shutdownNow(); }
    }
    interface Checked { void run() throws Exception; }
    interface Condition { boolean get(); }
    static void fails(Checked work, String code) throws Exception {
        checks++; try { work.run(); throw new AssertionError("Accepted " + code); }
        catch (Exception e) { while (e.getCause() instanceof Exception) e = (Exception)e.getCause(); if (!code.equals(e.getMessage())) throw new AssertionError(code + ": " + e, e); }
    }
    static void failsFuture(Future<?> future, String code) throws Exception { fails(() -> future.get(2, TimeUnit.SECONDS), code); }
    static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    static void waitFor(Condition condition) throws Exception {
        waitFor(condition, 2_000);
    }
    static Object get(java.lang.reflect.Field field) { try { return field.get(null); } catch (Exception e) { throw new AssertionError(e); } }
    static void waitFor(Condition condition, long timeoutMs) throws Exception {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!condition.get()) { if (System.nanoTime() >= until) throw new AssertionError("Timed out"); Thread.sleep(2); }
    }
}

final class NativeBridge {
    static final class Call {
        interface Guard { void check() throws Exception; }
        final String method; final JSONObject params; String meetingLookRequestId = ""; Guard workspaceGuard; boolean nativeSent;
        final CompletableFuture<JSONObject> result = new CompletableFuture<>();
        Call(String method, JSONObject params) { this.method = method; this.params = params; }
    }
    static final class Admissions {
        WorkspaceAdmissions.TurnStart outcome = WorkspaceAdmissions.TurnStart.ADMITTED;
        WorkspaceAdmissions.TurnStart turnStarted(String thread) { return outcome; }
    }
    static final Admissions admissions = new Admissions();
    static final AtomicInteger starts = new AtomicInteger(), sequence = new AtomicInteger();
    static final List<JSONObject> interrupts = new CopyOnWriteArrayList<>();
    static final Set<String> unsubscribed = ConcurrentHashMap.newKeySet();
    static volatile boolean holdCreation, holdTurn, changeRoute, claimedBeforeText, failTurnBeforeSend;
    static volatile JSONObject lastStart, lastTurn; static volatile String thread;
    static volatile Call creation, turnCall; static int routeReads;
    static void reset() {
        starts.set(0); interrupts.clear(); unsubscribed.clear(); holdCreation = holdTurn = changeRoute = claimedBeforeText = failTurnBeforeSend = false;
        admissions.outcome = WorkspaceAdmissions.TurnStart.ADMITTED;
        lastStart = lastTurn = null; creation = turnCall = null; routeReads = 0;
    }
    static boolean enqueue(Call call) throws Exception {
        if (call.workspaceGuard != null) call.workspaceGuard.check();
        if (call.method.equals("turn/start") && failTurnBeforeSend) throw new IOException("busy");
        call.nativeSent = true;
        switch (call.method) {
            case "taku/meetingLookRoute":
                call.result.complete(new JSONObject().put("id", "openai/current-taku-model").put("model", "current-taku-model")
                        .put("revision", changeRoute && routeReads++ > 0 ? 2 : 1)); break;
            case "thread/start":
                starts.incrementAndGet(); creation = call; lastStart = call.params;
                if (!holdCreation) releaseCreation(); break;
            case "turn/start":
                turnCall = call; lastTurn = call.params; claimedBeforeText = MeetingLookRecommendations.owns(thread);
                if (!holdTurn) {
                    beginTurn("actual-turn"); releaseTurn("actual-turn");
                    message("actual-turn", "commentary", "commentary"); message("actual-turn", MeetingLookAgentRuntimeTest.TEXT, "final_answer");
                    endTurn("actual-turn", "completed");
                } break;
            case "turn/interrupt": interrupts.add(call.params); call.result.complete(new JSONObject()); break;
            case "thread/unsubscribe": unsubscribed.add(call.params.getString("threadId")); call.result.complete(new JSONObject()); break;
            default: throw new AssertionError(call.method);
        }
        return true;
    }
    static void releaseCreation() throws Exception {
        thread = "meeting-thread-" + sequence.incrementAndGet();
        JSONObject response = new JSONObject().put("thread", new JSONObject().put("id", thread)).put("model", "current-taku-model");
        MeetingLookRecommendations.created(creation, response); creation.result.complete(response);
    }
    static void releaseTurn(String id) throws Exception { turnCall.result.complete(new JSONObject().put("turn", new JSONObject().put("id", id))); }
    static void beginTurn(String id) throws Exception { event("turn/started", new JSONObject().put("turn", new JSONObject().put("id", id))); }
    static void endTurn(String id, String status) throws Exception { event("turn/completed", new JSONObject().put("turn", new JSONObject().put("id", id).put("status", status))); }
    static void message(String id, String text, String phase) throws Exception {
        event("item/completed", new JSONObject().put("turnId", id).put("item", new JSONObject().put("type", "agentMessage").put("text", text).put("phase", phase)));
    }
    static void event(String method, JSONObject params) throws Exception {
        MeetingLookRecommendations.event(new JSONObject().put("method", method).put("params", params.put("threadId", thread)));
    }
    static void forgetMeetingLook(String thread) { }
}
final class WorkspaceAdmissions {
    enum TurnStart { REJECTED, ADMITTED, HANDBACK }
}
final class AgentViews {
    static final Set<String> forgotten = ConcurrentHashMap.newKeySet();
    static void forgetMeetingLook(String thread) { forgotten.add(thread); }
}
final class MemoryGen {
    static JSONObject lean() throws Exception { return new JSONObject().put("features", new JSONObject().put("shell_tool", false)); }
}

final class MeetingLookBridge {
    static final Map<NativeBridge.Call,String> bindings=new ConcurrentHashMap<>();
    static void bind(NativeBridge.Call call,String id){bindings.put(call,id);}
    static String requestId(NativeBridge.Call call){String id=bindings.remove(call);return id==null?"":id;}
    static void forgetProjection(String id){AgentViews.forgetMeetingLook(id);}
}
