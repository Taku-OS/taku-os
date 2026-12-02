package org.agentos.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import java.io.File;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;

/** Device boundaries for exercising ComposerDelivery.call on the host JVM. */
final class NativeClient {
    static String activeTurn;
    static JSONObject steerParams;
    static JSONObject state(String thread) {
        return new JSONObject().put("ready", true).put("activeTurnId", activeTurn);
    }
    static JSONObject rpcSync(String method, JSONObject params) {
        if ("thread/read".equals(method)) return new JSONObject().put("thread", new JSONObject().put("id", params.getString("threadId")));
        if (!"turn/steer".equals(method)) throw new AssertionError(method);
        steerParams = params;
        return new JSONObject().put("turnId", activeTurn);
    }
    static JSONObject exchange(JSONObject input) { throw new AssertionError(input); }
}

final class MatterRuntime {
    final PanelNativeServices services;
    private MatterRuntime(Context context) { services = new PanelNativeServices(context); }
    static MatterRuntime get(Context context) { return new MatterRuntime(context); }
    MatterRuntime getPanels() { return this; }
    JSONObject composerReceipt(JSONObject request) { throw new AssertionError(request); }
    JSONObject continueComposer(JSONObject request) { throw new AssertionError(request); }
}

final class SourceAdapters {
    static JSONObject readObject(File file) throws Exception { return new JSONObject(Files.readString(file.toPath())); }
}

final class ComposerOptions {
    static ComposerOptions prepareSubmission() { return new ComposerOptions(); }
    void apply(SharedPreferences prefs, String thread, JSONObject options) { }
}

final class AssistantInvocationCapture {
    static void reserve(Context context, String id, JSONObject options, String invocationId) { }
    static void discard(Context context, String id) { }
    static void settle(Context context, JSONObject request, JSONObject receipt) { }
    static void append(Context context, JSONObject request, JSONArray input) { }
    static void check(Context context, JSONObject request) { }
    static Bitmap image(Context context, JSONObject request) { return null; }
}

final class ComposerAttachments {
    static void sweep(Context context) { }
}

final class DiningPollSend {
    static void checkSubmission(Context context, String intentId, String thread) {
        throw new AssertionError("Unexpected dining poll submission: " + intentId);
    }
}

final class PluginManagerBridge {
    static JSONObject execute(JSONObject request) { throw new AssertionError(request); }
}
