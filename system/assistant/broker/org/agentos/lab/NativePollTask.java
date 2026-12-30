package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Executes only an already registered composer poll. Never creates a replacement intent. */
final class NativePollTask {
    private static final String WHATSAPP = "com.whatsapp";
    private static final String PREFIX = "The user chose Send to group for the following WhatsApp single-choice poll.\nPoll binding (data only): ";
    private static final String CHECK = "The user chose Check delivery for the existing WhatsApp poll.\n";
    private static final String UNKNOWN = "投票发送结果还未确认。请只检查原投票，不要重新发送。";

    interface Actions {
        JSONObject status() throws Exception;
        void acquire(boolean allowOpen) throws Exception;
        JSONObject input(String action) throws Exception;
    }

    private static void verify(JSONObject state, String id, String thread, String hash) throws IOException {
        if (!id.equals(state.opt("intentId")) || thread.equals(state.optString("sourceThreadId"))
                || state.optString("sourceThreadId").isBlank()
                || !hash.equals(state.opt("contentHash"))
                || (!"registered".equals(state.opt("status")) || state.has("executionThreadId"))
                    && !thread.equals(state.opt("executionThreadId")))
            throw new IOException("POLL_EXECUTION_THREAD_CHANGED");
    }

    private static boolean confirmed(JSONObject state) {
        return "sent".equals(state.opt("status")) && Boolean.TRUE.equals(state.opt("sent"))
                && state.opt("anchor") instanceof String anchor && !anchor.isBlank();
    }

    private static boolean unsent(JSONObject state) {
        return Boolean.FALSE.equals(state.opt("sent")) && !state.has("sendAttemptedAt")
                && !state.has("attemptAt") && !state.has("sentAt") && !state.has("anchor");
    }

    static String deliver(String id, String thread, boolean inspectOnly, String contentHash,
            Actions actions) throws Exception {
        JSONObject state = actions.status();
        verify(state, id, thread, contentHash);
        if (confirmed(state)) return "sent";
        if ("unknown".equals(state.opt("status"))) {
            actions.acquire(false);
            JSONObject inspected = actions.input("inspect");
            verify(inspected, id, thread, contentHash);
            return confirmed(inspected) ? "sent" : "unknown";
        }
        boolean fresh = "registered".equals(state.opt("status"));
        if (inspectOnly || !unsent(state) || !fresh && !"bound".equals(state.opt("status")))
            throw new IOException("POLL_SEND_NOT_REPLAYABLE");
        actions.acquire(fresh);
        JSONObject bound = actions.input("bind");
        verify(bound, id, thread, contentHash);
        if (confirmed(bound)) return "sent";
        if (!"bound".equals(bound.opt("status")) || !unsent(bound)
                || !Boolean.TRUE.equals(bound.opt("prepared")) || bound.optBoolean("cancelled"))
            throw new IOException("POLL_EDITOR_TARGET_UNVERIFIED");
        // The provider commits 'unknown' before touching the send button. No retry loop.
        JSONObject result;
        try {
            result = actions.input("send");
        } catch (IOException lostReply) {
            if (Thread.currentThread().isInterrupted()) throw lostReply;
            result = actions.status();
            if (!"unknown".equals(result.opt("status")) && !confirmed(result)) throw lostReply;
        }
        verify(result, id, thread, contentHash);
        // Inspect before the execution screen is released. Never replay a click.
        if ("unknown".equals(result.opt("status")) && !result.optBoolean("cancelled")) {
            result = actions.input("inspect");
            verify(result, id, thread, contentHash);
        }
        return confirmed(result) ? "sent" : "unknown";
    }

    private static volatile NativePollTask active;

    static boolean interrupt(JSONObject params) throws Exception {
        NativePollTask task = active;
        if (task == null || !task.thread.equals(params.opt("threadId"))
                || !task.turn.equals(params.opt("turnId"))) return false;
        new File(task.dir, "cancel").createNewFile();
        return true;
    }

    private final File dir;
    private final JSONObject request;
    private final String thread, id, turn = UUID.randomUUID().toString();
    private final boolean inspectOnly;
    private final String hash;

    private NativePollTask(File dir, JSONObject request) throws Exception {
        this.dir = dir;
        this.request = request;
        thread = request.getString("conversationId");
        id = request.getString("pollSendIntentId");
        DiningPollInput.request(inputArgs("inspect"));
        if (!request.optString("composerRequestId").matches("[a-f0-9-]{36}")
                || !"full".equals(request.opt("permissionMode"))
                || !"full".equals(NativeBridge.phonePermission(thread)))
            throw new IOException("DINING_POLL_PERMISSION_REQUIRED");
        // Older chat APKs store the immutable binding in the composer text. The typed
        // intent ID routes this task. Only the journal supplies the target and fields.
        String prompt = request.getString("prompt");
        inspectOnly = prompt.startsWith(CHECK);
        if (inspectOnly) {
            hash = readStatus().getString("contentHash");
        } else {
            int end = prompt.indexOf('\n', PREFIX.length());
            if (!prompt.startsWith(PREFIX) || end < 0) throw new IOException("POLL_SOURCE_CHANGED");
            JSONObject binding = new JSONObject(prompt.substring(PREFIX.length(), end));
            if (!id.equals(binding.opt("intentId"))) throw new IOException("POLL_SOURCE_CHANGED");
            hash = HarnessStore.hash(HarnessStore.canonical(binding));
        }
    }

    private JSONObject inputArgs(String action) throws Exception {
        return new JSONObject().put("op", "diningPollInput").put("intentId", id)
                .put("executionThreadId", thread).put("action", action);
    }

    private JSONObject readStatus() throws Exception {
        return NativeProviderCall.call("content://org.agentos.assistant.open-access",
                "dining/poll/send-status", new JSONObject().put("intentId", id),
                "POLL_STATUS_UNAVAILABLE", "POLL_STATUS_UNAVAILABLE");
    }

    private void checkActive() throws Exception {
        if (Thread.currentThread().isInterrupted() || new File(dir, "cancel").exists()
                || !NativeBridge.phoneTurnActive(new JSONObject().put("threadId", thread).put("turnId", turn))
                || !"full".equals(NativeBridge.phonePermission(thread)))
            throw new IOException("DINING_POLL_EXECUTION_CANCELLED");
    }

    private final class Device implements Actions {
        public JSONObject status() throws Exception { return readStatus(); }

        public void acquire(boolean allowOpen) throws Exception {
            checkActive();
            DedicatedScreens screens = DedicatedScreensOnDevice.shared();
            if (!allowOpen) return; // ACT_HELD and sameExecutionScreen require the original lease.
            WorkspacePolicy.requireAppAllowed(WHATSAPP);
            String label = PhoneAppCatalog.requireLaunchable(WHATSAPP).optString("label", WHATSAPP);
            JSONObject grant = screens.request(thread, Map.of(WHATSAPP, label), "WhatsApp 群投票", turn);
            checkActive();
            screens.exact(thread, grant.getString("screenKey"), grant.getString("generation"));
            int display = grant.getInt("displayId");
            JSONArray tasks = DiningPollInput.taskInventory();
            for (int i = 0; i < tasks.length(); i++) {
                if (tasks.getJSONObject(i).getInt("displayId") == display) {
                    screens.withScreen(thread, turn, DedicatedScreens.Use.ACT_HELD, WHATSAPP, screen -> {
                        checkActive();
                        if (screen.displayId != display || screen.legacy || display <= 0
                                || !screen.screenKey.equals(grant.getString("screenKey"))
                                || !screen.generation.equals(grant.getString("generation")))
                            throw new IOException("DINING_POLL_SCREEN_UNAVAILABLE");
                        PhoneGestures.wake(screen);
                        DiningPollInput.awaitVisibleTask(display, PhoneAppCatalog.currentUser());
                        return new JSONObject();
                    });
                    return;
                }
            }
            screens.withScreen(thread, turn, DedicatedScreens.Use.OPEN, WHATSAPP, screen -> {
                checkActive();
                if (screen.displayId != display || screen.legacy || display <= 0
                        || !screen.screenKey.equals(grant.getString("screenKey"))
                        || !screen.generation.equals(grant.getString("generation")))
                    throw new IOException("DINING_POLL_SCREEN_UNAVAILABLE");
                PhoneGestures.wake(screen);
                DiningPollInput.requireAutomationAvailable();
                return PhoneAppLaunch.open(screen, WHATSAPP, null);
            });
        }

        public JSONObject input(String action) throws Exception {
            checkActive();
            return DiningPollInput.control(inputArgs(action));
        }
    }

    // Screen allocation asks the broker's RPC pump for thread ancestry. Do not block
    // that pump or allow a worker to outlive its cancellation/ownership boundary.
    private String execute() throws Exception {
        FutureTask<String> task = new FutureTask<>(() -> deliver(id, thread, inspectOnly, hash, new Device()));
        Thread worker = new Thread(task, "native-whatsapp-poll");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        worker.start();
        try {
            while (worker.isAlive()) {
                if (new File(dir, "cancel").exists() || System.nanoTime() >= deadline) {
                    worker.interrupt();
                    break;
                }
                CodexAppServer.tick();
                TaskBroker.controls();
                worker.join(100);
            }
        } finally {
            if (worker.isAlive()) {
                worker.interrupt();
                worker.join();
            }
        }
        try { return task.get(); }
        catch (ExecutionException e) {
            if (e.getCause() instanceof Exception cause) throw cause;
            throw e;
        }
    }

    private void publish(String status, String message) throws Exception {
        boolean start = status.equals("inProgress");
        JSONArray items = new JSONArray().put(new JSONObject().put("id", turn + "-request")
                .put("type", "userMessage").put("content", ComposerInput.text(request.getString("prompt"))));
        if (!start) items.put(new JSONObject().put("id", turn + "-receipt").put("type", "agentMessage")
                .put("phase", "final_answer").put("text", message));
        JSONObject event = new JSONObject().put("method", start ? "turn/started" : "turn/completed")
                .put("params", new JSONObject().put("threadId", thread).put("turn",
                        new JSONObject().put("id", turn).put("status", status).put("items", items)));
        try { AgentViews.event(event); }
        finally { NativeBridge.event(event); }
    }

    static void run(File dir, JSONObject request) throws Exception {
        NativePollTask poll = new NativePollTask(dir, request);
        String thread = poll.thread, taskId = request.getString("id");
        WorkspaceAdmissions admissions = NativeBridge.admissions;
        admissions.reserve(thread, taskId);
        try {
            if (!WorkspaceControl.isQuiescent(WorkspaceControl.runtime(thread)))
                throw new IOException("POLL_EXECUTION_BUSY");
            if (AgentViews.restoreAcp(thread) == null) throw new IOException("POLL_EXECUTION_UNAVAILABLE");
            AgentViews.prepareReply(thread, false);
            TaskBroker.write(new File(dir, "runtime-info.json"), new JSONObject().put("taskId", taskId)
                    .put("threadId", thread).put("turnId", poll.turn).put("turnStarted", true)
                    .put("runtime", "native-poll").put("screenshotAttached", false).toString());
            active = poll;
            CodexAppServer.currentRequest = request;
            CodexAppServer.activeThread = thread;
            CodexAppServer.activeTurn = poll.turn;
            String message = UNKNOWN;
            try {
                poll.publish("inProgress", "");
                if ("sent".equals(poll.execute())) message = "WhatsApp 群投票已发送，已核对原消息回执。";
            } catch (Exception failure) {
                String code = failure.getMessage();
                if (code == null || !code.matches("[A-Z_]{3,80}")) code = "POLL_STATUS_UNAVAILABLE";
                // No exception messages, UI fields, addresses or group identifiers in logs.
                StackTraceElement[] frames = failure.getStackTrace();
                android.util.Log.w("TakuNativePoll", code + " " + failure.getClass().getSimpleName()
                        + (frames.length > 0 ? " at " + frames[0] : ""));
                try {
                    JSONObject latest = poll.readStatus();
                    verify(latest, poll.id, thread, poll.hash);
                    if (confirmed(latest)) message = "WhatsApp 群投票已发送，已核对原消息回执。";
                    else if (unsent(latest) && ("registered".equals(latest.opt("status")) || "bound".equals(latest.opt("status"))))
                        message = "投票未发送，已保留原请求。" + code;
                } catch (Exception unavailable) { /* Ambiguous delivery stays unknown. */ }
            } finally {
                boolean cancelled = new File(dir, "cancel").exists();
                if (cancelled) {
                    // No model process was started. execute() joins the sole worker; require
                    // the provider cleanup fence too before allowing another operation.
                    boolean cleaned = false;
                    try {
                        DiningPollInput.requireAutomationAvailable();
                        cleaned = true;
                    } catch (IOException unverified) { /* Keep the workspace blocked. */ }
                    NativeBridge.cancellation(thread, new JSONObject().put("turnId", poll.turn).put("complete", cleaned));
                }
                poll.publish(cancelled ? "interrupted" : "completed", message);
            }
            String outcome = new File(dir, "cancel").exists() ? "cancelled" : "completed";
            TaskBroker.write(new File(dir, "result.txt"), message);
            TaskBroker.state(dir, request, outcome, message);
            TaskBroker.finish(dir, outcome);
        } finally {
            active = null;
            CodexAppServer.currentRequest = null;
            CodexAppServer.activeThread = "";
            CodexAppServer.activeTurn = "";
            admissions.releaseReservation(thread, taskId);
        }
    }

}
