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
final class ByokProviders {
  static boolean falConfigured;
  JSONObject falSettings() throws Exception { return new JSONObject().put("configured", falConfigured); }
  JSONObject geminiSettings() throws Exception { return falSettings(); }
  JSONObject falControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  void liveControl(JSONObject request) { throw new AssertionError("unrelated credential write"); }
  JSONObject falCredential() { throw new AssertionError("credential read"); }
  JSONObject liveCredential() { throw new AssertionError("credential read"); }
}
final class MagpieSettings {
  static String binding(String app, String type) { return ""; }
}
final class AudioTextTranslation {
  static JSONObject prepare() { throw new AssertionError("translation"); }
  static JSONObject translate(JSONObject request) { throw new AssertionError("translation"); }
}
