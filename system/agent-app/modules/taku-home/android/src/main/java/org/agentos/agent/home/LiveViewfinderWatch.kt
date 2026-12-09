package org.agentos.agent.home

/**
 * Notices a lent viewfinder surface the Audio Engine stopped drawing on. The engine drops the preview
 * by itself when a draw fails and says nothing, so the view counts the frames that arrive and asks
 * this once every [CHECK_MS]: a check without a new frame lends the surface again, at most [RETRIES]
 * times in a row, then gives up until something else (an engine camera report, a tap) asks again.
 */
internal class LiveViewfinderWatch {
  enum class Verdict { KEEP, REATTACH, GIVE_UP }

  private var seen = -1L
  private var misses = 0

  /** A new lend that this watch did not ask for: the count of tries starts over. */
  fun reset() { misses = 0 }

  /** One check; [frames] is how many frames were drawn on the surface so far. */
  fun check(frames: Long): Verdict {
    if (frames != seen) { seen = frames; misses = 0; return Verdict.KEEP }
    return if (++misses > RETRIES) Verdict.GIVE_UP else Verdict.REATTACH
  }

  companion object {
    const val CHECK_MS = 2_000L
    const val RETRIES = 3
  }
}
