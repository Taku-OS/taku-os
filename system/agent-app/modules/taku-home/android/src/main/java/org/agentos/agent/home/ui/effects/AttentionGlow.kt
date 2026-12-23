package org.agentos.agent.home.ui.effects

import android.animation.ValueAnimator
import android.graphics.Paint
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import org.agentos.agent.home.feed.LiveStatus

/** How much of the AI's attention is on one thing: none, resting on it, or at work on it. */
enum class Attention {
  None, Calm, Working;

  companion object {
    /**
     * A card being written or finalised, or one the user is pointing into, has the light whatever else is on
     * screen. A draft has it, calmly, only while it is the card in [focused]: the light is where the attention is.
     * A formal card has none: when a draft sets, the light leaves it.
     */
    fun on(live: LiveStatus?, focused: Boolean): Attention = when {
      live == null -> None
      live.writing || live.finalizing || live.opening || live.selection != null -> Working
      live.draft && focused -> Calm
      else -> None
    }
  }
}

/**
 * The aurora around one thing: [ScreenEdgeGlow], the renderer of the screen edge, with [AttentionGlowSpec]. It fades
 * in and out with the designer's envelope and flows faster while the AI is at work.
 */
@Stable
internal class AttentionGlow {
  private val clock = WorkingGlowClock().apply { speed = AttentionGlowSpec.CALM_SPEED }
  /** Compiled when the light first shows: most cards never have it. */
  private val glow by lazy { ScreenEdgeGlow() }
  private val paint = Paint()
  private var intensity = AttentionGlowSpec.CALM_INTENSITY
  private var speedTo = AttentionGlowSpec.CALM_SPEED
  private var intensityTo = AttentionGlowSpec.CALM_INTENSITY
  /** Read while drawing, so every frame of the clock redraws. */
  private var frame by mutableLongStateOf(0L)

  suspend fun follow(attention: Attention) {
    clock.working = attention != Attention.None
    // Leaving keeps the pace it had while it fades.
    if (attention != Attention.None) {
      val working = attention == Attention.Working
      speedTo = if (working) AttentionGlowSpec.WORKING_SPEED else AttentionGlowSpec.CALM_SPEED
      intensityTo = if (working) AttentionGlowSpec.WORKING_INTENSITY else AttentionGlowSpec.CALM_INTENSITY
    }
    var previous = 0L
    while (clock.visible) {
      // Reduced motion keeps the still light: once it is fully there, nothing is left to redraw.
      if (!ValueAnimator.areAnimatorsEnabled() && clock.working && clock.progress >= 1f) {
        intensity = intensityTo
        frame++
        return
      }
      withFrameNanos { now ->
        val dt = if (previous == 0L) 0f else ((now - previous) / 1_000_000f).coerceIn(0f, 64f)
        previous = now
        val ease = (dt / EASE_MS).coerceAtMost(1f)
        clock.speed += (speedTo - clock.speed) * ease
        intensity += (intensityTo - intensity) * ease
        clock.advance(dt)
        frame = now
      }
    }
  }

  /** The light around [target], whose corners have [radius], both in this scope's pixels. */
  fun draw(scope: DrawScope, target: Rect, radius: Float) = with(scope) {
    frame
    val level = clock.level
    if (level <= .0005f || target.width <= 0f || target.height <= 0f) return@with
    val scale = AttentionGlowSpec.scale(minOf(target.width, target.height) / density)
    val reach = AttentionGlowSpec.haloDp(scale) * density
    val width = target.width + 2 * reach
    val height = target.height + 2 * reach
    val corner = radius + reach
    glow.update(width, height, floatArrayOf(corner, corner, corner, corner), density, clock.timeSeconds, level,
      still = !ValueAnimator.areAnimatorsEnabled(), scale = scale, halo = AttentionGlowSpec.HALO, intensity = intensity)
    paint.shader = glow.shader
    drawIntoCanvas { canvas ->
      val native = canvas.nativeCanvas
      val save = native.save()
      native.translate(target.left - reach, target.top - reach)
      native.drawRect(0f, 0f, width, height, paint)
      native.restoreToCount(save)
    }
  }

  private companion object {
    /** Time to ease from the calm pace and strength to the working ones, and back. */
    const val EASE_MS = 360f
  }
}

/** The light for [attention], or null where the renderer's shader language is not available. */
@Composable
internal fun rememberAttentionGlow(attention: Attention): AttentionGlow? {
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
  val glow = remember { AttentionGlow() }
  LaunchedEffect(glow, attention) { glow.follow(attention) }
  return glow
}

/**
 * Draws the aurora over this element, around its own bounds with corners of [radius] (pixels, from its size). Put it
 * before any clip: the light reaches outside the element.
 */
@Composable
internal fun Modifier.attentionGlow(attention: Attention, radius: (Size) -> Float): Modifier {
  val glow = rememberAttentionGlow(attention) ?: return this
  return drawWithContent {
    drawContent()
    glow.draw(this, Rect(0f, 0f, size.width, size.height), radius(size))
  }
}
