// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.island

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.widget.ProgressBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.AssistantSession

/**
 * Private target for the island's session-bound PendingIntent. Never start another call on retry. A
 * newer call's tap can arrive through [onNewIntent] while an earlier attempt or its Retry prompt is
 * still on screen: it replaces both and opens the newly named session ([LiveOpenFlow]).
 */
class LiveOpenActivity : Activity() {
  private val scope = MainScope()
  private val flow = LiveOpenFlow()
  private var job: Job? = null
  private var retry: AlertDialog? = null

  override fun onCreate(state: Bundle?) {
    super.onCreate(state)
    val attempt = flow.tap(intent.getStringExtra(LiveIslandCard.EXTRA_SESSION)) ?: run { finish(); return }
    setContentView(ProgressBar(this), android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER))
    open(attempt)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    flow.tap(intent.getStringExtra(LiveIslandCard.EXTRA_SESSION))?.let(::open)
  }

  private fun open(attempt: LiveOpenFlow.Attempt) {
    // The previous attempt and its prompt belong to an earlier tap; only the newest may act.
    job?.cancel()
    retry?.dismiss()
    retry = null
    job = scope.launch(Dispatchers.Main.immediate) {
      val failure = try {
        AssistantSession.get(this@LiveOpenActivity).openLiveConversation(attempt.sessionId)
        null
      } catch (e: CancellationException) {
        throw e
      } catch (e: AssistantException) {
        e.code
      }
      when (flow.finished(attempt, failure)) {
        LiveOpenFlow.Outcome.CLOSE -> finish()
        LiveOpenFlow.Outcome.PROMPT -> prompt()
        LiveOpenFlow.Outcome.STALE -> Unit
      }
    }
  }

  private fun prompt() {
    retry = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
      .setMessage(R.string.live_island_open_failed)
      .setPositiveButton(R.string.live_island_retry) { _, _ -> flow.retry()?.let(::open) }
      .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
      .setOnCancelListener { finish() }
      .show()
  }

  override fun onStop() {
    job?.cancel()
    flow.stop()
    if (!isChangingConfigurations) finish()
    super.onStop()
  }

  override fun onDestroy() {
    scope.cancel()
    retry?.dismiss()
    super.onDestroy()
  }
}
