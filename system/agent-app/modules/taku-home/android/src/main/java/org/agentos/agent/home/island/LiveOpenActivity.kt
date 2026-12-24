// SPDX-License-Identifier: Apache-2.0
package org.agentos.agent.home.island

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.widget.ProgressBar
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.design.ButtonStyle
import org.agentos.agent.home.design.TakuButton
import org.agentos.agent.home.design.TakuDialog
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.design.rememberAppear

/**
 * Private target for the island's session-bound PendingIntent. Never start another call on retry. A
 * newer call's tap can arrive through [onNewIntent] while an earlier attempt or its Retry prompt is
 * still on screen: it replaces both and opens the newly named session ([LiveOpenFlow]).
 */
class LiveOpenActivity : AppCompatActivity() {
  private val scope = MainScope()
  private val flow = LiveOpenFlow()
  private var job: Job? = null
  private var showPrompt by mutableStateOf(false)

  override fun onCreate(state: Bundle?) {
    super.onCreate(state)
    val attempt = flow.tap(intent.getStringExtra(LiveIslandCard.EXTRA_SESSION)) ?: run { finish(); return }
    setContent {
      TakuTheme(dark = isSystemInDarkTheme()) {
        LiveOpenScreen(
          showPrompt = showPrompt,
          onCancel = ::finish,
          onRetry = ::retryAttempt,
        )
      }
    }
    open(attempt)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    flow.tap(intent.getStringExtra(LiveIslandCard.EXTRA_SESSION))?.let(::open)
  }

  private fun retryAttempt() {
    showPrompt = false
    flow.retry()?.let(::open)
  }

  private fun open(attempt: LiveOpenFlow.Attempt) {
    // The previous attempt and its prompt belong to an earlier tap; only the newest may act.
    job?.cancel()
    showPrompt = false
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
        LiveOpenFlow.Outcome.PROMPT -> showPrompt = true
        LiveOpenFlow.Outcome.STALE -> Unit
      }
    }
  }

  override fun onStop() {
    job?.cancel()
    flow.stop()
    if (!isChangingConfigurations) finish()
    super.onStop()
  }

  override fun onDestroy() {
    scope.cancel()
    super.onDestroy()
  }
}

@Composable
private fun LiveOpenScreen(
  showPrompt: Boolean,
  onCancel: () -> Unit,
  onRetry: () -> Unit,
) {
  val c = TakuTheme.colors
  if (!showPrompt) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
      val tint = c.icon.toArgb()
      Box(
        modifier = Modifier
          .clip(RoundedCornerShape(TakuRadius.card))
          .background(c.surfaceCard)
          .padding(TakuSpacing.lg),
        contentAlignment = Alignment.Center,
      ) {
        AndroidView(
          factory = { context -> ProgressBar(context) },
          update = { bar -> bar.indeterminateTintList = ColorStateList.valueOf(tint) },
          modifier = Modifier.size(28.dp),
        )
      }
    }
    return
  }

  val appear = rememberAppear(true)
  TakuDialog(onDismiss = onCancel, appear = appear) {
    BasicText(
      text = stringResource(R.string.live_island_open_failed),
      style = TakuTheme.type.bodyLg.copy(color = c.textPrimary, textAlign = TextAlign.Center),
      modifier = Modifier.fillMaxWidth(),
    )
    Row(
      horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
      modifier = Modifier.fillMaxWidth(),
    ) {
      TakuButton(
        label = stringResource(android.R.string.cancel),
        onClick = onCancel,
        modifier = Modifier.weight(1f),
        style = ButtonStyle.Secondary,
      )
      TakuButton(
        label = stringResource(R.string.live_island_retry),
        onClick = onRetry,
        modifier = Modifier.weight(1f),
        style = ButtonStyle.Primary,
      )
    }
  }
}
