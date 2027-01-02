package org.agentos.agent.home.ui

import org.agentos.agent.home.design.*
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalContext
import org.agentos.agent.home.steward.StewardComputers
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import org.agentos.agent.home.feed.CardSpan
import org.agentos.agent.home.feed.CardSurface
import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.FeedState
import org.agentos.agent.shared.nsh.NshGenUiHostView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A feed row: one full card, or up to two half cards side by side. */
internal data class FeedRow(val key: String, val cards: List<FeedCard>)

/** Only two squares stand side by side: a control is a strip, which would be cut off beside one and leave a gap below. */
private val FeedCard.isTile get() = span == CardSpan.HALF && surface != CardSurface.CONTROL

internal fun rows(cards: List<FeedCard>): List<FeedRow> {
  val out = ArrayList<FeedRow>()
  var pending: FeedCard? = null
  for (card in cards) {
    if (card.isTile) {
      val first = pending
      if (first == null) pending = card else { out += FeedRow("${first.id}|${card.id}", listOf(first, card)); pending = null }
    } else {
      pending?.let { out += FeedRow(it.id, listOf(it)) }; pending = null
      out += FeedRow(card.id, listOf(card))
    }
  }
  pending?.let { out += FeedRow(it.id, listOf(it)) }
  return out
}

/** The feed list index of [cardId]'s row (after the header and the pinned row), or null when not loaded. */
fun feedIndex(cards: List<FeedCard>, cardId: String): Int? = rows(cards).indexOfFirst { row -> row.cards.any { it.id == cardId } }.takeIf { it >= 0 }?.plus(2)

/** Feed page (0, 0-0…0-5): date header, pinned row and the infinite card list. */
@Composable
fun FeedPage(state: FeedState, controller: HomeController, backdrop: Backdrop?, listState: LazyListState, topInset: Dp, bottomInset: Dp) {
  val context = LocalContext.current.applicationContext
  val paired by remember(context) { StewardComputers.paired(context) }.collectAsState(initial = false)
  val arrivals = remember { FeedArrivals() }
  val feedRows = remember(state.cards, state.endReached) { rows(state.cards).also { arrivals.update(it, state.endReached) } }
  val overshoot = with(LocalDensity.current) { 2.dp.toPx() }
  val makeRoom = remember(overshoot) { MakeRoom(overshoot) }
  // Rows close ranks only when one has gone. At any other time they stand where the layout has them: chasing
  // a place that a card above changes with every frame of its new height, they would run into each other.
  var closing by remember(feedRows) { mutableStateOf(arrivals.rowsLeft) }
  LaunchedEffect(feedRows) {
    delay(MakeRoom.DURATION_MS)
    closing = false
    arrivals.settle()
  }
  // Above each item but the first, and within it, so that a new row makes room for its own.
  val gap = Modifier.padding(top = TakuSpacing.lg)
  var pinnedBounds by remember { mutableStateOf(Rect.Zero) }
  LaunchedEffect(listState, feedRows.size, state.loading, state.endReached, state.error) {
    // A page may contain only pinned cards, leaving the visible row count unchanged.
    // Recheck after loading completes so an initial in-flight request cannot stall paging.
    if (state.loading || state.endReached || state.error != null) return@LaunchedEffect
    snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
      .distinctUntilChanged()
      .filter { it >= listState.layoutInfo.totalItemsCount - 4 }
      .collect { controller.repo.loadMore() }
  }
  Box(
    Modifier
      .fillMaxSize()
      .pointerInput(controller.editingPins) {
        if (!controller.editingPins) return@pointerInput
        awaitEachGesture {
          val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
          if (!pinnedBounds.contains(down.position)) controller.editingPins = false
        }
      },
  ) {
    LazyColumn(
      state = listState,
      contentPadding = PaddingValues(top = topInset, bottom = bottomInset),
      modifier = Modifier.fillMaxSize(),
    ) {
      item(key = "header", contentType = "header") { Header(Modifier.padding(horizontal = TakuSpacing.gutter)) }
      item(key = "pins", contentType = "pins") {
        Box(gap) { PinnedRow(state.pins, controller, backdrop, Modifier.onGloballyPositioned { pinnedBounds = it.boundsInRoot() }) }
      }
      // Home's own My projects card (not a published FeedCard): Open Panel slides to its page.
      if (paired) item(key = "my-projects", contentType = "my-projects") {
        org.agentos.agent.home.steward.MyProjectsFeedCard(controller.pool, backdrop, gap.padding(horizontal = TakuSpacing.gutter))
      }
      items(feedRows, key = { it.key }, contentType = { if (it.cards.size == 2) "pair" else it.cards[0].surface.name }) { row ->
        val room = rememberRoom(row.key, arrivals)
        Row(
          horizontalArrangement = Arrangement.spacedBy(TakuSpacing.lg),
          modifier = Modifier
            .animateItem(fadeInSpec = null, placementSpec = if (closing) makeRoom else null)
            .openUp(room, makeRoom)
            .then(gap)
            .padding(horizontal = TakuSpacing.gutter)
            .fillMaxWidth(),
        ) {
          for (card in row.cards) DropIn(card.id, arrivals, room) { movement ->
            FeedCardItem(card, controller, backdrop, leaving = card.id in state.leaving, reported = state.heights[card.id], width = state.widths[card.id], modifier = Modifier.weight(1f).then(movement))
          }
          if (row.cards.size == 1 && row.cards[0].isTile) Spacer(Modifier.weight(1f))
        }
      }
      if (state.emptyState != null) item(key = "welcome", contentType = "welcome") {
        FeedWelcomeCard(backdrop, gap.padding(horizontal = TakuSpacing.gutter)) { controller.feedCardTapped(); controller.openTextInput() }
      }
      // Keep a failed request distinguishable from a successfully loaded, empty Feed.
      if (state.cards.isEmpty() && !state.loading && state.error != null) item(key = "empty", contentType = "empty") {
        FeedLoadError(gap.padding(horizontal = TakuSpacing.gutter)) { controller.repo.loadMore() }
      }
      if (!state.endReached) item(key = "more", contentType = "more") { Spacer(gap.height(1.dp)) }
    }
  }
}

@Composable
private fun FeedLoadError(modifier: Modifier, onRetry: () -> Unit) {
  val type = TakuTheme.type
  Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(TakuSpacing.md), modifier = modifier.fillMaxWidth().padding(vertical = 32.dp)) {
    BasicText("Your feed couldn’t load.", style = type.bodyLg.copy(color = TakuTheme.colors.textSecondary))
    Box(Modifier.clip(CircleShape).background(TakuTheme.colors.fillControl).clickable(onClick = onRetry).padding(horizontal = 16.dp, vertical = 10.dp)
      .semantics { role = Role.Button }) { BasicText("Try again", style = type.bodyLg.copy(color = TakuTheme.colors.textPrimary)) }
  }
}

@Composable
private fun Header(modifier: Modifier = Modifier) {
  val type = TakuTheme.type
  val date = remember { feedDate(Date(), Locale.getDefault()) }
  // Settings open from Taku Agent's sidebar (TAKU-581); the feed header is only the date.
  Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth().height(40.dp)) {
    BasicText(date, style = type.headingXl)
  }
}

/** "Tuesday, Dec 29", "星期二，12月29日". */
internal fun feedDate(date: Date, locale: Locale): String {
  val pattern = if (locale.language == Locale.CHINESE.language) "EEEE，M月d日" else "EEEE, MMM d"
  return SimpleDateFormat(pattern, locale).format(date).replaceFirstChar { it.titlecase(locale) }
}

/**
 * One feed card: the shared [CardFrame] registered with the controller, so the long-press menu
 * can redraw the card above the scrim and the dissolve can snapshot it.
 */
@Composable
fun FeedCardItem(card: FeedCard, controller: HomeController, backdrop: Backdrop?, leaving: Boolean, reported: Float?, width: Float?, modifier: Modifier = Modifier) {
  val haptics = LocalHapticFeedback.current
  val layer = rememberGraphicsLayer()
  DisposableEffect(card.id, layer) {
    controller.register(card.id, layer)
    onDispose { controller.unregister(card.id, layer) }
  }
  CompositionLocalProvider(LocalCardConcealed provides (controller.isBehindMenu(card.id) || LocalCardConcealed.current)) {
    CardFrame(card, reported, { controller.repo.setHeight(card.id, it) }, backdrop, cardSizing(card), modifier, layer, leaving,
      // A card whose body is a layer of its own is seen, as its picture, until the copy that dissolves has taken that.
      hidden = { leaving && (card.project == null || controller.hasCopy(card.id)) },
      bodyWidth = width, onBodyWidth = { controller.repo.setWidth(card.id, it) },
      onPlaced = { controller.place(card.id, it) },
      lifted = { controller.isLifted(card.id) },
      onTap = controller::feedCardTapped,
      onLongPress = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); controller.openMenu(card.id) })
  }
}

/** The card's frame: a control 64 high and as wide as its body, see [Capsule], a half one square, any other as high as its body, see [CardBody]. */
fun cardSizing(card: FeedCard): Modifier = when {
  card.surface == CardSurface.CONTROL -> Modifier.fillMaxWidth().height(TakuSize.pill)
  card.span == CardSpan.HALF -> Modifier.fillMaxWidth().aspectRatio(1f)
  else -> Modifier.fillMaxWidth()
}

fun cardPadding(surface: CardSurface): Dp = when (surface) {
  CardSurface.CONTROL -> TakuSpacing.xs
  CardSurface.MEDIA -> 0.dp
  CardSurface.CARD -> TakuSpacing.md
}

/** What [CardFrame] draws behind a card's body; a media body covers the frame itself. */
@Composable
internal fun cardFill(surface: CardSurface): Color = when (surface) {
  CardSurface.CONTROL -> TakuTheme.colors.surfaceGlass
  CardSurface.MEDIA -> Color.Transparent
  CardSurface.CARD -> TakuTheme.colors.surfaceCard
}

/**
 * The color a card on [area] of the screen stands on when its body is an NSH project. The project's
 * surface lies below the window and shows through a hole in it, which also takes away the wallpaper
 * and [fill] drawn there; below them is only black. So the project paints an opaque ground itself, and
 * the frame around it paints the same single color instead of the wallpaper's gradient.
 */
@Composable
internal fun projectGround(fill: Color, backdrop: Backdrop?, area: () -> Rect): Color {
  val canvas = TakuTheme.colors.canvas
  val ground by remember(fill, backdrop, canvas) { derivedStateOf { fill.compositeOver(backdrop?.blurredAverage(area()) ?: canvas) } }
  return ground
}

/** [onTap] and [onLongPress] of a card whose project has the touch in its own window, where [longPressOver] sees none of it. */
@Composable
private fun rememberCardTouches(onTap: (() -> Unit)?, onLongPress: (() -> Unit)?): NshGenUiHostView.Touches? {
  val tapped by rememberUpdatedState(onTap)
  val held by rememberUpdatedState(onLongPress)
  return if (onTap == null && onLongPress == null) null else remember {
    object : NshGenUiHostView.Touches {
      override fun onTap() { tapped?.invoke() }
      override fun onLongPress() { held?.invoke() }
    }
  }
}

/**
 * The native card frame shared by the feed and the panel pages: glass surface (blurred
 * wallpaper + Surface/900, radius 24, padding 12; the fully-rounded Surface/600 control track;
 * one color of both around an NSH project, see [projectGround];
 * or no glass for a media card whose body draws a photo) hosting the card's [CardBody].
 * Everything is recorded into [layer] (menus and dissolves redraw it).
 */
@Composable
fun CardFrame(
  card: FeedCard, bodyHeight: Float?, onBodyHeight: (Float) -> Unit, backdrop: Backdrop?, sizing: Modifier, modifier: Modifier = Modifier,
  layer: GraphicsLayer = rememberGraphicsLayer(), leaving: Boolean = false, hidden: () -> Boolean = { leaving },
  /** How wide the body of a control is, once it has said so. */
  bodyWidth: Float? = null, onBodyWidth: (Float) -> Unit = {},
  onPlaced: (Rect) -> Unit = {},
  /**
   * Whether [layer] is drawn above the page instead. The hole of a project is not to be in the page then: a page that is
   * blurred has a soft edge around each, through which the window's background shines.
   */
  lifted: () -> Boolean = { false },
  onLongPress: (() -> Unit)? = null,
  /** Observes a tap without consuming it; the body still handles the tap. */
  onTap: (() -> Unit)? = null,
) {
  var area by remember { mutableStateOf(Rect.Zero) }
  val control = card.surface == CardSurface.CONTROL
  val shape = if (control) CircleShape else RoundedCornerShape(TakuRadius.card)
  val fill = cardFill(card.surface)
  val hasProject = remember(card) { card.project != null }
  val ground = if (hasProject) projectGround(fill, backdrop) { area } else fill
  val padding = cardPadding(card.surface)
  val capsule = if (control) rememberCapsule(bodyWidth?.let { it.dp + padding * 2 }) else null
  val touches = rememberCardTouches(onTap, onLongPress)
  Box(
    modifier
      .then(sizing)
      .then(capsule?.frame ?: Modifier)
      .onGloballyPositioned { area = Rect(it.positionInRoot(), it.size.toSize()); onPlaced(area) }
      .graphicsLayer { alpha = if (hidden()) 0f else 1f }
      .drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        if (!lifted()) drawLayer(layer)
      }
      .clip(shape)
      .drawBehind {
        if (fill == Color.Transparent) return@drawBehind
        if (backdrop != null && !hasProject) with(backdrop) { drawBlurredAt(area.topLeft) }
        drawRect(ground)
      }
      .then(if (fill == Color.Transparent) Modifier else Modifier.cardRim(shape))
      .then(if (onLongPress != null) Modifier.longPressOver(enabled = !leaving, onTap = onTap) { onLongPress() } else Modifier)
      .semantics { contentDescription = "${card.app}: ${card.summary}" }
      .padding(padding),
  ) {
    CompositionLocalProvider(LocalCardConcealed provides (leaving || LocalCardConcealed.current)) {
      CardBody(card, bodyHeight, ground, onBodyHeight, capsule?.body ?: Modifier, onWidth = onBodyWidth, touches = touches)
    }
  }
}
