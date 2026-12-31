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

    // A saved choice this build does not know: only Live Talk is unavailable, under its own name and code.
    java.util.concurrent.BlockingQueue<String> engine = new java.util.concurrent.LinkedBlockingQueue<>();
    AudioConfigBridge.attach(() -> { }, engine); engine.clear();
    for (Object unknown : new Object[] {"future-live", 7}) {
      Files.writeString(new File(SystemAi.ROOT, "audio-settings.json").toPath(), saved().put("liveProfileId", unknown).toString());
      JSONObject reported = live();
      check(reported.getString("error").equals("UNSUPPORTED_PROFILE") && !reported.getBoolean("configured") && reported.getString("profileId").equals(unknown instanceof String ? unknown : ""), "reported: " + reported);
      AudioConfigBridge.changed();
      check(new JSONObject(engine.poll()).getJSONObject("live").getString("error").equals("UNSUPPORTED_PROFILE"), "the engine stays subscribed and learns why");
      check(saved().get("liveProfileId").equals(unknown), "never replaced");
    }
    settings(select("gemini-live"));
    check(live().isNull("error"), "choosing again ends it");

    settings(select("local"));
    check(!live().getBoolean("configured") && !live().getJSONObject("local").getBoolean("configured"), "no server yet");
    settings(server(" https://192.168.1.20:18082/v1 ", "qwen3-vl-2b"));
    JSONObject local = live().getJSONObject("local");
    check(live().getBoolean("configured") && local.getString("endpoint").equals("https://192.168.1.20:18082/v1") && local.getString("model").equals("qwen3-vl-2b"), "saved: " + local);
    // An optional key belongs to the address it was saved for, and goes when the address does.
    JSONObject saveKey = new JSONObject().put("action", "saveLocalKey").put("key", "server-key");
    check(!local.getJSONObject("key").getBoolean("configured"), "a server needs no key");
    settings(saveKey);
    check("https://192.168.1.20:18082/v1".equals(NativeBridge.byok.localKeyFor) && live().getJSONObject("local").getJSONObject("key").getBoolean("configured"), "key of this server");
    settings(server("https://192.168.1.20:18082/v1", "another-model"));
    check(live().getJSONObject("local").getJSONObject("key").getBoolean("configured"), "another model on the same server keeps the key");
    settings(server("https://192.168.1.21:18082/v1", "another-model"));
    check(NativeBridge.byok.localKeyFor == null && !live().getJSONObject("local").getJSONObject("key").getBoolean("configured"), "another server gets no key");
    settings(saveKey);
    settings(new JSONObject().put("action", "removeLocalKey"));
    check(live().getJSONObject("local").getBoolean("configured") && NativeBridge.byok.localKeyFor == null, "the key goes alone");
    check(refused(new JSONObject(saveKey.toString()).put("endpoint", "https://192.168.1.99")).equals("INVALID_ARGUMENT"), "a key names no address");
    settings(server("https://192.168.1.20:18082/v1", "qwen3-vl-2b"));
    long revision = saved().getLong("revision");
    settings(server("https://192.168.1.20:18082/v1", "qwen3-vl-2b"));
    check(saved().getLong("revision") == revision, "the same server again is no change");
    for (String near : new String[] {"https://10.0.0.2:8080", "https://mac.local/v1", "wss://box.lan/realtime", "https://studio:1234/v1", "https://[fd12::1]/v1", "https://[fd00:ec2:1::254]/v1",
        "http://127.0.0.1:8080/v1", "http://localhost:8080/v1", "https://[::1]/v1"})
      check(settings(server(near, "m")).getJSONObject("live").getJSONObject("local").getString("endpoint").equals(near), "near: " + near);
    for (String wrong : new String[] {"", "192.168.1.20", "https://api.openai.com/v1", "https://8.8.8.8/v1", "https://172.32.0.1", "https://user:secret@192.168.1.20/v1",
        "https://192.168.1.20/v1?key=secret", "https://192.168.1.20/v1#x", "ftp://192.168.1.20", "ws://192.168.1.20", "https://sk-secret.local/v1", "https://192.168.1.999",
        // Plain HTTP beyond the phone itself, and addresses that are nobody's server at home.
        "http://192.168.1.20/v1", "http://mac.local/v1", "http://127.0.0.2/v1", "http://[::1]/v1", "ws://127.0.0.1/v1", "https://169.254.169.254/v1", "https://169.254.1.1/v1", "https://[fe80::1]/v1",
        "https://0.0.0.0/v1", "https://[::]/v1", "https://224.0.0.251/v1", "https://[ff02::fb]/v1",
        // Shared by carriers, and where clouds describe their own machines.
        "https://100.64.0.9", "https://100.100.100.200/latest", "https://100.127.255.254/v1", "https://[fd00:ec2::254]/v1", "https://[FD00:0EC2:0:0:0:0:0:0254]/v1",
        "https://[fd00:ec2::23]/v1", "https://[fd20:ce::254]/v1", "https://[fd00:c1::a9fe:a9fe]/v1", "https://[fd00:42::42]/v1"})
      check(refused(server(wrong, "m")).equals("INVALID_ARGUMENT"), "refused: " + wrong);
    for (String wrong : new String[] {"", "two words", "sk-secret", "a".repeat(200)}) check(refused(server("https://192.168.1.20/v1", wrong)).equals("INVALID_ARGUMENT"), "model: " + wrong);
    check(refused(server("https://192.168.1.20/v1", "m").put("key", "secret")).equals("INVALID_ARGUMENT"), "no key travels with an address");
    Files.writeString(new File(SystemAi.ROOT, "audio-settings.json").toPath(), saved().put("liveLocal", new JSONObject().put("endpoint", "http://192.168.1.20/v1").put("model", "m")).toString());
    check(!live().getBoolean("configured"), "an address that may not be used, from a damaged file or an earlier version, reads as not configured");
    settings(server("https://192.168.1.20/v1", "m")); settings(saveKey);
    settings(new JSONObject().put("action", "removeLocalEndpoint"));
    check(NativeBridge.byok.localKeyFor == null, "removing the server removes its key");
    check(!saved().has("liveLocal") && live().getString("profileId").equals("local"), "removing the server keeps the choice, unconfigured");

    settings(select("qwen-omni"));
    check(!live().getBoolean("configured"), "Qwen without a key");
    NativeBridge.byok.keys.add(ByokProviders.QWEN_FILE);
    check(live().getBoolean("configured"), "Qwen with a key");
    check(refused(new JSONObject().put("action", "saveQwenKey").put("key", "k").put("region", "x")).equals("INVALID_ARGUMENT"), "unknown field next to a key");
    System.out.println("PASS LiveModelSettingsTest: known profiles only, earlier choices kept, an unknown one reported as UNSUPPORTED_PROFILE, own-network addresses without credentials, Qwen key state");
  }
}
