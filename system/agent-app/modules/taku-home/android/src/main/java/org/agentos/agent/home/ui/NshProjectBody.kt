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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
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
 * The rows of the window between which Home leaves a page as it is. Above them and below, it draws the page again from
 * what the window has of it, blurred and faded: under the status bar and behind the entry at the bottom. A card's own
 * layer is not in the window, so the card ends at these rows and its picture goes on, which is blurred with its frame.
 */
internal class SharpRows {
  /** From the top of the window, in pixels. */
  var top by mutableFloatStateOf(0f)
  /** From its bottom. */
  var bottom by mutableFloatStateOf(0f)
}

/** Null where nothing is drawn over the cards: in a menu that lifts one out of its page. */
internal val LocalSharpRows = staticCompositionLocalOf<SharpRows?> { null }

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
  val rows = LocalSharpRows.current
  val (above, below) = (rows?.top ?: 0f) to (rows?.bottom ?: 0f)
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
            place.leave(above, below)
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
  private var card: LayoutCoordinates? = null
  /** How far from the top and the bottom of the window the card's own layer is seen, see [SharpRows]. */
  private var above = 0f
  private var below = 0f

  fun leave(above: Float, below: Float) {
    if (above == this.above && below == this.below) return
    this.above = above
    this.below = below
    card?.takeIf { it.isAttached }?.let(::follow)
  }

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
    this.card = card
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
    val rows = sharpRows(
      top = if (seen.top <= 0f) whole.top else seen.top, bottom = if (seen.bottom >= root.size.height) whole.bottom else seen.bottom,
      above = if (above > 0f) above else Float.NEGATIVE_INFINITY, below = if (below > 0f) root.size.height - below else Float.POSITIVE_INFINITY,
    ) ?: return Rect()
    val from = card.localPositionOf(root, Offset(if (seen.left <= 0f) whole.left else seen.left, rows.first))
    val to = card.localPositionOf(root, Offset(if (seen.right >= root.size.width) whole.right else seen.right, rows.second))
    return Rect(from.x.roundToInt(), from.y.roundToInt(), to.x.roundToInt(), to.y.roundToInt())
      .takeIf { it.width() < card.size.width || it.height() < card.size.height }
  }
}

/** What is left of the rows from [top] to [bottom] between [above] and [below], all down the window; null for nothing. */
internal fun sharpRows(top: Float, bottom: Float, above: Float, below: Float): Pair<Float, Float>? {
  val from = maxOf(top, above)
  val to = minOf(bottom, below)
  return if (to > from) from to to else null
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
