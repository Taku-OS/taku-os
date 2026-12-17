// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;

/**
 * The real AudioConfigBridge settings path for "Hey Taku": `configureWake` validation, defaults,
 * revisions, the stored shape and damaged values, against the audio-config host doubles.
 */
public final class WakeSettingsTest {
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
  static JSONObject settings(JSONObject request) throws Exception { return AudioConfigBridge.settings(request.put("op", "settings")); }
  static JSONObject saved() throws Exception { return new JSONObject(Files.readString(new File(SystemAi.ROOT, "audio-settings.json").toPath())); }
  static JSONObject read() throws Exception { return settings(new JSONObject().put("action", "read")); }
  static JSONObject wake(Object enabled, Object allowWhenLocked) {
    JSONObject request = new JSONObject().put("action", "configureWake");
    if (enabled != null) request.put("enabled", enabled);
    if (allowWhenLocked != null) request.put("allowWhenLocked", allowWhenLocked);
    return request;
  }
  static String refused(JSONObject request) throws Exception {
    try { settings(request); } catch (AudioConfigFailure failure) { return failure.code; }
    throw new AssertionError("accepted " + request);
  }
  static boolean stored(boolean enabled, boolean allowWhenLocked) throws Exception {
    JSONObject wake = saved().getJSONObject("wake");
    return wake.length() == 2 && wake.get("enabled").equals(enabled) && wake.get("allowWhenLocked").equals(allowWhenLocked);
  }
  static boolean is(JSONObject snapshot, boolean enabled, boolean allowWhenLocked) {
    JSONObject wake = snapshot.getJSONObject("wake");
    return wake.length() == 2 && wake.getBoolean("enabled") == enabled && wake.getBoolean("allowWhenLocked") == allowWhenLocked;
  }

  public static void main(String[] args) throws Exception {
    // Defaults: off, and allowed when locked once on; nothing stored yet.
    JSONObject first = read();
    check(is(first, false, true), "defaults: " + first.getJSONObject("wake"));
    long revision = first.getLong("audioRevision");
    check(settings(wake(false, null)).getLong("audioRevision") == revision, "turning off what is off is no change");
    check(settings(wake(null, true)).getLong("audioRevision") == revision, "allowing while unset is no change");
    // One field at a time; the other keeps its value. Each real change saves once.
    JSONObject on = settings(wake(true, null));
    check(is(on, true, true) && on.getLong("audioRevision") == revision + 1, "on saves once");
    check(stored(true, true), "stored as wake: " + saved());
    JSONObject tight = settings(wake(null, false));
    check(is(tight, true, false) && tight.getLong("audioRevision") == revision + 2, "tightening keeps it on");
    check(settings(wake(true, false)).getLong("audioRevision") == revision + 2, "both fields unchanged keep the revision");
    JSONObject both = settings(wake(false, true));
    check(is(both, false, true) && both.getLong("audioRevision") == revision + 3, "both fields in one request");
    // The subscription snapshot carries the same values the engine and the Taku Audio page read.
    check(is(read(), false, true), "read after writes");
    // Validation: at least one field, booleans only, nothing else.
    check(refused(wake(null, null)).equals("INVALID_ARGUMENT"), "no field");
    for (Object wrong : new Object[] {"true", 1, JSONObject.NULL}) {
      check(refused(wake(wrong, null)).equals("INVALID_ARGUMENT"), "enabled " + wrong);
      check(refused(wake(null, wrong)).equals("INVALID_ARGUMENT"), "allowWhenLocked " + wrong);
    }
    check(refused(wake(true, null).put("keywords", "Hey Taku")).equals("INVALID_ARGUMENT"), "extra field");
    check(refused(wake(true, null).put("wakeMode", "keyword")).equals("INVALID_ARGUMENT"), "no wake word choice");
    // Pause/Resume/Stop are engine runtime state, never a broker action.
    check(refused(new JSONObject().put("action", "wakeControl").put("mode", "stop")).equals("UNSUPPORTED_OPERATION"), "wakeControl is not stored");
    check(read().getLong("audioRevision") == revision + 3, "refused writes change nothing");
    // A damaged value reads as the restrictive setting; a write repairs it.
    Files.writeString(new File(SystemAi.ROOT, "audio-settings.json").toPath(), saved().put("wake", new JSONObject().put("enabled", "yes").put("allowWhenLocked", 0)).toString());
    check(is(read(), false, false), "malformed values fail closed");
    Files.writeString(new File(SystemAi.ROOT, "audio-settings.json").toPath(), saved().put("wake", "on").toString());
    check(is(read(), false, false), "a malformed wake object fails closed");
    check(is(settings(wake(true, null)), true, false), "a write repairs it from the restrictive reading");
    check(stored(true, false), "repaired: " + saved());
    System.out.println("PASS WakeSettingsTest: configureWake defaults, partial writes, revisions only on change, strict fields, damaged values fail closed");
  }
}
