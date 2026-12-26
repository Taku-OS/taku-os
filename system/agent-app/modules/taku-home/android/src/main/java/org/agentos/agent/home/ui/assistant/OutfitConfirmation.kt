package org.agentos.agent.home.ui.assistant

import android.graphics.BitmapFactory
import android.graphics.Rect
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.CharacterTryOnPhase
import org.agentos.agent.home.assistant.CharacterTryOnState
import org.agentos.agent.home.assistant.TryOnMode
import org.agentos.agent.home.assistant.OutfitChoice
import org.agentos.agent.home.assistant.OutfitSelection
import org.agentos.agent.home.design.TakuRadius
import org.agentos.agent.home.design.TakuSize
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.ui.onboarding.IslandButton
import org.agentos.agent.home.ui.onboarding.IslandButtonStyle
import kotlin.math.roundToInt

private data class OutfitPreview(val image: ImageBitmap, val area: Rect, val initial: OutfitSelection)

private fun preview(analysis: GarmentDetector.Analysis, bytes: ByteArray, state: CharacterTryOnState): OutfitPreview? {
  val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
  if (minOf(image.width, image.height) < OutfitSpan.MIN_EDGE) return null
  val area = GarmentDetector.area(image)
  val initial = state.selection ?: if (state.mode == TryOnMode.Character) {
    OutfitSelection(image.width, image.height, area.left, area.top, area.right, area.bottom, OutfitChoice.Automatic)
  } else analysis.select(image.width, image.height, area, state.target)
  return OutfitPreview(image.asImageBitmap(), area, initial)
}

@Composable
internal fun OutfitConfirmation(
  session: AssistantSession,
  state: CharacterTryOnState,
  cancel: () -> Unit,
  confirm: (Rect) -> Unit,
) {
  when (state.phase) {
    // The system island owns the compact progress UI, including while detection finishes.
    CharacterTryOnPhase.Checking, CharacterTryOnPhase.Starting -> return
    CharacterTryOnPhase.Failed -> {
      OutfitFailure(state.message, cancel)
      return
    }
    CharacterTryOnPhase.Confirming -> Unit
  }

  if (state.mode == TryOnMode.Choose) {
    OutfitPanel(outside = cancel) {
      BasicText(state.title, style = TakuTheme.type.bodyXl.copy(color = TakuTheme.colors.islandTextStrong))
      for ((mode, text) in listOf(TryOnMode.Outfit to "An outfit", TryOnMode.Character to "A character’s costume",
        TryOnMode.Meeting to "A look for a meeting or call")) {
        OutfitActions(text, { session.chooseTryOn(state.requestId, mode) })
      }
      OutfitActions("Cancel", cancel)
    }
    return
  }
  if (state.meetingBrief != null) {
    OutfitPanel(outside = cancel) {
      BasicText(state.title, style = TakuTheme.type.bodyXl.copy(color = TakuTheme.colors.islandTextStrong))
      BasicText(state.meetingBrief, style = TakuTheme.type.bodyLg.copy(color = TakuTheme.colors.islandText))
      BasicText("Try on generates an outfit image in the cloud. Charges may apply. You’ll review it before the camera turns on.",
        style = TakuTheme.type.bodyMd.copy(color = TakuTheme.colors.islandText))
      OutfitActions("Not now", cancel, "Try on") { session.confirmMeetingSuggestion(state.requestId) }
    }
    return
  }
  val requestId = state.requestId
  var frame by remember { mutableStateOf<OutfitPreview?>(null) }
  // On rotation the session retains the user selection. Never replace it with a second detection.
  var editing by rememberSaveable { mutableStateOf(false) }
  LaunchedEffect(requestId) {
    val result = try {
      session.outfitImage(requestId)?.let { (bytes, analysis) ->
        try { withContext(Dispatchers.Default) { preview(analysis, bytes, state) } }
        finally { bytes.fill(0) }
      }
    } catch (cancelled: CancellationException) {
      throw cancelled
    } catch (_: Exception) {
      null
    }
    frame = result
    ignoreStaleCard {
      if (result == null) session.outfitImageFailed(requestId)
      else session.initializeOutfit(requestId, result.initial)
    }
  }
  val source = frame ?: return
  // Wait for the session's validated selection before enabling any action.
  val selection = state.selection ?: return
  val required = selection.choice == OutfitChoice.Required
  val view = LocalView.current
  DisposableEffect(requestId, required) {
    val observer = view.viewTreeObserver
    val visible = Runnable { android.util.Log.i("TakuOutfit", if (required) "picker frame committed" else "confirmation frame committed") }
    if (android.os.Build.VERSION.SDK_INT >= 29) observer.registerFrameCommitCallback(visible)
    onDispose {
      if (android.os.Build.VERSION.SDK_INT >= 29 && observer.isAlive) observer.unregisterFrameCommitCallback(visible)
    }
  }

  val crop = Rect(selection.left, selection.top, selection.right, selection.bottom)
  if (editing || required) {
    val picking = !editing && selection.candidates.isNotEmpty()
    var draft by rememberSaveable(crop, picking) { mutableStateOf(crop) }
    fun back() {
      if (editing) editing = false else cancel()
    }
    fun choose(rect: Rect) {
      ignoreStaleCard { session.selectOutfit(requestId, rect) }
      editing = false
    }
    BackHandler(onBack = ::back)
    OutfitPanel(
      reset = if (picking) null else ({ draft = crop }),
      editor = { panelHeight ->
        OutfitEditor(source.image, source.area, crop, draft, panelHeight,
          if (picking) selection.candidates else emptyList(), state.target.noun, ::choose) { draft = it }
      },
    ) {
      val title = if (picking) "Tap the item you’d like to try on." else "Drag the corners to fit the item."
      BasicText(title, style = TakuTheme.type.bodyXl.copy(color = TakuTheme.colors.islandText))
      OutfitActions("Cancel", ::back, if (picking) "Select manually" else "Use crop") {
        if (picking) editing = true else choose(draft)
      }
    }
    return
  }

  OutfitPanel(outside = cancel) {
    OutfitItem(state.title, source.image, crop) { editing = true }
    Spacer(Modifier.height(TakuSpacing.md))
    if (state.mode == TryOnMode.Character) BasicText("Costume and accessories only. Keep your identity.",
      style = TakuTheme.type.bodyMd.copy(color = TakuTheme.colors.islandText))
    BasicText("Cloud AI uses this image and your front camera video for up to 60 seconds. Charges may apply.",
      style = TakuTheme.type.bodyMd.copy(color = TakuTheme.colors.islandText, lineBreak = LineBreak.Heading))
    OutfitActions("Not now", cancel, "Try on") { confirm(Rect(crop)) }
  }
}

/** Keep the original app visible except when precise selection requires the frozen frame. */
@Composable
private fun OutfitPanel(
  outside: (() -> Unit)? = null,
  reset: (() -> Unit)? = null,
  editor: (@Composable (Int) -> Unit)? = null,
  content: @Composable ColumnScope.() -> Unit,
) {
  BoxWithConstraints(Modifier.fillMaxSize()) {
    var panelHeight by remember { mutableIntStateOf(0) }
    if (outside != null) {
      Box(Modifier.fillMaxSize().pointerInput(outside) { detectTapGestures { outside() } })
    }
    if (editor != null && panelHeight > 0) editor(panelHeight)
    val density = LocalDensity.current
    val bottom = with(density) { maxOf(WindowInsets.ime.getBottom(this), WindowInsets.navigationBars.getBottom(this)).toDp() }
    val available = (maxHeight - bottom - TakuSpacing.xl).coerceAtLeast(96.dp)
    TopIslandPanel(
      Modifier.align(Alignment.TopCenter).widthIn(max = 560.dp)
        .onSizeChanged { panelHeight = it.height }.pointerInput(Unit) { detectTapGestures {} },
      cap = if (editor == null) available else minOf(available, maxHeight * .6f),
      trailing = {
        if (reset != null) BasicText("Reset", Modifier.clickable(role = Role.Button, onClick = reset)
          .padding(horizontal = TakuSpacing.sm, vertical = TakuSpacing.xs),
          style = TakuTheme.type.bodyLgMedium.copy(color = TakuTheme.colors.islandTextStrong))
      },
    ) {
      Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = TakuSpacing.lg), content = content)
    }
  }
}

@Composable
private fun OutfitItem(title: String, image: ImageBitmap, crop: Rect, adjust: () -> Unit) {
  val c = TakuTheme.colors
  val type = TakuTheme.type
  Row(
    Modifier.fillMaxWidth().clip(RoundedCornerShape(TakuRadius.lg)).clickable(role = Role.Button, onClick = adjust),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    // Keep the entire approved region visible, including narrow items from a group shot.
    Box(Modifier.height(70.dp), contentAlignment = Alignment.Center) {
      Canvas(Modifier.widthIn(max = 60.dp).aspectRatio(crop.width().toFloat() / crop.height())
        .clip(RoundedCornerShape(TakuRadius.lg)).semantics { contentDescription = "Selected image" }) {
        drawImage(image, srcOffset = IntOffset(crop.left, crop.top), srcSize = IntSize(crop.width(), crop.height()),
          dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
      }
    }
    Column {
      BasicText(title, style = type.bodyXl.copy(color = c.islandTextStrong))
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TakuSpacing.xxs)) {
        BasicText("Adjust crop", style = type.bodyMdMedium.copy(color = c.islandTextMuted))
        Canvas(Modifier.size(TakuSize.iconSm)) {
          val end = Offset(size.width * .625f, center.y)
          for (y in listOf(.29f, .71f)) {
            drawLine(c.islandTextMuted, Offset(size.width * .375f, size.height * y), end,
              strokeWidth = size.width / 12f, cap = StrokeCap.Round)
          }
        }
      }
    }
  }
}

@Composable
private fun OutfitActions(secondary: String, back: () -> Unit, primary: String? = null, next: () -> Unit = {}) {
  Row(Modifier.fillMaxWidth().padding(top = TakuSpacing.lg), horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm)) {
    IslandButton(secondary, IslandButtonStyle.Secondary, enabled = true, onClick = back)
    if (primary != null) IslandButton(primary, IslandButtonStyle.Primary, enabled = true, onClick = next)
  }
}

@Composable
private fun OutfitFailure(message: String?, cancel: () -> Unit) {
  val (title, detail) = when {
    message == "I couldn’t read this photo." -> message to "Open a larger image and ask me to try it on again."
    message == null -> "Try-on couldn’t start." to "Open the photo and ask me to try it on again."
    message.contains("expired", ignoreCase = true) ->
      "This selection expired." to "Open the photo and ask me to try it on again."
    message.contains("Install or update") ->
      "Try-on isn’t available." to "Install or update Taku Try-On, then come back to this photo."
    else -> "Try-on couldn’t start." to message.ifBlank { "Open the photo and ask me to try it on again." }
  }
  OutfitPanel(outside = cancel) {
    val ink = TakuTheme.colors.islandText
    BasicText(title, style = TakuTheme.type.bodyXl.copy(color = ink))
    BasicText(detail, Modifier.padding(top = 6.dp), style = TakuTheme.type.bodyLg.copy(color = ink))
    OutfitActions("Close", cancel)
  }
}
