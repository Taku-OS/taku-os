package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.json.JSONObject;

/** Host stand-ins for ModelConnection's neighbours. ModelConnection and ModelConnectionFile are production sources. */
final class TaskBroker {
    static File TASKS = new File(System.getProperty("java.io.tmpdir"), "agy-connection-tasks-unused");
    static String read(File f) throws Exception { return new String(Files.readAllBytes(f.toPath()), "UTF-8"); }
    static String command(String... a) throws Exception { throw new IOException("no device"); }
}
final class MagpieSettings {
    /** Settings.Global stand-in for the Magpie scene bindings. */
    static final Map<String, String> scenes = new HashMap<>();
    static final List<String> binds = new ArrayList<>();
    interface Commit { void save() throws Exception; }
    static String bindModel(String scene, String model, boolean replace, Commit commit) throws Exception {
        String result = bindModel(scene, model, replace);
        commit.save(); return result;
    }
    static String bindModel(String scene, String model, boolean replace) { binds.add(scene + "=" + model); scenes.put(scene, "group/route-" + scene); return scenes.get(scene); }
    static String scene(String scene) { return scenes.getOrDefault(scene, ""); }
}
final class NativeBridge {
    static final Map<Integer, Object> calls = new ConcurrentHashMap<>();
    static final Map<String, JSONObject> state = new LinkedHashMap<>();
    private static final ReentrantLock lock = new ReentrantLock();
    static CleanupWork.Held lock() { return CleanupWork.lock(lock); }
    static String read(InputStream in, int limit) throws IOException { return new String(in.readAllBytes(), "UTF-8"); }
}
final class CodexAppServer {
    static JSONObject currentRequest;
    static CodexAppServer shared;
    static int closes;
    void close() { closes++; }
}
final class AgentAccount { static boolean refreshRequested; }
final class AcpDrivers {
    static final AcpDrivers SHARED = new AcpDrivers();
    JSONObject describe(JSONObject result) throws Exception { return result.put("claude",ClaudeCode.status()); }
    String prepare(String mode,String model) throws Exception {
        if (RuntimeRegistry.BUILTINS.require(mode).usesCatalog()) return AgyAcpChat.prepareUse(model);
        ClaudeCode.requireReady(); return "";
    }
}
final class ClaudeCode {
    static boolean connected;
    static void requireReady() throws IOException { if(!connected)throw new IOException("CLAUDE_SIGN_IN_REQUIRED"); }
    static JSONObject status() { return new JSONObject().put("state",connected?"ready":"needs_login"); }
}
final class AgyAcpChat {
    static JSONObject runtimeControl(JSONObject input) { throw new AssertionError("Unexpected switch"); }
    static String codexRecap(String id) { return ""; }
    static void bindDefault(String id) {}
    static void delivered(String id, String owner) {}
    static boolean running;
    static String offered = "gemini-3.8-flash";
    static final List<String> prepared = new ArrayList<>();
    static boolean anyRunning() { return running; }
    static JSONObject connectionView() throws Exception { return new JSONObject().put("state", "ready"); }
    static String prepareUse(String model) throws Exception {
        prepared.add(model);
        String picked = model.isEmpty() ? offered : model;
        if (!picked.equals(offered) && !picked.equals("gemini-4-pro")) throw new IOException("AGY_MODEL_UNAVAILABLE");
        return picked;
    }
}
final class MagpieWorkerRelay { static final String BASE_URL = "http://127.0.0.1:3425"; }
final class MagpieGatewayAuth { static String bearerHeader(File directory) { throw new AssertionError("No live catalog in this fixture"); } }
