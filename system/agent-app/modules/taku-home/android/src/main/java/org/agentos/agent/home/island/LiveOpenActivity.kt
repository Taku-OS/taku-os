// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.island

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.widget.ProgressBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.AssistantSession

/** Private target for the island's session-bound PendingIntent. Never start another call on retry. */
class LiveOpenActivity : Activity() {
  private val scope = MainScope()
  private var retry: AlertDialog? = null

  override fun onCreate(state: Bundle?) {
    super.onCreate(state)
    val id = intent.getStringExtra(LiveIslandCard.EXTRA_SESSION)
    if (id.isNullOrBlank()) { finish(); return }
    setContentView(ProgressBar(this), android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER))
    open(id)
  }

  private fun open(id: String) {
    scope.launch(Dispatchers.Main.immediate) {
      try {
        AssistantSession.get(this@LiveOpenActivity).openLiveConversation(id)
        finish()
      } catch (e: CancellationException) {
        throw e
      } catch (e: AssistantException) {
        if (e.code != "THREAD_UNAVAILABLE") { finish(); return@launch }
        retry = AlertDialog.Builder(this@LiveOpenActivity, android.R.style.Theme_Material_Dialog_Alert)
          .setMessage(R.string.live_island_open_failed)
          .setPositiveButton(R.string.live_island_retry) { _, _ -> open(id) }
          .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
          .setOnCancelListener { finish() }
          .show()
      }
    }
  }

  override fun onStop() {
    scope.cancel()
    if (!isChangingConfigurations) finish()
    super.onStop()
  }

  override fun onDestroy() {
    scope.cancel()
    retry?.dismiss()
    super.onDestroy()
  }
}
