// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio.realtime

/**
 * The clock by which WebRTC tells the far end when a frame was captured. It reads the phone's wall clock once in
 * the life of its process and counts on from there with `System.nanoTime`, so it ignores every later correction of
 * the wall clock and stands still while the phone sleeps. [apartMs] is that one reading: wall clock minus `nanoTime`,
 * in milliseconds. It holds for every peer of the process, and for no other process.
 */
internal class FrameClock(wallMs: () -> Long = System::currentTimeMillis, awakeNs: () -> Long = System::nanoTime) {
    val apartMs: Long by lazy { wallMs() - awakeNs() / 1_000_000 }
}
