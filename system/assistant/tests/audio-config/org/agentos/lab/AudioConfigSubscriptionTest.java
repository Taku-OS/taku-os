// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.io.Closeable;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.json.JSONObject;

/**
 * The engine's configuration stream is pushed on change. Idle keepalive frames never read the
 * configuration, and every registered subscriber sees the same latest snapshot: a change that only a
 * newly attached subscriber happened to read is handed to the existing ones as well.
 */
public final class AudioConfigSubscriptionTest {
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
  static boolean audio(String frame) { return new JSONObject(frame).getBoolean("audioEnabled"); }
  static final class Socket implements Closeable {
    boolean closed;
    @Override public void close() { closed = true; }
  }

  public static void main(String[] args) throws Exception {
    BlockingQueue<String> engine = new ArrayBlockingQueue<>(16), secondary = new ArrayBlockingQueue<>(16);
    Socket engineSocket = new Socket(), secondarySocket = new Socket();

    AudioConfigBridge.attach(engineSocket, engine);
    String engineLast = engine.poll();
    check(audio(engineLast), "the engine starts with voice on");

    // Many keepalive periods with nothing changed: no configuration read at all.
    int reads = SystemAi.configReads;
    for (int i = 0; i < 20; i++) check(AudioConfigBridge.nextFrame(engine, engineLast, 0).equals(engineLast), "keepalive resends");
    check(SystemAi.configReads == reads, "idle frames across many periods never read the configuration");

    // External `settings put global taku_ai_audio_enabled 0` that nobody reported, then a second
    // subscriber attaches and reads it.
    SystemAi.audioEnabled = false;
    AudioConfigBridge.attach(secondarySocket, secondary);
    check(!audio(secondary.poll()), "the new subscriber reads voice off");
    String pushed = AudioConfigBridge.nextFrame(engine, engineLast, 0);
    check(!audio(pushed), "the existing subscriber is not left with voice on");
    engineLast = pushed;

    // A reported change reaches both; no duplicate for an unchanged attach.
    SystemAi.audioEnabled = true;
    AudioConfigBridge.changed();
    check(audio(engine.poll()) && audio(secondary.poll()), "a reported change reaches every subscriber");
    BlockingQueue<String> third = new ArrayBlockingQueue<>(16);
    AudioConfigBridge.attach(new Socket(), third);
    check(engine.isEmpty() && secondary.isEmpty(), "an attach with nothing new does not resend to others");

    // A robot settings write is pushed like any other change, with the token only masked.
    third.clear();
    AudioConfigBridge.settings(new JSONObject().put("op", "settings").put("action", "configureLiveRobot")
      .put("enabled", true).put("endpoint", "http://192.168.1.20:8785").put("fps", 4));
    String robotFrame = engine.poll();
    check(robotFrame != null && robotFrame.equals(secondary.poll()) && robotFrame.equals(third.poll()), "robot settings reach every subscriber");
    JSONObject robot = new JSONObject(robotFrame).getJSONObject("live").getJSONObject("robot");
    check(robot.getBoolean("enabled") && robot.getString("endpoint").equals("http://192.168.1.20:8785") && robot.getInt("fps") == 4
      && robot.getBoolean("tokenConfigured") && robot.getString("tokenMasked").equals("•••• wxyz") && robot.length() == 5, "pushed robot settings");
    AudioConfigBridge.settings(new JSONObject().put("op", "settings").put("action", "configureLiveRobot")
      .put("enabled", true).put("endpoint", "http://192.168.1.20:8785").put("fps", 4));
    check(engine.isEmpty() && secondary.isEmpty() && third.isEmpty(), "an unchanged robot write pushes nothing");
    // Standby and wake patches: a change is pushed once to every subscriber, an unchanged merged value pushes nothing.
    for (JSONObject patch : new JSONObject[]{
        new JSONObject().put("op", "settings").put("action", "configureLiveStandby").put("hotTimeoutSec", 30),
        new JSONObject().put("op", "settings").put("action", "configureWake").put("alwaysOnWake", true)}) {
      long revision = AudioConfigBridge.settings(new JSONObject(patch.toString())).getLong("audioRevision");
      String frame = engine.poll();
      check(frame != null && frame.equals(secondary.poll()) && frame.equals(third.poll()), "a " + patch.getString("action") + " patch reaches every subscriber");
      JSONObject standby = new JSONObject(frame).getJSONObject("live").getJSONObject("standby");
      check(new JSONObject(frame).getLong("audioRevision") == revision && standby.getInt("hotTimeoutSec") == 30 && standby.getInt("coldTimeoutSec") == 60
        && standby.getBoolean("lockScreenWakeEnabled") && standby.getJSONArray("keywords").length() == 2, "the pushed frame holds the merged value");
      check(AudioConfigBridge.settings(new JSONObject(patch.toString())).getLong("audioRevision") == revision
        && engine.isEmpty() && secondary.isEmpty() && third.isEmpty(), "an unchanged " + patch.getString("action") + " patch keeps the revision and pushes nothing");
    }
    check(!engineSocket.closed && !secondarySocket.closed, "subscribers stay open");
    check(AudioConfigBridge.KEEPALIVE_SECONDS >= 10, "keepalive is not a 2-second poll");
    System.out.println("AudioConfigSubscriptionTest passed");
  }
}
