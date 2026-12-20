package org.agentos.agent.home.panels

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.util.JsonReader
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.StringReader
import kotlinx.coroutines.delay
import org.agentos.agent.home.design.GlassSurface
import org.agentos.agent.home.design.TakuMotion
import org.agentos.agent.home.design.TakuSize
import org.agentos.agent.home.design.TakuSpacing
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.design.rememberAppear
import org.agentos.agent.home.design.staggeredAppear
import org.agentos.live.panel.DraftHtml
import org.agentos.live.panel.DraftShell
import org.json.JSONObject
import org.json.JSONTokener

/** The header scrolls with the document. The hint has its own space above the AI entry. */
@Composable
fun LivePanelPage(panelId: String, mounted: Boolean, top: Dp, bottom: Dp, modifier: Modifier = Modifier) {
  val panels by LivePanels.state.collectAsState()
  val panel = panels.firstOrNull { it.id == panelId } ?: return
  key(panelId, mounted) {
    var generation by remember { mutableIntStateOf(0) }
    val document = remember(panel.built != null, generation) { Document(panelId) { generation++ } }
    val appear = rememberAppear(panelId)
    var headerHeight by remember { mutableIntStateOf(0) }
    var previous by remember { mutableStateOf(if (panel.writing) panel.built?.let(DraftHtml::markup) else panel.draft) }
    var wasWriting by remember { mutableStateOf(panel.writing) }
    var undo by remember { mutableStateOf(false) }

    LaunchedEffect(panel.writing, panel.draft) {
      undo = false
      if (panel.writing) {
        wasWriting = true
      } else {
        // The first streamed fragment has no earlier revision to undo.
        undo = wasWriting && !previous.isNullOrEmpty() && previous != panel.draft
        previous = panel.draft
        wasWriting = false
        if (undo) {
          delay(5000)
          undo = false
        }
      }
    }

    Box(modifier.fillMaxSize().padding(bottom = bottom)) {
      if (mounted && headerHeight > 0) {
        val start = with(LocalDensity.current) { headerHeight.toDp() }
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
          Box(Modifier.weight(1f)) {
            // Only a change of security context or a full reload creates a new WebView.
            key(document) {
              PanelContent(document, panel, start)
            }
          }
          Row(
            Modifier.padding(horizontal = TakuSpacing.gutter, vertical = TakuSpacing.sm)
              .staggeredAppear(appear, 1),
            horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            if (panel.built != null) {
              val hint = document.label?.let { "已选「${it.replace('「', '『').replace('」', '』')}」，说说怎么改" }
                ?: "长按想修改的地方，再说怎么改"
              GlassSurface(null, Modifier.weight(1f, fill = false).press(document::clear), CircleShape, TakuTheme.colors.surfaceRaised) {
                Crossfade(hint, animationSpec = TakuMotion.scrim(), label = "Panel hint") {
                  BasicText(it, Modifier.padding(horizontal = TakuSpacing.md, vertical = TakuSpacing.sm),
                    style = TakuTheme.type.bodyMd, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
              }
            }
            Reveal(undo) {
              Action("撤销", destructive = false) {
                if (undo && !panel.writing) {
                  undo = false
                  document.clear()
                  LivePanels.listener?.pressed(panelId, "undo")
                }
              }
            }
          }
        }
      }

      PanelHeader(panel, document, Modifier.fillMaxWidth()
        .onSizeChanged { headerHeight = it.height }
        .graphicsLayer { translationY = -document.scroll.coerceAtMost(headerHeight).toFloat() }
        .padding(top = top)
        .staggeredAppear(appear, 0, from = 0.97f))
    }
  }
}

@Composable
private fun Modifier.press(tap: () -> Unit, hold: (() -> Unit)? = null): Modifier {
  val source = remember { MutableInteractionSource() }
  val pressed by source.collectIsPressedAsState()
  val scale by animateFloatAsState(if (pressed) .95f else 1f, TakuMotion.settle(), label = "Panel press")
  return graphicsLayer { scaleX = scale; scaleY = scale }
    .combinedClickable(interactionSource = source, indication = null, onLongClick = hold, onClick = tap)
}

@Composable
private fun Reveal(visible: Boolean, content: @Composable () -> Unit) {
  AnimatedVisibility(
    visible,
    enter = fadeIn(TakuMotion.scrim()) + scaleIn(TakuMotion.appear(), initialScale = .92f),
    exit = fadeOut(TakuMotion.scrim()) + scaleOut(TakuMotion.settle(), targetScale = .95f),
  ) { content() }
}

@Composable
private fun Action(text: String, destructive: Boolean, tap: () -> Unit) {
  val colors = TakuTheme.colors
  GlassSurface(null, Modifier.press(tap), CircleShape, if (destructive) colors.surfaceCard else colors.surfaceInverse) {
    Box(Modifier.heightIn(min = TakuSize.control).padding(horizontal = TakuSpacing.lg), contentAlignment = Alignment.Center) {
      BasicText(text, style = TakuTheme.type.bodyMdMedium.copy(
        color = if (destructive) colors.accentDestructive else colors.textOnInverse,
      ), maxLines = 1)
    }
  }
}

@Composable
private fun PanelHeader(panel: LivePanel, document: Document, modifier: Modifier) {
  var deleting by remember { mutableIntStateOf(0) }
  LaunchedEffect(deleting) {
    if (deleting != 0) {
      delay(4000)
      deleting = 0
    }
  }
  Row(
    modifier.padding(TakuSpacing.gutter).heightIn(min = TakuSize.control),
    horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm, Alignment.CenterHorizontally),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    BasicText(
      panel.title.ifBlank { "Panel" },
      modifier = Modifier.weight(1f, fill = false).semantics { heading() }
        .press(document::clear) {
          document.clear()
          deleting++
        },
      style = TakuTheme.type.bodyXlMedium,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
    val busy = panel.writing || panel.building
    Reveal(busy || panel.built == null && panel.draft.isNotBlank()) {
      GlassSurface(null, Modifier.press(document::clear), CircleShape, TakuTheme.colors.surfaceRaised) {
        Row(
          Modifier.padding(horizontal = TakuSpacing.md, vertical = TakuSpacing.xs),
          horizontalArrangement = Arrangement.spacedBy(TakuSpacing.sm),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          if (busy) {
            val dot = remember { Animatable(1f) }
            LaunchedEffect(dot) {
              while (true) {
                dot.animateTo(.35f, TakuMotion.settle())
                delay(100)
                dot.animateTo(1f, TakuMotion.settle())
                delay(100)
              }
            }
            Spacer(Modifier.size(TakuSpacing.xs + TakuSpacing.xxs).graphicsLayer { alpha = dot.value }
              .background(TakuTheme.colors.accentSend, CircleShape))
          }
          BasicText(if (busy || panel.built != null) "更新中" else "未生效",
            style = TakuTheme.type.bodySm.copy(color = TakuTheme.colors.textTertiary))
        }
      }
    }
    Reveal(deleting != 0) {
      Action("删除面板", destructive = true) {
        if (deleting != 0) {
          deleting = 0
          // Outside a live session nobody is shaping panels, and removing one needs nobody.
          LivePanels.listener?.pressed(panel.id, "close") ?: LivePanels.remove(panel.id)
        }
      }
    }
  }
}

private class Document(val panelId: String, val reload: () -> Unit) {
  var scroll by mutableIntStateOf(0)
  var label by mutableStateOf<String?>(null)
  var clearSelection: (() -> Unit)? = null
  fun clear() { clearSelection?.invoke() }
}

@Composable
private fun PanelContent(document: Document, panel: LivePanel, top: Dp) {
  AndroidView(
    factory = { context ->
      if (panel.built == null) DraftView(context, document)
      else BuiltView(context, document, panel.built)
    },
    update = { view ->
      view.insets(top, TakuSpacing.sm)
      when (view) {
        is DraftView -> view.show(panel.draft, panel.writing, panel.building)
        is BuiltView -> view.show(panel)
      }
    },
    onRelease = { it.release() },
    modifier = Modifier.fillMaxSize(),
  )
}

@SuppressLint("SetJavaScriptEnabled")
private fun WebView.closedOff() {
  setBackgroundColor(Color.TRANSPARENT)
  overScrollMode = WebView.OVER_SCROLL_NEVER
  settings.apply {
    javaScriptEnabled = true
    blockNetworkLoads = true
    allowFileAccess = false
    allowContentAccess = false
    setGeolocationEnabled(false)
    setSupportZoom(false)
    if (Build.VERSION.SDK_INT >= 26) safeBrowsingEnabled = false
  }
}

/** Stays on the page it was given: a link or a form in a panel leads nowhere. */
private open class Staying : WebViewClient() {
  override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
}

private abstract class PanelView(context: Context, protected val document: Document) : WebView(context) {
  protected var released = false
    private set
  protected var loaded = false
    private set
  private var started = false
  private var topInset = 0f
  private var bottomInset = 0f

  protected abstract val page: String

  init {
    closedOff()
    setOnScrollChangeListener { _, _, y, _, _ -> document.scroll = y }
    webViewClient = object : Staying() {
      override fun onPageFinished(page: WebView, url: String?) {
        pageReady()
      }
    }
    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
      if (!released && width > 0 && height > 0) {
        if (!started) loadPanel()
        postInvalidateOnAnimation()
      }
    }
  }

  private fun loadPanel() {
    started = true
    // Give even a built script the measured viewport and insets on its first layout.
    val padding = "padding-top:${topInset}px;padding-bottom:${bottomInset}px"
    val html = page.replaceFirst("<body>", "<body style=\"$padding\">")
    loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    postDelayed(fallback, 1000L)
  }

  // Draft also signals readiness directly. A late navigation still gets its normal render.
  protected fun pageReady() {
    if (!started || released || loaded) return
    loaded = true
    applyInsets()
    render()
    postVisualStateCallback(0, object : VisualStateCallback() {
      override fun onComplete(requestId: Long) {
        if (released) return
        removeCallbacks(fallback)
        postInvalidateOnAnimation()
      }
    })
  }

  private val fallback = Runnable {
    if (!released) {
      if (!loaded) render()
      postInvalidateOnAnimation()
    }
  }

  protected open fun render() {}

  fun insets(top: Dp, bottom: Dp) {
    if (topInset == top.value && bottomInset == bottom.value) return
    topInset = top.value
    bottomInset = bottom.value
    if (loaded) applyInsets()
  }

  private fun applyInsets() {
    evaluateJavascript(
      "document.body.style.paddingTop='${topInset}px';document.body.style.paddingBottom='${bottomInset}px'",
    ) { if (!released) postInvalidateOnAnimation() }
  }

  open fun release() {
    released = true
    removeCallbacks(fallback)
    destroy()
  }
}

@SuppressLint("ViewConstructor")
private class DraftView(context: Context, document: Document) : PanelView(context, document) {
  private val main = Handler(Looper.getMainLooper())
  private var latest: Triple<String, Boolean, Boolean>? = null

  init {
    addJavascriptInterface(Host(), DraftShell.HOST)
  }

  override val page get() = DraftShell.PAGE

  fun show(html: String, writing: Boolean, building: Boolean) {
    val next = Triple(html, writing, building)
    if (next == latest) return
    latest = next
    if (loaded) render()
  }

  override fun render() {
    val (html, writing, building) = latest ?: return
    evaluateJavascript("window.Draft?.render(${JSONObject.quote(html)},$writing,$building)") {
      if (!released) postInvalidateOnAnimation()
    }
  }

  /** Called by the page, on a thread of the WebView. Only the page's own script can reach it. */
  private inner class Host {
    @JavascriptInterface
    fun post(message: String) {
      if (message == "ready") main.post { pageReady() }
    }
  }
}

/** A page that runs the model's script never gets the draft's interface. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
private class BuiltView(context: Context, document: Document, fragment: String) : PanelView(context, document) {
  override val page = DraftShell.built(fragment)
  private var current = fragment
  private var writing = false
  private var building = false
  private var picking = false
  private var selection = 0
  private var pending = 0
  private val reload = Runnable { if (!released) document.reload() }

  fun show(panel: LivePanel) {
    val next = panel.built ?: return
    val landed = writing && !panel.writing
    val changed = writing != panel.writing || building != panel.building
    writing = panel.writing
    building = panel.building
    if (landed || next != current) clear()
    if (changed && loaded) render()
    if (current == next) return

    val old = current
    current = next
    if (!loaded || DraftHtml.script(old) != DraftHtml.script(next)) {
      // This runs while Compose is laying the page out. Replacing the view has to wait until it is done.
      removeCallbacks(reload)
      post(reload)
      return
    }
    // A lost callback must not leave stale content indefinitely. Never hide or constrain the live page.
    if (++pending == 1) postDelayed(reload, 1500)
    val patch = DraftShell.patch(JSONObject.quote(DraftHtml.markup(old)), JSONObject.quote(DraftHtml.markup(next)))
    evaluateJavascript(patch) { result ->
      if (released) return@evaluateJavascript
      // Consecutive patches run in order. A later success cannot repair a failed earlier patch.
      if (--pending == 0) removeCallbacks(reload)
      if (result != "true") { removeCallbacks(reload); post(reload) } else postInvalidateOnAnimation()
    }
  }

  override fun render() {
    evaluateJavascript(DraftShell.updating(writing, building || writing && document.label == null), null)
  }

  private fun clear() {
    if (!picking && document.label == null) return
    selection++
    picking = false
    document.label = null
    evaluateJavascript(DraftShell.CLEAR, null)
    LivePanels.listener?.selected(document.panelId, null)
    if (writing) render()
  }

  private fun point(x: Float, y: Float) {
    clear()
    picking = true
    val request = ++selection
    // No zoom and a device-width viewport. MotionEvent and elementFromPoint are both viewport-relative.
    val density = resources.displayMetrics.density
    evaluateJavascript(DraftShell.point(x / density, y / density)) { raw ->
      if (released || request != selection) return@evaluateJavascript
      val picked = decode(raw)
      if (picked == null) {
        clear()
        return@evaluateJavascript
      }
      picking = false
      document.label = picked.second
      LivePanels.listener?.selected(document.panelId, picked.first)
      if (writing) render()
    }
  }

  // evaluateJavascript quotes the JSON string again. Read a flat, bounded payload without recursively
  // parsing objects supplied by the panel. Neither geometry nor a command ever goes to the listener.
  private fun decode(raw: String?): Pair<String, String>? = runCatching {
    if (raw == null || raw.length > DraftShell.MAX_RESULT * 6 + 2 || !raw.startsWith('"')) return null
    val json = JSONTokener(raw).nextValue() as? String ?: return null
    if (json.length > DraftShell.MAX_RESULT) return null
    JsonReader(StringReader(json)).use {
      it.beginObject()
      if (it.nextName() != "html") return null
      val html = it.nextString().take(DraftHtml.MAX_SELECTED)
      if (!html.startsWith('<') || it.nextName() != "label") return null
      html to it.nextString().take(20)
    }
  }.getOrNull()

  // GestureDetector owns tap/slop recognition. Its platform long-press timeout isn't configurable,
  // so arm a shorter timer, cancelled by a drag, a second pointer, the pager or release.
  private var down: MotionEvent? = null
  private var held = false
  private val hold = Runnable {
    val event = down ?: return@Runnable
    if (released) return@Runnable
    held = true
    val x = event.x
    val y = event.y
    event.action = MotionEvent.ACTION_CANCEL
    gestures.onTouchEvent(event)
    super.onTouchEvent(event)
    cancelHold()
    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    point(x, y)
  }

  private fun cancelHold() {
    removeCallbacks(hold)
    down?.recycle()
    down = null
  }

  private val gestures: GestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
    override fun onDown(e: MotionEvent): Boolean {
      cancelHold()
      down = MotionEvent.obtain(e)
      postDelayed(hold, 350)
      return true
    }

    override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
      cancelHold()
      return false
    }

    override fun onSingleTapUp(e: MotionEvent): Boolean {
      clear()
      return false
    }
  }).apply {
    setIsLongpressEnabled(false)
    setOnDoubleTapListener(null)
  }

  init {
    document.clearSelection = ::clear
    setOnLongClickListener { true }
    isLongClickable = false
  }

  override fun showContextMenu() = false
  override fun showContextMenu(x: Float, y: Float) = false

  override fun onDetachedFromWindow() {
    cancelHold()
    super.onDetachedFromWindow()
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (event.actionMasked == MotionEvent.ACTION_DOWN) held = false
    if (held) return true
    gestures.onTouchEvent(event)
    when (event.actionMasked) {
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancelHold()
    }
    // Leave the original event stream and parent interception alone until the hold wins.
    return super.onTouchEvent(event)
  }

  override fun release() {
    cancelHold()
    removeCallbacks(reload)
    clear()
    document.clearSelection = null
    super.release()
  }
}
