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
    BlockingQueue<String> engine = new ArrayBlockingQueue<>(16), recording = new ArrayBlockingQueue<>(16);
    Socket engineSocket = new Socket(), recordingSocket = new Socket();

    AudioConfigBridge.attach(engineSocket, engine);
    String engineLast = engine.poll();
    check(audio(engineLast), "the engine starts with voice on");

    // Many keepalive periods with nothing changed: no configuration read at all.
    int reads = SystemAi.configReads;
    for (int i = 0; i < 20; i++) check(AudioConfigBridge.nextFrame(engine, engineLast, 0).equals(engineLast), "keepalive resends");
    check(SystemAi.configReads == reads, "idle frames across many periods never read the configuration");

    // External `settings put global taku_ai_audio_enabled 0` that nobody reported, then a second
    // subscriber (the recording service) attaches and reads it.
    SystemAi.audioEnabled = false;
    AudioConfigBridge.attach(recordingSocket, recording);
    check(!audio(recording.poll()), "the new subscriber reads voice off");
    String pushed = AudioConfigBridge.nextFrame(engine, engineLast, 0);
    check(!audio(pushed), "the existing subscriber is not left with voice on");
    engineLast = pushed;

    // A reported change reaches both; no duplicate for an unchanged attach.
    SystemAi.audioEnabled = true;
    AudioConfigBridge.changed();
    check(audio(engine.poll()) && audio(recording.poll()), "a reported change reaches every subscriber");
    BlockingQueue<String> third = new ArrayBlockingQueue<>(16);
    AudioConfigBridge.attach(new Socket(), third);
    check(engine.isEmpty() && recording.isEmpty(), "an attach with nothing new does not resend to others");
    check(!engineSocket.closed && !recordingSocket.closed, "subscribers stay open");
    check(AudioConfigBridge.KEEPALIVE_SECONDS >= 10, "keepalive is not a 2-second poll");
    System.out.println("AudioConfigSubscriptionTest passed");
  }
}
