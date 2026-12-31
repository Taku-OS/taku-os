package org.agentos.agent.home.panels

import android.content.Context
import android.text.format.DateUtils
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.R
import org.agentos.agent.home.design.Backdrop
import org.agentos.agent.home.design.ButtonSize
import org.agentos.agent.home.design.ButtonStyle
import org.agentos.agent.home.design.TakuButton
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.ui.NshBodyHeight
import org.agentos.agent.home.ui.NshBodyState
import org.agentos.agent.home.ui.NshProjectBody
import org.agentos.agent.shared.nsh.NshProject
import org.agentos.agent.shared.nsh.NshSurface
import org.agentos.agent.shared.panels.PanelConversation
import org.agentos.agent.shared.panels.PanelTargetException
import java.util.UUID

/**
 * One Panel page. It fills the page and scrolls, title included, under the status bar and the bottom
 * glass, like the Feed, so Home's progressive blurs soften its edges. The page has content only while
 * it is on screen or at most one page away ([mounted]); leaving that range ends its reads and its
 * render session. [selected] is the page the pager settled on: only that one follows a live matter.
 */
@Composable
fun PanelPage(
  panelId: String, title: String, mounted: Boolean, selected: Boolean, backdrop: Backdrop?, top: Dp, bottom: Dp, modifier: Modifier = Modifier,
) {
  Box(modifier.fillMaxSize()) {
    if (!mounted) return@Box
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val page = remember(panelId) { PanelPageState() }
    var attempt by remember(panelId) { mutableIntStateOf(0) }
    LaunchedEffect(panelId, attempt) {
      val directory = PanelDirectory.get(context)
      val reader = PanelReader.of(context)
      directory.start()
      // Every committed directory change rereads the page, and so does Home coming back. The state
      // flow holds only the latest change, so changes during a read lead to one more read.
      lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        directory.state.map { it.read }.distinctUntilChanged().collect {
          page.reread { withContext(Dispatchers.IO) { reader.read(panelId) } }
        }
      }
    }
    val followed = page.content.matter?.matterId.takeIf { selected }
    LaunchedEffect(followed) {
      if (followed == null) return@LaunchedEffect
      lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
        followMatter(context, followed, page::update)
      }
    }
    PanelContentView(page.content, title, backdrop, top, bottom) {
      page.startOver()
      attempt++
    }
  }
}

/** [title] is the directory's, shown until the panel itself is read. */
@Composable
internal fun PanelContentView(content: PanelContent, title: String, backdrop: Backdrop?, top: Dp, bottom: Dp, onRetry: () -> Unit) {
  if (content is PanelContent.Ready) return ReadyPanel(content, title, backdrop, top, bottom, onRetry)
  Column(Modifier.fillMaxSize().padding(top = top, bottom = bottom)) {
    PanelTitle(title)
    Column(
      Modifier.weight(1f).fillMaxWidth().padding(horizontal = TakuSpacing.gutter),
      verticalArrangement = Arrangement.spacedBy(TakuSpacing.md, Alignment.CenterVertically),
    ) {
      when (content) {
        is PanelContent.Failed -> {
          Notice(stringResource(if (content.code == PanelDirectoryPages.UPDATE_REQUIRED) R.string.panel_update_required else R.string.panel_unavailable))
          RetryButton(onRetry)
        }
        PanelContent.Missing -> Notice(stringResource(R.string.panel_missing))
        else -> Notice(stringResource(R.string.panel_loading))
      }
    }
  }
}

@Composable
private fun ReadyPanel(content: PanelContent.Ready, title: String, backdrop: Backdrop?, top: Dp, bottom: Dp, onRetry: () -> Unit) {
  val (detail, body) = content
  Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = top, bottom = bottom + TakuSpacing.lg),
  ) {
    PanelTitle(detail.title.ifBlank { title })
    Column(
      Modifier.fillMaxWidth().padding(start = TakuSpacing.gutter, end = TakuSpacing.gutter, top = TakuSpacing.lg),
      verticalArrangement = Arrangement.spacedBy(TakuSpacing.md),
    ) {
      sourceText(detail)?.let { Notice(it) }
      if (detail.updateRejected) Notice(rejectedUpdateText(detail))
      when (body) {
        is PanelBody.Project -> PanelProject(body.project, body.fallbackText, backdrop)
        is PanelBody.Matter -> MatterBody(body.matter, backdrop)
        PanelBody.Unavailable -> {
          Notice(stringResource(R.string.panel_unavailable))
          RetryButton(onRetry)
        }
      }
      ContinueButton(detail, enabled = detail.canContinue && body != PanelBody.Unavailable)
      if (detail.updateOutcome == "published" && detail.updatedAt > 0) {
        BasicText(stringResource(R.string.panel_updated, moment(detail.updatedAt)), style = TakuTheme.type.bodySm.copy(color = TakuTheme.colors.textTertiary))
      }
    }
  }
}

@Composable
private fun PanelProject(project: NshProject, fallbackText: String, backdrop: Backdrop?) {
  // Kept across revisions and page unmounts, so the page does not jump while the project mounts.
  var height by rememberSaveable(project.presentationRef) { mutableStateOf(NshBodyHeight.PANEL.initialDp) }
  var attempt by remember(project.presentationRef) { mutableIntStateOf(0) }
  key(attempt) {
    NshProjectBody(
      project = project,
      surface = NshSurface.PANELS,
      // Its surface lies below the window, so Home's button and bottom edge stay over it, and shows the wallpaper
      // that is missing there: the project's cards stand on the page with no frame around them.
      behind = TakuTheme.colors.canvas,
      wallpaper = backdrop,
      // A panel's project changes through its conversation; it has no actions of its own on Home.
      actions = null,
      onContentHeight = { measured -> NshBodyHeight.PANEL.next(height, measured)?.let { height = it } },
      modifier = Modifier.fillMaxWidth(),
      height = height.dp,
    ) { state ->
      val failed = state == NshBodyState.FAILED
      if (fallbackText.isNotBlank()) PanelText(fallbackText) else if (failed) PanelText(stringResource(R.string.panel_unavailable))
      if (failed) RetryButton { attempt++ }
    }
  }
}

@Composable
private fun MatterBody(matter: PanelMatter, backdrop: Backdrop?) {
  val project = matter.project
  if (project != null && matter.phase == PanelMatter.Phase.SETTLED) {
    PanelProject(project, matter.text.ifEmpty { matter.title }, backdrop)
  } else {
    if (matter.title.isNotEmpty()) BasicText(matter.title, style = TakuTheme.type.bodyLgMedium)
    if (matter.text.isNotEmpty()) PanelText(matter.text)
    else if (matter.phase != PanelMatter.Phase.UPDATING) PanelText(stringResource(R.string.panel_unavailable))
  }
  when (matter.phase) {
    PanelMatter.Phase.SETTLED -> Unit
    PanelMatter.Phase.UPDATING -> Notice(stringResource(R.string.panel_reply_updating))
    PanelMatter.Phase.INTERRUPTED -> Notice(stringResource(R.string.panel_reply_interrupted))
    PanelMatter.Phase.FAILED -> Notice(stringResource(R.string.panel_reply_failed))
  }
  SourceNotices(matter.sources)
}

/** What the sources' state means for the user; the source, read time and code are one tap away. */
@Composable
private fun SourceNotices(sources: List<PanelSource>) {
  val now = System.currentTimeMillis()
  val notices = sources.mapNotNull { source -> source.notice(now)?.let { source to it } }
  if (notices.isEmpty()) return
  var open by rememberSaveable { mutableStateOf(false) }
  for ((source, message) in notices) {
    val details = listOfNotNull(
      stringResource(source.nameRes),
      source.readAt.takeIf { it > 0 }?.let { stringResource(R.string.panel_source_read_at, moment(it)) },
      source.code.ifEmpty { null },
    ).joinToString(" · ")
    Notice(stringResource(message), details.takeIf { open })
  }
  BasicText(
    stringResource(if (open) R.string.panel_details_hide else R.string.panel_details),
    style = TakuTheme.type.bodySm.copy(color = TakuTheme.colors.textTertiary),
    modifier = Modifier.clickable(role = Role.Button) { open = !open }.padding(vertical = TakuSpacing.xs),
  )
}

@Composable
private fun ContinueButton(detail: PanelDetail, enabled: Boolean) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var opening by remember(detail.panelId) { mutableStateOf(false) }
  var problem by remember(detail.panelId) { mutableStateOf<Int?>(null) }
  TakuButton(
    stringResource(R.string.panel_continue),
    onClick = {
      opening = true
      problem = null
      scope.launch {
        problem = openConversation(context, detail.panelId)
        opening = false
      }
    },
    modifier = Modifier.fillMaxWidth(), style = ButtonStyle.Primary, size = ButtonSize.Medium, enabled = enabled && !opening,
  )
  problem?.let { Notice(stringResource(it)) }
}

/** Null once the conversation is opening, otherwise the message to show. */
@StringRes
private suspend fun openConversation(context: Context, panelId: String): Int? = try {
  val target = withContext(Dispatchers.IO) { PanelConversation.resolve(context.contentResolver, panelId, UUID.randomUUID().toString()) }
  context.startActivity(PanelConversation.intent(context.packageName, target))
  null
} catch (cancelled: CancellationException) {
  throw cancelled
} catch (failure: Exception) {
  Log.w("TakuPanelPage", "cannot open the conversation of panel $panelId", failure)
  if ((failure as? PanelTargetException)?.code == PanelConversation.SOURCE_THREAD_NOT_FOUND) R.string.panel_thread_unavailable
  else R.string.panel_continue_failed
}

@Composable
private fun sourceText(detail: PanelDetail): String? = when (detail.sourceState) {
  "current" -> null
  "offline" -> listOfNotNull(stringResource(R.string.panel_offline), detail.sourceObservedAt.takeIf { it > 0 }?.let { moment(it) }).joinToString(" · ")
  "thread-unavailable" -> stringResource(R.string.panel_thread_unavailable)
  else -> withCode(stringResource(R.string.panel_no_source), detail.sourceCode)
}

@Composable
private fun rejectedUpdateText(detail: PanelDetail): String =
  if (detail.updateCode == "PANEL_UPDATE_AMBIGUOUS") stringResource(R.string.panel_update_ambiguous)
  else withCode(stringResource(R.string.panel_update_failed), detail.updateCode)

private fun withCode(text: String, code: String) = if (code.isEmpty()) text else "$text ($code)"

@Composable
private fun moment(at: Long): String = DateUtils.formatDateTime(LocalContext.current, at,
  DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_NO_YEAR)

@Composable
private fun PanelText(text: String) = BasicText(text, style = TakuTheme.type.bodyMd)

@Composable
private fun RetryButton(onRetry: () -> Unit) =
  TakuButton(stringResource(R.string.panel_retry), onRetry, Modifier.fillMaxWidth(), ButtonStyle.Primary, ButtonSize.Medium)

@Composable
private fun Notice(text: String, details: String? = null) {
  val style = TakuTheme.type.bodySm
  Column(
    verticalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
    modifier = Modifier.fillMaxWidth()
      .clip(RoundedCornerShape(TakuRadius.lg))
      .background(TakuTheme.colors.fillSubtle)
      .padding(horizontal = TakuSpacing.md, vertical = TakuSpacing.sm)
      .semantics { liveRegion = LiveRegionMode.Polite },
  ) {
    BasicText(text, style = style.copy(color = TakuTheme.colors.textSecondary))
    if (details != null) BasicText(details, style = style.copy(color = TakuTheme.colors.textTertiary))
  }
}

/** The page title: Heading/xl with 16 × 12 dp padding. */
@Composable
private fun PanelTitle(title: String) {
  BasicText(
    title.ifBlank { stringResource(R.string.panel_untitled) },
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
