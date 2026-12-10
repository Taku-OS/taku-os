// SPDX-License-Identifier: Apache-2.0
// The fake speaker keeps Android's AudioTrack contract that LiveAudioIo's playback ACKs depend on:
// the head advances in real time up to what was written, pause freezes it, flush discards unplayed
// audio and resets the head to zero (C614-M1: an old head after flush acknowledged new audio early).
import android.media.AudioTrack
import android.media.FakeSpeaker

fun main() {
  FakeSpeaker.sink = { _, _, _, _ -> }
  val rate = 1000
  for(round in 1..3) {
    val t = AudioTrack(rate)
    t.play()
    check(t.write(ByteArray(80), 0, 80, AudioTrack.WRITE_NON_BLOCKING) == 80)     // 40 frames
    Thread.sleep(60)
    val played = t.playbackHeadPosition
    check(played in 30..40) { "round $round: the head follows the clock up to what was written: $played" }
    // Interrupted: pause and flush, as LiveAudioIo.stopPlayback does.
    t.pause(); t.flush()
    check(t.playbackHeadPosition == 0) { "round $round: flush resets the head: ${t.playbackHeadPosition}" }
    Thread.sleep(30)
    check(t.playbackHeadPosition == 0) { "round $round: nothing plays while paused" }
    // The next turn: 10 frames written from zero must not count as played before they are.
    t.play()
    t.write(ByteArray(200), 0, 200, AudioTrack.WRITE_NON_BLOCKING)                  // 100 frames
    val early = t.playbackHeadPosition
    check(early < 10) { "round $round: new audio is not reported played at once (old head kept): $early" }
    Thread.sleep(140)
    check(t.playbackHeadPosition == 100) { "round $round: and it plays out in time: ${t.playbackHeadPosition}" }
  }
  // Another sample rate.
  val t = AudioTrack(48000); t.play(); t.write(ByteArray(9600), 0, 9600, 1); t.pause(); t.flush(); t.play()
  t.write(ByteArray(960), 0, 960, 1)
  check(t.playbackHeadPosition < 480) { "48 kHz: no early ACK after flush: ${t.playbackHeadPosition}" }
  println("PASS fake AudioTrack: real-time head, pause freezes it, flush resets it; no early playback after an interruption (3 rounds, 1 kHz and 48 kHz)")
}
