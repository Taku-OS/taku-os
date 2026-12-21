package org.agentos.agent.home.ui.cards

import android.animation.ValueAnimator
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp
import org.agentos.agent.home.design.TakuElevation
import org.agentos.agent.home.design.TakuMotion
import org.agentos.agent.home.feed.CardSelection
import org.agentos.agent.home.feed.LiveStatus

/**
 * How a card's frame says draft or formal, as animated amounts read while drawing. A draft is glass held slightly
 * off the page; when it becomes formal it sets: the solid card surface, full size again with one small overshoot.
 */
@Stable
internal class CardMaterial(
  /** 0 the formal card surface … 1 draft glass. */
  private val glassState: State<Float>,
  private val scaleState: State<Float>,
  /** 0 … 1: the body gives way while it is being rewritten. */
  private val writingState: State<Float>,
  private val pulse: State<Float>?,
  /** 0 the light is around the card … 1 around the element the user pointed at. */
  private val pointState: State<Float>,
  /** The element pointed at, kept while the light returns to the card. */
  val pointed: CardSelection?,
) {
  val glass get() = glassState.value
  val scale get() = scaleState.value
  val point get() = pointState.value
  /** The body's opacity: full, or breathing while a rewrite is on its way. */
  val body get() = 1f - (1f - (pulse?.value ?: STILL_BODY)) * writingState.value

  companion object {
    /** A draft is held at this size. */
    const val DRAFT_SCALE = 0.975f
    const val PULSE_LOW = 0.45f
    /** With reduced motion the body does not breathe; it stays this far back while written. */
    const val STILL_BODY = 0.7f
    const val PULSE_MS = 600
  }
}

@Composable
internal fun rememberCardMaterial(live: LiveStatus?): CardMaterial {
  val motion = ValueAnimator.areAnimatorsEnabled()
  val draft = live?.draft == true
  val writing = live?.writing == true
  val glass = animateFloatAsState(if (draft) 1f else 0f, if (motion) TakuMotion.material() else snap(), label = "card material")
  val scale = animateFloatAsState(if (draft) CardMaterial.DRAFT_SCALE else 1f,
    if (!motion) snap() else if (draft) TakuMotion.settle() else TakuMotion.set(), label = "card scale")
  val written = animateFloatAsState(if (writing) 1f else 0f, if (motion) tween(300) else snap(), label = "card writing")
  // Keeps breathing until it has faded back, so the body never jumps.
  val pulse = if (motion && (writing || written.value > 0f)) rememberInfiniteTransition(label = "card writing").animateFloat(
    1f, CardMaterial.PULSE_LOW, infiniteRepeatable(tween(CardMaterial.PULSE_MS, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "card pulse")
  else null
  // Not state: it only has to outlast the selection while the light travels back.
  val pointed = remember { arrayOfNulls<CardSelection>(1) }
  live?.selection?.let { pointed[0] = it }
  val point = animateFloatAsState(if (live?.selection != null) 1f else 0f, if (motion) TakuMotion.morph() else snap(), label = "card point")
  return CardMaterial(glass, scale, written, pulse, point, pointed[0])
}

/** Where the aurora sits: the whole card ([frame], with [corner]) moving to the element pointed at inside its body. */
internal fun CardMaterial.attentionTarget(frame: Rect, corner: Float, padding: Float, density: Float, elementCorner: Float): Pair<Rect, Float> {
  val element = pointed
  val t = point.coerceIn(0f, 1f)
  if (element == null || t <= 0f) return frame to corner
  val to = Rect(
    padding + element.x * density, padding + element.y * density,
    padding + (element.x + element.width) * density, padding + (element.y + element.height) * density,
  )
  fun mix(a: Float, b: Float) = a + (b - a) * t
  return Rect(mix(frame.left, to.left), mix(frame.top, to.top), mix(frame.right, to.right), mix(frame.bottom, to.bottom)) to
    mix(corner, minOf(elementCorner, to.height / 2f, to.width / 2f))
}

/**
 * The shadow of a card held off the page, outside its outline only: glass is translucent, so a shadow under it
 * would show through. [amount] 0 … 1.
 */
internal fun DrawScope.drawLift(corner: Float, color: Color, amount: Float, paint: android.graphics.Paint, blur: Dp = TakuElevation.lifted, drop: Dp = TakuElevation.badge) {
  if (amount <= 0f) return
  val outline = Path().apply { addRoundRect(RoundRect(0f, 0f, size.width, size.height, CornerRadius(corner))) }
  clipPath(outline, ClipOp.Difference) {
    drawIntoCanvas { canvas ->
      // An opaque caster takes the shadow's own alpha; the caster itself is clipped away.
      paint.color = color.copy(alpha = 1f).toArgb()
      paint.setShadowLayer(blur.toPx(), 0f, drop.toPx(), color.copy(alpha = color.alpha * amount).toArgb())
      canvas.nativeCanvas.drawRoundRect(0f, 0f, size.width, size.height, corner, corner, paint)
    }
  }
}
