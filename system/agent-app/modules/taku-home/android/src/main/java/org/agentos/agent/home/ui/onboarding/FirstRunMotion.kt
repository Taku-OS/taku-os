package org.agentos.agent.home.ui.onboarding

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.feed.FeedWelcome

internal val SetupEase = CubicBezierEasing(.2f, .78f, .15f, 1f)
private val LocalMotionEnabled = compositionLocalOf { ValueAnimator.areAnimatorsEnabled() }

/** Observe once for the whole tree, including transitions that are already running. */
@Composable
internal fun FirstRunMotion(content: @Composable () -> Unit) {
  val resolver = LocalContext.current.contentResolver
  fun enabled() = ValueAnimator.areAnimatorsEnabled() &&
    Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
  var active by remember(resolver) { mutableStateOf(enabled()) }
  DisposableEffect(resolver) {
    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
      override fun onChange(selfChange: Boolean, uri: Uri?) { active = enabled() }
    }
    resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
    active = enabled()
    onDispose { resolver.unregisterContentObserver(observer) }
  }
  // The setting observer can run before Android applies a new process duration scale.
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    DisposableEffect(resolver) {
      val listener = ValueAnimator.DurationScaleChangeListener { active = enabled() }
      ValueAnimator.registerDurationScaleChangeListener(listener)
      onDispose { ValueAnimator.unregisterDurationScaleChangeListener(listener) }
    }
  }
  CompositionLocalProvider(LocalMotionEnabled provides active, content = content)
}

@Composable
internal fun motionEnabled(): Boolean = LocalMotionEnabled.current && ValueAnimator.areAnimatorsEnabled()

/** Each key owns its coroutine. Enabling animations later must not replay a settled entrance. */
@Composable
internal fun entrance(durationMs: Int, key: Any = Unit, easing: Easing = SetupEase): State<Float> {
  val enabled = motionEnabled()
  val progress = remember(key) { Animatable(if (enabled) 0f else 1f) }
  LaunchedEffect(progress, enabled) {
    if (!enabled) progress.snapTo(1f)
    else if (progress.value < 1f) progress.animateTo(1f, tween(durationMs, easing = easing))
  }
  return if (enabled) progress.asState() else rememberUpdatedState(1f)
}

@Composable
internal fun ConnectionNotice(label: String, modifier: Modifier = Modifier) {
  val progress by entrance(400, label)
  Box(
    modifier.fillMaxWidth().graphicsLayer {
      alpha = progress
      scaleX = .91f + .09f * progress
      scaleY = scaleX
    }.background(TakuTheme.colors.islandChip, CircleShape)
      .semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 16.dp, vertical = 8.dp),
    contentAlignment = Alignment.Center,
  ) {
    BasicText(label, style = TakuTheme.type.bodyLgMedium.copy(color = TakuTheme.colors.islandText))
  }
}

@Composable
internal fun EmptyHome(modifier: Modifier, intro: Boolean, animateStar: Boolean = true) {
  val colors = TakuTheme.colors
  val type = TakuTheme.type
  val lift = if (intro) entrance(740) else null
  Column(
    modifier.fillMaxWidth().graphicsLayer {
      alpha = lift?.value ?: 1f
      translationY = 78.dp.toPx() * (1f - alpha)
    }.padding(horizontal = 16.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    DotStar(animateStar)
    BasicText(FeedWelcome.title, style = type.headingXl.copy(color = colors.textPrimary, textAlign = TextAlign.Center),
      modifier = Modifier.padding(top = 24.dp))
    BasicText(FeedWelcome.message,
      style = type.bodyLg.copy(color = colors.textTertiary, textAlign = TextAlign.Center),
      modifier = Modifier.padding(top = 16.dp))
  }
}

@Composable
private fun DotStar(animate: Boolean) {
  val elapsed = if (animate) entrance(StarGrid.duration, easing = LinearEasing) else null
  val ink = TakuTheme.colors.icon
  Canvas(Modifier.size(64.dp)) {
    val t = (elapsed?.value ?: 1f) * StarGrid.duration
    val unit = size.minDimension / 64f
    for (point in StarGrid.points) {
      val p = SetupEase.transform(point.fraction(t))
      drawCircle(ink, 2f * unit * (.2f + .8f * p), Offset(point.x * unit, point.y * unit), alpha = p)
    }
  }
}
