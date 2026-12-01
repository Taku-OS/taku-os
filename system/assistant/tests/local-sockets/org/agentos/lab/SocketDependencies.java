package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;

// Service doubles only; the three socket server classes and their gates are unmodified.
final class AgentAccount {
    static int calls;
    static String snapshot() { calls++; return "{\"state\":\"signed-out\"}"; }
}
final class SystemAi {
    static final File ROOT = new File(System.getProperty("socket.test.root"));
    static int reads, writes;
    static JSONObject config() {
        reads++;
        return new JSONObject().put("enabled", true).put("audioEnabled", true)
                .put("revision", 1).put("apps", new JSONObject());
    }
    static void control(JSONObject request) { writes++; }
    static void save(File file, JSONObject value) throws Exception { writes++; Files.writeString(file.toPath(), value.toString()); }
}
final class TaskBroker {
    static String read(File file) throws Exception { return Files.readString(file.toPath()); }
}
final class MagpieSettings {
    static String binding(String pkg, String kind) { return ""; }
}
final class NativeBridge {
    static final Byok byok = new Byok();
    static final class Byok {
        int credentialCalls;
        JSONObject falSettings() { return new JSONObject().put("configured", true); }
        JSONObject geminiSettings() { return new JSONObject().put("configured", true); }
        JSONObject falControl(JSONObject request) { return falSettings(); }
        void liveControl(JSONObject request) { }
        JSONObject falCredential() { credentialCalls++; return new JSONObject().put("key", "fixture-only"); }
        JSONObject liveCredential() { credentialCalls++; return new JSONObject().put("key", "fixture-only"); }
    }
}
final class AudioTextTranslation {
    static JSONObject prepare() { return new JSONObject(); }
    static JSONObject translate(JSONObject request) { return new JSONObject(); }
}
