package org.agentos.agent.home.ui

import org.agentos.agent.home.design.*
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import org.agentos.agent.home.feed.CardSize
import org.agentos.agent.home.feed.CardSpan
import org.agentos.agent.home.feed.CardSurface
import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.FeedState
import org.agentos.agent.home.feed.LiveStatus
import org.agentos.agent.home.ui.cards.attentionTarget
import org.agentos.agent.home.ui.cards.drawLift
import org.agentos.agent.home.ui.cards.rememberCardMaterial
import org.agentos.agent.home.ui.cards.rememberCardWords
import org.agentos.agent.home.ui.effects.Attention
import org.agentos.agent.home.ui.effects.rememberAttentionGlow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A feed row: one full card, two halves or three thirds. */
internal data class FeedRow(val key: String, val cards: List<FeedCard>) {
  val places get() = 6 / cards[0].span.columns
}

/**
 * The library's row rule (its composition/mobileRows.ts, which runs in a page and cannot lay out this native list): no
 * row has a missing cell. The first card of a row keeps its place and its partners move up to it. Two smalls left over
 * are drawn as mediums and a tile left alone as a large card. A card with no such form keeps its size.
 */
internal fun rows(cards: List<FeedCard>): List<FeedRow> {
  val small = cards.filterTo(ArrayList()) { it.span == CardSpan.THIRD }
  val half = cards.filterTo(ArrayList()) { it.span == CardSpan.HALF }
  val groups = HashMap<String,List<FeedCard>>()
  fun take(from: MutableList<FeedCard>, limit: Int, count: Int) = repeat(limit / count) {
    val row = List(count) { from.removeAt(0) }
    groups[row[0].id] = row
  }
  // The last trio is given up when keeping it would strand one tile: four tiles are two rows of two.
  val trios = small.size / 3
  val regroup = trios > 0 && (small.size % 3 + half.size) % 2 == 1
  take(small, 3 * (if (regroup) trios - 1 else trios), 3)
  take(half, half.size, 2)
  val left = (small + half).mapTo(HashSet()) { it.id }
  val rest = cards.filterTo(ArrayList()) { it.id in left }
  take(rest, rest.size, 2)
  return cards.mapNotNull { card ->
    val row = groups[card.id]
    when {
      row != null -> if (row.size == 2) row.map { if (it.span == CardSpan.THIRD) it.drawnAt(CardSize.MEDIUM) ?: it else it } else row
      card.span == CardSpan.FULL -> listOf(card)
      rest.any { it.id == card.id } -> listOf(card.drawnAt(CardSize.LARGE) ?: card)
      else -> null
    }
  }.map { row -> FeedRow(row.joinToString("|") { it.id }, row) }
}

/** The feed list index of [cardId]'s row (after the header and the pinned row), or null when not loaded. */
fun feedIndex(cards: List<FeedCard>, cardId: String): Int? = rows(cards).indexOfFirst { row -> row.cards.any { it.id == cardId } }.takeIf { it >= 0 }?.plus(2)

/** Feed page (0, 0-0…0-5): date header, pinned row and the infinite card list. */
@Composable
fun FeedPage(state: FeedState, controller: HomeController, backdrop: Backdrop?, listState: LazyListState, topInset: Dp, bottomInset: Dp) {
  val context = LocalContext.current.applicationContext
  val paired by remember(context) { StewardComputers.paired(context) }.collectAsState(initial = false)
  val feedRows = remember(state.cards) { rows(state.cards) }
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
      verticalArrangement = Arrangement.spacedBy(TakuSpacing.lg),
      modifier = Modifier.fillMaxSize(),
    ) {
      item(key = "header", contentType = "header") { Header(Modifier.padding(horizontal = TakuSpacing.gutter)) { controller.openProfile() } }
      item(key = "pins", contentType = "pins") {
        PinnedRow(state.pins, controller, backdrop, Modifier.onGloballyPositioned { pinnedBounds = it.boundsInRoot() }, live = state.live)
      }
      // Home's own My projects card (not a published FeedCard): Open Panel slides to its page.
      if (paired) item(key = "my-projects", contentType = "my-projects") {
        org.agentos.agent.home.steward.MyProjectsFeedCard(controller.pool, backdrop, Modifier.padding(horizontal = TakuSpacing.gutter))
      }
      items(feedRows, key = { it.key }, contentType = { if (it.cards.size > 1) it.cards[0].span.name else it.cards[0].surface.name }) { row ->
        Row(
          horizontalArrangement = Arrangement.spacedBy(TakuSpacing.lg),
          modifier = Modifier
            .padding(horizontal = TakuSpacing.gutter)
            .fillMaxWidth()
            .animateItem(fadeInSpec = spring(stiffness = Spring.StiffnessMediumLow), placementSpec = spring(dampingRatio = 0.82f, stiffness = 380f)),
        ) {
          for (card in row.cards) FeedCardItem(card, controller, backdrop, leaving = card.id in state.leaving, reported = state.heights[card.id], modifier = Modifier.weight(1f), live = state.live[card.id])
          repeat(row.places - row.cards.size) { Spacer(Modifier.weight(1f)) }
        }
      }
      if (state.emptyState != null) item(key = "welcome", contentType = "welcome") {
        FeedWelcomeCard(backdrop, Modifier.padding(horizontal = TakuSpacing.gutter)) { controller.feedCardTapped(); controller.openTextInput() }
      }
      // Keep a failed request distinguishable from a successfully loaded, empty Feed.
      if (state.cards.isEmpty() && !state.loading && state.error != null) item(key = "empty", contentType = "empty") {
        FeedLoadError(Modifier.padding(horizontal = TakuSpacing.gutter)) { controller.repo.loadMore() }
      }
      if (!state.endReached) item(key = "more", contentType = "more") { Spacer(Modifier.height(1.dp)) }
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
private fun Header(modifier: Modifier = Modifier, onProfile: () -> Unit) {
  val type = TakuTheme.type
  val date = remember { SimpleDateFormat("EEEE, MMM d", Locale.getDefault()).format(Date()) }
  val avatar = rememberAssetImage("asset:feed/home/avatar-user.webp", 144)
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = modifier.fillMaxWidth().height(40.dp)) {
    BasicText(date.replaceFirstChar { it.titlecase(Locale.getDefault()) }, style = type.headingXl)
    // Issue #32 F1: the avatar is a control; it opens Taku AI (the account and AI settings).
    Box(Modifier.size(40.dp).clip(CircleShape).background(TakuTheme.colors.fillPlaceholder).clickable(onClick = onProfile).semantics { contentDescription = "Taku AI settings"; role = Role.Button }) {
      if (avatar != null) Image(avatar, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
  }
}

/**
 * One feed card: the shared [CardFrame] registered with the controller, so the long-press menu
 * can redraw the card above the scrim and the dissolve can snapshot it. [live] is the card's draft
 * state when it is a live card; the frame shows it as material and light.
 */
@Composable
fun FeedCardItem(card: FeedCard, controller: HomeController, backdrop: Backdrop?, leaving: Boolean, reported: Float?, modifier: Modifier = Modifier, live: LiveStatus? = null) {
  val haptics = LocalHapticFeedback.current
  val layer = rememberGraphicsLayer()
  DisposableEffect(card.id, layer) {
    controller.register(card.id, layer)
    onDispose { controller.unregister(card.id, layer) }
  }
  // The draft has set: one light tick, as the material settles. Not on a card composed after the fact.
  var seen by remember(card.id) { mutableStateOf(controller.shaping.memory.finalised) }
  val finalised = controller.shaping.memory.finalised
  LaunchedEffect(finalised) {
    if (finalised == card.id && seen != card.id) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    seen = finalised
  }
  val words = rememberCardWords()
  // Written as a web card, or about to be one.
  val web = card.sourceId == "web" && card.json.has("document") || org.agentos.agent.home.feed.FeedRepository.get(LocalContext.current).web.let { card.id in it }
  val status = when {
    web -> null
    live?.writing == true -> words.writing
    live?.finalizing == true -> words.finalising
    live?.failure != null -> live.failure
    live?.draft == true -> words.draft
    live != null -> words.finalised
    else -> null
  }
  val context = LocalContext.current
  val sizing = cardSizing(card, reported, squareHalf = true)
  val inset = if (card.json.optJSONObject("document")?.let(org.agentos.agent.home.feed.WebCards::ownsPadding) == true) 0.dp else cardPadding(card.surface)
  CardFrame(card, controller.pool, backdrop, if (status == null && !web || web && card.span != CardSpan.FULL) sizing else Modifier.fillMaxWidth(), modifier, layer, leaving,
    status = status, bodyHeight = (reported ?: ESTIMATE).dp,
    onPlaced = { controller.place(card.id, it) },
    onTap = {
      controller.feedCardTapped()
      if (live?.draft == true) org.agentos.agent.home.cards.LiveCards.get(context).settle(listOf(card.id), org.agentos.agent.home.feed.FeedOrigin.GUI)
    },
    onLongPress = {
      haptics.performHapticFeedback(HapticFeedbackType.LongPress)
      if (web) controller.shaping.toggleSelection(card.id)
      controller.openMenu(card.id)
    },
    live = live, attention = Attention.on(live, focused = controller.shaping.focus == card.id),
    solid = web && card.json.optJSONObject("document")?.has("size") == true,
    absence = if (web && !card.json.has("document")) org.agentos.agent.home.ui.cards.CardStatus.absence(live,words).title else null,
    inset = inset,
    content = if (web) ({ WebCardItem(card,controller,live,inset) }) else null)
}

/** The card's frame height: control 64, half square (feed) or the reported body plus padding. */
fun cardSizing(card: FeedCard, reported: Float?, squareHalf: Boolean): Modifier {
  val padding = cardPadding(card.surface)
  return when {
    card.surface == CardSurface.CONTROL -> Modifier.fillMaxWidth().height(64.dp)
    card.span != CardSpan.FULL && squareHalf -> Modifier.fillMaxWidth().aspectRatio(1f)
    else -> Modifier.fillMaxWidth().height(((reported ?: ESTIMATE) + 2 * padding.value).dp)
  }
}

fun cardPadding(surface: CardSurface): Dp = when (surface) {
  CardSurface.CONTROL -> TakuSpacing.xs
  CardSurface.MEDIA -> 0.dp
  CardSurface.CARD -> TakuSpacing.md
}

/**
 * The native card frame shared by the feed and the panel pages: glass surface (blurred
 * wallpaper + Surface/900, radius 24, padding 12; the fully-rounded Surface/600 control track;
 * or no glass for a media card whose body draws a photo) hosting the card's React Native body.
 * Everything is recorded into [layer] (menus and dissolves redraw it).
 *
 * A live card's state is in the frame, never in a bar beside it. A draft ([live]) is glass (Surface/600 with the
 * glass rim), with a shadow around it; when it becomes formal it sets into the card surface. The
 * aurora ([attention]) is around the card, or around the one element the user pointed at. Neither the shadow nor
 * the light is part of [layer].
 */
@Composable
fun CardFrame(
  card: FeedCard, pool: ReactCardPool, backdrop: Backdrop?, sizing: Modifier, modifier: Modifier = Modifier,
  layer: GraphicsLayer = rememberGraphicsLayer(), leaving: Boolean = false,
  onPlaced: (Rect) -> Unit = {}, onLongPress: (() -> Unit)? = null,
  /** Observes a tap without consuming it; the React body still handles the tap. */
  onTap: (() -> Unit)? = null,
  live: LiveStatus? = null,
  attention: Attention = Attention.None,
  status: String? = null,
  bodyHeight: Dp = ESTIMATE.dp,
  /** The body brings its own opaque page, so the shell is opaque too instead of glass. */
  solid: Boolean = false,
  inset: Dp = cardPadding(card.surface),
  /** There is no card here yet, or none came. Said before what was asked for, so that is not heard as the card. */
  absence: String? = null,
  content: (@Composable () -> Unit)? = null,
) {
  var origin by remember { mutableStateOf(Offset.Zero) }
  val control = card.surface == CardSurface.CONTROL
  val media = card.surface == CardSurface.MEDIA
  val shape = if (control) CircleShape else RoundedCornerShape(TakuRadius.card)
  val colors = TakuTheme.colors
  val material = rememberCardMaterial(live)
  val glow = rememberAttentionGlow(attention)
  var bodyTop by remember { mutableStateOf(0f) }
  val shadow = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG) }
  Box(
    modifier
      .then(sizing)
      .onGloballyPositioned { origin = it.positionInRoot(); onPlaced(it.boundsInRoot()) }
      .graphicsLayer { alpha = if (leaving) 0f else 1f }
      .drawWithContent {
        val corner = if (control) size.height / 2f else TakuRadius.card.toPx()
        if (!media) drawLift(corner, colors.shadowMenu, material.glass, shadow)
        drawContent()
        if (glow != null) {
          val (target, radius) = material.attentionTarget(Rect(0f, 0f, size.width, size.height), corner, inset.toPx(), density, TakuRadius.lg.toPx())
          glow.draw(this, target.translate(0f, bodyTop * material.point), radius)
        }
      }
      .drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
      }
      .clip(shape)
      .drawBehind {
        if (media) return@drawBehind
        if (backdrop != null) with(backdrop) { drawBlurredAt(origin) }
        val glass = material.glass
        drawRect(if (solid) colors.surfaceCard.copy(alpha = 1f) else if (control) colors.surfaceGlass else lerp(colors.surfaceCard, colors.surfaceGlass, glass))
        if (glass > 0f) {
          val corner = if (control) size.height / 2f else TakuRadius.card.toPx()
          drawRoundRect(colors.glassRim, cornerRadius = CornerRadius(corner), style = Stroke(2.dp.toPx()), alpha = glass)
        }
      }
      .then(if (onLongPress != null) Modifier.longPressOver(enabled = !leaving, onTap = onTap) { onLongPress() } else Modifier)
      .semantics { contentDescription = listOfNotNull(card.app, absence, card.summary).joinToString(": ") }
      .padding(inset),
  ) {
    val body = if (live == null) Modifier else Modifier.graphicsLayer { alpha = material.body }
    if (content != null) content()
    else if (status == null) CardBody(card, pool, body)
    else Column {
      BasicText(status, style = TakuTheme.type.bodySmMedium, modifier = Modifier.onGloballyPositioned { bodyTop = it.size.height.toFloat() }.padding(bottom = TakuSpacing.xs))
      CardBody(card, pool, body.height(bodyHeight))
    }
  }
}

@Composable
fun CardBody(card: FeedCard, pool: ReactCardPool, modifier: Modifier = Modifier) {
  val type = TakuTheme.type
  val probe = remember(card.id) { pool.host != null }
  if (!probe) {
    BasicText(card.summary, style = type.bodyMd, modifier = modifier.fillMaxWidth())
    return
  }
  AndroidView(
    factory = { pool.acquire(card.id) ?: android.widget.Space(it) },
    onRelease = { pool.release(card.id) },
    modifier = modifier.fillMaxSize(),
  )
}

private const val ESTIMATE = 180f
