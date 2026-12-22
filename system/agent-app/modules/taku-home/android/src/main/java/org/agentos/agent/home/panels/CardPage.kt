package org.agentos.agent.home.panels

import org.agentos.agent.home.feed.CardSize
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import org.agentos.agent.home.design.Backdrop
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.FeedState
import org.agentos.agent.home.feed.LiveCard
import org.agentos.agent.home.ui.FeedCardItem
import org.agentos.agent.home.ui.HomeController

/**
 * A card on a page of its own. It is the same card as in the stream, in the same frame, with the same long-press menu:
 * the page only gives it a heading and room. Mounted while it is on screen or at most one page away. Whether it is a
 * draft is the frame's to show (material and light), so the page has no bar of its own for it.
 */
@Composable
fun CardPage(card: FeedCard, state: FeedState, controller: HomeController, backdrop: Backdrop?, mounted: Boolean, top: Dp, bottom: Dp, modifier: Modifier = Modifier) {
  Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = top, bottom = bottom)) {
    // The pin label comes from this same header or heading when the card has one.
    val spec = card.json.optJSONObject("ui")?.optJSONObject("spec")
    val root = spec?.optJSONObject("elements")?.optJSONObject(spec.optString("root"))
    if (card.sourceId != "web" && LiveCard.title(card.json) == null && root?.optString("type")?.endsWith("Preset") != true) BasicText(
      card.pin.label.ifBlank { "Panel" },
      style = TakuTheme.type.headingXl,
      modifier = Modifier.padding(horizontal = TakuSpacing.gutter, vertical = TakuSpacing.md).semantics { heading() },
    )
    if (mounted) FeedCardItem(card, controller, backdrop, leaving = false, reported = state.heights[card.id], modifier = Modifier.padding(horizontal = TakuSpacing.gutter).then(
      CardSize.of(card.json.optJSONObject("document")?.optString("size"))?.takeIf { it.square }?.let { Modifier.width(it.width.dp) } ?: Modifier),
      live = state.live[card.id])
  }
}
