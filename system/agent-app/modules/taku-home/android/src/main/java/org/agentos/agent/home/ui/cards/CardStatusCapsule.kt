package org.agentos.agent.home.ui.cards

import android.animation.ValueAnimator
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.design.TakuElevation
import org.agentos.agent.home.design.TakuMotion
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSize
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.feed.LiveStatus
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** What the capsule shows: a card's status, or a refusal on its own. */
private data class CapsuleContent(val line: CardStatusLine?, val notice: String?)

/**
 * The state of the card in view, in words, at the top of the screen and not in the card: "Writing · title",
 * "Draft · title", "Finalising · title", "Finalised" for two seconds, or why finalising came to nothing. It is drawn
 * by Home in the island's language (the system island belongs to SystemUI and is fed by notifications); it sits
 * just below the status bar so it never covers the real one. A tap opens the draft's own actions, the same ones
 * the card menu has.
 */
@Composable
internal fun BoxScope.CardStatusCapsule(shaping: CardShaping, line: CardStatusLine?, live: LiveStatus?, top: Dp) {
  val words = rememberCardWords()
  val colors = TakuTheme.colors
  val type = TakuTheme.type
  val notice = shaping.notice
  val content = if (line == null && notice == null) null else CapsuleContent(line, notice)
  // What it last said stays while it leaves.
  val shown = remember { arrayOfNulls<CapsuleContent>(1) }
  if (content != null) shown[0] = content
  val actions = if (line == null) emptyList() else CardMenus.capsule(live, shaping.canUndo(line.cardId))
  val open = shaping.expanded && line != null && notice == null
  LaunchedEffect(line?.cardId, line == null) { if (line == null) shaping.expanded = false }

  if (open) {
    BackHandler { shaping.expanded = false }
    Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null) { shaping.expanded = false })
  }
  AnimatedVisibility(
    visible = content != null,
    enter = fadeIn(TakuMotion.appear()) + scaleIn(TakuMotion.appear(), initialScale = 0.8f) + slideInVertically(TakuMotion.appear()) { -it },
    exit = fadeOut(TakuMotion.scrim()) + scaleOut(TakuMotion.scrim(), targetScale = 0.8f),
    modifier = Modifier.align(Alignment.TopCenter).padding(top = top, start = TakuSpacing.gutter, end = TakuSpacing.gutter),
  ) {
    val current = shown[0] ?: return@AnimatedVisibility
    val shape = RoundedCornerShape(TakuRadius.card)
    val said = current.line
    val tappable = said != null && current.notice == null && (said.phase == CardPhase.Consent || actions.isNotEmpty() || said.phase == CardPhase.Failed || said.phase == CardPhase.NotOpened || said.busy)
    Column(
      Modifier
        .shadow(TakuElevation.menu, shape, ambientColor = colors.shadowMenu, spotColor = colors.shadowMenu)
        .clip(shape)
        .background(if (open) colors.islandSurface else colors.islandSolid)
        .animateContentSize(TakuMotion.morph())
        .then(if (open) Modifier.fillMaxWidth() else Modifier)
        .clickable(remember { MutableInteractionSource() }, indication = null, enabled = tappable) {
          if (said?.phase == CardPhase.Consent) shaping.manageSources(said.cardId)
          else shaping.expanded = !shaping.expanded
        }
        .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
        modifier = Modifier.height(TakuSize.controlCompact).padding(start = TakuSpacing.sm, end = TakuSpacing.md),
      ) {
        val refusal = current.notice
        if (refusal != null || said == null) {
          BasicText(refusal.orEmpty(), style = type.bodySm.copy(color = colors.islandText), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = TakuSpacing.xs))
        } else {
          CapsuleGlyph(busy = said.busy, ink = if (said.phase == CardPhase.Finalised) colors.accentPositive else colors.islandInk)
          AnimatedContent(
            targetState = words.phase(said),
            transitionSpec = {
              (fadeIn(tween(180)) + slideInVertically(TakuMotion.settle()) { it / 2 }) togetherWith
                (fadeOut(tween(120)) + slideOutVertically(TakuMotion.settle()) { -it / 2 }) using SizeTransform(clip = false)
            },
            label = "card phase",
          ) { phase -> BasicText(phase, style = type.bodySmMedium.copy(color = colors.islandTextStrong), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 240.dp)) }
          val detail = if (said.phase == CardPhase.Failed || said.phase == CardPhase.NotOpened) said.reason.orEmpty() else said.title
          val seconds = said.since?.takeIf { said.busy }?.let { rememberSeconds(it) }
          if (seconds != null) BasicText("· ${words.elapsed(seconds)}", style = type.bodySm.copy(color = colors.islandTextMuted), maxLines = 1)
          else if (said.phase != CardPhase.Finalised && said.note == null && detail.isNotBlank()) {
            BasicText("· $detail", style = type.bodySm.copy(color = colors.islandTextMuted), maxLines = 1, overflow = TextOverflow.Ellipsis,
              modifier = Modifier.widthIn(max = 160.dp))
          }
        }
      }
      if (open && said != null) {
        Column(verticalArrangement = Arrangement.spacedBy(TakuSpacing.md), modifier = Modifier.padding(start = TakuSpacing.md, end = TakuSpacing.md, bottom = TakuSpacing.md)) {
          val hint = words.hint(said)
          if (hint.isNotBlank()) BasicText(hint, style = type.bodySm.copy(color = colors.islandTextMuted))
          if (actions.isNotEmpty()) Row(horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm), modifier = Modifier.fillMaxWidth()) {
            for (action in actions) {
              val primary = action == CardAction.Finalise || action == CardAction.Retry
              CapsuleButton(words.action(action), if (primary) colors.islandAction else colors.islandChip, if (primary) colors.islandActionText else colors.islandChipText, Modifier.weight(1f)) {
                when (action) {
                  CardAction.Undo -> shaping.undo(said.cardId)
                  CardAction.Discard -> shaping.discard(said.cardId)
                  CardAction.Finalise -> shaping.finalize(said.cardId)
                  CardAction.Retry -> shaping.retry(said.cardId)
                  else -> Unit
                }
              }
            }
          }
        }
      }
    }
  }
}

/** The seconds since [since], once they are worth saying. */
@Composable
private fun rememberSeconds(since: Long): Long? {
  var now by remember(since) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
  LaunchedEffect(since) { while (true) { delay(1000 - (SystemClock.elapsedRealtime() - since) % 1000); now = SystemClock.elapsedRealtime() } }
  return ((now - since) / 1000).takeIf { now - since >= CardStatus.PATIENCE_MS }
}

@Composable
private fun CapsuleButton(label: String, fill: Color, ink: Color, modifier: Modifier, onClick: () -> Unit) {
  Box(
    contentAlignment = Alignment.Center,
    modifier = modifier.heightIn(min = TakuSize.control).clip(CircleShape).background(fill).clickable(onClick = onClick)
      .semantics { role = Role.Button }.padding(horizontal = TakuSpacing.sm),
  ) { BasicText(label, style = TakuTheme.type.bodyLg.copy(color = ink), maxLines = 1) }
}

/** The island's 3×3 dot glyph: at rest, or its columns breathing one after another while the AI is at work. */
@Composable
private fun CapsuleGlyph(busy: Boolean, ink: Color) {
  val phase = if (busy && ValueAnimator.areAnimatorsEnabled()) rememberInfiniteTransition(label = "capsule glyph")
    .animateFloat(0f, 1f, infiniteRepeatable(tween(1000, easing = LinearEasing), RepeatMode.Restart), label = "capsule dots") else null
  Canvas(Modifier.size(TakuSize.iconSm)) {
    val pitch = size.width / 3f
    for (index in 0 until 9) {
      val column = index % 3
      val alpha = phase?.let { 0.25f + 0.75f * abs(sin(PI.toFloat() * (it.value - column * 0.15f))) } ?: 0.9f
      drawCircle(ink, radius = pitch * 0.3f, center = Offset(pitch * (column + 0.5f), pitch * (index / 3 + 0.5f)), alpha = alpha)
    }
  }
}
