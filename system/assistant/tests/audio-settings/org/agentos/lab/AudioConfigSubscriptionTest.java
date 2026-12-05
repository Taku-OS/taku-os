// SPDX-License-Identifier: Apache-2.0
package org.agentos.lab;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;

/** The engine's configuration stream is pushed on change; an idle subscriber never re-reads System AI settings. */
public final class AudioConfigSubscriptionTest {
  static void check(boolean value, String label) { if (!value) throw new AssertionError(label); }
  public static void main(String[] args) throws Exception {
    BlockingQueue<String> queue = new ArrayBlockingQueue<>(16);
    int reads = SystemAi.configReads;
    check(AudioConfigBridge.nextFrame(queue, null, 0) == null, "nothing to send before the first snapshot");
    check(AudioConfigBridge.nextFrame(queue, "{\"a\":1}", 0).equals("{\"a\":1}"), "idle keepalive resends the last snapshot");
    queue.add("{\"a\":2}");
    check(AudioConfigBridge.nextFrame(queue, "{\"a\":1}", 0).equals("{\"a\":2}"), "a pushed change is sent");
    AudioConfigBridge.changed();
    check(SystemAi.configReads == reads, "idle frames and a change with no subscribers do not read the configuration");
    check(AudioConfigBridge.KEEPALIVE_SECONDS >= 10, "keepalive is not a 2-second poll");
    System.out.println("AudioConfigSubscriptionTest passed");
  }
}
