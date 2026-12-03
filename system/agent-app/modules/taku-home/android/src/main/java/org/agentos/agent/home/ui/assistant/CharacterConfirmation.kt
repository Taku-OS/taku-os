package org.agentos.agent.home.ui.assistant

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.CharacterTryOnPhase
import org.agentos.agent.home.assistant.CharacterTryOnState
import org.agentos.agent.home.design.TakuTheme

/** Compact confirmation over the current video, using the existing island colors. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CharacterConfirmation(state: CharacterTryOnState, session: AssistantSession) {
  val colors = TakuTheme.colors
  val title = when (state.phase) {
    CharacterTryOnPhase.Checking -> "Checking character preview…"
    CharacterTryOnPhase.Confirming -> state.label?.let { "Try $it?" } ?: "Try this look?"
    CharacterTryOnPhase.Starting -> "Opening preview…"
    CharacterTryOnPhase.Failed -> state.message ?: "Character preview could not open."
  }
  val cancel = { ignoreStaleCard { session.cancelCharacter(state.requestId) } }
  BackHandler(onBack = cancel)

  Box(Modifier.fillMaxSize()) {
    Box(Modifier.fillMaxSize().pointerInput(state.requestId, session) {
      detectTapGestures { cancel() }
    })
    BoxWithConstraints(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(16.dp)) {
      Column(
        Modifier.align(Alignment.TopCenter).widthIn(max = 380.dp).fillMaxWidth().heightIn(max = maxHeight)
          .clip(RoundedCornerShape(24.dp)).background(colors.islandSolid)
          .pointerInput(Unit) { detectTapGestures {} }
          .verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        BasicText(title, style = TakuTheme.type.bodyXl.copy(color = colors.islandTextStrong))
        FlowRow(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          CharacterAction(
            if (state.phase == CharacterTryOnPhase.Failed) "Close" else "Not now",
            colors.islandChip, colors.islandChipText, cancel,
          )
          if (state.phase == CharacterTryOnPhase.Confirming) {
            CharacterAction("Try on", colors.islandAction, colors.islandActionText) {
              ignoreStaleCard { session.confirmCharacter(state.requestId) }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun CharacterAction(label: String, background: Color, ink: Color, onClick: () -> Unit) {
  Box(
    Modifier.clip(RoundedCornerShape(24.dp)).background(background)
      .clickable(role = Role.Button, onClick = onClick)
      .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp),
    contentAlignment = Alignment.Center,
  ) {
    BasicText(label, style = TakuTheme.type.bodyMdMedium.copy(color = ink))
  }
}

/** A tap can arrive before recomposition removes an expired or dismissed card. */
private inline fun ignoreStaleCard(action: () -> Unit) {
  try { action() } catch (failure: AssistantException) {
    if (failure.code != "STALE_REQUEST") throw failure
  }
}
