package org.agentos.agent.home.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.TwoWayConverter
import androidx.compose.animation.core.VectorizedFiniteAnimationSpec
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import org.agentos.agent.home.design.TakuMotion
import org.agentos.agent.home.feed.FeedCard
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * A frame [height] high that takes a moment to a new height and can be sent elsewhere on the way. What is in
 * it is laid out once, at the height the frame ends with, and cut off meanwhile: a live card is drawn by
 * another process, which would have to lay it out again for every height in between.
 */
@Composable
internal fun Modifier.shell(height: Dp): Modifier {
  val shown by animateDpAsState(height, TakuMotion.resize(), label = "shell")
  return clipToBounds().layout { measurable, constraints ->
    val settled = height.roundToPx()
    val body = measurable.measure(constraints.copy(minHeight = settled, maxHeight = settled))
    layout(body.width, shown.roundToPx()) { body.place(0, 0) }
  }
}

/**
 * The frame of a control: as wide as what is in it, and as the whole row until that is known. As in a [shell], the body
 * is laid out once, as wide as the row, and cut off, so that words which grow longer find their room.
 */
internal class Capsule(private val open: State<Float>) {
  /** The width it closes to. */
  var closed by mutableStateOf<State<Dp>?>(null)
  private var row = 0
  private var framed = 0

  val frame = Modifier.layout { measurable, constraints ->
    val share = open.value
    row = constraints.maxWidth
    framed = closed?.let { lerp(it.value.roundToPx().coerceAtMost(row), row, share) } ?: row
    val frame = measurable.measure(constraints.copy(minWidth = framed, maxWidth = framed))
    layout(row, frame.height) { frame.place(0, 0) }
  }

  val body = Modifier.clipToBounds().layout { measurable, constraints ->
    val whole = constraints.maxWidth + row - framed
    val body = measurable.measure(constraints.copy(minWidth = whole, maxWidth = whole))
    layout(constraints.maxWidth, body.height) { body.place(0, 0) }
  }
}

/** [width] is what the frame closes to, null while nobody knows. */
@Composable
internal fun rememberCapsule(width: Dp?): Capsule {
  val open = animateFloatAsState(if (width == null) 1f else 0f, TakuMotion.resize(), label = "capsule")
  val capsule = remember { Capsule(open) }
  capsule.closed = if (width == null) null else animateDpAsState(width, TakuMotion.resize(), label = "capsule width")
  return capsule
}

/**
 * What is new in the Feed: a card that came in while the Feed was there. Until its end has been reached, a card
 * below all that were there may as well be an older one, loaded as the user scrolls, and is none.
 */
internal class FeedArrivals {
  private var cards = emptySet<String>()
  private var rowKeys = emptySet<String>()
  private var complete = false
  private val landing = HashSet<String>()
  private val opening = HashSet<String>()

  /** The last [update] took a row away or put its cards together anew. */
  var rowsLeft = false
    private set

  fun update(rows: List<FeedRow>, endReached: Boolean) {
    val (before, keysBefore) = cards to rowKeys
    cards = rows.flatMapTo(HashSet()) { row -> row.cards.map(FeedCard::id) }
    rowKeys = rows.mapTo(HashSet()) { it.key }
    rowsLeft = !rowKeys.containsAll(keysBefore)
    val current = if (complete) rows else rows.take(rows.indexOfLast { row -> row.cards.any { it.id in before } } + 1)
    complete = endReached
    for (row in current) {
      val arrived = row.cards.map(FeedCard::id).filter { it !in before }
      landing += arrived
      // Where rows close ranks they also make room, all in one movement.
      if (arrived.size == row.cards.size && !rowsLeft) opening += row.key
    }
    landing.retainAll(cards)
    opening.retainAll(rowKeys)
  }

  /** True once for a new card, when it is first shown. */
  fun lands(cardId: String) = landing.remove(cardId)

  /** True once for a row of new cards, when it is first shown. */
  fun opens(rowKey: String) = opening.remove(rowKey)

  /** The rows the last [update] moved are in place: one that is scrolled to from here on just is there. */
  fun settle() = opening.clear()
}

/**
 * A new card drops into its place once the user is there to see it. [card] takes the movement, and what is in it knows of
 * it, and of the room its row is still making, see [rememberRoom].
 */
@Composable
internal fun DropIn(cardId: String, arrivals: FeedArrivals, room: Animatable<Float, *>, card: @Composable (Modifier) -> Unit) {
  val landed = remember(cardId) { Animatable(if (arrivals.lands(cardId)) 0f else 1f) }
  val onScreen = LocalPageOnScreen.current
  LaunchedEffect(landed, onScreen) { if (onScreen) landed.animateTo(1f, TakuMotion.arrive()) }
  val arriving by remember(landed, room) { derivedStateOf { landed.value < 1f || room.value < 1f } }
  CompositionLocalProvider(LocalCardConcealed provides (arriving || LocalCardConcealed.current)) {
    card(Modifier.graphicsLayer {
      translationY = -DROP.toPx() * (1f - landed.value)
      alpha = landed.value
    })
  }
}

/** How far a new row has opened the list for itself, from 0 to 1, which it does once the user is there to see it. */
@Composable
internal fun rememberRoom(rowKey: String, arrivals: FeedArrivals): Animatable<Float, *> {
  val room = remember(rowKey) { Animatable(if (arrivals.opens(rowKey)) 0f else 1f) }
  val onScreen = LocalPageOnScreen.current
  LaunchedEffect(room, onScreen) { if (onScreen) room.animateTo(1f, tween(MakeRoom.DURATION_MS.toInt(), easing = LinearEasing)) }
  return room
}

/**
 * What is below a new row follows the layout, and keeps its distances on the way. The row is cut off where its [room]
 * ends, so it never lies over what is still to move.
 */
internal fun Modifier.openUp(room: Animatable<Float, *>, makeRoom: MakeRoom): Modifier =
  graphicsLayer { clip = room.value < 1f }.layout { measurable, constraints ->
    val row = measurable.measure(constraints)
    layout(row.width, makeRoom.along(0, row.height, room.value)) { row.place(0, 0) }
  }

private val DROP = 10.dp

/** Moves a row to its new place and [past] pixels beyond it before it rests, whichever way it goes. */
internal class MakeRoom(private val past: Float) : FiniteAnimationSpec<IntOffset> {
  override fun <V : AnimationVector> vectorize(converter: TwoWayConverter<IntOffset, V>) = object : VectorizedFiniteAnimationSpec<V> {
    override fun getDurationNanos(initialValue: V, targetValue: V, initialVelocity: V) = DURATION_NANOS

    override fun getValueFromNanos(playTimeNanos: Long, initialValue: V, targetValue: V, initialVelocity: V): V {
      val from = converter.convertFromVector(initialValue)
      val to = converter.convertFromVector(targetValue)
      val time = (playTimeNanos.toFloat() / DURATION_NANOS).coerceIn(0f, 1f)
      return converter.convertToVector(IntOffset(along(from.x, to.x, time), along(from.y, to.y, time)))
    }

    override fun getVelocityFromNanos(playTimeNanos: Long, initialValue: V, targetValue: V, initialVelocity: V): V = initialVelocity
  }

  /** Where what goes [from] one place [to] another is at [time], from 0 to 1. */
  fun along(from: Int, to: Int, time: Float): Int {
    val beyond = to + past * (to - from).sign
    val at = if (time < TURN) lerp(from.toFloat(), beyond, TakuMotion.land.transform(time / TURN))
    else lerp(beyond, to.toFloat(), TakuMotion.land.transform((time - TURN) / (1f - TURN)))
    return at.roundToInt()
  }

  companion object {
    const val DURATION_MS = 340L
    private const val DURATION_NANOS = DURATION_MS * 1_000_000
    /** When it is farthest, as a share of the whole time. */
    private const val TURN = 0.78f
  }
}
