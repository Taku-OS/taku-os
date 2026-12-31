package org.agentos.agent.home.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * One step a Live model takes on the screen (Taku Audio's `ScreenAction`). [seenAt] is when the newest picture the
 * model can have gone by was taken (elapsed realtime), 0 when that is not known.
 */
internal class LiveScreenRequest(val callId: String, val action: String, val args: JSONObject, val seenAt: Long)

/** The phone's screen for a Live call. It alone decides whether a step is allowed, right before it lands. */
internal interface LiveScreenPort {
  /** The user turned the screen service on, so a call can be told that it may operate the phone. */
  val available: Boolean
  /** Why nothing may be read or done on the screen right now, whoever asks; null when it may. Cheap: no app is asked. */
  fun blocked(): String?
  /** Attends to the screen for [watcher] while a call shares it; null when nobody does any more. */
  fun watch(watcher: Watcher?)
  /**
   * Carries out [request] once, or returns why it did not. [allowed] is the call's own say: it is asked together
   * with the phone's rules before anything is read, after every wait, and right before the step lands.
   */
  suspend fun perform(request: LiveScreenRequest, allowed: () -> Boolean): String?
  /** Takes every mark off the screen at once. */
  fun clearMarks()

  interface Watcher {
    /** Another window or page is in front. Marks belong to the old one; every step checks itself what it still fits. */
    fun switched()
    /** The picture scrolled or turned: places in it are no longer where the model saw them. */
    fun moved()
    /** The user touched the screen. */
    fun takenOver()
    /** [blocked] or [available] may answer differently now. */
    fun changed()
  }
}

/**
 * The steps of one Live call, one after another. Nothing is done twice: a step that did not work only says so, and
 * the model looks again. [reply] gets the call id and why it failed, or null when it was done; every step is
 * answered once.
 */
internal class LiveScreenActions(
  private val scope: CoroutineScope,
  private val port: LiveScreenPort,
  private val permitted: () -> Boolean,
  private val reply: (callId: String, problem: String?) -> Unit,
) {
  private class Permit { @Volatile var valid = true }

  private val waiting = ArrayDeque<LiveScreenRequest>()
  private var running: LiveScreenRequest? = null
  private var job: Job? = null
  private var permit = Permit()

  fun offer(request: LiveScreenRequest) {
    if (!permitted()) return reply(request.callId, NOT_SHARED)
    if (waiting.size >= MAX_WAITING) return reply(request.callId, "too many steps are waiting")
    waiting.addLast(request)
    if (job?.isActive != true) job = scope.launch { work() }
  }

  private suspend fun work() {
    while (true) {
      val next = waiting.removeFirstOrNull() ?: return
      val own = permit
      running = next
      val problem = if (!permitted()) NOT_SHARED else try {
        port.perform(next) { own.valid && permitted() }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        android.util.Log.i("LiveTalk", "screen step failed: ${failure.javaClass.simpleName}")
        "the phone could not do it"
      }
      if (running !== next) return
      running = null
      reply(next.callId, problem)
    }
  }

  /** The provider gave up on [callId]: it does not happen any more, and nobody is told. */
  fun cancel(callId: String) {
    waiting.removeAll { it.callId == callId }
    if (running?.callId != callId) return
    stopRunning()
    if (waiting.isNotEmpty()) job = scope.launch { work() }
  }

  fun switched() = port.clearMarks()

  /** The step under way checks itself whether it still fits; the ones behind it and the marks do not survive this. */
  fun moved() = drop(SCREEN_CHANGED)

  /** The screen is withdrawn or the user took over: nothing begun before this moment lands after it. */
  fun revoke(reason: String = NOT_SHARED) {
    val stopped = stopRunning()
    drop(reason)
    stopped?.let { reply(it.callId, reason) }
  }

  private fun stopRunning(): LiveScreenRequest? {
    permit.valid = false
    permit = Permit()
    val stopped = running
    running = null
    job?.cancel()
    job = null
    return stopped
  }

  private fun drop(reason: String) {
    val dropped = waiting.toList()
    waiting.clear()
    port.clearMarks()
    dropped.forEach { reply(it.callId, reason) }
  }

  companion object {
    const val NOT_SHARED = "the screen is not shared right now"
    const val SCREEN_CHANGED = "the screen changed, look at it again first"
    const val TAKEN_OVER = "the user is using the screen themselves"
    private const val MAX_WAITING = 16
  }
}
