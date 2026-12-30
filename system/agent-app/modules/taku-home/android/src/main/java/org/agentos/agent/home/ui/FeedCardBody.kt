package org.agentos.agent.home.ui

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.design.ButtonSize
import org.agentos.agent.home.design.TakuButton
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.feed.CardSpan
import org.agentos.agent.home.feed.CardSurface
import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.FeedDesign
import org.agentos.agent.home.feed.Intent
import org.agentos.agent.shared.nsh.FeedCardActions
import org.agentos.agent.shared.nsh.NshGenUiHostView
import org.agentos.agent.shared.nsh.NshSurface

/**
 * A feed card's body: its NSH project, or its summary while the project loads. The summary comes with
 * the card's actions as native buttons where it stands for the body: until the Agent has designed one,
 * when the project cannot be shown, and for a card without one. A body the Agent designed has no buttons
 * and cannot act; the card's own stand below it whatever becomes of it. The height in dp of all of it goes
 * to [onHeight], which sizes the frame around it. [height] is what it last reported, also before it
 * scrolled away or was published again, so the card keeps its place in the list. [ground] is what the
 * frame draws behind the body, opaque for a project: see [projectGround]. In a frame of a [fixed] size the body
 * fills it; otherwise the frame is as high as the body, which goes to a new height as a [shell] does. [onWidth] gets
 * how much of its width in dp the body of a control fills, whose frame closes around it, see [Capsule].
 */
@Composable
internal fun CardBody(
  card: FeedCard, height: Float?, ground: Color, onHeight: (Float) -> Unit, modifier: Modifier = Modifier,
  fixed: Boolean = card.surface == CardSurface.CONTROL || card.span == CardSpan.HALF, onWidth: (Float) -> Unit = {},
  touches: NshGenUiHostView.Touches? = null,
) {
  val project = remember(card) { card.project }
  if (project == null) return CardSummary(card, settled = true, onHeight, modifier)
  val context = LocalContext.current
  val designed = remember(card) { FeedDesign.of(card) != null }
  var buttons by remember(card.id) { mutableFloatStateOf(0f) }
  val body = height?.minus(buttons)
  NshProjectBody(
    project = project,
    surface = NshSurface.FEED,
    behind = ground,
    actions = remember(context, card.id, card.publication, designed) { if (designed) null else FeedCardActions(context, card.id, card.publication) },
    onContentHeight = { measured -> NshBodyHeight.FEED.next(body, measured)?.let { onHeight(it + buttons) } },
    modifier = if (fixed) modifier.fillMaxSize() else modifier.fillMaxWidth(),
    height = if (fixed) null else (height ?: card.initialBodyHeight()).dp,
    onContentWidth = { if (card.surface == CardSurface.CONTROL) onWidth(it.toFloat()) },
    touches = touches,
    footer = {
      if (designed) {
        val density = LocalDensity.current
        CardButtons(card, Modifier.onSizeChanged { size ->
          val next = with(density) { size.height.toDp().value }
          if (next != buttons) {
            // The body keeps its height; the frame grows by the buttons.
            onHeight((body ?: NshBodyHeight.FEED.initialDp) + next)
            buttons = next
          }
        }.padding(bodyInset(card)))
      }
    },
  ) { state -> CardSummary(card, settled = state == NshBodyState.FAILED, onHeight) }
}

/** [settled]: the summary is what this card shows, not a stand-in, so the frame takes its height. */
@Composable
private fun CardSummary(card: FeedCard, settled: Boolean, onHeight: (Float) -> Unit, modifier: Modifier = Modifier) {
  val density = LocalDensity.current
  val style = TakuTheme.type.bodyMd.copy(color = TakuTheme.colors.textSecondary)
  // A half card or a control has a fixed frame; the text ends where the frame does.
  if (!settled || card.span == CardSpan.HALF || card.surface == CardSurface.CONTROL) {
    BasicText(card.summary, style = style, overflow = TextOverflow.Ellipsis, modifier = modifier.fillMaxSize().padding(bodyInset(card)))
  } else {
    Column(
      verticalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
      modifier = modifier
        .fillMaxWidth()
        .wrapContentHeight(Alignment.Top, unbounded = true)
        .onSizeChanged { size -> if (size.height > 0) onHeight(with(density) { size.height.toDp().value }) }
        .padding(bodyInset(card)),
    ) {
      BasicText(card.summary, style = style)
      CardButtons(card)
    }
  }
}

/** The declared actions, through the same path as a body's own buttons: consent and history are the Feed's. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardButtons(card: FeedCard, modifier: Modifier = Modifier) {
  val shown = card.actions.values.filter { it.intent != Intent.None }
  if (shown.isEmpty()) return
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val actions = remember(context, card.id, card.publication) { FeedCardActions(context, card.id, card.publication) }
  var running by remember(card.id, card.publication) { mutableStateOf(false) }
  FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(TakuSpacing.xs), verticalArrangement = Arrangement.spacedBy(TakuSpacing.xs)) {
    for (action in shown) {
      TakuButton(action.label, size = ButtonSize.Medium, enabled = !running, onClick = {
        running = true
        scope.launch {
          val reply = try {
            withContext(Dispatchers.IO) { actions.run(action.id, "{}") }
          } finally {
            running = false
          }
          if (!reply.ok) Log.w("TakuHome", "${card.id}/${action.id}: ${reply.code}")
        }
      })
    }
  }
}

private fun bodyInset(card: FeedCard) = if (card.surface == CardSurface.CONTROL) TakuSpacing.xs else TakuSpacing.md

/** The body height to lay a card out with before its body has reported one. */
internal fun FeedCard.initialBodyHeight(): Float = if (project != null) NshBodyHeight.FEED.initialDp else SUMMARY_ESTIMATE_DP

private const val SUMMARY_ESTIMATE_DP = 64f
