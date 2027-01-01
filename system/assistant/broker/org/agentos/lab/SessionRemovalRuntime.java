package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.*;
import org.json.*;

/** GUI, content calls and native callers share this removal store and its result semantics. */
final class SessionRemovalRuntime {
    private static final String TAG = "TakuSessionRemovals";
    /** For both answers of Codex together: meanwhile the conversation takes no message. */
    private static final long CODEX_ANSWER_NANOS = 5_000_000_000L;
    private static volatile SessionRemovals store;

    static synchronized void initialize() throws Exception {
        if (store != null) return;
        DedicatedScreens screens = DedicatedScreensOnDevice.shared();
        SessionRemovals value = new SessionRemovals(new File(TaskBroker.ROOT.getParentFile(), "session-removals"),
                new SessionRemovals.Backend() {
                    public Set<String> family(String root) throws Exception {
                        Set<String> result = screens.removalFamily(root);
                        // Only Codex spawns sub-agents of its own; the other runtimes' conversations must not wait for it.
                        if (RuntimeManager.isCodexThread(root)) {
                            result.addAll(PhoneSubAgents.gone(NativeBridge::askCleanupCodex, root));
                            result.addAll(screens.removalFamily(root));
                        }
                        return result;
                    }
                    public JSONArray resources(Set<String> sessions) throws Exception { return screens.removalResources(sessions); }
                    public SessionRemovals.State state(String root) throws Exception {
                        if (!RuntimeManager.isCodexThread(root)) return RuntimeManager.acpRemovalState(root);
                        SessionRemovals.State result = PhoneSubAgents.removalState(NativeBridge::askCleanupCodex, root);
                        if (result == SessionRemovals.State.ARCHIVED) NativeBridge.threadAvailability(root, "archived");
                        return result;
                    }
                    public void apply(String root, String target) throws Exception {
                        boolean codex = RuntimeManager.isCodexThread(root);
                        if (target.equals("restore")) {
                            if (codex) unarchive(root); else NativeBridge.threadAvailability(root, "current");
                            return;
                        }
                        if (codex) NativeBridge.askCleanupCodex("thread/" + target, new JSONObject().put("threadId", root));
                        NativeBridge.threadAvailability(root, target.equals("delete") ? "deleted" : "archived");
                        ProactiveEvents.purgeShared(root);
                    }
                    public void cancel(String session) throws Exception {
                        screens.removalCancelled(session);
                        // Codex ends a turn along with its conversation; the other runtimes are not told of the removal.
                        RuntimeManager.stopAcpTurn(session);
                        NativeBridge.cancelRemovedSession(session); AgentViews.remove(session);
                    }
                    public void cleanup(JSONObject resource) throws Exception { screens.cleanupRemoval(resource); }
                    public void settled(String root, String target, Set<String> sessions) throws Exception {
                        switch (target) {
                            case "delete": for (String session : sessions) ThreadActivity.forget(session); break;
                            // The list still says what an archived conversation was about; only its place on top goes.
                            case "archive": ThreadActivity.pinToTop(root, false, System.currentTimeMillis()); break;
                            case "restore":
                                NativeBridge.threadAvailability(root, "current");
                                if (RuntimeManager.isCodexThread(root)) AgentViews.saveMetadata(readThread(root));
                                // Listing skips it while this record is pending, so its own row is put back here.
                                else if (AgentViews.restoreAcp(root) == null) throw new IOException("SESSION_RESTORE_UNCONFIRMED");
                                AgentViews.index();
                        }
                    }
                    public void retireChildNotifications(String root, Set<String> sessions, long acceptedAt) throws Exception {
                        SessionRemovals.retireChildTasks(new File(TaskBroker.ROOT, "tasks"), root, sessions, acceptedAt, TaskBroker::write);
                    }
                    public void deleteCalls(String threadId) throws Exception {
                        String reply = TaskBroker.command("/system/bin/content", "call", "--uri",
                                "content://org.agentos.assistant.open-access", "--method", "live/cleanupDeletedThread",
                                "--arg", new JSONObject().put("threadId", threadId).toString());
                        int start = reply.indexOf("result=");
                        if (start < 0 || !new JSONObject(new JSONTokener(reply.substring(start + 7))).optBoolean("ok"))
                            throw new IOException("LIVE_CALL_CLEANUP_FAILED");
                    }
                    public void forget(Set<String> sessions) {
                        screens.forgetRemoved(sessions);
                        // A removed conversation's filled Vault values can no longer reach the model.
                        for (String session : sessions) VaultSecretScrubber.clearTurn(session, "");
                    }
                }, message -> android.util.Log.w(TAG, message));
        screens.removalFence(value::pending);
        store = value;
    }
    private static JSONObject readThread(String root) throws Exception {
        return NativeBridge.askCleanupCodex("thread/read", new JSONObject().put("threadId", root).put("includeTurns", false)).getJSONObject("thread");
    }
    /** Codex marks a conversation it brings back as just updated; the list keeps the time it was last used. */
    private static void unarchive(String root) throws Exception {
        long updated = ThreadListOrder.seconds(readThread(root), "updatedAt");
        JSONObject back = PhoneSubAgents.unarchive(NativeBridge::askCleanupCodex, root).getJSONObject("thread");
        ThreadActivity.restored(root, updated, ThreadListOrder.seconds(back, "updatedAt"));
    }
    private static SessionRemovals shared() throws Exception {
        SessionRemovals value = store;
        if (value == null) { initialize(); value = store; }
        return value;
    }
    static boolean pending(String session) { SessionRemovals value = store; return value != null && value.pending(session); }
    static JSONObject submit(String root, String target) throws Exception { return shared().submit(root, target); }
    static JSONObject control(JSONObject input) throws Exception {
        String action = input.optString("action", "list");
        // The Assistant asks with an action of its own: a broker from before it refuses that, and would ignore `requireIdle`.
        boolean named = action.equals("submitIdle");
        boolean archive = (named || action.equals("submit")) && input.optString("target").equals("archive");
        if (named && !archive || input.has("requireIdle") && !(archive && input.get("requireIdle") instanceof Boolean)) throw new IOException("INVALID_ARGUMENT");
        if (named || input.optBoolean("requireIdle")) return archiveIdle(input.getString("threadId"));
        if (action.equals("list")) return shared().list();
        if (action.equals("get")) return shared().query(input.getString("threadId"), input.optString("requestId"));
        if (action.equals("submit")) return submit(input.getString("threadId"), input.getString("target"));
        throw new IOException("UNKNOWN_SESSION_REMOVAL_ACTION");
    }
    /** Archives a conversation nothing runs, waits or is queued in. A refusal changes nothing and stops nothing. */
    private static JSONObject archiveIdle(String root) throws Exception {
        SessionRemovals.validate(root);
        SessionRemovals removals = shared();
        // Asked again while it is already on its way out: what still runs is being stopped, so only the receipt matters.
        if (removals.pending(root) && !removals.query(root, "").optString("target").equals("restore")) return removals.submit(root, "archive");
        String reservation = UUID.randomUUID().toString();
        try (CleanupWork.Held held = NativeBridge.lock()) {
            synchronized (NativeBridge.admissions) {
                requireIdle(root, "");
                NativeBridge.admissions.beginArchive(root, reservation);
            }
        }
        // The reservation, not a lock other conversations need, keeps work out until the record fences it.
        try {
            // Codex runs nothing in an archived conversation, and lists the queue of none.
            if (RuntimeManager.isCodexThread(root) && !AgentViews.archived(root)) {
                requireNothingInCodex(root);
                // No reservation holds back a turn Codex started from its queue; it may have been announced meanwhile.
                try (CleanupWork.Held held = NativeBridge.lock()) {
                    synchronized (NativeBridge.admissions) { requireIdle(root, reservation); }
                }
            }
            return removals.submit(root, "archive");
        } finally { NativeBridge.admissions.endArchive(root, reservation); }
    }
    /**
     * Codex starts what waits in its own queue by itself, and its thread/queue/changed says only whose queue changed, so
     * it is asked. The caller has reserved the conversation, which keeps submissions out of that queue, and holds no
     * lock: the answer comes through the event pump, which needs them.
     */
    private static void requireNothingInCodex(String root) throws Exception {
        long deadline = System.nanoTime() + CODEX_ANSWER_NANOS;
        String work;
        try (CleanupWork scope = new CleanupWork(() -> Math.max(0, (deadline - System.nanoTime()) / 1_000_000))) {
            JSONObject queue = NativeBridge.askCleanupCodex("thread/queue/list", new JSONObject().put("threadId", root).put("limit", 1));
            if (queue.getJSONArray("data").length() != 0) work = "THREAD_QUEUED";
            else if (!queue.isNull("nextCursor")) throw new IOException("The queue is not listed in full");
            // A submission leaves the queue once its turn has started; the status says so before turn/started gets here.
            else work = readThread(root).getJSONObject("status").getString("type").equals("active") ? "THREAD_BUSY" : "";
        } catch (Exception unanswered) { throw unconfirmed("Codex did not say whether " + root + " is idle", unanswered); }
        if (!work.isEmpty()) throw new IOException(work);
    }
    /**
     * The reason goes to the log only: callers are told the innermost cause of an error, and this answer has to stay the
     * same. A malformed record is not quoted, since a task holds what the user wrote.
     */
    private static IOException unconfirmed(String what, Exception reason) {
        android.util.Log.w(TAG, what + ": " + (reason instanceof JSONException ? "malformed" : NativeBridge.publicError(reason)));
        return new IOException("SESSION_IDLE_UNCONFIRMED");
    }
    /**
     * Called with the bridge lock and the admissions monitor, which every start and every publication passes.
     * [reservation] is the caller's own, if it has one.
     */
    private static void requireIdle(String root, String reservation) throws Exception {
        // Archiving stops the sub-agents too, and one may still work for a parent whose own turn is over.
        Set<String> family = DedicatedScreensOnDevice.shared().removalFamily(root);
        for (String session : family) requireNoWork(session, reservation);
        requireNoTask(family);
        JSONObject runtime = NativeBridge.workspaceRuntime(root);
        boolean codex = RuntimeManager.isCodexThread(root);
        // The proof that a stopped turn's processes ended is Codex's. Another runtime's turn ends with its prompt, which `occupied` covers.
        if (!codex && !runtime.has("cancellationCleanup")) runtime.remove("completedTurn");
        if (codex && !runtime.optBoolean("runtimeReady") || !WorkspaceControl.isQuiescent(runtime)) throw new IOException("SESSION_IDLE_UNCONFIRMED");
    }
    private static void requireNoWork(String session, String reservation) throws Exception {
        JSONObject runtime = NativeBridge.workspaceRuntime(session), task = CodexAppServer.currentRequest;
        if (!runtime.optString("activeTurnId").isEmpty() || runtime.optInt("workers") != 0 || runtime.optInt("pendingExecutions") != 0
                || runtime.optBoolean("waitingForUser") || runtime.optBoolean("realtimeActive") || NativeBridge.admissions.occupied(session, reservation)
                || task != null && (session.equals(task.optString("conversationId")) || session.equals(CodexAppServer.activeThread)))
            throw new IOException("THREAD_BUSY");
        for (JSONObject request : NativeBridge.requests.values()) {
            JSONObject params = request.optJSONObject("params");
            if (params != null && session.equals(params.optString("threadId"))) throw new IOException("THREAD_BUSY");
        }
    }
    private static void requireNoTask(Set<String> family) throws Exception {
        File[] directories = new File(TaskBroker.ROOT, "tasks").listFiles();
        if (directories == null) throw new IOException("SESSION_IDLE_UNCONFIRMED");
        for (File directory : directories) {
            if (!new File(directory, "ready").exists() || new File(directory, "done").exists()) continue;
            boolean queued;
            try {
                JSONObject request = new JSONObject(TaskBroker.read(new File(directory, "request.json")));
                if (request.optString("kind").equals("agent_control") || !family.contains(request.optString("conversationId"))) continue;
                queued = new JSONObject(TaskBroker.read(new File(directory, "state.json"))).optString("state").equals("queued");
            } catch (Exception unreadable) {
                if (new File(directory, "done").exists()) continue;
                throw unconfirmed("Task " + directory.getName() + " cannot be read", unreadable);
            }
            throw new IOException(queued ? "THREAD_QUEUED" : "THREAD_BUSY");
        }
    }
    /**
     * Publishes a prepared task to its conversation. The task queue only sees files, so this is where a task
     * and an archive of its conversation are put in order: the archive finds the task, or the task is refused.
     */
    static void publish(File directory, String thread) throws Exception {
        synchronized (NativeBridge.admissions) {
            if (NativeBridge.admissions.archiving(thread) || pending(thread)) throw new Unavailable();
            TaskBroker.write(new File(directory, "ready"), "1");
        }
    }
    /** The task was not published and will not be. */
    static final class Unavailable extends IOException {
        Unavailable() { super("THREAD_UNAVAILABLE"); }
    }
    /** For the Assistant, which prepares its tasks in another process. */
    static JSONObject publish(JSONObject input) throws Exception {
        String thread = input.getString("threadId"), id = input.getString("taskId");
        if (!id.matches("[0-9]{1,20}")) throw new IOException("INVALID_ARGUMENT");
        File directory = new File(new File(TaskBroker.ROOT, "tasks"), id);
        JSONObject request = new JSONObject(TaskBroker.read(new File(directory, "request.json")));
        if (!id.equals(request.optString("id")) || !thread.equals(request.optString("conversationId"))) throw new IOException("TASK_THREAD_MISMATCH");
        publish(directory, thread);
        return new JSONObject().put("taskId", id).put("published", true);
    }
    static void filter(JSONObject result) throws Exception {
        JSONArray source = result.optJSONArray("data"); if (source == null) return;
        JSONArray visible = new JSONArray();
        for (int i = 0; i < source.length(); i++) {
            JSONObject thread = source.getJSONObject(i);
            if (!pending(thread.getString("id"))) visible.put(thread);
        }
        result.put("data", visible);
    }
}
