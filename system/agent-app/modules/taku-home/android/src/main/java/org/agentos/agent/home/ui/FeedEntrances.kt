package org.agentos.agent.home.ui

/** One bit each for G10 and A07. Kept above the pager, independent of card IDs and panel steps. */
internal class FeedEntrances(var seen: Int = 0) {
  fun shouldPlay(visible: Boolean, kind: Int) = visible && kind != 0 && (seen and kind) == 0
  fun shown(kind: Int) { seen = seen or kind }
  companion object {
    const val EMPTY = 1
    const val CONTENT = 2
  }
}
