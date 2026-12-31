package org.agentos.agent.home.ui

import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.toSize
import androidx.compose.ui.viewinterop.AndroidView
import org.agentos.agent.home.design.Backdrop
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.shared.nsh.NshCardActions
import org.agentos.agent.shared.nsh.NshGenUiHostView
import org.agentos.agent.shared.nsh.NshProject
import org.agentos.agent.shared.nsh.NshSurface
import org.agentos.genui.CardGround
import kotlin.math.roundToInt

internal enum class NshBodyState { LOADING, SHOWN, FAILED }

/** False on a page of Home that is composed ahead, before the user turns to it. What plays once waits for that. */
internal val LocalPageOnScreen = compositionLocalOf { true }

/** Whether what is around the card keeps it out of sight, see [NshGenUiHostView.concealed]. */
internal val LocalCardConcealed = compositionLocalOf { false }

/**
 * An NSH project in a [modifier] frame, with [standIn] over it until it has drawn, so the space
 * is never blank: one fades out as the other fades in. [footer] is below both. After a failure [standIn]
 * takes the place of the frame and sizes itself. Another build of the project, or a new publication of
 * its card, gets a fresh attempt.
 * [height] is that of all of it, which it goes to as a [shell] does; without one the [modifier] says how high it is.
 * [behind] is what is drawn behind the body where its surface covers it, see [CardGround]; with a [wallpaper] the body
 * stands on that instead, as if nothing were between them.
 *
 * The view belongs to its card: without an `onReset` a lazy list makes a new one for the next card, because
 * a surface that is used again keeps the crop of the card before. A view the list parks has left the window,
 * which ends its render session; [NshGenUiHostView.clear] lets go of the rest once it is dropped.
 */
@Composable
internal fun NshProjectBody(
  project: NshProject, surface: NshSurface, behind: Color, actions: NshCardActions?, onContentHeight: (Int) -> Unit,
  modifier: Modifier = Modifier, height: Dp? = null, onContentWidth: (Int) -> Unit = {}, wallpaper: Backdrop? = null,
  touches: NshGenUiHostView.Touches? = null,
  footer: @Composable () -> Unit = {}, standIn: @Composable (NshBodyState) -> Unit,
) {
  val attempt = project.copy(paramsJson = "")
  var state by remember(attempt) { mutableStateOf(NshBodyState.LOADING) }
  val reportHeight by rememberUpdatedState(onContentHeight)
  val reportWidth by rememberUpdatedState(onContentWidth)
  val listener = remember(attempt) {
    object : NshGenUiHostView.Listener {
      override fun onMounted(presentationRef: String, mountId: String) { state = NshBodyState.SHOWN }
      override fun onFailed(presentationRef: String, code: String, message: String?) { state = NshBodyState.FAILED }
      override fun onWaiting(presentationRef: String) { state = NshBodyState.LOADING }
      override fun onContentHeight(presentationRef: String, heightDp: Int) = reportHeight(heightDp)
      override fun onContentWidth(presentationRef: String, widthDp: Int) = reportWidth(widthDp)
    }
  }
  if (state == NshBodyState.FAILED) return standIn(NshBodyState.FAILED)
  val pageOnScreen = LocalPageOnScreen.current
  val concealed = LocalCardConcealed.current
  val window = LocalView.current
  val ground = CardGround(TakuTheme.colors.isDark, if (wallpaper == null) behind.toArgb() else 0)
  Column(if (height == null) modifier else modifier.shell(height)) {
    Box(Modifier.weight(1f)) {
      key(project.presentationRef, surface) {
        val place = remember { CardPlace(window) }
        AndroidView(
          factory = { context -> NshGenUiHostView(context).also { place.host = it; keepReadable(it) } },
          update = { host ->
            host.listener = listener
            host.actions = actions
            host.touches = touches
            host.pageOnScreen = pageOnScreen
            host.concealed = concealed
            place.wallpaper = wallpaper
            host.show(project, surface, ground)
          },
          onRelease = NshGenUiHostView::clear,
          modifier = Modifier.fillMaxSize().onGloballyPositioned(place::follow),
        )
      }
      FadingStandIn(shown = state == NshBodyState.LOADING) { standIn(NshBodyState.LOADING) }
    }
    footer()
  }
}

/** There at once, and gone before anything of the card is seen, see [NshGenUiHostView]. */
@Composable
private fun FadingStandIn(shown: Boolean, content: @Composable () -> Unit) =
  AnimatedVisibility(shown, enter = EnterTransition.None, exit = fadeOut(tween(NshGenUiHostView.STAND_IN_LEAVES_MS.toInt()))) { content() }

/** Tells a card's view where it stands and how much of it the frames around it leave, in the pass that lays those out. */
private class CardPlace(private val window: View) {
  lateinit var host: NshGenUiHostView
  private var origin = Offset.Zero

  /** What the window shows around the card, if it is to stand on that. */
  var wallpaper: Backdrop? = null
    set(value) {
      if (field === value) return
      field = value
      host.scenery = value?.let { backdrop ->
        object : NshGenUiHostView.Scenery {
          override fun paint(canvas: Canvas) = backdrop.paintSharpAt(origin, canvas)
        }
      }
    }

  fun follow(card: LayoutCoordinates) {
    val part = visiblePart(card, card.findRootCoordinates())
    if (part != host.visiblePart) {
      host.visiblePart = part
      // Compose lays out while it draws, which is too late for what the frame before it is to cut off. Asked for a
      // layout it does so before, and a frame that moves now will most likely move again.
      window.postOnAnimation(window::requestLayout)
    }
    val at = card.positionInRoot()
    if (at == origin) return
    origin = at
    if (wallpaper != null) host.sceneryMoved()
  }

  /** Null for all of it. What only the edge of the window cuts off counts as seen: nothing shows beyond that anyway. */
  private fun visiblePart(card: LayoutCoordinates, root: LayoutCoordinates): Rect? {
    val whole = root.localBoundingBoxOf(card, clipBounds = false)
    val seen = root.localBoundingBoxOf(card)
    if (seen.isEmpty) return if (whole.overlaps(root.size.toSize().toRect())) Rect() else null
    val from = card.localPositionOf(root, Offset(if (seen.left <= 0f) whole.left else seen.left, if (seen.top <= 0f) whole.top else seen.top))
    val to = card.localPositionOf(root, Offset(
      if (seen.right >= root.size.width) whole.right else seen.right, if (seen.bottom >= root.size.height) whole.bottom else seen.bottom,
    ))
    return Rect(from.x.roundToInt(), from.y.roundToInt(), to.x.roundToInt(), to.y.roundToInt())
      .takeIf { it.width() < card.size.width || it.height() < card.size.height }
  }
}

/** The height a surface gives its project: what the project measures, within the surface's limits. */
internal class NshBodyHeight(val initialDp: Float, private val maxDp: Float) {
  /** The height to change to, or null while [measuredDp] is what [currentDp] already shows. */
  fun next(currentDp: Float?, measuredDp: Int): Float? {
    val fitted = measuredDp.toFloat().coerceIn(MIN_DP, maxDp)
    return fitted.takeIf { currentDp == null || kotlin.math.abs(currentDp - fitted) >= SETTLED_DP }
  }

  companion object {
    /** One row the user can touch, which is also all a control has room for. */
    private const val MIN_DP = 56f
    /** Rounding between pixels and dp moves a measurement by less than this; it is not a new height. */
    private const val SETTLED_DP = 2f
    val FEED = NshBodyHeight(initialDp = 280f, maxDp = 640f)
    val PANEL = NshBodyHeight(initialDp = 460f, maxDp = 840f)
  }
}
