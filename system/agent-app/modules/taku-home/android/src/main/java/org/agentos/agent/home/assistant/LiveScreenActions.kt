package org.agentos.agent.home.assistant

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * One step a Live model takes on the screen (Taku Audio's `ScreenAction`). [seenAt] is when the newest picture the
 * model can have gone by was taken, 0 when nobody can say: such a step is refused. From [deadline] on Taku Audio has
 * told the model that nothing came of it, so nothing may. Both are elapsed realtime.
 */
internal class LiveScreenRequest(val callId: String, val action: String, val args: JSONObject, val seenAt: Long, val deadline: Long)

/** The phone's screen for a Live call. It alone decides whether a step is allowed, right before it lands. */
internal interface LiveScreenPort {
  /** The user turned the screen service on, so a call can be told that it may operate the phone. */
  val available: Boolean
  /** Why nothing may be read or done on the screen right now, whoever asks; null when it may. Cheap: no app is asked. */
  fun blocked(): String?
  /** Attends to the screen for [watcher] while a call shares it; null when nobody does any more. */
  fun watch(watcher: Watcher?)
  /** What a step that arrives now is meant for. */
  fun aim(): LiveScreenAim
  /**
   * Whether [request], meant for [aim] and still waiting, outlives the window or page that has just come in front:
   * only what is typed into the field that the model's own tap opened there.
   */
  fun follows(request: LiveScreenRequest, aim: LiveScreenAim): Boolean
  /**
   * Carries out [request], meant for [aim], once, or returns why it did not. [barred] is the call's own reason
   * against it: it is asked together with the phone's rules before anything is read, after every wait, and right
   * before the step lands.
   */
  suspend fun perform(request: LiveScreenRequest, aim: LiveScreenAim, barred: () -> String?): String?
  /** Takes every mark off the screen at once. */
  fun clearMarks()

  interface Watcher {
    /** Another window or page is in front. Marks and waiting steps belong to the old one. */
    fun switched()
    /** The picture scrolled or turned: places in it are no longer where the model saw them. */
    fun moved()
    /** The user touched the screen. */
    fun takenOver()
    /** The user switched assistant screenshots, and with them the permission of this call, whichever way they are now. */
    fun screenshotsSwitched()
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
  /** [aim] and [grant] are bound when the step arrives. [valid] ends for good once this very step is taken back. */
  private class Step(val request: LiveScreenRequest, val aim: LiveScreenAim, val grant: Long) { @Volatile var valid = true }

  /** Numbers the permissions to operate the screen. A withdrawn one never comes back: what is permitted later is another. */
  private var grant = 0L
  private val waiting = ArrayDeque<Step>()
  private var running: Step? = null
  private var job: Job? = null

  fun offer(request: LiveScreenRequest) {
    val step = Step(request, port.aim(), grant)
    barred(step)?.let { return reply(request.callId, it) }
    if (waiting.size >= MAX_WAITING) return reply(request.callId, "too many steps are waiting")
    waiting.addLast(step)
    if (job?.isActive != true) job = scope.launch { work() }
  }

  /** The call's own reason against [step] at this moment. */
  private fun barred(step: Step): String? {
    if (!permitted()) grant++
    return when {
      !step.valid || step.grant != grant -> NOT_SHARED
      SystemClock.elapsedRealtime() >= step.request.deadline -> EXPIRED
      else -> null
    }
  }

  private suspend fun work() {
    while (true) {
      val next = waiting.removeFirstOrNull() ?: return
      running = next
      val problem = barred(next) ?: try {
        port.perform(next.request, next.aim) { barred(next) }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        android.util.Log.i("LiveTalk", "screen step failed: ${failure.javaClass.simpleName}")
        "the phone could not do it"
      }
      if (running !== next) return
      running = null
      reply(next.request.callId, problem)
    }
  }

  /** The provider or Taku Audio gave up on [callId]: it does not happen any more, and nobody is told. */
  fun cancel(callId: String) {
    waiting.removeAll { it.request.callId == callId }
    if (running?.request?.callId != callId) return
    stopRunning()
    if (waiting.isNotEmpty()) job = scope.launch { work() }
  }

  /** The step under way checks itself whether it still fits, as it may be the tap that did this; see [LiveScreenPort.follows] for the rest. */
  fun switched() = drop(SCREEN_CHANGED) { !port.follows(it.request, it.aim) }

  /** Places in the picture are no longer where they were, for every step but the one under way. */
  fun moved() = drop(SCREEN_CHANGED)

  /** The screen is withdrawn or the user took over: nothing begun before this moment lands after it. */
  fun revoke(reason: String = NOT_SHARED) {
    grant++
    val stopped = stopRunning()
    drop(reason)
    stopped?.let { reply(it.request.callId, reason) }
  }

  private fun stopRunning(): Step? {
    val stopped = running?.also { it.valid = false }
    running = null
    job?.cancel()
    job = null
    return stopped
  }

  private fun drop(reason: String, which: (Step) -> Boolean = { true }) {
    val dropped = waiting.filter(which).onEach { it.valid = false }
    waiting.removeAll(dropped)
    port.clearMarks()
    dropped.forEach { reply(it.request.callId, reason) }
  }

  companion object {
    const val NOT_SHARED = "the screen is not shared right now"
    const val SCREEN_CHANGED = "the screen changed, look at it again first"
    const val TAKEN_OVER = "the user is using the screen themselves"
    const val EXPIRED = "this came too late"
    private const val MAX_WAITING = 16
  }
}
