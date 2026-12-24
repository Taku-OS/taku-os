package org.agentos.agent.home.ui.onboarding

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalDensity
import org.agentos.agent.home.design.TakuTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.onboarding.OnboardingRules
import org.agentos.agent.home.onboarding.OnboardingStep

internal val PanelInset = 8.dp

/** Sample the same recorded Feed as the bottom glass. Blur the background alone so a date or
 * card title can never show through the greeting. Pre-S devices get an opaque panel. */
@Composable
internal fun Modifier.panelBackdrop(scene: GraphicsLayer, overFeed: Boolean): Modifier {
  val tint = TakuTheme.colors.onboardingPanel
  if (!overFeed) return background(tint)
  if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) {
    return background(tint.copy(alpha = 1f))
  }
  val strip = rememberGraphicsLayer()
  val radius = with(LocalDensity.current) { 24.dp.toPx() }
  val blur = remember(radius) { BlurEffect(radius, radius) }
  return drawWithContent {
    val offset = -PanelInset.toPx()
    strip.renderEffect = blur
    strip.record { translate(offset, offset) { drawLayer(scene) } }
    drawLayer(strip)
    drawRect(tint)
    drawContent()
  }
}

private val ButtonEase = CubicBezierEasing(.25f, .1f, .25f, 1f)
private val BlinkEase = CubicBezierEasing(.42f, 0f, .58f, 1f)
private val ExpandedPanel = RoundedCornerShape(CARD_RADIUS)

/** A03 grows from a top-centred inset. CSS reduces the radius when two corners would overlap. */
internal class PanelReveal(private val remaining: Float) : Shape {
  override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
    val inset = size.width * .41f * remaining
    val bottom = size.height * (1f - .85f * remaining)
    val radius = minOf(
      with(density) { (CARD_RADIUS + 10.dp * remaining).toPx() },
      (size.width - 2 * inset) / 2, bottom / 2,
    )
    return Outline.Rounded(RoundRect(inset, 0f, size.width - inset, bottom, CornerRadius(radius)))
  }
}

/** Only the first panel gets A03. A04 replaces it immediately, including on interrupted entry. */
@Composable
internal fun Modifier.panelEntrance(page: Any, step: OnboardingStep, connecting: Boolean): Modifier {
  var mounted by remember { mutableStateOf(false) }
  // The first Feed panel follows T05 even when there was no card on screen during the wait.
  val opening = remember(page) { OnboardingRules.opensPanel(step, mounted) }
  SideEffect { mounted = true }
  val duration = when {
    connecting -> 400
    opening -> 720
    else -> 370
  }
  val progress by entrance(duration, page to connecting)
  return graphicsLayer {
    if (connecting) {
      alpha = progress
      scaleX = .91f + .09f * progress
      scaleY = scaleX
      shape = ExpandedPanel
      clip = true
      return@graphicsLayer
    }
    val remaining = 1f - progress
    transformOrigin = TransformOrigin(.5f, 0f)
    alpha = if (opening) progress else 1f - .25f * remaining
    scaleX = 1f - (if (opening) .06f else .02f) * remaining
    scaleY = scaleX
    translationY = (if (opening) 14.dp else (-7).dp).toPx() * remaining
    shape = if (opening && remaining > 0f) PanelReveal(remaining) else ExpandedPanel
    clip = true
  }
}

/** An indeterminate sweep. No time or distance on this track means a connection succeeded. */
@Composable
internal fun waitingIndicator(): Float {
  if (!motionEnabled()) return .5f
  val loop = rememberInfiniteTransition(label = "Waiting for service")
  return loop.animateFloat(
    0f, 1f,
    infiniteRepeatable(tween(1000, easing = BlinkEase), RepeatMode.Reverse),
    label = "Indeterminate connection",
  ).value
}

internal val EyeBlink = keyframes<Float> {
  durationMillis = 4000
  1f at 1800 using BlinkEase
  .07f at 1880 using BlinkEase
  1f at 2000
}

/** A05 uses one clock for both eyes. Leaving the page or enabling reduced motion drops the loop. */
@Composable
internal fun Modifier.blink(): Modifier {
  if (!motionEnabled()) return this
  val scale by rememberInfiniteTransition(label = "onboardingEyes").animateFloat(
    initialValue = 1f,
    targetValue = 1f,
    animationSpec = infiniteRepeatable(EyeBlink),
    label = "blink",
  )
  return graphicsLayer { scaleY = scale }
}

/** G02 reverses from the rendered value. Only visuals interpolate; the click gate updates now. */
@Composable
internal fun buttonProgress(enabled: Boolean): Float {
  val target = if (enabled) 1f else 0f
  if (!motionEnabled()) return target
  return animateFloatAsState(target, tween(240, easing = ButtonEase), label = "onboardingContinue").value
}
