package org.agentos.agent.home

import org.agentos.agent.home.island.LiveOpenFlow
import org.agentos.agent.home.island.LiveOpenFlow.Outcome

private fun expect(condition: Boolean, label: String) { if (!condition) throw AssertionError(label) }

/**
 * The island's open target is SINGLE_TOP: a newer call's tap reaches the running Activity through
 * onNewIntent. It replaces the earlier attempt and Retry prompt, and only the newest attempt may act.
 */
fun main() {
  val flow = LiveOpenFlow()
  expect(flow.tap(null) == null && flow.tap(" ") == null, "a tap without a session opens nothing")

  // Call A fails to open and shows Retry.
  val a = flow.tap("call-a")!!
  expect(flow.tap("call-a") == null, "a repeated tap keeps the attempt already opening the same call")
  expect(flow.retry() == null, "no Retry while an attempt is still running")
  expect(flow.finished(a, "THREAD_UNAVAILABLE") == Outcome.PROMPT && flow.sessionId == "call-a", "A offers Retry")

  // A ends while its prompt is visible; call B starts and its card is tapped (onNewIntent).
  val b = flow.tap("call-b")!!
  expect(b.sessionId == "call-b" && flow.sessionId == "call-b", "the second session replaces the prompt's: $b")
  expect(flow.retry() == null, "the old prompt's Retry cannot start another attempt while B opens")
  expect(flow.finished(a, "SESSION_CHANGED") == Outcome.STALE, "a late result of A neither closes nor prompts")
  expect(flow.finished(b, null) == Outcome.CLOSE, "B opens its conversation, then the Activity closes")
  println("PASS live open: a second session while A's Retry is visible opens B; A's late result is ignored")

  // Retry stays on its own session, and a newer tap while it retries still wins.
  val c = flow.tap("call-c")!!
  expect(flow.finished(c, "THREAD_UNAVAILABLE") == Outcome.PROMPT, "C offers Retry")
  val again = flow.retry()!!
  expect(again.sessionId == "call-c" && again != c, "Retry opens the same call as a new attempt")
  expect(flow.finished(c, "THREAD_UNAVAILABLE") == Outcome.STALE, "the replaced attempt cannot prompt again")
  val d = flow.tap("call-d")!!
  expect(flow.finished(again, null) == Outcome.STALE, "the replaced retry cannot close the Activity over D")
  expect(flow.finished(d, "SESSION_CHANGED") == Outcome.CLOSE, "an ended call closes without Retry")
  expect(flow.finished(d, null) == Outcome.STALE, "an attempt acts once")
  val e = flow.tap("call-e")!!
  expect(flow.tap("call-e") == null, "a duplicate tap does not restart")
  expect(flow.finished(e, "THREAD_UNAVAILABLE") == Outcome.PROMPT, "E offers Retry")
  expect(flow.tap("call-e") != null, "tapping the same card under its prompt tries again")
  println("PASS live open: Retry keeps its session; newer taps win; each attempt acts once")

  // Once the Activity stops, no attempt may act and Retry has no target.
  val f = flow.tap("call-f")!!
  flow.stop()
  expect(flow.finished(f, null) == Outcome.STALE && flow.retry() == null && flow.sessionId == null, "stopped: nothing acts")
  println("PASS live open: a stopped Activity ignores every late result")
}
