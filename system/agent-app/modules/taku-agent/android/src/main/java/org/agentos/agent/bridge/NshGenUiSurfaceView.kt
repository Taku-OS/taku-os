package org.agentos.agent.bridge

import android.content.Context
import android.graphics.Rect
import android.view.ViewParent
import android.view.ViewTreeObserver
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.viewevent.EventDispatcher
import expo.modules.kotlin.views.ExpoView
import org.agentos.agent.shared.nsh.ChatWindowGround
import org.agentos.agent.shared.nsh.FeedCardActions
import org.agentos.agent.shared.nsh.NshGenUiHostView
import org.agentos.agent.shared.nsh.NshProject
import org.agentos.agent.shared.nsh.NshSurface
import org.agentos.agent.shared.nsh.groundInChat

/** Chat's React Native handle on [NshGenUiHostView]: props in, mount and height events out. */
class NshGenUiSurfaceView(context: Context, appContext: AppContext) : ExpoView(context, appContext), NshGenUiHostView.Listener {
  val onMountStatus by EventDispatcher()
  val onContentSize by EventDispatcher()
  val onCardLongPress by EventDispatcher()

  var presentationRef = ""
  var artifactKey = ""
  var projectId = ""
  var projectRevision = 1.0
  var buildId = ""
  var surfaceKind = ""
  var paramsJson = ""
  var grantsJson = ""
  /** Chat's own appearance setting. */
  var chatDark = false
  /** The color of the frame the conversation draws around a card of its own, which the card stands on; 0 for none. */
  var frameColor = 0
  /** Something over the conversation has it in the background, where the window blurs it: the card is its picture there. */
  var concealed = false
  /** The card is shown as a picture alone, see [NshGenUiHostView.still]. */
  var still = false
  /**
   * Whether a long press on the card is the conversation's, which opens its menu on the reply. The card's own window has
   * the whole touch, so it tells of that, and nothing in the card is pressed any more.
   */
  var reportsLongPress = false

  private val host = NshGenUiHostView(context)
  private val touches = object : NshGenUiHostView.Touches {
    override fun onTap() = Unit
    override fun onLongPress() = onCardLongPress(mapOf("presentationRef" to presentationRef))
  }
  private val onWindowPainted: () -> Unit = ::update
  private val surface get() = NshSurface.of(surfaceKind)
  private var edges: EdgeBlurView? = null
  /**
   * The conversation blurs and fades under the title row and the composer. The card is a layer of its own and ends there.
   * Panels blurs its edges too, but its cards are scaled down in their tiles, where the rows of the one are not the other's.
   */
  private val endAtTheEdges = ViewTreeObserver.OnPreDrawListener {
    edges?.takeIf { surface == NshSurface.CHAT }?.let { edges ->
      val top = Rect().also { edges.offsetDescendantRectToMyCoords(this, it) }.top
      host.showRows(edges.sharpFrom - top, edges.sharpTo - top)
    }
    true
  }

  init {
    addView(host, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    ChatWindowGround.follow(onWindowPainted)
    edges = generateSequence(parent, ViewParent::getParent).filterIsInstance<EdgeBlurView>().firstOrNull()
    // Before the host's own, which the platform attaches next: it cuts the card off in the frame that is about to be drawn.
    viewTreeObserver.addOnPreDrawListener(endAtTheEdges)
    update()
  }

  override fun onDetachedFromWindow() {
    ChatWindowGround.unfollow(onWindowPainted)
    viewTreeObserver.removeOnPreDrawListener(endAtTheEdges)
    edges = null
    super.onDetachedFromWindow()
  }

  /** Applies the props React just set, together, over the window's present color. */
  fun update() {
    if (presentationRef.isEmpty() || artifactKey.isEmpty()) return host.clear()
    host.listener = this
    host.actions = FeedCardActions.forPresentation(context, presentationRef)
    // Before the card is mounted, which is when its window learns whom to tell.
    host.touches = touches.takeIf { reportsLongPress }
    host.concealed = concealed
    host.still = still
    if (surface != NshSurface.CHAT) host.visiblePart = null
    host.show(
      NshProject(
        presentationRef = presentationRef,
        artifactKey = artifactKey,
        projectId = projectId.ifBlank { "taku.genui" },
        projectRevision = projectRevision.toLong().coerceAtLeast(1L),
        paramsJson = paramsJson.ifBlank { "{}" },
        buildId = buildId,
      ),
      surface,
      surface.groundInChat(chatDark, systemDark = context.applicationContext.resources.configuration.isNightModeActive, frame = frameColor),
      grantsJson,
    )
  }

  override fun onMounted(presentationRef: String, mountId: String) =
    onMountStatus(mapOf("status" to "mounted", "presentationRef" to presentationRef, "mountId" to mountId))

  override fun onFailed(presentationRef: String, code: String, message: String?) =
    onMountStatus(buildMap {
      put("status", "failed")
      put("code", code)
      message?.let { put("message", it) }
      put("presentationRef", presentationRef)
    })

  override fun onWaiting(presentationRef: String) =
    onMountStatus(mapOf("status" to "waiting", "presentationRef" to presentationRef))

  override fun onContentHeight(presentationRef: String, heightDp: Int) =
    onContentSize(mapOf("height" to heightDp, "presentationRef" to presentationRef))
}
