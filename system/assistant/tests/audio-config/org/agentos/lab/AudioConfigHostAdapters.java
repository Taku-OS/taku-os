// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;

/**
 * Minimal host doubles for AudioConfigBridge host tests. They also compile against android.jar alone,
 * where org.json exceptions are checked, so the script can type-check the bridge as the ROM build does.
 */
final class SystemAi {
  static final File ROOT;
  static { try { ROOT = Files.createTempDirectory("audio-config-host-").toFile(); }
    catch (Exception e) { throw new ExceptionInInitializerError(e); } }
  static int configReads;
  /** Settings.Global as an external `settings put` leaves it. */
  static boolean audioEnabled = true;
  static JSONObject config() throws Exception { configReads++; return new JSONObject().put("enabled", true).put("audioEnabled", audioEnabled)
    .put("revision", 1).put("apps", new JSONObject()); }
  static void save(File file, JSONObject value) throws Exception { Files.writeString(file.toPath(), value.toString()); }
  static void control(JSONObject request) { throw new AssertionError("unrelated policy write"); }
}
final class TaskBroker { static String read(File file) throws Exception { return Files.readString(file.toPath()); } }
final class NativeBridge { static final ByokProviders byok = new ByokProviders(); }
/** Voice keys present on the host double; key writes belong to the real ByokProviders, not this bridge. */
final class ByokProviders {
  static final String GEMINI_FILE = "gemini-live.json";
  static final String MOSS_FILE = "moss.json";
  final java.util.Set<String> keys = new java.util.HashSet<>();
  boolean hasKeyFile(String name) { return keys.contains(name); }
  JSONObject falSettings() throws Exception { return configured("fal.json"); }
  JSONObject geminiSettings() throws Exception { return configured(GEMINI_FILE); }
  JSONObject mossSettings() throws Exception { return configured(MOSS_FILE); }
  private JSONObject configured(String name) throws Exception { return new JSONObject().put("configured", keys.contains(name)); }
  JSONObject falControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  void liveControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  void mossControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  JSONObject falCredential() { throw new AssertionError("credential read"); }
  JSONObject liveCredential() { throw new AssertionError("credential read"); }
  JSONObject mossCredential() { throw new AssertionError("credential read"); }
}
final class MagpieSettings {
  static String binding(String app, String type) { return ""; }
}
final class AudioTextTranslation {
  static JSONObject prepare() { throw new AssertionError("translation"); }
  static JSONObject translate(JSONObject request) { throw new AssertionError("translation"); }
}
