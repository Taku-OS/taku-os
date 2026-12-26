package org.agentos.agent.home.ui.assistant

import android.graphics.Rect
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect as FloatRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import org.agentos.agent.home.assistant.OutfitCandidate
import org.agentos.agent.home.design.TakuSize
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import kotlin.math.roundToInt

@Composable
internal fun OutfitEditor(
  image: ImageBitmap, area: Rect, initial: Rect, draft: Rect, panelHeight: Int,
  candidates: List<OutfitCandidate>, noun: String, choose: (Rect) -> Unit, change: (Rect) -> Unit,
) {
  val c = TakuTheme.colors
  val latest by rememberUpdatedState(draft)
  val update by rememberUpdatedState(change)
  BoxWithConstraints(Modifier.fillMaxSize().background(c.islandSolid)) {
    val density = LocalDensity.current
    val bottom = maxOf(WindowInsets.ime.getBottom(density), WindowInsets.navigationBars.getBottom(density))
    val gap = with(density) { TakuSpacing.lg.roundToPx() }
    if (constraints.maxHeight - bottom <= panelHeight + gap * 2) return@BoxWithConstraints
    // Include a restored draft on reflow, but never move the image mid-drag.
    val bounds = remember(image, constraints, panelHeight, bottom, gap, initial) {
      OutfitViewport(image.width, image.height, constraints.maxWidth, constraints.maxHeight,
        panelHeight + gap, constraints.maxHeight - bottom - gap,
        OutfitSpan(minOf(area.top, initial.top, draft.top), maxOf(area.bottom, initial.bottom, draft.bottom)))
    }
    val a = Offset(bounds.left + draft.left * bounds.sx, bounds.top + draft.top * bounds.sy)
    val b = Offset(bounds.left + draft.right * bounds.sx, bounds.top + draft.bottom * bounds.sy)
    val reach = with(density) { TakuSpacing.xl.toPx() }
    val gestures = if (candidates.isNotEmpty()) Modifier else Modifier
      .semantics { contentDescription = "Adjust the selected area" }
      // Only reserve the two handle rows. Android Back is still available along the other edges.
      .systemGestureExclusion { FloatRect(a.x - reach, a.y - reach, b.x + reach, a.y + reach) }
      .systemGestureExclusion { FloatRect(a.x - reach, b.y - reach, b.x + reach, b.y + reach) }
      .pointerInput(image, bounds) {
        awaitEachGesture {
          val down = awaitFirstDown()
          val original = latest
          val start = down.position
          val anchorX = (start.x - bounds.left) / bounds.sx
          val anchorY = (start.y - bounds.top) / bounds.sy
          val padX = (reach / bounds.sx).roundToInt()
          val padY = (reach / bounds.sy).roundToInt()
          if (anchorX !in (original.left - padX).toFloat()..(original.right + padX).toFloat() ||
              anchorY !in (original.top - padY).toFloat()..(original.bottom + padY).toFloat()) return@awaitEachGesture
          val horizontal = OutfitSpan(original.left, original.right)
          val vertical = OutfitSpan(original.top, original.bottom)
          drag(down.id) { event ->
            event.consume()
            val delta = event.position - start
            val x = horizontal.drag(anchorX.roundToInt(), (delta.x / bounds.sx).roundToInt(), padX, image.width)
            val y = vertical.drag(anchorY.roundToInt(), (delta.y / bounds.sy).roundToInt(), padY,
              bounds.selectable.end, bounds.selectable.start)
            update(Rect(x.start, y.start, x.end, y.end))
          }
        }
      }
    Canvas(Modifier.matchParentSize().then(gestures)) {
      drawImage(image, dstOffset = IntOffset(bounds.left, bounds.top), dstSize = IntSize(bounds.width, bounds.height))
      if (candidates.isNotEmpty()) {
        drawRect(c.islandSolid, alpha = .14f)
      } else {
        clipRect(a.x, a.y, b.x, b.y, ClipOp.Difference) { drawRect(c.islandSolid, alpha = .48f) }
        drawCropHandles(a, b, c.islandInk, c.islandSolid)
      }
    }
    candidates.forEachIndexed { index, item ->
      val x = bounds.left + (item.left + item.right) * bounds.sx / 2
      val y = bounds.top + (item.top + item.bottom) * bounds.sy / 2
      val w = with(density) { ((item.right - item.left) * bounds.sx).toDp().coerceAtLeast(48.dp) }
      val h = with(density) { ((item.bottom - item.top) * bounds.sy).toDp().coerceAtLeast(48.dp) }
      // The whole detected garment is tappable. The center dot is just its visual affordance.
      Box(Modifier.absoluteOffset { IntOffset((x - w.toPx() / 2).roundToInt(), (y - h.toPx() / 2).roundToInt()) }
        .size(w, h).semantics { contentDescription = "Select $noun ${index + 1}" }
        .clickable(role = Role.Button) { choose(Rect(item.left, item.top, item.right, item.bottom)) },
        contentAlignment = Alignment.Center) {
        Box(Modifier.size(TakuSize.control).background(c.islandActionText.copy(alpha = .5f), CircleShape)
          .border(1.5.dp, c.islandInk, CircleShape), contentAlignment = Alignment.Center) {
          Box(Modifier.size(13.dp).background(c.islandInk, CircleShape))
        }
      }
    }
  }
}

private fun DrawScope.drawCropHandles(a: Offset, b: Offset, ink: Color, shadow: Color) {
  val width = b.x - a.x
  val height = b.y - a.y
  drawRect(ink, a, Size(width, height), alpha = .75f, style = Stroke(1.5.dp.toPx()))
  val length = minOf(TakuSpacing.xl.toPx(), width / 3, height / 3)
  val radius = minOf(5.dp.toPx(), length / 2)
  val path = Path()
  for (dx in listOf(1, -1)) for (dy in listOf(1, -1)) {
    val x = if (dx == 1) a.x else b.x
    val y = if (dy == 1) a.y else b.y
    path.moveTo(x + length * dx, y)
    path.lineTo(x + radius * dx, y)
    path.quadraticTo(x, y, x, y + radius * dy)
    path.lineTo(x, y + length * dy)
  }
  drawPath(path, shadow, alpha = .25f, style = Stroke(5.dp.toPx()))
  drawPath(path, ink, style = Stroke(4.dp.toPx()))
}
