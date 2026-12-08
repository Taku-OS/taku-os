package org.agentos.agent.home.panels

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.ui.ReactCardPool

/**
 * One Panel page. Compose owns the page and the root's lifetime; the whole page, title included,
 * is the React Native `TakuPanel` root, which receives only the `panelId` (plus the title to show
 * while it loads and the page insets) and resolves the native matter through the one directory.
 * The root fills the page and scrolls under the status bar and the bottom glass, like the Feed, so
 * Home's top and bottom progressive blurs soften its edges instead of a hard clip. A page is
 * mounted only while it is on screen or at most one page away ([mounted]); unmounting a page stops
 * that root's surface and nothing else.
 */
@Composable
fun PanelPage(
  panelId: String,
  title: String,
  pool: ReactCardPool,
  mounted: Boolean,
  top: Dp,
  bottom: Dp,
  modifier: Modifier = Modifier,
) {
  Box(modifier.fillMaxSize()) {
    if (mounted) PanelRoot(panelId, title, pool, top, bottom)
  }
}

@Composable
private fun PanelRoot(panelId: String, title: String, pool: ReactCardPool, top: Dp, bottom: Dp) {
  // Props are read when the surface starts; a remount (page released and reacquired) takes new ones.
  val view = remember(panelId) { pool.acquirePanel(panelId, title, top.value, bottom.value) }
  DisposableEffect(panelId) { onDispose { pool.releasePanel(panelId) } }
  if (view == null) {
    Column(Modifier.fillMaxSize().padding(top = top)) {
      PanelTitle(title)
      BasicText(
        "Panels need the TakuOS agent interface; it is unavailable in this build.",
        style = TakuTheme.type.bodyMd.copy(color = TakuTheme.colors.textSecondary),
        modifier = Modifier.padding(horizontal = TakuSpacing.gutter),
      )
    }
  } else {
    AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
  }
}

/** The page title where `PanelRoot.tsx` draws it: Heading/xl with 16 × 12 dp padding. */
@Composable
private fun PanelTitle(title: String) {
  BasicText(
    title.ifBlank { "Panel" },
    style = TakuTheme.type.headingXl,
    modifier = Modifier
      .padding(horizontal = TakuSpacing.gutter, vertical = TakuSpacing.md)
      .semantics { heading() },
  )
}

/**
 * The single page shown instead of a directory when the installed Assistant speaks another Panel
 * contract. It names the update instead of pretending the user has no panels.
 */
@Composable
fun PanelsUpdateRequiredPage(top: Dp, bottom: Dp, modifier: Modifier = Modifier) {
  Column(modifier.fillMaxSize().padding(top = top)) {
    PanelTitle("Panels")
    BasicText(
      "This build and the installed TakuOS Assistant use different panel versions. Update TakuOS to see your pinned panels.",
      style = TakuTheme.type.bodyMd.copy(color = TakuTheme.colors.textSecondary),
      modifier = Modifier.padding(horizontal = TakuSpacing.gutter).padding(bottom = bottom),
    )
  }
}
