package org.agentos.lab;

import org.json.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Version-pinned stdio client; owned by TaskBroker, never a second scheduler. */
public final class CodexAppServer implements AutoCloseable {
    private static final int MAX_MESSAGE_CHARS = 8 * 1024 * 1024;
    private static final String MESSAGE_TOO_LARGE = "A single assistant message exceeds the safety limit of 8 Mi characters";
    private static final String INLINE_IMAGE_PREFIX = "data:image/";
    private static final Set<String> LIVE_TASK_FIELDS = Set.of("op", "action", "threadId", "taskId", "requestId", "text");
    private static final Set<String> LIVE_TASK_STATES = Set.of("queued", "running", "completed", "failed", "needs_user", "cancelled");
    private static final Set<String> LIVE_TERMINAL_STATES = Set.of("completed", "failed", "needs_user", "cancelled");
    private static final Set<String> LIVE_GOAL_STATES = Set.of("active", "paused", "blocked", "usageLimited", "budgetLimited", "complete");
    private static final java.util.regex.Pattern LIVE_UUID = java.util.regex.Pattern.compile("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}");
    private static final java.util.regex.Pattern LIVE_TASK_ID = java.util.regex.Pattern.compile("[0-9]{1,20}");
    interface Events {
        void accept(JSONObject event) throws Exception;
    }

    private final java.lang.Process process;
    private final TurnProcesses processes;
    private final BufferedWriter input;
    private final BlockingQueue<String> output = new LinkedBlockingQueue<>(256);
    private final Map<Integer, JSONObject> responses = new HashMap<>();
    private final Set<Integer> legacyPending = new HashSet<>();
    private final Events events;
    private final Thread reader;
    private volatile String readerFailure = "";
    private final java.util.concurrent.atomic.AtomicInteger nextId = new java.util.concurrent.atomic.AtomicInteger();
    /** Read by sign-ins on socket workers while the pump adds and removes entries. */
    final Map<String, FreshThread> freshThreads = new ConcurrentHashMap<>();
    /** A conversation without a message yet: it exists only in the process that created it. */
    static final class FreshThread {
        private static final long FIRST_MESSAGE_NANOS = TimeUnit.MINUTES.toNanos(2);
        final JSONObject result;
        /**
         * Until then a stale route waits for the first message, which its creator normally sends at once.
         * One that never comes must not keep the route any longer.
         */
        volatile long expectedUntil = System.nanoTime() + FIRST_MESSAGE_NANOS;
        FreshThread(JSONObject result) { this.result = result; }
    }
    private static final class MissingThread extends IOException {}
    private static final class Unanswered extends IOException {
        Unanswered(String method) { super("Assistant connection timed out: " + method); }
    }
    /** The runtime refused a request; [detail] is its own text, for the broker only. */
    private static final class Refused extends IOException {
        final String detail;
        Refused(String method, JSONObject error) {
            super("Assistant connection failed: " + method + "（" + error.optInt("code") + "）");
            detail = error.optString("message");
        }
    }
    private volatile boolean closed;
    private final String managedSlot;
    private static final long ROUTE_CHECK_NANOS = TimeUnit.SECONDS.toNanos(5);
    static PhoneNetwork network = PhoneNetwork.SYSTEM;
    /** The proxy this process was started with; Codex reads it from its environment only once. */
    private final String proxy;
    /** When the route is compared next; at once when work that held the process ends. */
    volatile long routeCheckDue = System.nanoTime() + ROUTE_CHECK_NANOS;
    /** A sign-in request this process never answered can still finish and take over the next one. */
    private volatile boolean loginAbandoned;
    private final boolean magpie;
    private final String workerRelayId;
    private final Map<String, String> threadModels = new HashMap<>();
    final ModelRefusals refusals = new ModelRefusals();
    /** Threads whose latest turn named a model the user picked; the rest follow the runtime default. */
    private final Set<String> pickedModels = new HashSet<>();
    /** The thread and model of each {@code turn/start} request, by request id, until the turn is known. */
    private final Map<Integer, String[]> startingTurns = new HashMap<>();
    /** The model each started turn ran with, so a late failure is charged to the right model. */
    private final Map<String, String> turnModels = new java.util.LinkedHashMap<String, String>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > 256; }
    };
    private static final String EOF = "\u0000";
    private static final long TASK_EXECUTION_LIMIT_NANOS = TimeUnit.MINUTES.toNanos(15);
    private static final long COMPOSER_EXECUTION_LIMIT_NANOS = TimeUnit.MINUTES.toNanos(90);
    private TaskStart taskStart;
    /**
     * Marks a task's turn/start whose request named no permission mode. prepareExecution, which records every
     * turn/start's mode from its sandboxPolicy, removes it before sending and records the mode as not chosen.
     */
    static final String PERMISSION_DEFAULTED = "takuPermissionDefaulted";

    private static final class TaskStart {
        final int requestId;
        final File directory;
        final JSONObject task;
        final String taskId, threadId;
        final List<GeneratedFiles.Submitted> pictures;
        final List<ComposerInput.Attachment> attachments;
        final ArrayDeque<JSONObject> deferred = new ArrayDeque<>();
        TaskStart(int requestId, File directory, JSONObject task, String threadId, List<GeneratedFiles.Submitted> pictures,
                List<ComposerInput.Attachment> attachments) {
            this.pictures = pictures;
            this.attachments = attachments;
            this.requestId = requestId;
            this.directory = directory;
            this.task = task;
            this.taskId = task.optString("id");
            this.threadId = threadId;
        }
        String bind(JSONObject result) throws Exception {
            String turn = result.getJSONObject("turn").getString("id");
            if (turn.isEmpty()) throw new IOException("SOURCE_CHANGED");
            File file = new File(directory, "runtime-info.json");
            JSONObject value = file.isFile() ? new JSONObject(TaskBroker.read(file)) : new JSONObject();
            if (value.has("taskId") && !taskId.equals(value.getString("taskId"))
                    || value.has("threadId") && !threadId.equals(value.getString("threadId"))
                    || value.has("turnId") && !turn.equals(value.getString("turnId"))) throw new IOException("SOURCE_CHANGED");
            TaskBroker.write(file, value.put("taskId", taskId).put("threadId", threadId).put("turnId", turn).toString());
            NativeBridge.imagesSubmitted(threadId, turn, pictures);
            NativeBridge.attachmentsSubmitted(threadId, attachments);
            EventTurn.bind(task, threadId, turn);
            return turn;
        }
    }

    private static final class LiveTask {
        final File directory;
        final JSONObject request;
        final String id, thread, state, turn;
        final boolean terminal;

        LiveTask(JSONObject input) throws Exception {
            id = input.getString("taskId");
            thread = input.getString("threadId");
            directory = new File(new File(TaskBroker.ROOT, "tasks"), id);
            if (!new File(directory, "ready").isFile()) throw new IOException("LIVE_TASK_UNCONFIRMED");
            request = record("request.json");
            if (!id.equals(request.optString("id")) || !thread.equals(request.optString("conversationId"))
                    || !input.getString("text").equals(request.optString("prompt"))
                    || request.has("kind") || request.has("panelUpdate") || request.has("composerRequestId"))
                throw new IOException("LIVE_TASK_MISMATCH");
            JSONObject status = record("state.json");
            state = status.optString("state");
            if (!id.equals(status.optString("id")) || !LIVE_TASK_STATES.contains(state))
                throw new IOException("LIVE_TASK_MISMATCH");
            terminal = new File(directory, "done").isFile();
            if (terminal && (!LIVE_TERMINAL_STATES.contains(state)
                    || !state.equals(TaskBroker.read(new File(directory, "done")).trim())))
                throw new IOException("LIVE_TASK_MISMATCH");
            if (new File(directory, "runtime-info.json").isFile()) {
                JSONObject runtime = record("runtime-info.json");
                Object boundTurn = runtime.opt("turnId");
                if (!id.equals(runtime.optString("taskId")) || !thread.equals(runtime.optString("threadId"))
                        || runtime.has("conversationId") && !thread.equals(runtime.optString("conversationId"))
                        || !(boundTurn instanceof String) || ((String) boundTurn).isBlank() || ((String) boundTurn).length() > 160)
                    throw new IOException("LIVE_TASK_MISMATCH");
                turn = (String) boundTurn;
            } else {
                if (state.equals("completed")) throw new IOException("LIVE_TASK_UNCONFIRMED");
                turn = "";
            }
        }

        private JSONObject record(String name) throws Exception {
            File file = new File(directory, name);
            if (!file.isFile()) throw new IOException("LIVE_TASK_UNCONFIRMED");
            return new JSONObject(TaskBroker.read(file));
        }

        JSONObject snapshot(JSONObject current) throws Exception {
            boolean needsUser = state.equals("needs_user");
            if (!terminal && !turn.isEmpty()) for (JSONObject pending : NativeBridge.requests.values()) {
                JSONObject params = pending.optJSONObject("params");
                if (params != null && thread.equals(params.optString("threadId")) && turn.equals(params.optString("turnId")))
                    needsUser = true;
            }
            JSONObject result = new JSONObject().put("taskId", id).put("state", state).put("terminal", terminal)
                    .put("needsUser", needsUser).put("cancellationRequested", new File(directory, "cancel").isFile()
                            || !turn.isEmpty() && current != null && turn.equals(current.optString("phoneStoppedTurnId")));
            if (!turn.isEmpty()) result.put("turnId", turn);
            if (current != null && current.has("goal")) result.put("goalActive", goalActive(current));
            if (!terminal && !turn.isEmpty()) {
                // Polled while NativeBridge's state lock is held: read only this turn's progress fields
                // from the live view, never a copy of the whole thread.
                LiveTaskProgress.Turn progress;
                synchronized (AgentViews.class) { progress = LiveTaskProgress.capture(AgentViews.threads.get(thread), turn); }
                LiveTaskProgress.append(result, thread, turn, progress, current, NativeBridge.requests.values(), needsUser);
            }
            File reply = new File(directory, "result.txt");
            if (terminal && state.equals("completed") && reply.isFile()) {
                char[] text = new char[4001];
                int length = 0;
                try (Reader reader = new InputStreamReader(new FileInputStream(reply), StandardCharsets.UTF_8)) {
                    while (length < text.length) {
                        int count = reader.read(text, length, text.length - length);
                        if (count < 0) break;
                        length += count;
                    }
                }
                int visible = Math.min(length, 4000);
                if (visible > 0 && Character.isHighSurrogate(text[visible - 1])) visible--;
                result.put("reply", new String(text, 0, visible)).put("replyTruncated", length > visible);
            }
            return result;
        }
    }

    private static boolean goalActive(JSONObject state) {
        JSONObject goal = state.optJSONObject("goal");
        return goal != null && goal.optString("status").equals("active");
    }

    static JSONObject liveTask(JSONObject input) throws Exception {
        if (input.length() != LIVE_TASK_FIELDS.size()) throw new IOException("INVALID_ARGUMENT");
        for (String field : LIVE_TASK_FIELDS) if (!(input.opt(field) instanceof String)) throw new IOException("INVALID_ARGUMENT");
        if (!LIVE_UUID.matcher(input.getString("threadId")).matches() || !LIVE_UUID.matcher(input.getString("requestId")).matches()
                || !LIVE_TASK_ID.matcher(input.getString("taskId")).matches()
                || input.getString("text").isBlank() || input.getString("text").length() > 16000
                || !input.getString("action").equals("read") && !input.getString("action").equals("replace")
                    && !input.getString("action").equals("cancel")) throw new IOException("INVALID_ARGUMENT");
        boolean replace = input.getString("action").equals("replace");
        boolean cancel = !input.getString("action").equals("read");
        LiveTask task = new LiveTask(input);
        if (replace && !task.request.optString("permissionMode").equals("readOnly")) throw new IOException("LIVE_TASK_NOT_READ_ONLY");
        CodexAppServer server = shared;
        JSONObject goal = null;
        if (cancel && !task.terminal) {
            if (server == null || server.closed) throw new IOException("RUNTIME_UNAVAILABLE");
            goal = server.call("thread/goal/get", new JSONObject().put("threadId", task.thread));
            task = new LiveTask(input);
        }
        try (CleanupWork.Held held = NativeBridge.lock()) {
            JSONObject current = NativeBridge.state.get(task.thread);
            if (currentRequest != null && task.id.equals(currentRequest.optString("id"))
                    && (!task.thread.equals(currentRequest.optString("conversationId"))
                        || !activeThread.isEmpty() && !task.thread.equals(activeThread)
                        || !activeTurn.isEmpty() && !task.turn.equals(activeTurn))) throw new IOException("LIVE_TASK_MISMATCH");
            if (replace && !task.request.optString("permissionMode").equals("readOnly")) throw new IOException("LIVE_TASK_NOT_READ_ONLY");
            JSONObject result = task.snapshot(current);
            if (!cancel || task.terminal || !task.state.equals("queued") && !task.state.equals("running")) return result;
            if (server != shared || server.closed) throw new IOException("RUNTIME_UNAVAILABLE");
            JSONObject detail = goal.optJSONObject("goal");
            if (!goal.has("goal") || !goal.isNull("goal") && (detail == null
                    || !(detail.opt("status") instanceof String) || !LIVE_GOAL_STATES.contains(detail.getString("status"))))
                throw new IOException("LIVE_GOAL_UNCONFIRMED");
            if (goalActive(goal) || current != null && goalActive(current)) throw new IOException("LIVE_GOAL_ACTIVE");
            for (NativeBridge.Call pending : NativeBridge.calls.values()) requireNoGoalMutation(pending, task.thread);
            for (NativeBridge.Call pending : NativeBridge.inbox) requireNoGoalMutation(pending, task.thread);
            result.put("goalActive", false);
            if (task.turn.isEmpty()) {
                if (current != null && !current.optString("activeTurnId").isEmpty()) throw new IOException("TURN_CHANGED");
                if (server.taskStart != null && task.thread.equals(server.taskStart.threadId)) throw new IOException("LIVE_TASK_STARTING");
                TaskBroker.write(new File(task.directory, "cancel"), "1");
            } else {
                if (currentRequest == null || !task.id.equals(currentRequest.optString("id"))
                        || !task.thread.equals(activeThread) || !task.turn.equals(activeTurn)
                        || current == null || !task.turn.equals(current.optString("activeTurnId"))) throw new IOException("TURN_CHANGED");
                if (replace && !"readOnly".equals(NativeBridge.phonePermissions.get(task.thread))) throw new IOException("LIVE_TASK_NOT_READ_ONLY");
                // This check and exact-turn send run on the task pump without another event dispatch.
                server.interrupt(task.thread, task.turn);
            }
            return result.put("cancellationRequested", true);
        }
    }

    private static void requireNoGoalMutation(NativeBridge.Call pending, String thread) throws IOException {
        if ((pending.method.equals("thread/goal/set") || pending.method.equals("thread/goal/clear"))
                && pending.params != null && thread.equals(pending.params.optString("threadId")))
            throw new IOException("LIVE_GOAL_UNCONFIRMED");
    }

    CodexAppServer(File diagnostics, Events events) throws Exception {
        this.events = events;
        String instance = UUID.randomUUID().toString();
        magpie = ModelConnection.local();
        ProcessBuilder builder = new ProcessBuilder(ModelConnection.command())
                .redirectError(new File("/dev/null"));
        managedSlot = RuntimeManager.runtimeSlot("codex");
        RuntimeManager.bindUpdate("codex", builder);
        builder.environment().remove("TAKU_MAGPIE_KEY");
        proxy = route();
        builder.environment().put("TAKU_NETWORK_PROXY", proxy);
        String relayId = null;
        if (magpie) {
            MagpieWorkerRelay relay = MagpieWorkerRelay.shared();
            relayId = instance;
            builder.environment().put("TAKU_MAGPIE_WORKER_TOKEN", relay.issueWorkerToken(relayId));
        }
        workerRelayId = relayId;
        builder.environment().put(TurnProcesses.OWNER_ENV, instance);
        try {
            process = builder.start();
        } catch (Exception unavailable) {
            RuntimeManager.bootFailed("codex", managedSlot);
            if (relayId != null) MagpieWorkerRelay.revokeShared(relayId);
            throw unavailable;
        }
        try { processes = new TurnProcesses(instance); }
        catch (Exception unavailable) {
            if (relayId != null) MagpieWorkerRelay.revokeShared(relayId);
            process.destroyForcibly();
            throw unavailable;
        }
        input =
                new BufferedWriter(
                        new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        reader =
                new Thread(
                        () -> {
                            try (BufferedReader stream =
                                    new BufferedReader(
                                            new InputStreamReader(
                                                    process.getInputStream(),
                                                    StandardCharsets.UTF_8))) {
                                String line;
                                while (!closed && (line = readBoundedLine(stream)) != null)
                                    output.put(line);
                            } catch (Exception failure) {
                                if (!closed) readerFailure = failure.getMessage() == null
                                        ? "Failed to read assistant output" : failure.getMessage();
                            } finally {
                                if (!closed)
                                    try {
                                        output.put(EOF);
                                    } catch (InterruptedException ignored) {
                                    }
                            }
                        },
                        "codex-stdio-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private static String readBoundedLine(BufferedReader stream) throws IOException {
        StringBuilder line = new StringBuilder();
        boolean quoted = false, escaped = false;
        int value;
        while ((value = stream.read()) != -1) {
            if (value == '\n') return line.toString();
            if (value == '\r') continue;
            if (line.length() >= MAX_MESSAGE_CHARS)
                throw new IOException(MESSAGE_TOO_LARGE);
            if (!quoted && value == '"' && imageUrlValue(line) && discardInlineImage(stream)) {
                // The broker displays history and receipts. The runtime keeps the full images for the model.
                if (line.length() > MAX_MESSAGE_CHARS - 2)
                    throw new IOException(MESSAGE_TOO_LARGE);
                line.append("\"\"");
                continue;
            }
            line.append((char) value);
            if (escaped) escaped = false;
            else if (quoted && value == '\\') escaped = true;
            else if (value == '"') quoted = !quoted;
        }
        return line.length() == 0 ? null : line.toString();
    }

    private static boolean imageUrlValue(StringBuilder line) {
        int colon = previousNonWhitespace(line, line.length() - 1);
        if (colon < 0 || line.charAt(colon) != ':') return false;
        int end = previousNonWhitespace(line, colon - 1);
        return endsWithKey(line, end, "\"imageUrl\"")
                || endsWithKey(line, end, "\"image_url\"") || endsWithKey(line, end, "\"url\"");
    }

    private static int previousNonWhitespace(StringBuilder line, int index) {
        while (index >= 0 && (line.charAt(index) == ' ' || line.charAt(index) == '\t')) index--;
        return index;
    }

    private static boolean endsWithKey(StringBuilder line, int end, String key) {
        int start = end - key.length() + 1;
        if (start < 0) return false;
        for (int i = 0; i < key.length(); i++) if (line.charAt(start + i) != key.charAt(i)) return false;
        int before = previousNonWhitespace(line, start - 1);
        return before >= 0 && (line.charAt(before) == '{' || line.charAt(before) == ',');
    }

    /** Drop inline image bytes before they can consume the history response budget. */
    private static boolean discardInlineImage(BufferedReader stream) throws IOException {
        stream.mark(INLINE_IMAGE_PREFIX.length());
        for (int i = 0; i < INLINE_IMAGE_PREFIX.length(); i++) {
            if (stream.read() != INLINE_IMAGE_PREFIX.charAt(i)) {
                stream.reset();
                return false;
            }
        }
        boolean escaped = false;
        // Keep a ceiling on one image value as well, including an unterminated value.
        for (int size = INLINE_IMAGE_PREFIX.length(); size <= MAX_MESSAGE_CHARS; size++) {
            int value = stream.read();
            if (value == -1 || value == '\n') throw new IOException("Unterminated inline image in assistant output");
            if (escaped) escaped = false;
            else if (value == '\\') escaped = true;
            else if (value == '"') return true;
        }
        throw new IOException(MESSAGE_TOO_LARGE);
    }

    private synchronized void send(JSONObject value) throws Exception {
        input.write(value.toString());
        input.newLine();
        input.flush();
    }

    private int request(String method, JSONObject params) throws Exception {
        WorkspaceAdmissions.Ticket admission = NativeBridge.admissions.queue(method, params == null ? "" : params.optString("threadId"));
        try {
            prepareExecution(method, params);
            int id = nextId.incrementAndGet();
            NativeBridge.admissions.beforeSend(id, admission);
            send(new JSONObject().put("id", id).put("method", method).put("params", params));
            starting(id, method, params);
            return id;
        } catch (Exception error) {
            NativeBridge.admissions.failedBeforeSend(admission);
            throw error;
        }
    }

    void nativeRequest(NativeBridge.Call call) throws Exception {
        if (call.cleanup) {
            // Nonblocking inbox admission already happened on the removal worker. No execution
            // admission or observation callback is needed for its state queries and mutations.
            sendNative(call);
            return;
        }
        NativeBridge.admissions.requireCurrent(call.admission);
        if (call.method.equals("taku/workspacePreflight")) {
            call.claimDispatch();
            call.result.complete(workspacePreflight(call.params));
            return;
        }
        // Each page this request returns marks the default chosen across the whole catalog.
        if (call.method.equals("model/list") && !magpie && refusals.needsCatalog()) refusals.resolve(catalog());
        // Native per-screen threads bypass the legacy TaskBroker.run path. Give
        // them the same actual device/app context before the model plans a turn.
        // Memory organizer threads are not agent conversations: they get only the organizer's own
        // instructions and evidence, never the agent background (device, skills, board, card).
        if ((call.method.equals("turn/start") || call.method.equals("thread/realtime/start")) && call.params != null && !MemoryGen.owns(call.params.optString("threadId"))) {
            String thread = call.params.getString("threadId");
            AgentSkills.refresh(this, false);
            boolean primary = call.method.equals("turn/start") && !call.params.has("outputSchema");
            String words = primary && call.userWords ? TakuChatMemory.typed(call.params.optJSONArray("input")) : null;
            HarnessContext.prepare(this, thread, new JSONObject().put("conversationId", thread)
                    .put("userWords", words != null).put("prompt", words)
                    .put("includeScreenshot", false).put("replyMode", primary ? "primary" : "disabled"));
        }
        if (call.params != null && (call.method.equals("turn/start") || call.method.equals("thread/realtime/start")) && MemoryGen.owns(call.params.optString("threadId")))
            AgentViews.prepareReply(call.params.getString("threadId"), false);
        NativeBridge.admissions.requireCurrent(call.admission);
        prepareExecution(call.method, call.params);
        if (call.workspaceGuard != null) call.workspaceGuard.check();
        TakuChatMemory.request(call.method, call.params, call.userWords, call.result);
        sendNative(call);
    }

    // Resolve an invitation only after acquiring the same writer monitor as send().
    private synchronized void sendNative(NativeBridge.Call call) throws Exception {
        JSONObject outbound = call.dispatchParams();
        call.claimDispatch();
        int id = nextId.incrementAndGet();
        JSONObject request = new JSONObject().put("id", id).put("method", call.method);
        if (outbound != null) request.put("params", outbound);
        NativeBridge.admissions.beforeSend(id, call.admission);
        NativeBridge.calls.put(id, call);
        call.nativeSent = true;
        try {
            send(request);
        } catch (Exception failed) {
            // The admission stays: a failed write can still have delivered the request.
            NativeBridge.calls.remove(id, call);
            throw failed;
        }
        starting(id, call.method, call.params);
    }

    /** Readiness of this native thread's selected model; no inference or ownership change. */
    private JSONObject workspacePreflight(JSONObject params) throws Exception {
        SystemAi.requireEnabled();
        if (!signedIn()) throw new IOException("WORKSPACE_MODEL_DISCONNECTED");
        String thread = params.getString("threadId");
        JSONArray models = catalog();
        // The workspace turn runs with exactly the model checked here (WorkspaceExecutionRuntime).
        boolean follows = !magpie && !pickedModels.contains(thread);
        String selected = magpie ? threadModels.getOrDefault(thread, ModelConnection.settings().optString("model"))
                : follows ? followed(threadModels.get(thread), models) : threadModels.get(thread);
        JSONObject chosen = entry(models, selected);
        for (int i = 0; chosen == null && (selected == null || selected.isEmpty()) && i < models.length(); i++)
            if (models.getJSONObject(i).optBoolean("isDefault")) chosen = models.getJSONObject(i);
        if (chosen == null) throw new IOException("WORKSPACE_MODEL_UNAVAILABLE");
        if (params.optBoolean("image")) {
            JSONArray modalities = chosen.optJSONArray("inputModalities");
            boolean image = false;
            if (modalities != null) for (int i = 0; i < modalities.length(); i++) image |= "image".equals(modalities.optString(i));
            if (!image) throw new IOException("WORKSPACE_IMAGE_MODEL_REQUIRED");
        }
        return new JSONObject().put("model", chosen.getString("model")).put("followsDefault", follows)
                .put("provider", magpie ? "magpie" : "openai")
                .put("systemRevision", SystemAi.config().getLong("revision"));
    }

    private String modelProvider() { return magpie ? "magpie" : "openai"; }

    private void prepareExecution(String method, JSONObject params) throws Exception {
        if (method.equals("mcpServer/tool/call") && params != null) {
            try (CleanupWork.Held held = NativeBridge.lock()) {
                BuiltinMcpConfig.requireDirectCallPermission(params.optString("server"),
                        NativeBridge.phonePermissions.get(params.optString("threadId")));
            }
        }
        if (WorkspaceAdmissions.execution(method) && params != null
                && SessionRemovalRuntime.pending(params.optString("threadId"))) throw new IOException("SCREEN_SESSION_REMOVING");
        if (method.equals("turn/start") || method.equals("turn/steer") || method.equals("thread/realtime/start")) {
            SystemAi.requireEnabled();
            if (params != null && !DedicatedScreensOnDevice.shared().agentAdmitted(params.optString("threadId")))
                throw new IOException("SCREEN_AGENT_PAUSED");
        }
        if (params == null) return;
        if (method.equals("turn/steer")) validateImages(params);
        if (method.equals("thread/start") || method.equals("thread/resume") || method.equals("thread/fork")) {
            params.put("modelProvider", modelProvider());
            if (!params.has("model")) {
                // Read every time: the default follows the signed-in account and its refusals.
                String model = magpie ? ModelConnection.settings().getString("model") : refusals.resolve(catalog());
                if (model != null) params.put("model", model);
                if (method.equals("thread/resume")) pickedModels.remove(params.optString("threadId"));
            }
        }
        if (method.equals("turn/start")) {
            boolean follows = params.remove(ModelRefusals.FOLLOWS_DEFAULT) != null;
            if (!magpie) followDefault(params, follows);
        }
        if (method.equals("turn/start")) {
            validateImages(params);
            processes.starting(params.getString("threadId"));
            JSONObject sandbox=params.optJSONObject("sandboxPolicy");
            boolean chosen=params.remove(PERMISSION_DEFAULTED)==null;
            if(sandbox!=null)NativeBridge.setPhonePermission(params.getString("threadId"),sandbox.optString("type").equals("readOnly")?"readOnly":sandbox.optString("type").equals("workspaceWrite")?"ask":"full",chosen);
        }
        if (method.equals("turn/interrupt")) {
            NativeBridge.stopPhoneTurn(params.getString("threadId"),params.getString("turnId"));
            PhoneGestures.endTurn(params.getString("threadId"),params.getString("turnId"));
            processes.interrupting(params.getString("threadId"), params.getString("turnId"));
        }
    }

    private void validateImages(JSONObject params) throws Exception {
        if (!magpie) return;
        JSONArray input = params.optJSONArray("input");
        boolean image = false;
        if (input != null) for (int i = 0; i < input.length(); i++) {
            JSONObject part = input.optJSONObject(i);
            if (part != null) image |= part.optString("type").equals("image") || part.optString("type").equals("localImage");
        }
        if (!image) return;
        String selected = params.optString("model", threadModels.getOrDefault(params.optString("threadId"),
                ModelConnection.settings().optString("model")));
        JSONArray models = call("model/list", new JSONObject().put("limit", 100)).getJSONArray("data");
        for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.getJSONObject(i);
            if (!model.optString("model").equals(selected)) continue;
            JSONArray modalities = model.optJSONArray("inputModalities");
            if (modalities != null) for (int j = 0; j < modalities.length(); j++)
                if (modalities.optString(j).equals("image")) return;
            throw new IOException("The current model does not support images. Select a model that supports images, or remove images and screenshots before sending.");
        }
        throw new IOException("Cannot confirm the current model's image capability. Refresh the model catalog and retry.");
    }

    void nativeTurnStarted(String thread) { freshThreads.remove(thread); }

    void rememberNativeThread(JSONObject result) throws Exception {
        if (result.has("thread")) {
            String id = result.getJSONObject("thread").getString("id");
            freshThreads.put(id, new FreshThread(result));
        }
    }

    /**
     * Settles the model of a {@code turn/start}. A turn naming a model without [follows] keeps
     * the user's pick, even one the account refused. Otherwise the thread follows the runtime
     * default: it keeps its model until the account refuses it, then moves to the default after
     * refusals, with that model's own effort and tier (issue #262).
     */
    private void followDefault(JSONObject params, boolean follows) throws Exception {
        String thread = params.getString("threadId");
        if (params.has("model") && !follows) pickedModels.add(thread);
        else if (follows) pickedModels.remove(thread);
        if (pickedModels.contains(thread)) return;
        String current = params.has("model") ? params.getString("model") : threadModels.get(thread);
        if (!refusals.refused(current) && !(follows && current == null)) return;
        JSONArray models = catalog();
        JSONObject model = entry(models, followed(null, models));
        if (model == null || model.getString("model").equals(current)) return;
        params.put("model", model.getString("model"));
        if (model.isNull("defaultReasoningEffort")) params.remove("effort");
        else params.put("effort", model.getString("defaultReasoningEffort"));
        params.put("serviceTier", model.isNull("defaultServiceTier") ? JSONObject.NULL : model.get("defaultServiceTier"));
    }

    /** A default-following thread's model: [current] unless refused, else the default after refusals. */
    private String followed(String current, JSONArray models) {
        return current != null && !refusals.refused(current) ? current : refusals.resolve(models);
    }

    private static JSONObject entry(JSONArray models, String id) throws JSONException {
        if (id == null || id.isEmpty()) return null;
        for (int i = 0; i < models.length(); i++) {
            JSONObject model = models.getJSONObject(i);
            if (id.equals(model.optString("model"))) return model;
        }
        return null;
    }

    /** Every page of the runtime's model catalog, in order. */
    private JSONArray catalog() throws Exception {
        JSONArray models = new JSONArray();
        Set<String> cursors = new HashSet<>();
        JSONObject params = new JSONObject().put("limit", 100);
        while (true) {
            JSONObject page = call("model/list", params);
            JSONArray data = page.getJSONArray("data");
            for (int i = 0; i < data.length(); i++) models.put(data.get(i));
            if (page.isNull("nextCursor") || page.optString("nextCursor").isEmpty()) return models;
            if (!cursors.add(page.getString("nextCursor"))) throw new IOException("MODEL_CATALOG_INVALID");
            params = new JSONObject().put("limit", 100).put("cursor", page.getString("nextCursor"));
        }
    }

    /** Notes the model a {@code turn/start} sent as request [id] runs with. */
    private void starting(int id, String method, JSONObject params) {
        if (magpie || !method.equals("turn/start") || params == null) return;
        String thread = params.optString("threadId");
        String model = params.has("model") ? params.optString("model") : threadModels.get(thread);
        if (model != null) startingTurns.put(id, new String[] {thread, model});
    }

    /**
     * The model [event]'s turn ran with: bound to the turn when its start was answered; before
     * that, the thread's start still waiting for its answer; else the thread's model.
     */
    private String turnModel(JSONObject event) {
        JSONObject params = event.optJSONObject("params");
        if (params == null) return null;
        JSONObject turn = params.optJSONObject("turn");
        String id = turn == null ? "" : turn.optString("id");
        String model = event.optString("method").equals("turn/completed") ? turnModels.remove(id) : turnModels.get(id);
        if (model != null) return model;
        String thread = params.optString("threadId");
        for (String[] start : startingTurns.values()) if (start[0].equals(thread)) model = start[1];
        return model != null ? model : threadModels.get(thread);
    }

    /** Records each thread's model and keeps every {@code model/list} answer off refused models. */
    void rememberModel(String method, JSONObject params, JSONObject result) throws Exception {
        if (method.equals("model/list") && !magpie) refusals.page(result);
        if (result.has("thread") && result.has("model"))
            threadModels.put(result.getJSONObject("thread").getString("id"), result.getString("model"));
        if (method.equals("turn/start") && params != null && params.has("model"))
            threadModels.put(params.getString("threadId"), params.getString("model"));
    }

    void nativeReject(Object id) throws Exception {
        send(new JSONObject().put("id",id).put("error",new JSONObject().put("code",-32800).put("message","User cancelled native request")));
    }

    void nativeReply(Object id, JSONObject result) throws Exception {
        EventTurn.answered(id, result);
        send(new JSONObject().put("id", id).put("result", result));
    }

    JSONObject call(String method, JSONObject params) throws Exception {
        return awaitResponse(method, params, request(method, params));
    }

    /** [attachments]: the checked attachment list [params]' input was built from. */
    private JSONObject startTaskTurn(File directory, JSONObject task, JSONObject params, List<ComposerInput.Attachment> attachments)
            throws Exception {
        // Captured before the request: Codex reads the pictures once it has it.
        List<GeneratedFiles.Submitted> pictures = NativeBridge.pictures(params.optJSONArray("input"));
        int id = request("turn/start", params);
        taskStart = new TaskStart(id, directory, task, params.getString("threadId"), pictures, attachments);
        try {
            return awaitResponse("turn/start", params, id);
        } finally {
            // Without the owning response, no buffered reply can become authoritative.
            taskStart = null;
        }
    }

    private JSONObject awaitResponse(String method, JSONObject params, int id) throws Exception {
        legacyPending.add(id);
        try {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!responses.containsKey(id)) {
            pump(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            if (System.nanoTime() > deadline) throw new Unanswered(method);
        }
        JSONObject response = responses.remove(id);
        if (response.has("error") && response.getJSONObject("error").optInt("code") == -32600
                && response.getJSONObject("error").optString("message").startsWith("no rollout found for thread id "))
            throw new MissingThread();
        if (response.has("error"))
            if (response.getJSONObject("error").optString("message").contains("routing discovery"))
                throw new IOException("Assistant network connection failed. Check the phone network and local proxy.");
        if (response.has("error")) throw new Refused(method, response.getJSONObject("error"));
        JSONObject result = response.getJSONObject("result");
        rememberModel(method, params, result);
        return result;
        } finally { legacyPending.remove(id); responses.remove(id); }
    }

    void initialize() throws Exception {
        try {
            JSONObject hello = call(
                "initialize",
                new JSONObject()
                        .put(
                                "clientInfo",
                                new JSONObject()
                                        .put("name", "taku_android")
                                        .put("title", "Taku Android")
                                        .put("version", "0.1.0"))
                        .put("capabilities", new JSONObject().put("experimentalApi", true)));
            if (managedSlot != null && !hello.has("userAgent")) throw new IOException("RUNTIME_UPDATE_HEALTH");
            send(new JSONObject().put("method", "initialized"));
        } catch (Exception error) {
            // A provider's JSON-RPC business error is not a failed binary or protocol.
            String reason = String.valueOf(error.getMessage());
            if (!process.isAlive() || reason.equals("RUNTIME_UPDATE_HEALTH")
                    || reason.equals("Assistant connection timed out: initialize")
                    || reason.startsWith("Assistant connection failed: initialize（-3260"))
                RuntimeManager.bootFailed("codex", managedSlot);
            throw error;
        }
        RuntimeManager.watchExit("codex", managedSlot, process, () -> closed);
        // Complete the migration before any native session can load MCP tools. A conflicting
        // user edit causes a fresh attempt on the next app-server start.
        BuiltinMcpConfig.retireLegacyOffer(new File("/data/local/agentos/home/.codex"), this::call);
    }

    boolean signedIn() throws Exception {
        if (magpie) {
            JSONObject state = ModelConnection.read();
            boolean ready = state.optBoolean("running") && state.getJSONArray("models").length() > 0;
            AgentAccount.gateway(ready, state.optString("message"));
            return ready;
        }
        JSONObject account = call("account/read", new JSONObject().put("refreshToken", false));
        AgentAccount.read(account);
        return !account.isNull("account");
    }

    /**
     * Starts one ChatGPT sign-in on the route in effect now, which the user may have just changed to
     * retry; one that yields no page or code ends as failed in the account view.
     */
    static void login(String type) throws Exception {
        CodexAppServer kept = shared;
        if (kept != null) kept.routeCheckDue = System.nanoTime();
        retireOutdated();
        try {
            shared().signIn(type);
        } catch (Exception error) {
            AgentAccount.failed(failureDetail(error));
            throw error;
        }
    }

    private void signIn(String type) throws Exception {
        if (signedIn() || !AgentAccount.loginId().isEmpty()) return;
        AgentAccount.starting();
        try {
            AgentAccount.started(call("account/login/start", new JSONObject().put("type", type)));
        } catch (Unanswered abandoned) {
            loginAbandoned = true;
            throw abandoned;
        }
    }

    private static String failureDetail(Exception error) {
        return error instanceof Refused ? ((Refused) error).detail : String.valueOf(error.getMessage());
    }

    private static String route() throws IOException {
        String endpoint = network.endpoint();
        return endpoint == null ? "" : endpoint;
    }

    private boolean outdated() {
        if (loginAbandoned) return true;
        long now = System.nanoTime();
        if (now - routeCheckDue < 0) return false;
        routeCheckDue = now + ROUTE_CHECK_NANOS;
        try { return !proxy.equals(route()); }
        catch (IOException unreadable) { return false; }
    }

    /** Whether something would be lost with this process. A task still queued starts on the next one. */
    private boolean inUse() {
        return !legacyPending.isEmpty() || !AgentAccount.loginId().isEmpty()
                || ModelConnection.running() || NativeBridge.admissions.active();
    }

    /** Whether a conversation that only this process has still expects its first message. */
    private boolean awaitsFirstMessage() {
        long now = System.nanoTime();
        for (FreshThread thread : freshThreads.values()) if (thread.expectedUntil - now > 0) return true;
        return !freshThreads.isEmpty() && firstMessageQueued();
    }

    /** A first message can wait behind other tasks for longer than any conversation is kept without one. */
    private boolean firstMessageQueued() {
        File[] tasks = new File(TaskBroker.ROOT, "tasks").listFiles();
        if (tasks == null) return false;
        for (File task : tasks) {
            if (!new File(task, "ready").isFile() || new File(task, "done").exists()) continue;
            try {
                JSONObject request = new JSONObject(TaskBroker.read(new File(task, "request.json")));
                if (freshThreads.containsKey(request.optString("conversationId"))) return true;
            } catch (Exception damaged) {
                // Sends nothing: TaskBroker sets a damaged record aside when its turn comes.
            }
        }
        return false;
    }

    /** The composer can create an in-memory thread before its first task is committed. */
    static boolean updateWouldInterrupt() {
        CodexAppServer server = shared;
        return server != null && (server.inUse() || server.awaitsFirstMessage());
    }

    /** Between tasks, drops a process whose route or sign-in is stale; the next request starts a new one. */
    private static void retireOutdated() {
        CodexAppServer server = shared;
        if (server == null) return;
        if (server.inUse()) {
            server.routeCheckDue = System.nanoTime();
            return;
        }
        if (!server.outdated() || server.awaitsFirstMessage()) return;
        server.close();
        shared = null;
    }

    void pump(long millis) throws Exception {
        NativeBridge.tick();
        String line = output.poll(Math.min(millis, 1000), TimeUnit.MILLISECONDS);
        if (line == null) return;
        if (EOF.equals(line)) throw new IOException(readerFailure.isEmpty() ? "The assistant service has exited" : readerFailure);
        JSONObject event = new JSONObject(line);
        if (event.has("id") && !event.has("method")) {
            // Before any buffered event of the turn is dispatched (TaskStart.deferred).
            String[] started = startingTurns.remove(event.getInt("id"));
            JSONObject startedTurn = event.optJSONObject("result") == null ? null : event.getJSONObject("result").optJSONObject("turn");
            if (started != null && startedTurn != null) turnModels.put(startedTurn.optString("id"), started[1]);
            NativeBridge.admissions.response(event.getInt("id"), !event.has("error"));
            if (NativeBridge.complete(event)) return;
            if (legacyPending.contains(event.getInt("id"))) responses.put(event.getInt("id"), event);
            TaskStart start = taskStart;
            if (start != null && start.requestId == event.getInt("id")) {
                if (!event.has("error")) activeTurn = start.bind(event.getJSONObject("result"));
                taskStart = null;
                if (!event.has("error")) while (!start.deferred.isEmpty()) dispatch(start.deferred.removeFirst());
            }
            return;
        }
        TaskStart start = taskStart;
        JSONObject params = event.optJSONObject("params");
        if (start != null && params != null && start.threadId.equals(params.optString("threadId"))) {
            if (start.deferred.size() >= 256) throw new IOException("TASK_START_RESPONSE_PENDING");
            start.deferred.addLast(event);
            return;
        }
        dispatch(event);
    }

    private void dispatch(JSONObject event) throws Exception {
        if (event.has("id")) {
            NativeBridge.request(this, event);
            return;
        }
        JSONObject cleanup = null;
        try { cleanup = processes.event(event); }
        catch (Exception unavailable) {
            cleanup = new JSONObject().put("complete", false).put("reason", "process-inspection-unavailable");
        }
        if (cleanup != null) NativeBridge.cancellation(event.getJSONObject("params").optString("threadId"), cleanup);
        if (!magpie) refusals.observe(event, turnModel(event));
        NativeBridge.event(event);
        events.accept(event);
    }

    void interrupt(String thread, String turn) throws Exception {
        PhoneGestures.endTurn(thread,turn);
        AgentViews.interruptReply(thread, turn);
        request("turn/interrupt", new JSONObject().put("threadId", thread).put("turnId", turn));
    }

    @Override
    public void close() {
        processes.close();
        NativeBridge.closed();
        closed = true;
        if (workerRelayId != null) MagpieWorkerRelay.revokeShared(workerRelayId);
        reader.interrupt();
        try {
            input.close();
        } catch (Exception ignored) {
        }
        process.destroy();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    static volatile CodexAppServer shared;
    static JSONObject workspaceProcessProof(String thread) throws Exception {
        CodexAppServer server = shared;
        if (server == null || server.closed || !server.process.isAlive())
            return new JSONObject().put("verified", false).put("complete", false)
                    .put("reason", "runtime-unavailable").put("observedAt", System.currentTimeMillis());
        return server.processes.workspaceProof(thread);
    }
    static boolean booting;
    // Native callbacks read task ownership from socket workers while this dispatcher runs the turn.
    static volatile JSONObject currentRequest;
    static volatile String activeThread = "", activeTurn = "";
    static String finalText = "", completion = "";
    private static TurnFailure turnFailure;

    static CodexAppServer shared() throws Exception {
        String before = RuntimeManager.runtimeSlot("codex");
        try {
            return startIfNeeded();
        } catch (Exception error) {
            // Restart before submitting any work, and only if this attempt rolled back.
            if (before != null && !before.equals(RuntimeManager.runtimeSlot("codex"))) return startIfNeeded();
            throw error;
        }
    }

    private static CodexAppServer startIfNeeded() throws Exception {
        if (shared == null) {
            AgentViews.runtimeClosed();
            File diagnostics = new File(TaskBroker.ROOT, "agent-view");
            diagnostics.mkdirs();
            shared =
                    new CodexAppServer(
                            diagnostics,
                            event -> {
                                AgentAccount.event(event);
                                AgentViews.event(event);
                                try { HarnessContext.event(event); }
                                catch (Exception auditUnavailable) { HarnessContext.auditIncomplete = true; }
                                try { TakuChatMemory.event(event); }
                                catch (Exception memoryUnavailable) { }
                                JSONObject params = event.optJSONObject("params");
                                if (params == null
                                        || currentRequest == null
                                        || !activeThread.equals(params.optString("threadId")))
                                    return;
                                String method = event.optString("method");
                                JSONObject turn = params.optJSONObject("turn");
                                String eventTurn = turn == null ? params.optString("turnId") : turn.optString("id");
                                if (activeTurn.isEmpty() || !activeTurn.equals(eventTurn)) return;
                                if ("item/completed".equals(method)) {
                                    JSONObject item = params.optJSONObject("item");
                                    if (item != null
                                            && "agentMessage".equals(item.optString("type")))
                                        finalText = item.optString("text");
                                }
                                if ("turn/completed".equals(method)) {
                                    JSONObject ended = params.getJSONObject("turn");
                                    if (activeTurn.equals(ended.getString("id"))) {
                                        completion = ended.getString("status");
                                        if ("completed".equals(completion) && shared != null && shared.managedSlot != null)
                                            RuntimeManager.stable("codex", shared.managedSlot);
                                        turnFailure = "failed".equals(completion) ? TurnFailure.from(ended.optJSONObject("error")) : null;
                                    }
                                }
                            });
            try {
                booting=true;
                try { shared.initialize(); SkillUninstall.recover(shared); } finally { booting=false; }
            } catch (Exception error) {
                shared.close();
                shared = null;
                throw error;
            }
        }
        return shared;
    }

    static JSONObject options(String instructions) throws Exception {
        JSONObject options = new JSONObject()
                .put("cwd", "/data/local/agentos/work")
                .put("approvalPolicy", "never")
                .put("sandbox", "danger-full-access");
        if (instructions != null) options.put("developerInstructions", instructions);
        return options;
    }

    static void control(File directory, JSONObject request) throws Exception {
        JSONObject answer = new JSONObject();
        try {
            String method = request.getString("method");
            JSONObject params = request.optJSONObject("params");
            if (params == null) params = new JSONObject();
            JSONObject result;
            boolean acpRead = Set.of("thread/read", "thread/activity/markRead", "thread/pinToTop/set").contains(method) && !RuntimeManager.isCodexThread(params.optString("threadId"));
            boolean acpDefault = "thread/start".equals(method) && !RuntimeManager.isActiveCodex();
            CodexAppServer server = acpRead || acpDefault || "thread/list".equals(method) ? shared : shared();
            if (method.startsWith("skills/")) {
                boolean active = currentRequest != null;
                try (CleanupWork.Held bridgeHeld = NativeBridge.lock()) {
                    for (JSONObject state : NativeBridge.state.values())
                        active |= !state.optString("activeTurnId").isEmpty();
                }
                if (active && !method.equals("skills/read")) throw new IOException("A task is running. Manage skills after it finishes.");
                if (active) result = AgentSkills.readWhileRunning(params.optString("threadId"));
                else {
                    boolean admitted = false;
                    try { NativeBridge.admissions.beginSkillMaintenance(); admitted = true; }
                    catch (IOException busy) { if (!method.equals("skills/read")) throw busy; }
                    if (!admitted) result = AgentSkills.readWhileRunning(params.optString("threadId"));
                    else try { result = AgentSkills.control(server, method, params); }
                    finally { NativeBridge.admissions.endSkillMaintenance(); }
                }
            } else if (method.equals("harness/read") || method.equals("harness/refresh")) {
                String id = params.optString("threadId");
                if (method.equals("harness/refresh")) {
                    if (currentRequest != null) throw new IOException("A task is running. The update will apply to the next turn.");
                    if (!server.freshThreads.containsKey(id)) server.call("thread/resume", options(HarnessContext.background(id)).put("threadId", id).put("excludeTurns", true));
                    AgentSkills.refresh(server, false);
                    JSONObject context = new JSONObject(params.toString()).put("conversationId", id);
                    try { context.put("displayId", TaskBroker.command("/system_ext/bin/phone-display", "id").trim()); } catch (Exception missingDisplay) { context.put("displayId", ""); }
                    HarnessContext.prepare(server, id, context);
                }
                result = HarnessContext.read(id);
            } else if (method.startsWith("account/")) {
                result = accountControl(server, method, params);
            } else if ("thread/start".equals(method)) {
                if (acpDefault) {
                    result = RuntimeManager.createAcpThread();
                } else {
                    AgentSkills.refresh(server, false);
                    JSONObject seed = HarnessContext.seed();
                    result = server.call(method, options(seed.getString("text")).put("dynamicTools", NativeBridge.toolDefinitions()));
                    HarnessContext.started(result.getJSONObject("thread").getString("id"), seed);
                    AgentViews.save(result.getJSONObject("thread"));
                    server.freshThreads.put(result.getJSONObject("thread").getString("id"), new FreshThread(result));
                }
            } else if ("thread/list".equals(method) && params.optBoolean("archived")) {
                JSONArray page = new JSONArray();
                List<JSONObject> others = RuntimeManager.archivedAcpThreads();
                listCodex(() -> !others.isEmpty(), codex -> {
                    JSONArray archived = threadPage(codex, true);
                    for (int i = 0; i < archived.length(); i++) page.put(archived.getJSONObject(i));
                });
                for (JSONObject thread : others) page.put(thread);
                result = new JSONObject().put("data", AgentViews.rows(page)).put("source", "app-server");
                SessionRemovalRuntime.filter(result);
                FeedTurns.filterThreads(result);
            } else if ("thread/list".equals(method)) {
                listCodex(RuntimeManager::hasAcpHistory, codex -> {
                    JSONArray data = threadPage(codex, false);
                    for (int i = 0; i < data.length(); i++) {
                        JSONObject row = data.getJSONObject(i);
                        if (!AgentViews.threads.containsKey(row.getString("id"))) AgentViews.saveMetadata(row);
                    }
                    for (JSONObject pinned : ThreadActivity.pinnedBeyond(id -> AgentViews.threads.containsKey(id)
                            || !RuntimeManager.isCodexThread(id) || SessionRemovalRuntime.pending(id),
                            id -> codex.call("thread/read", new JSONObject().put("threadId", id).put("includeTurns", false)).getJSONObject("thread"),
                            codex.modelProvider()))
                        AgentViews.saveMetadata(pinned);
                });
                RuntimeManager.restoreAcpThreads();
                AgentViews.index();
                result = new JSONObject(TaskBroker.read(new File(AgentViews.ROOT, "threads.json")));
                SessionRemovalRuntime.filter(result);
                FeedTurns.filterThreads(result);
            } else if ("thread/activity/markRead".equals(method)) {
                String id = params.getString("threadId");
                if (!id.matches("[a-f0-9-]{36}")) throw new IOException("Invalid conversation identifier");
                result = ThreadActivity.markRead(id, System.currentTimeMillis());
                AgentViews.index();
            } else if ("thread/pinToTop/set".equals(method)) {
                String id = params.getString("threadId");
                boolean pin = params.getBoolean("pinned");
                // Unpinning always works; a pin outlives everything else in the record, so it must name a live conversation.
                if (pin) requireLive(server, id);
                result = ThreadActivity.pinToTop(id, pin, System.currentTimeMillis());
                AgentViews.index();
            } else if ("thread/name/set".equals(method)) {
                String id = params.getString("threadId"), name = params.getString("name").trim();
                if (!id.matches("[a-f0-9-]{36}") || name.isEmpty() || name.length() > 120)
                    throw new IOException("Invalid conversation title");
                server.call(method, new JSONObject().put("threadId", id).put("name", name));
                if (server.freshThreads.containsKey(id)) {
                    result = server.freshThreads.get(id).result;
                    result.getJSONObject("thread").put("name", name);
                } else result =
                        server.call(
                                "thread/read",
                                new JSONObject().put("threadId", id).put("includeTurns", false));
                JSONObject updated = result.getJSONObject("thread");
                AgentViews.saveMetadata(updated);
                result = new JSONObject().put("threadId", id).put("loaded", true);
            } else if ("thread/read".equals(method)) {
                String id = params.getString("threadId");
                if (!id.matches("[a-f0-9-]{36}")) throw new IOException("Invalid conversation identifier");
                boolean fresh = server != null && server.freshThreads.containsKey(id);
                if (!RuntimeManager.isCodexThread(id)) {
                    JSONObject projected = RuntimeManager.readAcpThread(id);
                    fresh = projected.getJSONArray("turns").length() == 0;
                    result = new JSONObject().put("thread", projected);
                } else if (fresh) {
                    result = new JSONObject(server.freshThreads.get(id).result.toString());
                    JSONObject projected = AgentViews.snapshot(id);
                    if (projected != null) result.put("thread", projected);
                } else try {
                    result =
                        server.call(
                                "thread/read",
                                new JSONObject().put("threadId", id).put("includeTurns", false));
                } catch (MissingThread missing) {
                    File projection = new File(AgentViews.ROOT, id + ".json");
                    JSONObject prior = new JSONObject(TaskBroker.read(projection));
                    if (prior.optJSONArray("turns") == null || prior.getJSONArray("turns").length() != 0)
                        throw missing;
                    result = new JSONObject().put("threadUnavailable", true);
                }
            if (result.has("thread")) {
                JSONObject nativeThread = result.getJSONObject("thread");
                AgentViews.saveMetadata(nativeThread);
                JSONArray turns = nativeThread.optJSONArray("turns");
                result = new JSONObject().put("threadId", nativeThread.getString("id")).put("loaded", true)
                        .put("freshEmpty", fresh && turns != null && turns.length() == 0);
            }
            } else throw new IOException("Unsupported conversation operation");
            if (result.has("thread")) {
                String id = result.getJSONObject("thread").getString("id");
                if (method.equals("thread/read") || method.equals("thread/name/set")) AgentViews.prepareReply(id, true);
                result.put("thread", AgentViews.snapshot(id));
            }
            answer.put("ok", true).put("result", result);
        } catch (Exception error) {
            answer.put("ok", false).put("message", NativeBridge.publicError(error));
        }
        TaskBroker.write(new File(directory, "response.json"), answer.toString());
        TaskBroker.write(new File(directory, "done"), "control");
    }

    private interface CodexList { void add(CodexAppServer codex) throws Exception; }

    /**
     * Codex's part of a conversation list. While Codex cannot start, the conversations of the other
     * runtimes are the list and stay within reach; with none of those, its failure is the answer.
     */
    private static void listCodex(BooleanSupplier others, CodexList list) throws Exception {
        try { list.add(shared()); }
        catch (Exception unavailable) { if (!others.getAsBoolean()) throw unavailable; }
    }

    private static JSONArray threadPage(CodexAppServer codex, boolean archived) throws Exception {
        return codex.call("thread/list", new JSONObject()
                .put("cwd", "/data/local/agentos/work").put("limit", 100).put("archived", archived)
                // The interactive queue also serves composer sends. Do not scan rollouts here.
                .put("useStateDbOnly", true).put("sourceKinds", new JSONArray())).getJSONArray("data");
    }

    private static void requireLive(CodexAppServer server, String id) throws Exception {
        if (SessionRemovalRuntime.pending(id) || FeedTurns.hidden(id)) throw new IOException("THREAD_UNAVAILABLE");
        if (!RuntimeManager.isCodexThread(id)) {
            RuntimeManager.requireAvailableAcpThread(id);
            RuntimeManager.readAcpThread(id);
        } else if (PhoneSubAgents.removalState(server::call, id) != SessionRemovals.State.ACTIVE)
            throw new IOException("THREAD_UNAVAILABLE");
    }

    private static JSONObject accountControl(
            CodexAppServer server, String method, JSONObject params) throws Exception {
        if ("account/login/start".equals(method)) {
            // Refused before anything starts, so the account view stays as it is.
            if (server.magpie) throw new IOException("Manage Magpie services in Model connection.");
            if (currentRequest != null) throw new IOException("execution active");
            String type = params.optString("type");
            if (!type.equals("chatgpt") && !type.equals("chatgptDeviceCode"))
                throw new IOException("unsupported account mode");
            try { login(type); }
            catch (Exception error) { throw new IOException("account operation failed"); }
            return new JSONObject();
        }
        try {
            if ("account/read".equals(method)) {
                server.signedIn();
            } else if ("account/login/cancel".equals(method)) {
                String id = AgentAccount.loginId();
                if (!id.isEmpty()) server.call(method, new JSONObject().put("loginId", id));
                AgentAccount.cancelled();
            } else throw new IOException("unsupported account operation");
            // Queue responses contain no account metadata, code, URL, or token.
            return new JSONObject();
        } catch (Exception error) {
            AgentAccount.failed(failureDetail(error));
            throw new IOException("account operation failed");
        }
    }

    static void tick() throws Exception {
        retireOutdated();
        NativeBridge.tick();
        // A sign-in or a connection switch on a socket worker can replace the shared process meanwhile.
        CodexAppServer server = shared;
        if (server != null) {
            server.pump(1);
            // Drain already-arrived events even while idle, up to 2000 lines; processing one long-output event per 150ms would delay turn completion by minutes.
            for (int i = 0; i < 2000 && server == shared && !server.output.isEmpty(); i++) server.pump(0);
            if (AgentAccount.refreshRequested && server == shared) {
                AgentAccount.refreshRequested = false;
                server.signedIn();
            }
        }
    }

    static long executionLimitNanos(JSONObject request) {
        // The trusted composer gateway adds this receipt to persisted user submissions.
        // Panel continuations can also carry a receipt and keep the normal task budget.
        boolean composer = !request.has("kind") && !request.has("panelUpdate")
                && LIVE_UUID.matcher(request.optString("conversationId")).matches()
                && LIVE_UUID.matcher(request.optString("composerRequestId")).matches();
        return composer ? COMPOSER_EXECUTION_LIMIT_NANOS : TASK_EXECUTION_LIMIT_NANOS;
    }

    static void run(File directory, JSONObject request) throws Exception {
        run(directory, request, System::nanoTime);
    }

    static void run(File directory, JSONObject request, LongSupplier monotonicNanos) throws Exception {
        // Queued tasks run back to back, without a tick in between.
        retireOutdated();
        CodexAppServer server = shared();
        currentRequest = request;
        finalText = "";
        completion = "";
        turnFailure = null;
        activeThread = "";
        activeTurn = "";
        HarnessContext.auditIncomplete = false;
        boolean chat = request.has("conversationId");
        try {
            if (cancelledBeforeTurn(directory, request)) return;
            if (!server.signedIn()) {
                finishTask(directory, request, "needs_user", "This device has no connected account. Connect an account to start a conversation; your message draft remains on the phone.");
                return;
            }
            AgentSkills.refresh(server, false);
            JSONObject result;
            if (chat) {
                String requested = request.getString("conversationId");
                result = server.freshThreads.containsKey(requested) ? server.freshThreads.get(requested).result
                        : server.call("thread/resume", options(HarnessContext.background(requested)).put("threadId", requested).put("excludeTurns", true));
            } else {
                JSONObject seed = HarnessContext.seed();
                result = server.call("thread/start", options(seed.getString("text")).put("dynamicTools", NativeBridge.toolDefinitions()));
                HarnessContext.started(result.getJSONObject("thread").getString("id"), seed);
            }
            JSONObject thread = result.getJSONObject("thread");
            activeThread = thread.getString("id");
            if (chat) AgentViews.saveMetadata(thread);
            else AgentViews.save(thread);
            // Also protect composer requests queued before this build. Never filter explicit attachments.
            if (chat && request.optBoolean("includeScreenshot") && ComposerInput.omitStickerClawScreenshot(
                    request.optString("foreground"), request.optString("prompt"))) {
                request.put("includeScreenshot", false).remove("screenshot");
            }
            String replyMode = !chat ? "disabled" : request.optBoolean("feedAgent") ? "feedAgent" : "primary";
            HarnessContext.prepare(server, activeThread, new JSONObject(request.toString()).put("replyMode", replyMode));
            JSONArray content = ComposerInput.text(request.getString("prompt"));
            if (request.has("panelUpdate")) ComposerInput.appendPanelContext(content, request.optString("panelContext"));
            ComposerInput.appendQuote(content, request.optJSONObject("quote"));
            ComposerInput.appendPlugins(content, request.optJSONArray("plugins"));
            if ((!chat || request.optBoolean("includeScreenshot", false))
                    && new File(request.optString("screenshot")).isFile())
                content.put(
                        new JSONObject()
                                .put("type", "localImage")
                                .put("path", request.getString("screenshot")));
            if (chat) {
                JSONArray selected = AgentSkills.selected(activeThread);
                for (int i = 0; i < selected.length(); i++) {
                    JSONObject skill = selected.getJSONObject(i);
                    content.put(new JSONObject().put("type", "skill").put("name", skill.getString("name")).put("path", skill.getString("path")));
                }
            }
            if (cancelledBeforeTurn(directory, request)) return;
            List<ComposerInput.Attachment> attachments = ComposerInput.attachments(TaskBroker.ROOT, request.optJSONArray("attachments"));
            JSONObject params = ComposerInput.turnParams(activeThread, request.getString("prompt"), content, attachments);
            for (String key : new String[]{"model", "effort", "multiAgentMode", "serviceTier", ModelRefusals.FOLLOWS_DEFAULT})
                if (request.has(key)) params.put(key, request.opt(key));
            if ("economy".equals(request.optString("modelPreference")) && !request.has("model")) {
                // Automatic reminders run on the account's cheaper model when the catalog has one.
                try {
                    String economy = FeedTurns.economyModel(server.catalog());
                    if (economy != null) params.put("model", economy);
                } catch (Exception catalogUnavailable) {
                    // The default model judges instead.
                }
            }
            // A request without permissionMode (a shortcut or another background task) still runs with full access,
            // but no one chose it: lan_printer re-checks the broker's live phonePermission state, which then holds none.
            boolean chosen=request.opt("permissionMode") instanceof String;
            String permission=ProactiveEventJobs.turnPermission(request);
            if(!chosen)params.put(PERMISSION_DEFAULTED,true);
            params.put("approvalPolicy",permission.equals("ask")?"on-request":"never");
            params.put("sandboxPolicy",new JSONObject().put("type",permission.equals("readOnly")?"readOnly":permission.equals("ask")?"workspaceWrite":"dangerFullAccess"));
            if (!chat)
                params.put(
                        "outputSchema",
                        new JSONObject(
                                TaskBroker.read(
                                        new File(
                                                "/system_ext/etc/agentos/task-result.schema.json"))));
            if (chat && !request.optBoolean("feedAgent")) {
                try { TakuChatMemory.taskTurn(request, params); } catch (Exception memoryUnavailable) { }
            }
            JSONObject resultTurn = server.startTaskTurn(directory, request, params, attachments);
            server.freshThreads.remove(activeThread);
            activeTurn = resultTurn.getJSONObject("turn").getString("id");
            try { HarnessContext.turnStarted(activeThread, activeTurn, request.getString("id")); }
            catch (Exception auditUnavailable) { HarnessContext.auditIncomplete = true; }
            TaskBroker.write(
                    new File(directory, "runtime-info.json"),
                    new JSONObject()
                            .put("taskId", request.getString("id"))
                            .put("threadId", activeThread)
                            .put("turnId", activeTurn)
                            .put("runtime", "codex-" + RuntimeManager.codexVersion())
                            .put("model", result.getString("model"))
                            .put("turnStarted", true)
                            .put("harnessAuditComplete", !HarnessContext.auditIncomplete)
                            .put("screenshotAttached", (!chat || request.optBoolean("includeScreenshot", false)) && new File(request.optString("screenshot")).isFile())
                            .toString());
            TaskBroker.state(directory, request, "running", "Taku is working. You can continue using your phone.");
            // One fixed budget for the turn, including its final result. Streaming
            // messages, tool calls and user replies must not renew this deadline.
            long deadline = monotonicNanos.getAsLong() + executionLimitNanos(request);
            boolean stopped = false, timedOut = false;
            while (completion.isEmpty()) {
                if (!stopped
                        && (new File(directory, "cancel").exists()
                                || monotonicNanos.getAsLong() > deadline)) {
                    timedOut = !new File(directory, "cancel").exists();
                    server.interrupt(activeThread, activeTurn);
                    stopped = true;
                    deadline = monotonicNanos.getAsLong() + TimeUnit.SECONDS.toNanos(10);
                    TaskBroker.state(directory, request, "running", "Stopping. Completed actions will not be automatically undone.");
                }
                if (stopped && monotonicNanos.getAsLong() > deadline) {
                    server.close();
                    shared = null;
                    throw new IOException("Stopping has not been confirmed. Check the results on your phone");
                }
                server.pump(100);
                TaskBroker.controls();
            }
            String status = "failed", message = turnFailure == null ? "This turn failed. Please retry." : turnFailure.message;
            if ("interrupted".equals(completion)) {
                status = timedOut ? "failed" : "cancelled";
                message = timedOut ? "Execution timed out. Check the results of any actions." : "Stopped. Completed actions will not be automatically undone.";
                JSONObject cleanup = NativeBridge.state(activeThread).optJSONObject("cancellationCleanup");
                if (cleanup != null && !cleanup.optBoolean("complete")) {
                    status = "failed";
                    message = "The conversation was interrupted, but the underlying process has not confirmed stopping. Check the results of any actions.";
                }
            } else if ("completed".equals(completion)) {
                if (chat) {
                    EventOutcome.Verdict verdict = EventTurn.settle(request, "completed", "This turn has ended. See the reply for the actual results.");
                    status = verdict.state();
                    message = verdict.message();
                } else {
                    JSONObject answer = new JSONObject(finalText);
                    status = answer.getString("status");
                    message = answer.getString("message");
                    if (!Arrays.asList("completed", "failed", "needs_user").contains(status))
                        throw new IOException("Invalid runtime result format");
                }
                TaskBroker.write(new File(directory, "result.txt"), chat ? java.util.Objects.toString(AgentViews.readableTurn(activeThread, activeTurn), "") : finalText);
            }
            if (chat) {
                try {
                    JSONObject canonical =
                            server.call(
                                    "thread/read",
                                    new JSONObject()
                                            .put("threadId", activeThread)
                                            .put("includeTurns", false));
                    AgentViews.saveMetadata(canonical.getJSONObject("thread"));
                } catch (Exception historyUnavailable) {
                    // Execution has already reached a real terminal state; a view refresh
                    // failure must not turn completed device work into a failed task.
                    message += TaskBroker.HISTORY_UNSYNCED;
                }
            }
            if (HarnessContext.auditIncomplete) message += TaskBroker.HARNESS_INCOMPLETE;
            finishTask(directory, request, status, message);
        } finally {
            PhoneGestures.endTurn(activeThread,activeTurn);
            HarnessContext.turnEnded(activeThread, activeTurn);
            EventTurn.end();
            currentRequest = null;
            server.routeCheckDue = System.nanoTime();
            activeThread = "";
            activeTurn = "";
        }
    }

    /**
     * The one way a task of the queue ends, on every path of every runtime: the conclusion is stored first
     * ({@link EventTurn#conclude}), then the task record, and `done` last, so a crash in between is completed
     * with the same conclusion.
     */
    static void finishTask(File directory, JSONObject request, String state, String message) throws Exception {
        EventOutcome.Verdict end = EventTurn.conclude(request, state, message);
        TaskBroker.state(directory, request, end.state(), end.message());
        writePanelCompletion(directory, request, end.state());
        TaskBroker.finish(directory, end.state());
    }

    /**
     * Panel updates publish only from exactly one completed card reply of this task's turn, so the
     * manifest records every candidate and the failure code instead of guessing the newest reply.
     */
    static void writePanelCompletion(File directory, JSONObject request, String status) throws Exception {
        if (request.optJSONObject("panelUpdate") == null) return;
        String thread = request.getJSONObject("panelUpdate").getString("originThreadId"), turn = "";
        File info = new File(directory, "runtime-info.json");
        if (info.isFile()) {
            JSONObject value = new JSONObject(TaskBroker.read(info));
            if (!thread.equals(value.optString("threadId"))) throw new IOException("SOURCE_CHANGED");
            turn = value.optString("turnId");
        }
        JSONObject manifest = new JSONObject().put("schema", "taku.panel-completion/1")
                .put("taskId", request.optString("id")).put("threadId", thread).put("turnId", turn)
                .put("status", status).put("candidates", new JSONArray()).put("reply", JSONObject.NULL);
        if ("completed".equals(status) && !thread.isEmpty() && !turn.isEmpty()) {
            JSONArray replies = AgentViews.panelCompletion(thread, turn).optJSONArray("replies");
            JSONArray candidates = new JSONArray();
            if (replies != null) for (int i = 0; i < replies.length(); i++) {
                JSONObject reply = replies.getJSONObject(i), provenance = reply.optJSONObject("provenance");
                candidates.put(new JSONObject().put("replyId", reply.optString("id"))
                        .put("key", reply.optString("key")).put("revision", reply.getLong("revision"))
                        .put("contractHash", provenance == null ? "" : provenance.optString("contractHash"))
                        .put("anchorOrdinal", provenance == null ? -1 : provenance.optInt("anchorOrdinal", -1)));
            }
            manifest.put("candidates", candidates);
            if (replies != null && replies.length() == 1)
                manifest.put("reply", new JSONObject(replies.getJSONObject(0).toString()));
            else manifest.put("code", candidates.length() == 0 ? "REPLY_INCOMPLETE" : "PANEL_UPDATE_AMBIGUOUS");
        }
        TaskBroker.write(new File(directory, "panel-completion.json"), manifest.toString());
    }

    static boolean cancelledBeforeTurn(File directory, JSONObject request)
            throws Exception {
        if (!new File(directory, "cancel").exists()) return false;
        finishTask(directory, request, "cancelled", "Cancelled before execution.");
        return true;
    }
}
