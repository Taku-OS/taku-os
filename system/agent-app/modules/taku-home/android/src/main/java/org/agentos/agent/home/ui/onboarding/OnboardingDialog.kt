package org.agentos.agent.home.ui.onboarding

import android.os.Build
import android.view.WindowManager
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import org.agentos.agent.home.design.TakuTheme

private val ScrimEase = CubicBezierEasing(0f, 0f, .58f, 1f)

/** A separate window keeps TalkBack and keyboard focus inside while the dialog owns input. */
@Composable
internal fun OnboardingDialog(
  title: String,
  description: String,
  dismissLabel: String?,
  confirmLabel: String,
  onDismiss: () -> Unit,
  onConfirm: () -> Unit,
  onCancel: () -> Unit = onDismiss,
) {
  Dialog(onDismissRequest = onCancel, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window
    val blur = with(LocalDensity.current) { 8.dp.roundToPx() }
    DisposableEffect(window, blur) {
      // O01 owns the entire scrim. I02 removes both tracks without a window exit animation.
      window?.setDimAmount(0f)
      window?.setWindowAnimations(0)
      if (window != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        window.attributes = window.attributes.apply { blurBehindRadius = blur }
      }
      onDispose { /* Dialog owns and releases its window. */ }
    }

    val scrim by entrance(230, easing = ScrimEase)
    val pop by entrance(380)
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
      Spacer(
        Modifier.matchParentSize()
          .graphicsLayer { alpha = .48f * scrim }
          .background(TakuTheme.colors.scrim.copy(alpha = 1f))
          .pointerInput(onCancel) { detectTapGestures { onCancel() } },
      )
      Column(
        Modifier
          .padding(horizontal = 16.dp)
          .width(332.dp)
          .graphicsLayer { alpha = pop; scaleX = .91f + .09f * pop; scaleY = scaleX }
          .clip(RoundedCornerShape(40.dp))
          .background(TakuTheme.colors.surfaceCard.copy(alpha = .92f))
          .verticalScroll(rememberScrollState())
          .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        BasicText(
          title, Modifier.fillMaxWidth().semantics { heading() },
          style = TakuTheme.type.subHeadingLg.copy(
            color = TakuTheme.colors.textPrimary, textAlign = TextAlign.Center,
            fontSize = 18.sp, lineHeight = 22.sp, letterSpacing = 0.sp,
          ),
        )
        BasicText(description, style = TakuTheme.type.bodyLg.copy(color = TakuTheme.colors.textSecondary))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          if (dismissLabel != null) {
            DialogAction(dismissLabel, onDismiss, Modifier.weight(1f).focusRequester(focus), primary = false)
          }
          val primary = if (dismissLabel == null) Modifier.focusRequester(focus) else Modifier
          DialogAction(confirmLabel, onConfirm, primary.weight(1f), primary = true)
        }
      }
    }
  }
}

/** 2:22 / 2:24. Grow past 40 dp when a larger font requires another line. */
@Composable
private fun DialogAction(label: String, onClick: () -> Unit, modifier: Modifier, primary: Boolean) {
  val colors = TakuTheme.colors
  Box(
    modifier.heightIn(min = 40.dp).clip(CircleShape)
      .background(if (primary) colors.surfaceInverse else colors.fillControl)
      .clickable(role = Role.Button, onClick = onClick)
      .padding(horizontal = 12.dp, vertical = 8.dp),
    contentAlignment = Alignment.Center,
  ) {
    BasicText(
      label,
      style = TakuTheme.type.bodyLgMedium.copy(
        color = if (primary) colors.textOnInverse else colors.textPrimary, textAlign = TextAlign.Center,
      ),
    )
  }
}
