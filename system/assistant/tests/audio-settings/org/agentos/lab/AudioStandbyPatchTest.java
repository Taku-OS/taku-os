// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * configureLiveStandby and configureWake at the public broker settings boundary are field patches of
 * the one saved liveStandby value: a field the request leaves out keeps the saved value, so a writer
 * holding an old snapshot cannot put back what another writer saved in between.
 */
public final class AudioStandbyPatchTest {
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
  static JSONObject standby(String field, Object value) {
    return new JSONObject().put("op", "settings").put("action", "configureLiveStandby").put(field, value);
  }
  static JSONObject wake(String field, Object value) {
    return new JSONObject().put("op", "settings").put("action", "configureWake").put(field, value);
  }
  static JSONArray words(String... words) { return new JSONArray(List.of(words)); }
  static JSONObject read() throws Exception {
    return AudioConfigBridge.settings(new JSONObject().put("op", "settings").put("action", "read"));
  }
  static JSONObject state(JSONObject snapshot) { return snapshot.getJSONObject("live").getJSONObject("standby"); }
  static void set(JSONObject request) throws Exception { AudioConfigBridge.settings(request); }
  static void rejected(JSONObject bad) throws Exception {
    try { AudioConfigBridge.settings(bad); throw new AssertionError("accepted " + bad); }
    catch (AudioConfigFailure expected) { check(expected.code.equals("INVALID_ARGUMENT"), "strict error code for " + bad); }
  }
  /** The read snapshot and the file both hold exactly these seven values. */
  static void stored(Path file, boolean enabled, int hot, int cold, boolean lock, boolean always, String mode, JSONArray keywords, String label) throws Exception {
    JSONObject disk = new JSONObject(Files.readString(file)).getJSONObject("liveStandby");
    for (JSONObject value : new JSONObject[]{state(read()), disk})
      check(value.length() == 7 && value.getBoolean("enabled") == enabled && value.getInt("hotTimeoutSec") == hot && value.getInt("coldTimeoutSec") == cold
        && value.getBoolean("lockScreenWakeEnabled") == lock && value.getBoolean("alwaysOnWake") == always && value.getString("wakeMode").equals(mode)
        && value.getJSONArray("keywords").similar(keywords), label + ": " + value);
  }
  static void together(JSONObject first, JSONObject second) throws Exception {
    var gate = new CyclicBarrier(2);
    Throwable[] failed = new Throwable[1];
    Thread a = new Thread(() -> { try { gate.await(); AudioConfigBridge.settings(first); } catch (Throwable e) { failed[0] = e; } });
    Thread b = new Thread(() -> { try { gate.await(); AudioConfigBridge.settings(second); } catch (Throwable e) { failed[0] = e; } });
    a.start(); b.start(); a.join(); b.join();
    if (failed[0] != null) throw new AssertionError("concurrent patch failed", failed[0]);
  }

  public static void main(String[] args) throws Exception {
    Path file = SystemAi.ROOT.toPath().resolve("audio-settings.json");
    JSONArray both = words("Hey Taku", "嘿 Taku"), english = words("Hey Taku"), chinese = words("嘿 Taku");
    try {
      // Nothing saved: the first patch starts from the defaults a read reports.
      JSONObject defaults = state(read());
      check(defaults.getBoolean("enabled") && defaults.getInt("hotTimeoutSec") == 15 && defaults.getInt("coldTimeoutSec") == 60 && defaults.getBoolean("lockScreenWakeEnabled")
        && !defaults.getBoolean("alwaysOnWake") && defaults.getString("wakeMode").equals("keyword") && defaults.getJSONArray("keywords").similar(both), "defaults");
      check(!Files.exists(file), "a read saves nothing");
      JSONObject answer = AudioConfigBridge.settings(standby("hotTimeoutSec", 20));
      check(state(answer).similar(state(read())), "the patch response is the saved snapshot");
      stored(file, true, 20, 60, true, false, "keyword", both, "first patch over the defaults");

      // Each single-field patch leaves the other six as stored.
      set(standby("coldTimeoutSec", 90));
      stored(file, true, 20, 90, true, false, "keyword", both, "coldTimeoutSec only");
      set(standby("lockScreenWakeEnabled", false));
      stored(file, true, 20, 90, false, false, "keyword", both, "lockScreenWakeEnabled only");
      set(standby("enabled", false));
      stored(file, false, 20, 90, false, false, "keyword", both, "enabled only");
      set(wake("alwaysOnWake", true));
      stored(file, false, 20, 90, false, true, "keyword", both, "alwaysOnWake only");
      set(wake("wakeMode", "speech"));
      stored(file, false, 20, 90, false, true, "speech", both, "wakeMode only");
      set(wake("keywords", chinese));
      stored(file, false, 20, 90, false, true, "speech", chinese, "keywords only, replacing the list");
      set(wake("keywords", english));
      stored(file, false, 20, 90, false, true, "speech", english, "keywords replace, never append");
      // Two fields, and every field as before the patch contract.
      set(standby("hotTimeoutSec", 30).put("enabled", true));
      stored(file, true, 30, 90, false, true, "speech", english, "two standby fields");
      set(wake("alwaysOnWake", false).put("keywords", both));
      stored(file, true, 30, 90, false, false, "speech", both, "two wake fields");
      set(standby("enabled", true).put("hotTimeoutSec", 15).put("coldTimeoutSec", 60).put("lockScreenWakeEnabled", true));
      set(wake("alwaysOnWake", false).put("wakeMode", "keyword").put("keywords", both));
      stored(file, true, 15, 60, true, false, "keyword", both, "every field of both commands");

      // Standby, stale writer: A reads 15/60, B sets 30/120, A changes only the lock-screen wake.
      JSONObject stale = state(read());
      check(stale.getInt("hotTimeoutSec") == 15 && stale.getInt("coldTimeoutSec") == 60, "A's snapshot");
      set(standby("hotTimeoutSec", 30).put("coldTimeoutSec", 120));
      set(standby("lockScreenWakeEnabled", false));
      stored(file, true, 30, 120, false, false, "keyword", both, "B's timeouts survive A's lock-screen patch");
      // The reverse order: A's lock-screen wake survives B's later timeouts.
      set(standby("lockScreenWakeEnabled", true));
      set(standby("hotTimeoutSec", 45).put("coldTimeoutSec", 300));
      stored(file, true, 45, 300, true, false, "keyword", both, "A's lock-screen wake survives B's timeouts");

      // Wake, stale writer: A reads both keywords, B keeps only one, A changes only always-on wake.
      check(state(read()).getJSONArray("keywords").similar(both), "A's wake snapshot");
      set(wake("keywords", chinese));
      set(wake("alwaysOnWake", true));
      stored(file, true, 45, 300, true, true, "keyword", chinese, "B's keywords survive A's always-on patch");
      // The reverse order: A's always-on wake survives B's later keywords and mode.
      set(wake("alwaysOnWake", false));
      set(wake("keywords", english).put("wakeMode", "speech"));
      stored(file, true, 45, 300, true, false, "speech", english, "A's always-on wake survives B's keywords");
      // Across the two commands: neither puts back the other's half.
      set(wake("alwaysOnWake", true));
      set(standby("enabled", false));
      set(wake("wakeMode", "keyword"));
      stored(file, false, 45, 300, true, true, "keyword", english, "standby and wake patches keep each other's fields");

      // An unchanged merged value neither bumps the revision nor rewrites the file.
      long revision = read().getLong("audioRevision");
      byte[] disk = Files.readAllBytes(file);
      for (JSONObject same : new JSONObject[]{standby("enabled", false), standby("hotTimeoutSec", 45), standby("coldTimeoutSec", 300),
          standby("lockScreenWakeEnabled", true), standby("hotTimeoutSec", 45).put("coldTimeoutSec", 300),
          wake("alwaysOnWake", true), wake("wakeMode", "keyword"), wake("keywords", english),
          wake("alwaysOnWake", true).put("wakeMode", "keyword").put("keywords", english)})
        set(same);
      check(read().getLong("audioRevision") == revision && Arrays.equals(disk, Files.readAllBytes(file)), "an unchanged patch keeps the revision and the file");
      set(standby("hotTimeoutSec", 46));
      set(wake("keywords", both));
      check(read().getLong("audioRevision") == revision + 2, "each changed patch bumps the revision once");

      // No field, an unknown field, a wrong type, or a merged value outside today's rules: refused, nothing written.
      byte[] kept = Files.readAllBytes(file);
      JSONObject[] refused = {
        new JSONObject().put("op", "settings").put("action", "configureLiveStandby"),
        new JSONObject().put("op", "settings").put("action", "configureWake"),
        standby("extra", true), standby("hotTimeoutSec", 20).put("extra", true), standby("alwaysOnWake", true), standby("keywords", both),
        standby("hotTimeoutSec", 20).put("wakeMode", "speech"),
        wake("extra", true), wake("alwaysOnWake", true).put("extra", true), wake("enabled", true), wake("hotTimeoutSec", 20),
        wake("alwaysOnWake", true).put("lockScreenWakeEnabled", false),
        standby("enabled", "true"), standby("enabled", 1), standby("enabled", JSONObject.NULL), standby("lockScreenWakeEnabled", "false"),
        standby("lockScreenWakeEnabled", JSONObject.NULL), standby("hotTimeoutSec", "20"), standby("hotTimeoutSec", 20.0), standby("hotTimeoutSec", 20L),
        standby("hotTimeoutSec", true), standby("hotTimeoutSec", JSONObject.NULL), standby("coldTimeoutSec", "60"), standby("coldTimeoutSec", 60.5),
        standby("coldTimeoutSec", JSONObject.NULL),
        standby("hotTimeoutSec", 4), standby("hotTimeoutSec", 121), standby("hotTimeoutSec", -1), standby("coldTimeoutSec", 14), standby("coldTimeoutSec", 601),
        standby("lockScreenWakeEnabled", false).put("hotTimeoutSec", 121), standby("hotTimeoutSec", 20).put("coldTimeoutSec", 601),
        wake("alwaysOnWake", "true"), wake("alwaysOnWake", 1), wake("alwaysOnWake", JSONObject.NULL), wake("wakeMode", 1), wake("wakeMode", JSONObject.NULL),
        wake("wakeMode", "unknown"), wake("wakeMode", ""), wake("keywords", "Hey Taku"), wake("keywords", JSONObject.NULL), wake("keywords", new JSONArray()),
        wake("keywords", words("unknown")), wake("keywords", new JSONArray().put(1)), wake("keywords", words("Hey Taku", "Hey Taku")),
        wake("keywords", words("Hey Taku", "嘿 Taku", "Hey Taku")), wake("alwaysOnWake", false).put("wakeMode", "unknown"),
        wake("alwaysOnWake", false).put("keywords", new JSONArray())
      };
      for (JSONObject bad : refused) {
        rejected(bad);
        check(Arrays.equals(kept, Files.readAllBytes(file)), "a refused patch leaves disk unchanged: " + bad);
      }
      // The timeouts have independent ranges and no rule ties them together: the range ends are accepted in any combination.
      set(standby("hotTimeoutSec", 120));
      set(standby("coldTimeoutSec", 15));
      stored(file, false, 120, 15, true, true, "keyword", both, "hot 120 with cold 15");
      set(standby("hotTimeoutSec", 5).put("coldTimeoutSec", 600));
      stored(file, false, 5, 600, true, true, "keyword", both, "hot 5 with cold 600");

      // A saved value that no longer passes validation is patched from the defaults a read reports.
      for (String damaged : new String[]{"{\"enabled\":true,\"hotTimeoutSec\":500,\"coldTimeoutSec\":60,\"lockScreenWakeEnabled\":false}",
          "{\"enabled\":false,\"hotTimeoutSec\":30,\"coldTimeoutSec\":120,\"lockScreenWakeEnabled\":false,\"alwaysOnWake\":true,\"wakeMode\":\"bogus\",\"keywords\":[\"Hey Taku\"]}",
          "{\"hotTimeoutSec\":30}", "\"on\""}) {
        Files.writeString(file, "{\"revision\":7,\"profiles\":{},\"liveStandby\":" + damaged + "}");
        check(state(read()).similar(defaults), "damaged saved value reads as the defaults: " + damaged);
        set(standby("coldTimeoutSec", 100));
        stored(file, true, 15, 100, true, false, "keyword", both, "damaged saved value, standby patch from the defaults");
        Files.writeString(file, "{\"revision\":7,\"profiles\":{},\"liveStandby\":" + damaged + "}");
        set(wake("alwaysOnWake", true));
        stored(file, true, 15, 60, true, true, "keyword", both, "damaged saved value, wake patch from the defaults");
      }
      // A value saved before the wake fields existed keeps its standby half and takes the wake defaults.
      Files.writeString(file, "{\"revision\":7,\"profiles\":{\"zh-CN\":{\"voiceId\":\"zh-CN-local-1\",\"speed\":1}},\"liveRobot\":{\"enabled\":false,\"endpoint\":\"\",\"fps\":3},"
        + "\"liveStandby\":{\"enabled\":false,\"hotTimeoutSec\":30,\"coldTimeoutSec\":120,\"lockScreenWakeEnabled\":false}}");
      set(wake("wakeMode", "speech"));
      stored(file, false, 30, 120, false, false, "speech", both, "older saved value keeps its standby half");
      JSONObject whole = new JSONObject(Files.readString(file));
      check(whole.getLong("revision") == 8 && whole.getJSONObject("profiles").has("zh-CN") && whole.getJSONObject("liveRobot").getInt("fps") == 3, "a patch keeps the other voice settings");

      // Two writers patching different fields at the same moment: both land, every round.
      set(standby("enabled", true).put("hotTimeoutSec", 15).put("coldTimeoutSec", 60).put("lockScreenWakeEnabled", true));
      set(wake("alwaysOnWake", false).put("wakeMode", "keyword").put("keywords", both));
      int rounds = 300;
      for (int round = 0; round < rounds; round++) {
        int hot = 5 + round % 100; boolean lock = round % 2 == 0;
        JSONObject before = state(read());
        long started = read().getLong("audioRevision");
        int changes = (before.getInt("hotTimeoutSec") != hot ? 1 : 0) + (before.getBoolean("lockScreenWakeEnabled") != lock ? 1 : 0);
        together(standby("hotTimeoutSec", hot), standby("lockScreenWakeEnabled", lock));
        stored(file, true, hot, 60, lock, false, "keyword", both, "concurrent standby round " + round);
        check(read().getLong("audioRevision") == started + changes, "one revision per changed standby patch in round " + round);
      }
      for (int round = 0; round < rounds; round++) {
        boolean always = round % 2 == 0; JSONArray keywords = round % 3 == 0 ? both : round % 3 == 1 ? english : chinese;
        JSONObject before = state(read());
        long started = read().getLong("audioRevision");
        int changes = (before.getBoolean("alwaysOnWake") != always ? 1 : 0) + (before.getJSONArray("keywords").similar(keywords) ? 0 : 1);
        together(wake("alwaysOnWake", always), wake("keywords", keywords));
        stored(file, true, 5 + (rounds - 1) % 100, 60, false, always, "keyword", keywords, "concurrent wake round " + round);
        check(read().getLong("audioRevision") == started + changes, "one revision per changed wake patch in round " + round);
      }
      // One writer per command: the timeouts and the wake mode share one saved object and both land.
      for (int round = 0; round < rounds; round++) {
        int cold = 15 + round % 500; String mode = round % 2 == 0 ? "speech" : "keyword";
        together(standby("coldTimeoutSec", cold), wake("wakeMode", mode));
        stored(file, true, 5 + (rounds - 1) % 100, cold, false, false, mode, chinese, "concurrent standby and wake round " + round);
      }

      Files.writeString(file, "not json");
      for (JSONObject patch : new JSONObject[]{standby("hotTimeoutSec", 20), wake("alwaysOnWake", true)}) {
        try { AudioConfigBridge.settings(patch); throw new AssertionError("wrote over unreadable settings"); }
        catch (AudioConfigFailure expected) { check(expected.code.equals("SETTINGS_UNREADABLE"), "unreadable settings are not overwritten"); }
        check(Files.readString(file).equals("not json"), "unreadable settings stay as they were");
      }
      System.out.println("PASS AudioStandbyPatchTest: configureLiveStandby and configureWake field patches (single field, stale writer in both orders, "
        + refused.length + " refused patches, unchanged patch, damaged and older saved values, " + 3 * rounds + " concurrent rounds)");
    } finally { Files.deleteIfExists(file); Files.delete(SystemAi.ROOT.toPath()); }
  }
}
