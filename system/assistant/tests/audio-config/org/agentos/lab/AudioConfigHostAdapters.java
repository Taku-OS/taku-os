// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;

/**
 * Minimal host doubles for the AudioConfigBridge tests. The settings tests add the ByokProviders double
 * (AudioConfigByokDouble.java); the provider defaults test compiles the real ByokProviders instead.
 */
final class SystemAi {
  static final File ROOT;
  static { try { ROOT = Files.createTempDirectory("audio-config-host-").toFile(); }
    catch (Exception e) { throw new ExceptionInInitializerError(e); } }
  static int configReads;
  /** Written by the real ByokProviders when a key changes. */
  static volatile long catalogUntil;
  /** Settings.Global as an external `settings put` leaves it. */
  static boolean audioEnabled = true;
  static JSONObject config() { configReads++; return new JSONObject().put("enabled", true).put("audioEnabled", audioEnabled)
    .put("revision", 1).put("apps", new JSONObject()); }
  /** Replaced whole, as the real one does: it is read without the lock it is written under. */
  static void save(File file, JSONObject value) throws Exception {
    File next = new File(file.getPath() + ".tmp"); Files.writeString(next.toPath(), value.toString());
    Files.move(next.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
  }
  static void control(JSONObject request) { throw new AssertionError("unrelated policy write"); }
}
final class TaskBroker { static String read(File file) throws Exception { return Files.readString(file.toPath()); } }
final class NativeBridge {
  interface Codex { JSONObject ask(String method, JSONObject params) throws Exception; }
  static final ByokProviders byok = new ByokProviders();
  /** The shared Codex app-server; a test that expects a call to it installs one. */
  static volatile Codex codex = (method, params) -> { throw new AssertionError("unexpected Codex call " + method); };
  static JSONObject askCodex(String method, JSONObject params) throws Exception { return codex.ask(method, params); }
}
final class MagpieSettings {
  static String binding(String app, String type) { return ""; }
}
final class AudioTextTranslation {
  static JSONObject prepare() { throw new AssertionError("translation"); }
  static JSONObject translate(JSONObject request) { throw new AssertionError("translation"); }
}
