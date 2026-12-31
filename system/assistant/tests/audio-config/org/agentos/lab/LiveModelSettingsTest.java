// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;

/** The real AudioConfigBridge settings path for choosing a Live model and for the user's own model server. */
public final class LiveModelSettingsTest {
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
  static JSONObject settings(JSONObject request) throws Exception { return AudioConfigBridge.settings(request.put("op", "settings")); }
  static JSONObject live() throws Exception { return settings(new JSONObject().put("action", "read")).getJSONObject("live"); }
  static JSONObject saved() throws Exception { return new JSONObject(Files.readString(new File(SystemAi.ROOT, "audio-settings.json").toPath())); }
  static String refused(JSONObject request) throws Exception {
    try { settings(request); } catch (AudioConfigFailure failure) { return failure.code; }
    throw new AssertionError("accepted " + request);
  }
  static JSONObject select(String profile) { return new JSONObject().put("action", "selectLiveProvider").put("profileId", profile); }
  static JSONObject server(Object endpoint, Object model) { return new JSONObject().put("action", "saveLocalEndpoint").put("endpoint", endpoint).put("model", model); }

  public static void main(String[] args) throws Exception {
    // A choice made before this version is kept, and an unknown one is refused instead of replaced.
    settings(select("gemini-live"));
    check(live().getString("profileId").equals("gemini-live"), "an earlier choice stays");
    for (String unknown : new String[] {"", "skydive2", "grok", "GEMINI-LIVE"}) check(refused(select(unknown)).equals("INVALID_ARGUMENT"), "unknown profile " + unknown);
    check(live().getString("profileId").equals("gemini-live"), "a refused choice changes nothing");

    settings(select("local"));
    check(!live().getBoolean("configured") && !live().getJSONObject("local").getBoolean("configured"), "no server yet");
    settings(server(" http://192.168.1.20:18082/v1 ", "qwen3-vl-2b"));
    JSONObject local = live().getJSONObject("local");
    check(live().getBoolean("configured") && local.getString("endpoint").equals("http://192.168.1.20:18082/v1") && local.getString("model").equals("qwen3-vl-2b"), "saved: " + local);
    long revision = saved().getLong("revision");
    settings(server("http://192.168.1.20:18082/v1", "qwen3-vl-2b"));
    check(saved().getLong("revision") == revision, "the same server again is no change");
    for (String near : new String[] {"http://10.0.0.2:8080", "https://mac.local/v1", "wss://box.lan/realtime", "http://studio:1234/v1", "http://100.64.0.9", "http://[fd12::1]:80/v1"})
      check(settings(server(near, "m")).getJSONObject("live").getJSONObject("local").getString("endpoint").equals(near), "near: " + near);
    for (String wrong : new String[] {"", "192.168.1.20", "http://api.openai.com/v1", "http://8.8.8.8/v1", "http://172.32.0.1", "http://user:secret@192.168.1.20/v1",
        "http://192.168.1.20/v1?key=secret", "http://192.168.1.20/v1#x", "ftp://192.168.1.20", "ws://192.168.1.20", "http://sk-secret.local/v1", "http://192.168.1.999"})
      check(refused(server(wrong, "m")).equals("INVALID_ARGUMENT"), "refused: " + wrong);
    for (String wrong : new String[] {"", "two words", "sk-secret", "a".repeat(200)}) check(refused(server("http://192.168.1.20/v1", wrong)).equals("INVALID_ARGUMENT"), "model: " + wrong);
    check(refused(server("http://192.168.1.20/v1", "m").put("key", "secret")).equals("INVALID_ARGUMENT"), "no key travels with an address");
    Files.writeString(new File(SystemAi.ROOT, "audio-settings.json").toPath(), saved().put("liveLocal", new JSONObject().put("endpoint", "http://8.8.8.8").put("model", "m")).toString());
    check(!live().getBoolean("configured"), "a damaged address reads as not configured");
    settings(new JSONObject().put("action", "removeLocalEndpoint"));
    check(!saved().has("liveLocal") && live().getString("profileId").equals("local"), "removing the server keeps the choice, unconfigured");

    settings(select("qwen-omni"));
    check(!live().getBoolean("configured"), "Qwen without a key");
    NativeBridge.byok.keys.add(ByokProviders.QWEN_FILE);
    check(live().getBoolean("configured"), "Qwen with a key");
    check(refused(new JSONObject().put("action", "saveQwenKey").put("key", "k").put("region", "x")).equals("INVALID_ARGUMENT"), "unknown field next to a key");
    System.out.println("PASS LiveModelSettingsTest: known profiles only, earlier choices kept, own-network addresses without credentials, Qwen key state");
  }
}
