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
      for (String field : new String[]{"enabled", "endpoint", "fps"}) {
        JSONObject missing = request(true, good, 4); missing.remove(field);
        rejected(missing, "missing " + field);
      }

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
        + " refused gateway addresses, fps 1..5, atomic rejection, disk readback, masked token and removal");
    } finally { Files.deleteIfExists(file); Files.delete(SystemAi.ROOT.toPath()); }
  }
}
