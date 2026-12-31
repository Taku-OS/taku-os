package org.agentos.lab;

import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.ZipFile;
import org.json.*;

/** Device adapters and unused entrypoints only. Turn preparation, discovery and updates are real. */
final class TaskBroker {
    static final String HISTORY_UNSYNCED = " History has not fully synchronized. Reopen the conversation to refresh.";
    static final String HARNESS_INCOMPLETE = " Some Harness receipts have not been saved; native execution results are unchanged.";
    static File ROOT;
    static String read(File file) throws Exception { return Files.readString(file.toPath()); }
    static void write(File file, String text) throws Exception {
        file.getParentFile().mkdirs();
        Files.writeString(file.toPath(), text);
    }
    static String command(String... args) {
        if (Arrays.equals(args, new String[]{"/system_ext/bin/phone-display", "id"})) return "fixture-display";
        throw new AssertionError("Unexpected device command");
    }
    static void notifyUser(String id) {}
    static void state(File directory, JSONObject request, String status, String message) throws Exception {
        write(new File(directory, "state.json"), new JSONObject().put("state", status).put("message", message).toString());
    }
    /** Event wakes suppress subagent publication; other tasks do not need that adapter here. */
    static void finish(File directory, String outcome) throws Exception { write(new File(directory, "done"), outcome); }
    static void controls() {} // The fixture has no queued control tasks.
}
final class ModelConnection {
    static List<String> command() {
        return List.of(System.getProperty("java.home") + "/bin/java", "-cp",
                System.getProperty("java.class.path"), NativeTurnSkillsTest.class.getName(),
                "--runtime", TaskBroker.ROOT.getPath());
    }
    static boolean local() { return false; }
    static boolean running() { return false; }
    static JSONObject settings() { return new JSONObject().put("model", "fixture"); }
    static JSONObject read() { throw new AssertionError("Model settings are outside this test"); }
}
final class TurnProcesses {
    static final String OWNER_ENV = "TAKU_RUNTIME_INSTANCE";
    TurnProcesses(String owner) {}
    void starting(String thread) {}
    void interrupting(String thread, String turn) {}
    JSONObject event(JSONObject event) { return null; }
    JSONObject workspaceProof(String thread) { return new JSONObject(); }
    void close() {}
}
final class WorkspaceAdmissions {
    boolean active() { return false; }
    static final class Ticket {}
    Ticket queue(String method, String thread) { return new Ticket(); }
    void requireCurrent(Ticket ticket) {}
    void beforeSend(int id, Ticket ticket) {}
    void failedBeforeSend(Ticket ticket) {}
    void response(int id, boolean success) {}
    void beginSkillMaintenance() throws IOException { throw new AssertionError("Skill management is outside this test"); }
    void endSkillMaintenance() {}
    static boolean execution(String method) { return false; }
}
final class NativeBridge {
    static final class Call {
        interface Guard { void check() throws Exception; }
        final String method;
        final JSONObject params;
        final CompletableFuture<JSONObject> result = new CompletableFuture<>();
        WorkspaceAdmissions.Ticket admission = new WorkspaceAdmissions.Ticket();
        Guard workspaceGuard;
        boolean nativeSent, cleanup, userWords;
        Call(String method, JSONObject params) { this.method = method; this.params = params; }
        JSONObject dispatchParams() { return params; }
        void claimDispatch() {}
    }
    static final WorkspaceAdmissions admissions = new WorkspaceAdmissions();
    static final Map<Integer, Call> calls = new HashMap<>();
    static final Map<String, JSONObject> state = new HashMap<>();
    static final Map<String, JSONObject> requests = new HashMap<>();
    static final Map<String, String> phonePermissions = new HashMap<>();
    static final Queue<Call> inbox = new ArrayDeque<>();
    static CleanupWork.Held lock() { return new CleanupWork.Held(); }
    static void tick() throws Exception {
        for (int n = 0; n < 4; n++) {
            Call call = inbox.poll();
            if (call == null) return;
            CodexAppServer.shared.nativeRequest(call);
        }
    }
    static boolean complete(JSONObject response) {
        Call call = calls.remove(response.getInt("id"));
        if (call == null) return false;
        call.result.complete(response.getJSONObject("result"));
        return true;
    }
    static List<GeneratedFiles.Submitted> pictures(JSONArray input) { return List.of(); }
    static void imagesSubmitted(String thread, String turn, List<GeneratedFiles.Submitted> pictures) {}
    static void attachmentsSubmitted(String thread, List<ComposerInput.Attachment> attachments) {}
    static void event(JSONObject event) {}
    static void request(CodexAppServer server, JSONObject request) { throw new AssertionError("Unexpected server request"); }
    static void cancellation(String thread, JSONObject cleanup) {}
    static void setPhonePermission(String thread, String permission) { phonePermissions.put(thread, permission); }
    static void setPhonePermission(String thread, String permission, boolean chosen) { phonePermissions.put(thread, permission); }
    static void stopPhoneTurn(String thread, String turn) {}
    static JSONObject state(String thread) { return state.get(thread); }
    static JSONArray toolDefinitions() { return new JSONArray(); }
    static String publicError(Exception error) { return error.getMessage(); }
    static void closed() { calls.clear(); inbox.clear(); }
}
final class CleanupWork {
    static final class Held implements AutoCloseable {
        @Override public void close() {}
    }
}
final class SessionRemovalRuntime {
    static boolean pending(String thread) { return false; }
    static void filter(JSONObject result) {}
}
/** Pinning a conversation asks whether it is live; that is outside this fixture. */
final class SessionRemovals {
    enum State { ACTIVE }
}
final class PhoneSubAgents {
    interface Rpc { JSONObject call(String method, JSONObject params) throws Exception; }
    static SessionRemovals.State removalState(Rpc rpc, String session) { throw new AssertionError("Unexpected check"); }
}
final class HarnessCatalog {
    static String apk() { return new File(TaskBroker.ROOT, "assistant.apk").getPath(); }
    static String asset(ZipFile zip, String path) throws Exception {
        try (InputStream input = zip.getInputStream(zip.getEntry(path))) {
            return new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }
    static JSONArray modules() { return new JSONArray(); }
    static String compose(JSONArray modules) throws Exception { return HarnessStore.canonical(modules); }
}
final class HarnessEnvironment {
    static JSONObject collect(JSONObject request) {
        return new JSONObject().put("os", new JSONObject()).put("capabilities", new JSONObject())
                .put("current", new JSONObject().put("backgroundDisplayId", request.optString("displayId")));
    }
}
final class MemoryBridge {
    static JSONObject context;
    static JSONObject query;
    static final BlockingQueue<List<String>> commands = new LinkedBlockingQueue<>();
    static String command(String... args) { commands.add(List.of(args)); return ""; }
    static JSONObject provider(String method, JSONObject params) throws Exception {
        if (!method.equals("context")) throw new AssertionError(method);
        query = params;
        if (params.optBoolean("skipMemory"))
            return new JSONObject().put("state","disabled").put("items",new JSONArray());
        return context;
    }
}
final class TakuChatMemory { static String typed(JSONArray input) {return input==null?null:input.optJSONObject(0).optString("text");}  static boolean userWords(JSONObject request) { return request.optBoolean("userWords"); } static void request(String method,JSONObject params,boolean userWords,java.util.concurrent.CompletableFuture<JSONObject> result) {} static void taskTurn(JSONObject task,JSONObject params) {} static void event(JSONObject event) {} static void switched(boolean on) {} }
final class MemoryGen {
    static final Set<String> threads = new HashSet<>();
    static boolean owns(String thread) { return threads.contains(thread); }
}
final class DedicatedScreensOnDevice {
    static DedicatedScreensOnDevice shared() { return new DedicatedScreensOnDevice(); }
    boolean agentAdmitted(String thread) { return true; }
}
final class SystemAi {
    static void requireEnabled() {}
    static JSONObject config() { return new JSONObject().put("revision", 1); }
}
final class AgentViews {
    static final File ROOT = new File("unused-view-fixture");
    static final Map<String, JSONObject> threads = new HashMap<>();
    static JSONArray rows(JSONArray threads) { return threads; }
    static void prepareReply(String thread, boolean enabled) {}
    static void prepareReply(String thread, boolean enabled, JSONArray provided) {}
    static void interruptReply(String thread, String turn) {}
    static void event(JSONObject event) {}
    static void runtimeClosed() {}
    static void save(JSONObject thread) { threads.put(thread.getString("id"), thread); }
    static void saveMetadata(JSONObject thread) { save(thread); }
    static void index() {}
    static JSONObject snapshot(String thread) { return threads.get(thread); }
    static String readableTurn(String thread, String turn) { return ""; }
    static JSONObject panelCompletion(String thread, String turn) { return new JSONObject().put("replies", new JSONArray()); }
}
final class AgentAccount {
    static boolean refreshRequested;
    static void gateway(boolean ready, String message) {}
    static void read(JSONObject response) {}
    static void event(JSONObject event) {}
    static String loginId() { return ""; }
    static void starting() {}
    static void started(JSONObject response) {}
    static void cancelled() {}
    static void failed(String detail) {}
}
final class PhoneGestures { static void endTurn(String thread, String turn) {} }
final class UiCardRequest { static final String ROLES = ""; }
final class SkillIcons { static void installed(JSONObject row, File directory, JSONObject display) {} }
final class SkillVersion {
    static boolean hasBackup(String name) { return false; }
    static JSONObject check(String path) { throw new AssertionError("Unexpected version check"); }
    static void upgrade(String path, String commit) { throw new AssertionError("Unexpected upgrade"); }
    static void rollback(String path) { throw new AssertionError("Unexpected rollback"); }
}
final class SkillUninstall {
    static void recover(CodexAppServer server) {}
    static void deleteTree(java.nio.file.Path path) throws IOException {
        try (var paths = Files.walk(path)) {
            for (var entry : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(entry);
        }
    }
    static void remove(CodexAppServer server, JSONObject skill) { throw new AssertionError("Unexpected uninstall"); }
}
final class SkillCommunity {
    static JSONArray sources() { return new JSONArray(); }
    static JSONObject catalog(String source) { throw new AssertionError("Unexpected community read"); }
    static JSONObject detail(String source, String name, String commit) { throw new AssertionError("Unexpected community read"); }
    static void add(String repo, String path, boolean privateRepo) { throw new AssertionError("Unexpected community write"); }
    static JSONObject install(String source, String name, String commit) { throw new AssertionError("Unexpected install"); }
}

final class ThreadActivity {
    interface Reader {JSONObject read(String thread) throws Exception;}
    static java.util.List<JSONObject> pinnedBeyond(java.util.function.Predicate<String> listed, Reader reader, String provider) {return java.util.List.of();}
    static JSONObject pinToTop(String thread, boolean pin, long now) {return new JSONObject();}
    static JSONObject markRead(String thread, long now) {
        throw new AssertionError("Thread activity is outside this fixture");
    }
}

final class RuntimeManager {
    // The host fixture uses bundled Codex, with no managed update slot.
    static String codexVersion() { return "fixture"; }
    static String runtimeSlot(String id) { return null; }
    static void bindUpdate(String id, ProcessBuilder builder) {}
    static void bootFailed(String id, String slot) {}
    static void watchExit(String id, String slot, Process process, java.util.function.BooleanSupplier closed) {}
    static void stable(String id, String slot) { throw new AssertionError("Unexpected managed runtime slot"); }
    static boolean hasAcpHistory() { return false; }
    static List<JSONObject> archivedAcpThreads() { return List.of(); }
    static void restoreAcpThreads() {}
    static JSONObject readAcpThread(String id) { throw new AssertionError("Unexpected ACP read"); }
    static void requireAvailableAcpThread(String id) { throw new AssertionError("Unexpected ACP check"); }
    static boolean isActiveCodex() { return true; }
    static boolean isCodexThread(String threadId) { return true; }
    static JSONObject createAcpThread() throws Exception {
        throw new AssertionError("ACP runtime is outside this fixture");
    }
    static void runAcpTask(File directory, JSONObject request) throws Exception {
        throw new AssertionError("ACP runtime is outside this fixture");
    }
}

final class NativePollTask {
    static void run(File dir, JSONObject request) throws Exception {
        if (!"registered-id".equals(request.getString("pollSendIntentId"))) throw new AssertionError();
        TaskBroker.finish(dir, "native-poll");
    }
}
