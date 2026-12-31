package org.agentos.agent.home.feed

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.assistant.GatewayException
import org.json.JSONObject

/**
 * Gets the bodies of cards that were published with a brief instead of one, one card at a time. The
 * card is on the Feed meanwhile, with its summary and actions, and is itself the record of what is
 * still to do: after a restart, or once the phone is online again, every [waiting] card is asked for.
 *
 * What a design may cost and how often it is tried is Taku Assistant's to say; this only asks when it was
 * told to. [permitted] is asked before a card's design is requested and again before it is shown, because
 * its publisher may have been told to stop meanwhile.
 */
internal class FeedComposer(
  private val scope: CoroutineScope,
  private val waiting: () -> List<FeedCard>,
  private val permitted: suspend (FeedCard) -> Boolean,
  private val compose: (JSONObject) -> JSONObject,
  /** False when the card did not take the body. */
  private val attach: (FeedCard, JSONObject) -> Boolean,
  private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
  /** Where one publication of a card stands. [spent]: its design cannot be used and is not asked for again. */
  private class Tries(val publication: String?, var silences: Int = 0, var notBefore: Long = 0L, var spent: Boolean = false)

  private val signal = Channel<Unit>(Channel.CONFLATED)
  private val tries = object : LinkedHashMap<String, Tries>() {
    override fun removeEldestEntry(eldest: Map.Entry<String, Tries>) = size > MAX_REMEMBERED
  }

  fun start() = scope.launch {
    while (true) {
      val next = synchronized(tries) { waiting().map { it to triesOf(it) }.filterNot { (_, tried) -> tried.spent }.minByOrNull { (_, tried) -> tried.notBefore } }
      val pause = next?.let { (_, tried) -> tried.notBefore - clock() }
      when {
        pause == null -> signal.receive()
        pause > 0 -> withTimeoutOrNull(pause) { signal.receive() }
        else -> ask(next.first, next.second)
      }
    }
  }

  private fun triesOf(card: FeedCard): Tries =
    tries[card.id]?.takeIf { it.publication == card.publication } ?: Tries(card.publication).also { tries[card.id] = it }

  /** A card may have come, gone or changed. */
  fun wake() { signal.trySend(Unit) }

  /** The user is looking: what waited for the network, the compiler or an answer is asked for now. */
  fun retryNow() {
    synchronized(tries) { for (tried in tries.values) tried.notBefore = 0L }
    wake()
  }

  /** The body of [cardId] was taken back: the next one is asked for, but not in a tight loop. */
  fun takenBack(cardId: String) {
    synchronized(tries) { tries[cardId]?.let(::hold) }
    wake()
  }

  private suspend fun ask(card: FeedCard, tried: Tries) {
    val design = FeedDesign.of(card) ?: return
    val outcome = try {
      if (!permitted(card)) return hold(tried, card.id, "NOT_PERMITTED")
      compose(design.request(card)).also { if (it.optString("outcome") == "compiled" && !permitted(card)) return hold(tried, card.id, "NOT_PERMITTED") }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (failure: Exception) {
      return hold(tried, card.id, (failure as? GatewayException)?.code ?: failure.toString())
    }
    when (outcome.optString("outcome")) {
      "compiled" -> try {
        // The card may still wait for one: asked again at once, it would keep every card after it from its turn.
        if (!attach(card, outcome)) return hold(tried, card.id, "BODY_NOT_TAKEN")
      } catch (failure: FeedException) {
        return hold(tried, card.id, failure.code)
      }
      "exhausted" -> {
        synchronized(tries) { tried.spent = true }
        Log.w(TAG, "${card.id} keeps its summary: ${outcome.optString("code")}")
      }
      else -> synchronized(tries) {
        tried.silences = 0
        tried.notBefore = clock() + outcome.optLong("retryAfterMs", WAITS_MS[0]).coerceAtLeast(0L)
      }
    }
  }

  private fun hold(tried: Tries, cardId: String, code: String) {
    synchronized(tries) { hold(tried) }
    Log.w(TAG, "$cardId keeps its summary for now: $code")
  }

  private fun hold(tried: Tries) {
    tried.notBefore = clock() + WAITS_MS[tried.silences.coerceAtMost(WAITS_MS.lastIndex)]
    tried.silences++
  }

  private companion object {
    const val TAG = "TakuHome"
    const val MAX_REMEMBERED = 512
    /** Between questions that Taku Assistant did not answer; it says itself how long to wait after the others. */
    val WAITS_MS = longArrayOf(5_000L, 30_000L, 120_000L, 600_000L, 1_800_000L)
  }
}
