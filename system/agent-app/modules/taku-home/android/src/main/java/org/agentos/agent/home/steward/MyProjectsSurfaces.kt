package org.agentos.agent.home.steward

import android.os.Bundle
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.agentos.agent.home.design.Backdrop
import org.agentos.agent.home.design.GlassSurface
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.ui.ReactCardPool

/**
 * The My projects page in Home's pager. Compose owns the slot and the status-bar inset; the React
 * root `TakuMyProjects` draws the page (header, computers, sessions or the connect flow) and pads
 * its scroll content by [bottom] so the last rows clear the Taku entry. Mounted only while the
 * page is on screen or one page away, like a Panel page.
 */
@Composable
fun MyProjectsPage(pool: ReactCardPool, mounted: Boolean, top: Dp, bottom: Dp, modifier: Modifier = Modifier) {
  Box(modifier.fillMaxSize().padding(top = top - 6.dp).imePadding().semantics { contentDescription = "My projects" }) {
    if (mounted) MyProjectsRoot(pool, bottom) else Box(Modifier.fillMaxSize())
  }
}

@Composable
private fun MyProjectsRoot(pool: ReactCardPool, bottom: Dp) {
  val view = remember { pool.acquireRoot(MyProjectsHome.PAGE_COMPONENT, Bundle().apply { putDouble("bottomInset", bottom.value.toDouble()) }) }
  DisposableEffect(Unit) { onDispose { pool.releaseRoot(MyProjectsHome.PAGE_COMPONENT, stop = true) } }
  if (view != null) AndroidView(factory = { MyProjectsTouchHost(it).apply { addView(view) } }, modifier = Modifier.fillMaxSize())
}

/**
 * The My projects card at the top of the Feed: the shared glass card (blurred wallpaper under
 * Surface/900, radius 24, padding 12) around the React body `TakuMyProjectsCard`, sized to the
 * height the body reports. It is Home's own card, not a published FeedCard.
 */
@Composable
fun MyProjectsFeedCard(pool: ReactCardPool, backdrop: Backdrop?, modifier: Modifier = Modifier) {
  if (pool.host == null) return
  val reported by MyProjectsHome.cardHeight.collectAsStateWithLifecycle()
  val body = reported ?: ESTIMATE
  GlassSurface(backdrop, modifier.fillMaxWidth().height((body + 2 * PADDING).dp), RoundedCornerShape(TakuRadius.card)) {
    AndroidView(
      factory = { pool.acquireRoot(MyProjectsHome.CARD_COMPONENT) ?: android.widget.Space(it) },
      onRelease = { pool.releaseRoot(MyProjectsHome.CARD_COMPONENT, stop = false) },
      modifier = Modifier.fillMaxSize().padding(TakuSpacing.md),
    )
  }
}

private const val ESTIMATE = 260f
private const val PADDING = 12f
