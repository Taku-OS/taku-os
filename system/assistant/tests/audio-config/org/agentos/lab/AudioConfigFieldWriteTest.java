// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;

/**
 * Reading and dictation settings are written field by field. Two pages opened on the same snapshot
 * each change a different field; both changes survive, because neither page writes back the field
 * it only displayed.
 */
public final class AudioConfigFieldWriteTest {
  static final File FILE = new File(SystemAi.ROOT, "audio-settings.json");
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
  static JSONObject settings(String action) { return new JSONObject().put("op", "settings").put("action", action); }
  static JSONObject send(JSONObject request) throws Exception { return AudioConfigBridge.settings(request); }
  static JSONObject reading(String language) throws Exception { return Files.isRegularFile(FILE.toPath())
    ? new JSONObject(Files.readString(FILE.toPath())).getJSONObject("profiles").optJSONObject(language) : null; }
  static JSONObject dictation(JSONObject snapshot) { return snapshot.getJSONObject("dictation").getJSONObject("assistant-entry"); }
  static JSONObject dictation(String primary, Object fallback, String language) {
    return settings("configureDictation").put("scope", "assistant-entry").put("primaryProfileId", primary)
      .put("fallbackProfileId", fallback).put("language", language);
  }
  static void reject(JSONObject request, String code, String label) throws Exception {
    String before = Files.isRegularFile(FILE.toPath()) ? Files.readString(FILE.toPath()) : null;
    try { send(request); throw new AssertionError(label + ": accepted"); }
    catch (AudioConfigFailure expected) { check(expected.code.equals(code), label + ": " + expected.code); }
    String after = Files.isRegularFile(FILE.toPath()) ? Files.readString(FILE.toPath()) : null;
    check(before == null ? after == null : before.equals(after), label + ": file unchanged");
  }

  public static void main(String[] args) throws Exception {
    readingPages();
    dictationPages();
    System.out.println("AudioConfigFieldWriteTest passed");
  }

  static void readingPages() throws Exception {
    // Nothing saved: a speed-only change keeps the default voice the page showed.
    send(settings("configureReading").put("language", "en-US").put("speed", 1.25));
    check(reading("en-US").getString("voiceId").equals("en-US-local-0") && reading("en-US").getDouble("speed") == 1.25,
      "speed alone fills the default voice");

    // Full writes (the documented Agent form) are unchanged.
    JSONObject start = send(settings("configureReading").put("language", "zh-CN").put("voiceId", "zh-CN-local-3").put("speed", 1.0));
    long revision = start.getLong("audioRevision");

    // Page A and page B both opened on `start`. A changes the voice, then B (still showing the old
    // voice) changes the speed, and the reverse order on the second round.
    send(settings("configureReading").put("language", "zh-CN").put("voiceId", "zh-CN-local-58"));
    JSONObject after = send(settings("configureReading").put("language", "zh-CN").put("speed", 1.5));
    JSONObject zh = after.getJSONObject("reading").getJSONObject("zh-CN");
    check(zh.getString("voiceId").equals("zh-CN-local-58") && zh.getDouble("speed") == 1.5, "voice then speed: both kept");
    check(after.getLong("audioRevision") == revision + 2, "each field write advances the revision once");
    send(settings("configureReading").put("language", "zh-CN").put("speed", .75));
    zh = send(settings("configureReading").put("language", "zh-CN").put("voiceId", "zh-CN-local-20")).getJSONObject("reading").getJSONObject("zh-CN");
    check(zh.getString("voiceId").equals("zh-CN-local-20") && zh.getDouble("speed") == .75, "speed then voice: both kept");
    check(after.getJSONObject("reading").getJSONObject("en-US").getDouble("speed") == 1.25, "other languages untouched");

    reject(settings("configureReading").put("language", "zh-CN"), "INVALID_ARGUMENT", "no field to change");
    reject(settings("configureReading").put("language", "zh-CN").put("voiceId", "en-US-local-0"), "INVALID_ARGUMENT", "voice from another language");
    reject(settings("configureReading").put("language", "zh-CN").put("speed", 3), "INVALID_ARGUMENT", "speed out of range");
    reject(settings("configureReading").put("language", "zh-CN").put("speed", "1.0"), "INVALID_ARGUMENT", "speed as text");
    reject(settings("configureReading").put("language", "ja-JP").put("speed", 1.0), "INVALID_ARGUMENT", "unknown language");

    // A saved profile that cannot be read is not silently half-repaired; naming both fields replaces it.
    JSONObject saved = new JSONObject(Files.readString(FILE.toPath()));
    saved.getJSONObject("profiles").put("zh-CN", new JSONObject().put("voiceId", "zh-CN-local-3"));
    Files.writeString(FILE.toPath(), saved.toString());
    reject(settings("configureReading").put("language", "zh-CN").put("voiceId", "zh-CN-local-80"), "SETTINGS_UNREADABLE", "partial write over unreadable profile");
    zh = send(settings("configureReading").put("language", "zh-CN").put("voiceId", "zh-CN-local-80").put("speed", 1.0)).getJSONObject("reading").getJSONObject("zh-CN");
    check(zh.getString("voiceId").equals("zh-CN-local-80") && zh.getDouble("speed") == 1.0, "full write repairs the profile");

    // The older direct socket operation uses the same merge.
    JSONObject direct = new JSONObject().put("op", "configureReading").put("language", "zh-CN").put("speed", 1.25);
    java.lang.reflect.Method configure = AudioConfigBridge.class.getDeclaredMethod("configureReading", JSONObject.class);
    configure.setAccessible(true);
    zh = ((JSONObject) configure.invoke(null, direct)).getJSONObject("reading").getJSONObject("zh-CN");
    check(zh.getString("voiceId").equals("zh-CN-local-80") && zh.getDouble("speed") == 1.25, "direct operation keeps the voice");
  }

  static void dictationPages() throws Exception {
    NativeBridge.byok.keys.add("fal.json");
    JSONObject reading = send(settings("read")).getJSONObject("reading");

    // Nothing saved: a language-only change keeps the default backends.
    JSONObject view = dictation(send(settings("configureDictation").put("scope", "assistant-entry").put("language", "en-US")));
    check(view.getString("primaryProfileId").equals("zipformer") && view.isNull("fallbackProfileId")
      && view.getString("language").equals("en-US") && view.length() == 3, "language alone fills the default backends");

    // Two pages on the same snapshot: one picks a fallback, the other (still showing no fallback)
    // picks a language. Both survive.
    send(dictation("zipformer", JSONObject.NULL, "system"));
    send(settings("configureDictation").put("scope", "assistant-entry").put("fallbackProfileId", "fal-whisper"));
    view = dictation(send(settings("configureDictation").put("scope", "assistant-entry").put("language", "zh-CN")));
    check(view.getString("primaryProfileId").equals("zipformer") && view.getString("fallbackProfileId").equals("fal-whisper")
      && view.getString("language").equals("zh-CN"), "fallback then language: both kept");

    // The reverse: language first, then a stale page clears the fallback.
    send(settings("configureDictation").put("scope", "assistant-entry").put("language", "en-US"));
    view = dictation(send(settings("configureDictation").put("scope", "assistant-entry").put("fallbackProfileId", JSONObject.NULL)));
    check(view.isNull("fallbackProfileId") && view.getString("language").equals("en-US"), "language then fallback: both kept");

    // Choosing the saved fallback as primary clears the fallback, as the page always did; language stays.
    send(settings("configureDictation").put("scope", "assistant-entry").put("fallbackProfileId", "fal-whisper"));
    view = dictation(send(settings("configureDictation").put("scope", "assistant-entry").put("primaryProfileId", "fal-whisper")));
    check(view.getString("primaryProfileId").equals("fal-whisper") && view.isNull("fallbackProfileId")
      && view.getString("language").equals("en-US"), "primary over the saved fallback clears it");
    reject(settings("configureDictation").put("scope", "assistant-entry").put("fallbackProfileId", "fal-whisper"),
      "INVALID_ARGUMENT", "fallback equal to the saved primary");

    // Without a fal key, a change that leaves fal selected is refused as before.
    NativeBridge.byok.keys.remove("fal.json");
    reject(settings("configureDictation").put("scope", "assistant-entry").put("language", "zh-CN"), "PROVIDER_NOT_CONFIGURED", "fal still selected");
    view = dictation(send(settings("configureDictation").put("scope", "assistant-entry").put("primaryProfileId", "zipformer")));
    check(view.getString("primaryProfileId").equals("zipformer") && view.getString("language").equals("en-US"), "switching away from fal is allowed");

    reject(settings("configureDictation").put("scope", "assistant-entry"), "INVALID_ARGUMENT", "no field to change");
    reject(settings("configureDictation").put("scope", "other").put("language", "en-US"), "INVALID_ARGUMENT", "unknown scope");
    reject(settings("configureDictation").put("scope", "assistant-entry").put("language", "ja"), "INVALID_ARGUMENT", "unknown language");
    reject(settings("configureDictation").put("scope", "assistant-entry").put("language", "en-US").put("extra", 1), "INVALID_ARGUMENT", "unknown field");

    // An unreadable saved block is only replaced by a request naming every field.
    JSONObject saved = new JSONObject(Files.readString(FILE.toPath()));
    saved.getJSONObject("dictation").put("assistant-entry", new JSONObject().put("primaryProfileId", "zipformer"));
    Files.writeString(FILE.toPath(), saved.toString());
    reject(settings("configureDictation").put("scope", "assistant-entry").put("language", "zh-CN"), "SETTINGS_UNREADABLE", "partial write over unreadable block");
    view = dictation(send(dictation("zipformer", JSONObject.NULL, "zh-CN")));
    check(view.getString("language").equals("zh-CN") && view.isNull("fallbackProfileId"), "full write repairs the block");

    check(send(settings("read")).getJSONObject("reading").toString().equals(reading.toString()), "dictation writes leave reading profiles alone");
  }
}
