// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.nio.file.Files;
import java.util.Arrays;
import org.json.JSONObject;

/**
 * Robot remote-control settings at the public broker settings boundary: the endpoint and fps rules,
 * disk readback, and a token that is only ever reported as configured/masked.
 */
public final class AudioRobotSettingsTest {
  static final String TOKEN = "robot-fixture-token-Zq7w";
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
  static JSONObject request(boolean enabled, Object endpoint, Object fps) {
    return new JSONObject().put("op", "settings").put("action", "configureLiveRobot")
      .put("enabled", enabled).put("endpoint", endpoint).put("fps", fps);
  }
  static JSONObject read() throws Exception {
    return AudioConfigBridge.settings(new JSONObject().put("op", "settings").put("action", "read"));
  }
  static JSONObject robot(JSONObject snapshot) { return snapshot.getJSONObject("live").getJSONObject("robot"); }
  static void rejected(JSONObject bad, String label) throws Exception {
    try { AudioConfigBridge.settings(bad); throw new AssertionError("accepted " + label); }
    catch (AudioConfigFailure expected) {
      check(expected.code.equals("INVALID_ARGUMENT"), "strict error code for " + label);
      check(!String.valueOf(expected.getMessage()).contains(TOKEN) && !expected.toString().contains(TOKEN), "no token in the failure for " + label);
    }
  }

  static JSONObject patch(String field, Object value) {
    return new JSONObject().put("op", "settings").put("action", "configureLiveRobot").put(field, value);
  }
  static void stored(java.nio.file.Path file, boolean enabled, String endpoint, int fps, String label) throws Exception {
    JSONObject state = robot(read()), disk = new JSONObject(Files.readString(file)).getJSONObject("liveRobot");
    for (JSONObject value : new JSONObject[]{state, disk})
      check(value.getBoolean("enabled") == enabled && value.getString("endpoint").equals(endpoint) && value.getInt("fps") == fps, label + ": " + value);
    check(disk.length() == 3, label + ": disk holds enabled, endpoint and fps only");
  }

  /** configureLiveRobot is a field patch: a field the request leaves out keeps the saved value. Enters with (true, good, 5) saved. */
  static void patches(java.nio.file.Path file, String good) throws Exception {
    String other = "https://robot.example.com:8443";
    stored(file, true, good, 5, "start");
    // Each single-field patch leaves the other two as stored, and its response is the new snapshot.
    JSONObject answer = AudioConfigBridge.settings(patch("fps", 2));
    check(robot(answer).similar(robot(read())), "the patch response is the saved snapshot");
    stored(file, true, good, 2, "fps only");
    AudioConfigBridge.settings(patch("enabled", false));
    stored(file, false, good, 2, "enabled only");
    AudioConfigBridge.settings(patch("endpoint", other));
    stored(file, false, other, 2, "endpoint only");
    AudioConfigBridge.settings(patch("enabled", true));
    stored(file, true, other, 2, "enabled back on");
    // Two fields, and all three as before.
    AudioConfigBridge.settings(patch("enabled", false).put("fps", 3));
    stored(file, false, other, 3, "two fields");
    AudioConfigBridge.settings(request(true, good, 5));
    stored(file, true, good, 5, "all three");

    // A writer holding an old snapshot: A reads, B turns the robot off and moves the address, A changes only the frame rate.
    JSONObject stale = robot(read());
    check(stale.getBoolean("enabled") && stale.getString("endpoint").equals(good), "A's snapshot");
    AudioConfigBridge.settings(patch("enabled", false).put("endpoint", other));
    AudioConfigBridge.settings(patch("fps", 1));
    stored(file, false, other, 1, "B's switch and address survive A's fps patch");
    // The reverse order: A's fps survives B's later switch and address.
    AudioConfigBridge.settings(patch("fps", 4));
    AudioConfigBridge.settings(patch("enabled", true).put("endpoint", good));
    stored(file, true, good, 4, "A's fps survives B's switch and address");

    // An unchanged merged value neither bumps the revision nor rewrites the file.
    long revision = read().getLong("audioRevision");
    byte[] disk = Files.readAllBytes(file);
    for (JSONObject same : new JSONObject[]{patch("fps", 4), patch("enabled", true), patch("endpoint", good), patch("enabled", true).put("fps", 4)})
      AudioConfigBridge.settings(same);
    check(read().getLong("audioRevision") == revision && Arrays.equals(disk, Files.readAllBytes(file)), "an unchanged patch keeps the revision and the file");
    AudioConfigBridge.settings(patch("fps", 5));
    check(read().getLong("audioRevision") == revision + 1, "a changed patch bumps the revision once");

    // The merged value is what is validated. Saved here: (true, good, 5).
    stored(file, true, good, 5, "saved before the refusals");
    byte[] kept = Files.readAllBytes(file);
    JSONObject[] refusedPatches = {
      new JSONObject().put("op", "settings").put("action", "configureLiveRobot"),
      patch("endpoint", ""), patch("fps", 0), patch("fps", 6), patch("fps", 4.0), patch("fps", "4"), patch("fps", JSONObject.NULL),
      patch("enabled", "true"), patch("enabled", JSONObject.NULL), patch("endpoint", 8785), patch("endpoint", JSONObject.NULL),
      patch("endpoint", "http://example.com:8785"), patch("endpoint", good + "/"),
      patch("token", TOKEN), patch("extra", true), patch("fps", 3).put("extra", true), patch("fps", 3).put("key", TOKEN),
      patch("fps", 3).put("endpoint", "http://example.com:8785"), patch("enabled", true).put("endpoint", "")
    };
    for (JSONObject bad : refusedPatches) {
      rejected(bad, bad.toString());
      check(Arrays.equals(kept, Files.readAllBytes(file)), "a refused patch leaves disk unchanged: " + bad);
    }
    // Clearing the address needs the switch off, in the same patch or already saved.
    AudioConfigBridge.settings(patch("enabled", false).put("endpoint", ""));
    stored(file, false, "", 5, "off and cleared in one patch");
    byte[] cleared = Files.readAllBytes(file);
    rejected(patch("enabled", true), "on with no saved address");
    rejected(patch("enabled", true).put("fps", 2), "on with no saved address, with fps");
    check(Arrays.equals(cleared, Files.readAllBytes(file)), "turning on without an address leaves disk unchanged");
    AudioConfigBridge.settings(patch("fps", 2));
    stored(file, false, "", 2, "fps while off and without an address");
    AudioConfigBridge.settings(patch("endpoint", good));
    AudioConfigBridge.settings(patch("endpoint", ""));
    stored(file, false, "", 2, "the address alone can be cleared while off");
    AudioConfigBridge.settings(patch("enabled", true).put("endpoint", good));
    stored(file, true, good, 2, "on with its address in one patch");

    // A saved value that no longer passes validation is patched from the defaults a read reports.
    Files.writeString(file, "{\"revision\":7,\"profiles\":{},\"liveRobot\":{\"enabled\":true,\"endpoint\":\"http://example.com:8785\",\"fps\":4}}");
    rejected(patch("enabled", true), "on over a damaged saved value");
    AudioConfigBridge.settings(patch("fps", 3));
    stored(file, false, "", 3, "damaged saved value patched from the defaults");
    // No saved robot value at all.
    Files.writeString(file, "{\"revision\":7,\"profiles\":{\"zh-CN\":{\"voiceId\":\"zh-CN-local-1\",\"speed\":1}}}");
    AudioConfigBridge.settings(patch("endpoint", good));
    stored(file, false, good, 4, "first patch starts from the defaults");
    JSONObject whole = new JSONObject(Files.readString(file));
    check(whole.getLong("revision") == 8 && whole.getJSONObject("profiles").has("zh-CN"), "a patch keeps the other voice settings");

    // Two writers patching different fields at the same moment: both land, every round.
    int rounds = 300;
    for (int round = 0; round < rounds; round++) {
      int fps = 1 + round % 5; boolean enabled = round % 2 == 0;
      long started = read().getLong("audioRevision");
      boolean fpsChanges = robot(read()).getInt("fps") != fps, enabledChanges = robot(read()).getBoolean("enabled") != enabled;
      var gate = new java.util.concurrent.CyclicBarrier(2);
      Throwable[] failed = new Throwable[1];
      Thread gui = new Thread(() -> { try { gate.await(); AudioConfigBridge.settings(patch("fps", fps)); } catch (Throwable e) { failed[0] = e; } });
      Thread agent = new Thread(() -> { try { gate.await(); AudioConfigBridge.settings(patch("enabled", enabled)); } catch (Throwable e) { failed[0] = e; } });
      gui.start(); agent.start(); gui.join(); agent.join();
      if (failed[0] != null) throw new AssertionError("concurrent patch failed", failed[0]);
      stored(file, enabled, good, fps, "concurrent round " + round);
      check(read().getLong("audioRevision") == started + (fpsChanges ? 1 : 0) + (enabledChanges ? 1 : 0), "one revision per changed patch in round " + round);
    }
    AudioConfigBridge.settings(request(true, good, 5));
  }

  public static void main(String[] args) throws Exception {
    var file = SystemAi.ROOT.toPath().resolve("audio-settings.json");
    try {
      JSONObject initial = robot(read());
      check(!initial.getBoolean("enabled") && initial.getString("endpoint").isEmpty() && initial.getInt("fps") == 4
        && !initial.getBoolean("tokenConfigured") && initial.isNull("tokenMasked") && initial.length() == 5, "defaults: off, no address, 4 fps, no token");
      check(!Files.exists(file), "a read saves nothing");

      String[] accepted = {
        "http://127.0.0.1:8785", "http://192.168.1.20:8785", "http://10.0.0.5:8785", "http://mac.local:8785",
        "https://robot.example.com", "https://robot.example.com:8443", "http://172.16.0.9:8785", "http://172.31.255.254",
        "http://169.254.10.2:8785", "http://localhost:8785", "http://[::1]:8785", "http://[fe80::1]:8785",
        "https://8.8.8.8", "https://[2001:db8::1]:8785", "http://MAC.local:65535",
        "https://" + "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(56) + ".example"
      };
      check(accepted[accepted.length - 1].length() == 200, "the longest accepted address is 200 characters");
      for (String endpoint : accepted) {
        for (boolean enabled : new boolean[]{true, false}) {
          JSONObject saved = AudioConfigBridge.settings(request(enabled, endpoint, 3));
          JSONObject state = robot(read());
          JSONObject disk = new JSONObject(Files.readString(file)).getJSONObject("liveRobot");
          check(state.getBoolean("enabled") == enabled && state.getString("endpoint").equals(endpoint) && state.getInt("fps") == 3, "roundtrip " + endpoint);
          check(state.similar(robot(saved)), "saved response and read agree for " + endpoint);
          check(disk.length() == 3 && disk.getBoolean("enabled") == enabled && disk.getString("endpoint").equals(endpoint) && disk.getInt("fps") == 3, "disk holds enabled, endpoint and fps only");
        }
      }
      for (int fps = 1; fps <= 5; fps++) {
        AudioConfigBridge.settings(request(true, "http://192.168.1.20:8785", fps));
        check(robot(read()).getInt("fps") == fps, "fps " + fps);
      }
      long revision = read().getLong("audioRevision");
      AudioConfigBridge.settings(request(true, "http://192.168.1.20:8785", 5));
      check(read().getLong("audioRevision") == revision, "an unchanged write keeps the revision");

      byte[] before = Files.readAllBytes(file);
      String[] refused = {
        "http://example.com:8785", "http://8.8.8.8:8785", "http://172.32.0.1:8785", "http://172.15.0.1:8785", "http://192.169.1.1",
        "http://11.0.0.1", "http://169.255.0.1", "http://[2001:db8::1]:8785", "http://[fec0::1]", "http://local", "http://mac.localx",
        "http://mac.local.example.com", "http://192.168.1.20.example.com", "http://10.1", "http://2130706433", "http://010.0.0.5",
        "http://0x7f.0.0.1", "http://256.0.0.1", "http://127.0.0.1.",
        "http://user@192.168.1.20:8785", "http://user:pw@192.168.1.20:8785", "https://user@robot.example.com",
        "http://192.168.1.20:8785/", "http://192.168.1.20:8785/api/robot", "https://robot.example.com/", "https://robot.example.com/x",
        "http://192.168.1.20:8785?x=1", "https://robot.example.com?token=1", "http://192.168.1.20:8785#f", "http://192.168.1.20:8785/?x",
        "ftp://192.168.1.20:8785", "ws://192.168.1.20:8785", "wss://robot.example.com", "file:///sdcard/x", "content://org.agentos.audio.open-access",
        "javascript:alert(1)", "192.168.1.20:8785", "//192.168.1.20:8785", "HTTP://192.168.1.20:8785", "http:/192.168.1.20", "http://",
        "http://:8785", "http://192.168.1.20:", "http://192.168.1.20:0", "http://192.168.1.20:65536", "http://192.168.1.20:99999",
        "http://192.168.1.20:8785 ", " http://192.168.1.20:8785", "http://192.168.1.20:8785\n", "http://192.168.1.20\t:8785",
        "http://mac_mini.local:8785", "http://-mac.local", "http://mac..local", "http://[::1", "http://[::1]x", "http://[fe80::1%wlan0]:8785",
        "http://[zz::1]", "http://[]", "http://maс.local",
        "https://" + "a".repeat(63) + "." + "b".repeat(63) + "." + "c".repeat(57) + ".example",
        "http://192.168.1.20:8785" + "/".repeat(200)
      };
      for (String endpoint : refused) {
        rejected(request(true, endpoint, 4), endpoint);
        rejected(request(false, endpoint, 4), endpoint + " (off)");
        check(Arrays.equals(before, Files.readAllBytes(file)), "a refused address leaves disk unchanged: " + endpoint);
      }
      String good = "http://192.168.1.20:8785";
      JSONObject[] invalid = {
        request(true, "", 4), request(true, good, 0), request(true, good, 6), request(true, good, -1), request(true, good, 4.0),
        request(true, good, 4.5), request(true, good, "4"), request(true, good, 4L), request(true, good, JSONObject.NULL), request(true, good, true),
        request(true, 8785, 4), request(true, JSONObject.NULL, 4), request(true, good, 4).put("enabled", "true"),
        request(true, good, 4).put("enabled", 1), request(true, good, 4).put("enabled", JSONObject.NULL),
        request(true, good, 4).put("token", TOKEN), request(true, good, 4).put("key", TOKEN), request(true, good, 4).put("extra", true)
      };
      for (JSONObject bad : invalid) {
        rejected(bad, bad.toString());
        check(Arrays.equals(before, Files.readAllBytes(file)), "an invalid request leaves disk unchanged");
      }
      patches(file, good);

      // Token: saved through the credential owner, reported masked, never present in any snapshot or on this disk.
      rejected(new JSONObject().put("op", "settings").put("action", "saveRobotToken"), "saveRobotToken without key");
      rejected(new JSONObject().put("op", "settings").put("action", "saveRobotToken").put("key", 42), "numeric token");
      rejected(new JSONObject().put("op", "settings").put("action", "saveRobotToken").put("key", TOKEN).put("endpoint", good), "token with extra field");
      rejected(new JSONObject().put("op", "settings").put("action", "removeRobotToken").put("key", TOKEN), "removeRobotToken with key");
      JSONObject saved = AudioConfigBridge.settings(new JSONObject().put("op", "settings").put("action", "saveRobotToken").put("key", TOKEN));
      JSONObject after = read();
      check(robot(saved).getBoolean("tokenConfigured") && robot(saved).getString("tokenMasked").equals("•••• Zq7w"), "save answers configured and masked");
      check(robot(after).similar(robot(saved)) && robot(after).length() == 5, "read reports the same five fields");
      check(robot(after).getBoolean("enabled") && robot(after).getString("endpoint").equals(good) && robot(after).getInt("fps") == 5, "saving the token keeps the address, switch and fps");
      for (String text : new String[]{saved.toString(), after.toString(), Files.readString(file)})
        check(!text.contains(TOKEN) && !text.contains("fixture-token"), "the token is in no snapshot and not in audio-settings.json");
      AudioConfigBridge.settings(request(false, "", 2));
      JSONObject cleared = robot(read());
      check(!cleared.getBoolean("enabled") && cleared.getString("endpoint").isEmpty() && cleared.getInt("fps") == 2 && cleared.getBoolean("tokenConfigured"), "\"\" clears the address and keeps the token");
      JSONObject removed = AudioConfigBridge.settings(new JSONObject().put("op", "settings").put("action", "removeRobotToken"));
      check(!robot(removed).getBoolean("tokenConfigured") && robot(removed).isNull("tokenMasked") && !robot(read()).getBoolean("tokenConfigured"), "removal");

      // A saved value that no longer passes validation reads as the defaults instead of breaking the snapshot.
      for (String damaged : new String[]{"{\"enabled\":true,\"endpoint\":\"http://example.com:8785\",\"fps\":4}", "{\"enabled\":true,\"endpoint\":\"\",\"fps\":4}",
          "{\"enabled\":false,\"endpoint\":\"\",\"fps\":9}", "{\"endpoint\":\"\"}", "\"on\""}) {
        Files.writeString(file, "{\"revision\":7,\"profiles\":{},\"liveRobot\":" + damaged + "}");
        JSONObject fallback = robot(read());
        check(!fallback.getBoolean("enabled") && fallback.getString("endpoint").isEmpty() && fallback.getInt("fps") == 4, "damaged saved value reads as defaults: " + damaged);
      }
      Files.writeString(file, "not json");
      try { AudioConfigBridge.settings(request(true, good, 4)); throw new AssertionError("wrote over unreadable settings"); }
      catch (AudioConfigFailure expected) { check(expected.code.equals("SETTINGS_UNREADABLE"), "unreadable settings are not overwritten"); }
      check(Files.readString(file).equals("not json"), "unreadable settings stay as they were");
      System.out.println("PASS AudioRobotSettingsTest: " + accepted.length + " accepted and " + refused.length
        + " refused gateway addresses, fps 1..5, field patches (single field, stale writer, merged validation, concurrent writers), atomic rejection, disk readback, masked token and removal");
    } finally { Files.deleteIfExists(file); Files.delete(SystemAi.ROOT.toPath()); }
  }
}
