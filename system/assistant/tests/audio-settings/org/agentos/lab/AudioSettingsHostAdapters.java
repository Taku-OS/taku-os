// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;

/** Only platform/policy dependencies are replaced; AudioConfigBridge and its validators run intact. */
final class SystemAi {
  static final File ROOT;
  static { try { ROOT = Files.createTempDirectory("audio-settings-host-").toFile(); }
    catch (Exception e) { throw new ExceptionInInitializerError(e); } }
  static JSONObject config() { return new JSONObject().put("enabled", true).put("audioEnabled", true)
    .put("revision", 1).put("apps", new JSONObject()); }
  /** Temp file then rename, as the broker's SystemAi.save does: the snapshot read after a write runs outside the writers' monitor and must never see a half-written file. */
  static synchronized void save(File file, JSONObject value) throws Exception {
    var temp = file.toPath().resolveSibling(file.getName() + ".tmp");
    Files.writeString(temp, value.toString());
    Files.move(temp, file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
  }
  static void control(JSONObject request) { throw new AssertionError("unrelated policy write"); }
}
final class TaskBroker { static String read(File file) throws Exception { return Files.readString(file.toPath()); } }
final class NativeBridge { static final ByokProviders byok = new ByokProviders(); }
final class ByokProviders {
  static final String MOSS_FILE = "moss.json", GEMINI_FILE = "gemini-live.json";
  boolean hasKeyFile(String name) { return false; }
  JSONObject falSettings() { return new JSONObject().put("configured", false); }
  JSONObject geminiSettings() { return falSettings(); }
  JSONObject mossSettings() { return falSettings(); }
  JSONObject falControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  void liveControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  void mossControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  JSONObject falCredential() { throw new AssertionError("credential read"); }
  JSONObject liveCredential() { throw new AssertionError("credential read"); }
  JSONObject mossCredential() { throw new AssertionError("credential read"); }
  /** Stands in for the 0600 token file: the bridge is only ever handed configured/masked. */
  String robotToken;
  JSONObject robotSettings() {
    return new JSONObject().put("configured", robotToken != null).put("error", JSONObject.NULL)
      .put("masked", robotToken == null ? JSONObject.NULL : "•••• " + robotToken.substring(robotToken.length() - 4));
  }
  void robotControl(JSONObject request) {
    robotToken = request.getString("action").equals("saveRobotToken") ? request.getString("key") : null;
  }
  JSONObject robotCredential() { throw new AssertionError("credential read"); }
}
final class MagpieSettings { static String binding(String app, String type) { return ""; } }
final class AudioTextTranslation {
  static JSONObject prepare() { throw new AssertionError("translation"); }
  static JSONObject translate(JSONObject request) { throw new AssertionError("translation"); }
}
