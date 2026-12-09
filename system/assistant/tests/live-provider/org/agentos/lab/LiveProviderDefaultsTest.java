// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;

/** Host checks for the MOSS-Live key view and the default Live Talk provider of an unsaved selection. */
public final class LiveProviderDefaultsTest {
  static void check(boolean condition, String label) { if (!condition) throw new AssertionError(label); }
  static void write(File dir, String name, String text) throws Exception {
    Files.write(new File(dir, name).toPath(), text.getBytes(StandardCharsets.UTF_8));
  }
  static void clear(File dir) { for (File f : dir.listFiles()) f.delete(); }

  /** The robot gateway token uses the voice keys' store and view, and is not a voice key itself. */
  static void robotToken(File dir, ByokProviders byok) throws Exception {
    clear(dir);
    String token = "robot-fixture-token-a1b2";
    JSONObject none = byok.robotSettings();
    check(!none.getBoolean("configured") && none.isNull("masked") && none.isNull("error"), "no robot token");
    JSONObject off = AudioConfigBridge.robot(new JSONObject(), none);
    check(!off.getBoolean("enabled") && off.getString("endpoint").isEmpty() && off.getInt("fps") == 4
      && !off.getBoolean("tokenConfigured") && off.isNull("tokenMasked") && off.length() == 5, "robot defaults");

    write(dir, "robot.json", "{\"key\":\"" + token + "\"}");
    check(AudioConfigBridge.defaultLiveProfile(byok).equals("moss-live") && !byok.mossSettings().getBoolean("configured"),
      "a robot token is not a voice key and selects no provider");
    JSONObject saved = byok.robotSettings();
    check(saved.getBoolean("configured") && saved.getString("masked").equals("•••• a1b2") && saved.isNull("error"), "masked robot token");
    // A second instance over the same directory is what the broker has after a restart.
    JSONObject reopened = new ByokProviders(dir, new File(dir, "magpie"), "http://127.0.0.1:1").robotSettings();
    check(reopened.toString().equals(saved.toString()), "the token survives a broker restart");
    JSONObject audio = new JSONObject().put("liveRobot", new JSONObject().put("enabled", true).put("endpoint", "http://192.168.1.20:8785").put("fps", 5));
    JSONObject view = AudioConfigBridge.robot(audio, saved);
    check(view.getBoolean("enabled") && view.getString("endpoint").equals("http://192.168.1.20:8785") && view.getInt("fps") == 5
      && view.getBoolean("tokenConfigured") && view.getString("tokenMasked").equals("•••• a1b2") && view.length() == 5, "robot settings view");
    for (String text : new String[]{saved.toString(), reopened.toString(), view.toString()})
      check(!text.contains(token) && !text.contains("fixture-token"), "settings never expose the robot token");

    write(dir, "robot.json", "{\"key\":\"short\"}");
    check(byok.robotSettings().getString("masked").equals("••••"), "a short token shows no characters");
    for (String damaged : new String[]{"{\"key\":42}", "not json", "{\"key\":\"has space\"}", "{\"key\":\"tok\u00e9n-12345\"}", "{\"key\":\"\"}"}) {
      write(dir, "robot.json", damaged);
      JSONObject unreadable = byok.robotSettings();
      check(!unreadable.getBoolean("configured") && unreadable.isNull("masked") && unreadable.getString("error").equals("KEY_UNREADABLE"), "unreadable robot token degrades");
      check(!AudioConfigBridge.robot(audio, unreadable).getBoolean("tokenConfigured"), "an unreadable token is not configured");
    }

    write(dir, "robot.json", "{\"key\":\"" + token + "\"}");
    String[] refused = {"", "   ", "two words-" + token, token + "\n" + token, token + ",x", "tok\u00e9n-" + token, "tok\u0007" + token, "x".repeat(4097)};
    for (String bad : refused) {
      try {
        byok.robotControl(new JSONObject().put("action", "saveRobotToken").put("key", bad));
        throw new AssertionError("invalid robot token accepted");
      } catch (AudioConfigFailure expected) {
        check(expected.code.equals("INVALID_ARGUMENT"), "invalid robot token code");
        check(!expected.toString().contains(token) && !expected.getMessage().contains("x".repeat(16)), "the refusal never repeats the token");
      }
      check(byok.robotSettings().getString("masked").equals("•••• a1b2"), "a refused token keeps the saved one");
    }
    try { byok.robotControl(new JSONObject().put("action", "saveMossKey").put("key", token)); throw new AssertionError("foreign action accepted"); }
    catch (AudioConfigFailure expected) { check(expected.code.equals("UNSUPPORTED_OPERATION"), "robot control only handles robot actions"); }
    byok.robotControl(new JSONObject().put("action", "removeRobotToken"));
    check(!new File(dir, "robot.json").exists() && !byok.robotSettings().getBoolean("configured"), "removal deletes the token file");
    byok.robotControl(new JSONObject().put("action", "removeRobotToken"));
    check(!byok.robotSettings().getBoolean("configured"), "removing a missing token is a no-op");
  }

  public static void main(String[] args) throws Exception {
    File dir = Files.createTempDirectory("taku-live-provider").toFile();
    ByokProviders byok = new ByokProviders(dir, new File(dir, "magpie"), "http://127.0.0.1:1");

    check(AudioConfigBridge.defaultLiveProfile(byok).equals("moss-live"), "new device defaults to MOSS-Live");
    JSONObject none = byok.mossSettings();
    check(!none.getBoolean("configured") && none.isNull("masked") && none.isNull("error"), "no MOSS key");

    write(dir, "fal.json", "{\"key\":\"fal-fixture-key-1234\"}");
    check(AudioConfigBridge.defaultLiveProfile(byok).equals("fal-grok"), "legacy fal device keeps Grok");
    write(dir, "gemini-live.json", "{\"key\":\"gemini-fixture-key-5678\"}");
    check(AudioConfigBridge.defaultLiveProfile(byok).equals("fal-grok"), "fal and Gemini keep the old Grok default");
    new File(dir, "fal.json").delete();
    check(AudioConfigBridge.defaultLiveProfile(byok).equals("gemini-live"), "Gemini-only device keeps Gemini Live");

    write(dir, "moss.json", "{\"key\":\"moss-fixture-key-abcd\"}");
    check(AudioConfigBridge.defaultLiveProfile(byok).equals("moss-live"), "a MOSS key selects MOSS-Live");
    JSONObject saved = byok.mossSettings();
    check(saved.getBoolean("configured") && saved.getString("masked").equals("•••• abcd") && saved.isNull("error"), "masked MOSS key");
    check(!saved.toString().contains("moss-fixture-key"), "settings never expose the key");
    check(byok.geminiSettings().getBoolean("configured"), "Gemini key independent of MOSS");

    write(dir, "moss.json", "{\"key\":42}");
    JSONObject unreadable = byok.mossSettings();
    check(!unreadable.getBoolean("configured") && unreadable.getString("error").equals("KEY_UNREADABLE"), "unreadable MOSS key degrades");
    check(AudioConfigBridge.defaultLiveProfile(byok).equals("moss-live"), "an unreadable MOSS key still marks a MOSS device");

    clear(dir);
    write(dir, "fal.json", "not json");
    check(AudioConfigBridge.defaultLiveProfile(byok).equals("fal-grok"), "an unreadable fal key still marks a legacy device");
    JSONObject standby = AudioConfigBridge.standby(new JSONObject());
    check(standby.getBoolean("enabled") && standby.getInt("hotTimeoutSec") == 15 && standby.getInt("coldTimeoutSec") == 60
      && standby.getBoolean("lockScreenWakeEnabled"), "standby defaults");
    JSONObject savedStandby = new JSONObject().put("liveStandby", new JSONObject().put("enabled", false).put("hotTimeoutSec", 30)
      .put("coldTimeoutSec", 120).put("lockScreenWakeEnabled", false));
    JSONObject read = AudioConfigBridge.standby(savedStandby);
    check(!read.getBoolean("enabled") && read.getInt("hotTimeoutSec") == 30 && read.getInt("coldTimeoutSec") == 120, "saved standby");
    check(!read.getBoolean("alwaysOnWake") && read.getString("wakeMode").equals("keyword") &&
      read.getJSONArray("keywords").length()==2,"legacy settings use opt-in defaults");
    savedStandby.getJSONObject("liveStandby").put("alwaysOnWake",true).put("wakeMode","speech")
      .put("keywords",new org.json.JSONArray().put("嘿 Taku"));
    JSONObject wake=AudioConfigBridge.standby(savedStandby);
    check(wake.getBoolean("alwaysOnWake") && wake.getString("wakeMode").equals("speech") &&
      wake.getJSONArray("keywords").getString(0).equals("嘿 Taku"),"saved wake settings");
    for (Object[] bad : new Object[][]{{4, 60}, {121, 60}, {15, 14}, {15, 601}, {"15", 60}, {15.5, 60}}) {
      JSONObject invalid = new JSONObject().put("liveStandby", new JSONObject().put("enabled", true).put("hotTimeoutSec", bad[0])
        .put("coldTimeoutSec", bad[1]).put("lockScreenWakeEnabled", true));
      check(AudioConfigBridge.standby(invalid).getInt("hotTimeoutSec") == 15, "out-of-range standby reads as defaults");
    }
    robotToken(dir, byok);
    clear(dir); dir.delete();
    System.out.println("PASS LiveProviderDefaultsTest: D5 default provider, MOSS key masking, unreadable-key handling, standby settings and the robot gateway token view");
  }
}
