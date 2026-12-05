// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.json.JSONObject;

/**
 * The engine's configuration stream is pushed on change. When nobody reports a change (the
 * assistant's Settings observer is not running), an existing subscriber still receives an external
 * `settings put global taku_ai_audio_enabled 0` within one bounded resync period, and idle frames
 * between resyncs never read the configuration.
 */
public final class AudioConfigSubscriptionTest {
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
  static boolean audio(String frame) { return new JSONObject(frame).getBoolean("audioEnabled"); }

  public static void main(String[] args) throws Exception {
    long[] now = {1_000_000};
    AudioConfigBridge.clock = () -> now[0];
    BlockingQueue<String> queue = new ArrayBlockingQueue<>(16);

    check(AudioConfigBridge.nextFrame(queue, null, 0) != null, "first idle frame establishes the published snapshot");
    String last = AudioConfigBridge.nextFrame(queue, null, 0);
    check(last == null, "inside the period nothing is re-read or resent");
    last = "{\"audioEnabled\":true}";
    queue.add("{\"audioEnabled\":true,\"pushed\":1}");
    check(AudioConfigBridge.nextFrame(queue, last, 0).contains("pushed"), "a pushed change is sent");
    AudioConfigBridge.changed();

    // Observer absent: the source flips to off and nothing calls changed().
    SystemAi.audioEnabled = false;
    int reads = SystemAi.configReads;
    for (int i = 0; i < 5; i++) {
      now[0] += 5_000;  // 25 s of 10-second idle ticks, compressed
      String frame = AudioConfigBridge.nextFrame(queue, last, 0);
      check(frame.equals(last), "idle frames inside the period resend the last snapshot");
    }
    check(SystemAi.configReads == reads, "no configuration read inside the resync period");
    now[0] += 5_000;  // 30 s after the last read
    String frame = AudioConfigBridge.nextFrame(queue, last, 0);
    check(!audio(frame), "the external voice switch-off reaches the existing subscriber");
    check(SystemAi.configReads == reads + 1, "one read for the whole period");
    check(queue.isEmpty(), "the resynced snapshot is not queued again for the same subscriber");
    now[0] += 30_000;
    check(AudioConfigBridge.nextFrame(queue, frame, 0).equals(frame), "an unchanged resync resends nothing new");
    check(AudioConfigBridge.KEEPALIVE_SECONDS >= 10 && AudioConfigBridge.RESYNC_MILLIS <= 30_000, "bounded, not a 2-second poll");
    System.out.println("AudioConfigSubscriptionTest passed");
  }
}
