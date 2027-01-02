package org.agentos.agent.shared.nsh

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.SurfaceControlViewHost
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.window.InputTransferToken
import org.agentos.genui.CardGround
import org.agentos.genui.InlineRenderContract.ARTIFACT_NOT_FOUND
import org.agentos.genui.InlineRenderContract.ARTIFACT_OUTDATED
import org.agentos.genui.InlineRenderContract.CAPABILITY_VERSION
import org.agentos.genui.InlineRenderContract.KEY_CAPABILITY_VERSION
import org.agentos.genui.InlineRenderContract.KEY_ON_SCREEN
import org.agentos.genui.InlineRenderContract.KEY_REPORTS_TOUCHES
import org.agentos.genui.InlineRenderContract.MOUNT_FAILED
import org.agentos.genui.InlineRenderContract.MSG_CONTENT_SIZE
import org.agentos.genui.InlineRenderContract.MSG_FIRST_FRAME
import org.agentos.genui.InlineRenderContract.MSG_FREE
import org.agentos.genui.InlineRenderContract.MSG_GROUND
import org.agentos.genui.InlineRenderContract.MSG_HOST_ACTION
import org.agentos.genui.InlineRenderContract.MSG_HOST_ACTION_REPLY
import org.agentos.genui.InlineRenderContract.MSG_LONG_PRESS
import org.agentos.genui.InlineRenderContract.MSG_MOUNT
import org.agentos.genui.InlineRenderContract.MSG_MOUNT_ERROR
import org.agentos.genui.InlineRenderContract.MSG_MOUNT_REPLY
import org.agentos.genui.InlineRenderContract.MSG_ON_SCREEN
import org.agentos.genui.InlineRenderContract.MSG_PICTURE
import org.agentos.genui.InlineRenderContract.MSG_PUSH_DATA
import org.agentos.genui.InlineRenderContract.MSG_RELAYOUT
import org.agentos.genui.InlineRenderContract.MSG_RELEASE
import org.agentos.genui.InlineRenderContract.MSG_TAKEN
import org.agentos.genui.CardControl
import org.agentos.genui.InlineRenderContract.MSG_CONTROLS
import org.agentos.genui.InlineRenderContract.MSG_CLICK_CONTROL
import org.agentos.genui.InlineRenderContract.MSG_TAP
import org.agentos.genui.MountIdentity
import org.agentos.genui.UserActivation
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil

/**
 * Shows one compiled NSH project inside this app's window. Chat (through its React Native wrapper),
 * the Feed and Panels all use this view.
 *
 * It binds `org.agentos.nshgenui/.InlineRenderService`, which mounts the project in a non-privileged
 * [SurfaceControlViewHost], and attaches the returned [SurfaceControlViewHost.SurfacePackage] to its
 * [SurfaceView]. [show] is idempotent, so its owner may call it on every update; [clear] ends the session
 * and leaves the view ready for another project, which gets a [SurfaceView] of its own.
 *
 * A project that ends before its first frame never replaces one that worked: [NshMountLedger] decides
 * when the project itself is to blame, [NshReceipts] tells Taku Assistant, and the view shows the version
 * it is given back, if there is one.
 *
 * The card's layer lies below the window, where nothing the window does to its own content reaches it. So the view
 * also keeps a picture of the card as it last looked, and draws that in the window wherever the layer is not: where
 * the card is [concealed], around its [visiblePart], and all of it where the card is [still]. What the window blurs,
 * fades, scales or dissolves there has the card in it.
 *
 * A presentation has one session in the render host, and the view that asks last gets it. The one it is taken from
 * shows the picture until the user turns back to it or the presentation is free, and mounts again then.
 */
class NshGenUiHostView(context: Context) : FrameLayout(context) {
  interface Listener {
    /** The project has drawn. Until then, and after [onFailed], the space is the owner's to fill. */
    fun onMounted(presentationRef: String, mountId: String)
    fun onFailed(presentationRef: String, code: String, message: String?)
    /** Nothing is shown for now, and the project is mounted later: it is compiled again, or ended after it had drawn. */
    fun onWaiting(presentationRef: String)
    /** The project ended with [code] before it drew, and the view shows [project], the last version that did, in its place. */
    fun onRolledBack(code: String, project: NshProject) = Unit
    /** The project's natural height at the current width. */
    fun onContentHeight(presentationRef: String, heightDp: Int)
    /** How much of the current width the project's content takes. */
    fun onContentWidth(presentationRef: String, widthDp: Int) = Unit
  }

  /**
   * What the user does to the card as a whole. Its own window takes the touch over as the finger goes down and tells of
   * these; the window around this view only sees a touch that was cancelled.
   */
  interface Touches {
    fun onTap()
    /** The card has let go of the touch: nothing in it is pressed any more. */
    fun onLongPress()
  }

  /** Paints what the window has behind this view where that is a picture, for a [CardGround] without a color. */
  interface Scenery {
    /** On a canvas whose origin is this view's. */
    fun paint(canvas: Canvas)
  }

  private data class Shown(val project: NshProject, val surface: NshSurface, val ground: CardGround, val grantsJson: String) {
    /**
     * What the card's own window paints behind it. A ground that lets something through is what the window around this
     * view has there too, and the hole takes that away: it is painted once, below the card ([groundSurface]), and the
     * card's window has none, so its picture can be laid over the window as it is.
     */
    val behindCard get() = if (Color.alpha(ground.argb) == 255) ground else ground.copy(argb = Color.TRANSPARENT)
    /** Everything but the data and what is behind, which a mounted project takes without mounting again. */
    val mountKey get() = project.copy(paramsJson = "") to surface
  }

  /**
   * One attempt to show the project. Everything that is only valid for it lives here, so ending or
   * replacing the mount also ends its replies' say over this view and the user's touches on it.
   */
  private inner class Mount(val identity: MountIdentity) {
    /** The card's surface is in this view. */
    var attached = false
    var drawn = false
    /** It has drawn and was let out, see [enter]: from here on the user can see and touch it. */
    var entered = false
    /** The render host knows that the user has the card before them. */
    var seen = false
    /** Where the card's own window takes over a gesture, on Android 15 and later. */
    var inputToken: InputTransferToken? = null
    /** Its picture has been asked for, and how often that came to nothing in a row. */
    var pictureAsked = false
    var picturesFailed = 0
    val touches = NshTouchGate(ViewConfiguration.get(context).scaledTouchSlop)
  }

  /**
   * The gesture each window gave to a card last, told by when its finger went down. What a card gives back begins anew
   * wherever the finger is by then, which may be on the card next to it, and stays in the window from there on.
   */
  private object HandedOver {
    private val downTimes = WeakHashMap<View, Long>()
    fun has(window: View, gesture: MotionEvent) = downTimes[window] == gesture.downTime
    fun add(window: View, gesture: MotionEvent) { downTimes[window] = gesture.downTime }
  }

  /** The mounts tried in a row until one succeeds or [MAX_MOUNT_RETRIES] are spent. */
  private class Attempts {
    var retries = 0
    /** Taku Assistant has been told that the project is outdated; asking at every retry would only repeat it. */
    val recompilationRequested = AtomicBoolean()
    /** The owner has been told that the render host answers nobody. */
    var hostAwaited = false
  }

  /** [shown] in place of [refused], which its owner may go on asking for. */
  private class Rollback(val refused: NshProject, val shown: NshProject)

  var listener: Listener? = null
  /** What the shown card may ask Taku to do; null refuses every action. */
  var actions: NshCardActions? = null
  /** Set before [show]: a card is mounted either to tell of these or to keep every touch to itself. */
  var touches: Touches? = null
  /**
   * Whether the user has turned to the page this view is on. On a page that is only near, the project is
   * mounted and drawn ahead, and its entrance waits.
   */
  var pageOnScreen = true
    set(value) {
      if (field == value) return
      field = value
      onSeen()
    }
  private val seen get() = pageOnScreen && isShown

  /**
   * Whether the card is kept out of sight: while the frame around this view comes in or goes, and while something over the
   * whole page has it in the background. Its layer is not the window's: it lies over the holes of the cards around it, and
   * its own hole shows it whole and sharp, whatever blurs the window or is drawn translucent above.
   */
  var concealed = false
    set(value) {
      if (field == value) return
      field = value
      if (!value) enter() else {
        if (mount?.entered == true) conceal()
        wantPicture()
      }
    }

  /**
   * Whether the card is shown as its picture alone: small in a list, where its own layer could be neither scaled nor
   * cut off by what is around it. It is mounted for as long as it takes to have that picture, and nothing in it can be
   * touched: a touch is its owner's.
   */
  var still = false
    set(value) {
      if (field == value) return
      field = value
      if (value) {
        if (mount?.entered == true) conceal()
        if (mount?.drawn == true) askForPicture()
      } else if (mount == null) maybeMount(force = true) else enter()
    }
  /** The user can see and touch the card. */
  private val letOut get() = mount?.entered == true && !concealed && !still

  /**
   * The part of this view that its owner's frames leave to be seen, in its own pixels; null for all of it. A surface is
   * a layer of its own, which is not cut off at a frame Compose clips to: what reaches out of that shows through the hole
   * of whichever card it lies over.
   */
  var visiblePart: Rect? = null
    set(value) {
      if (field == value) return
      field = value
      if (value != null) wantPicture()
      postInvalidateOnAnimation()
    }

  /** Leaves what is between two rows of this view, in its own pixels, as the [visiblePart]. */
  fun showRows(top: Int, bottom: Int) {
    val part = Rect(0, top.coerceAtLeast(0), width, bottom.coerceAtMost(height))
    visiblePart = when {
      part.top == 0 && part.bottom == height -> null
      part.isEmpty -> Rect()
      else -> part
    }
  }

  /** What is behind the shown card; see [sceneryMoved]. */
  var scenery: Scenery? = null
    set(value) {
      if (field === value) return
      field = value
      sceneryMoved()
    }

  private val instanceId = UUID.randomUUID().toString()
  private val mainHandler = Handler(Looper.getMainLooper())
  private var shown: Shown? = null
  /** Where the shown card is drawn, and the card it was made for. */
  private var surfaceView: SurfaceView? = null
  private var surfaceCard: Pair<String, NshSurface>? = null
  private var surfaceReady = false
  /** What the window has a hole for and the card's layer is cut off at. */
  private var opening = NOTHING
  private val semantics = CardAccessibility(context) { id ->
    if (seen && letOut) sendToSession(MSG_CLICK_CONTROL) { putInt("control", id) }
  }.apply { visibility = INVISIBLE }
  private var serviceMessenger: Messenger? = null
  private var connection: Connection? = null
  private var mount: Mount? = null
  private var mountCount = 0L
  private var attempts = Attempts()
  private val reports = NshProjectReports(context.applicationContext.contentResolver)
  private val receipts = NshReceipts.get(context)
  private val ledger = NshMountLedger.get(context)
  private val renderHost = NshRenderHost(context.applicationContext.contentResolver)
  /** The process bound now, once it has said so. */
  @Volatile private var hostInstance: String? = null
  private var retryRunnable: Runnable? = null
  private var rollback: Rollback? = null
  /** The shown project will not be mounted again; only another one is. */
  private var refused = false
  private val firstFrameDeadline = Runnable(::onFirstFrameDeadline)
  /** The card as it last looked and what it was a picture of, see [MSG_PICTURE]. */
  private var picture: Bitmap? = null
  private var pictureOf: Shown? = null
  private var pictureAt = 0L
  private val pictureSoon = Runnable(::askForPicture)
  private val picturePaint = Paint(Paint.FILTER_BITMAP_FLAG)
  private val pictureFrame = Rect()
  /** The mount another view took the presentation from, until that is free or mounted here again. */
  private var taken: MountIdentity? = null
  /** A still card has its picture and needs no session until it shows something else. */
  private val settled get() = still && picture != null && pictureOf == shown

  /**
   * Stands in the window for the card's layer. Over all of it, it hides the hole [surfaceView] cuts in the window until
   * the card has drawn into it, and shows the card's [picture] wherever the card itself is kept out of sight. Around a
   * card that is let out, it shows the picture where the frames around this view cut the layer off. Only this view is
   * animated: the opacity of a surface view below its window changes the hole and not the card in it.
   */
  private val veil = object : View(context) {
    override fun onDraw(canvas: Canvas) {
      // Over all of the card the ground is this view's background; around the card's layer it must leave that free.
      if (!veilCovers) {
        canvas.clipOutRect(opening)
        if (Color.alpha(veilGround) != 0) canvas.drawColor(veilGround)
      } else if (Color.alpha(holeGround) != 0 && !opening.isEmpty) {
        // The hole has taken the window's own ground away, and the card comes in over what it stands on.
        canvas.save()
        canvas.clipRect(opening)
        canvas.drawColor(holeGround)
        canvas.restore()
      }
      scenery?.paint(canvas)
      val card = picture?.takeIf { !it.isRecycled } ?: return
      pictureFrame.set(0, 0, width, height)
      canvas.drawBitmap(card, null, pictureFrame, picturePaint)
    }
  }.apply {
    isClickable = false
    isFocusable = false
    importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    // A pre-draw visibility change must not need another layout pass.
    visibility = INVISIBLE
    layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
  }

  /** Whether the [veil] is over all of the card, or only around what is let out of it. */
  private var veilCovers = true
  /** An opaque ground, which the veil paints wherever it stands for the card. */
  private var veilGround = Color.TRANSPARENT
  /** A ground that lets something through: the window has it already, except in the hole. */
  private var holeGround = Color.TRANSPARENT

  private val replyMessenger = Messenger(object : Handler(Looper.getMainLooper()) {
    override fun handleMessage(msg: Message) = onReply(msg.what, msg.data)
  })

  /** One for each time this view binds, so the one it leaves can end while the next is there already. */
  private inner class Connection : ServiceConnection {
    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
      if (connection !== this) return
      serviceMessenger = Messenger(service)
      hostInstance = null
      worker.execute { hostInstance = renderHost.instance() }
      attempts = Attempts()
      maybeMount(force = true)
    }

    override fun onServiceDisconnected(name: ComponentName?) = onConnectionLost(this, retryDelayMs = 180L)

    override fun onBindingDied(name: ComponentName?) = onConnectionLost(this, retryDelayMs = 250L)
  }

  /** Both in the frame that is about to be drawn, so there is never a hole without the card, or a card beyond its hole. */
  private val openBeforeDraw = ViewTreeObserver.OnPreDrawListener {
    val next = if (letOut) visiblePart ?: Rect(0, 0, width, height) else NOTHING
    semantics.show(if (seen) next else NOTHING)
    if (next != opening) {
      opening = next
      surfaceView?.clipBounds = next
      cropLayer()
      showVeil()
    }
    // What is cut off of a card that changes meanwhile is a picture of it, and no older than a moment.
    if (letOut && visiblePart != null) wantPicture()
    true
  }

  init {
    addView(semantics, LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    addView(veil)
  }

  /**
   * Shows [project]. New data, or another [ground], light or dark, is sent to the mounted project, which goes on
   * showing what it shows until it has drawn that; any other change mounts again, with every retry ahead of it.
   */
  fun show(project: NshProject, surface: NshSurface, ground: CardGround, grantsJson: String = "{}") {
    val replacement = rollback?.takeIf { it.refused.copy(paramsJson = "") == project.copy(paramsJson = "") }?.shown
    if (replacement == null) rollback = null
    display(Shown(replacement ?: project, surface, ground, grantsJson.ifBlank { "{}" }))
  }

  private fun display(next: Shown) {
    val previous = shown
    if (next == previous) return
    if (previous == null || previous.mountKey != next.mountKey) {
      endSession()
      attempts = Attempts()
      refused = false
      taken = null
      forgetPicture()
      shown = next
      placeSurface(next)
      groundSurface()
      conceal()
      maybeMount(force = false)
      return
    }
    shown = next
    if (previous.ground != next.ground) {
      // Not at every shade a card passes as it scrolls over the wallpaper: a new buffer each time would cost frames.
      // One that lets something through is painted here alone, and seldom another: with Chat's appearance.
      if (previous.ground.dark != next.ground.dark || Color.alpha(previous.ground.argb) != Color.alpha(next.ground.argb) ||
        Color.alpha(next.ground.argb) != 255) groundSurface()
      if (mount?.drawn == true) {
        groundVeil(next.ground.argb)
        if (veilCovers) veil.setBackgroundColor(veilGround)
        showVeil()
      } else conceal()
      if (previous.behindCard != next.behindCard) sendToSession(MSG_GROUND, next.behindCard::writeTo)
    }
    if (previous.project.paramsJson != next.project.paramsJson) sendData(next.project.paramsJson)
    // Not for another shade of the ground alone, which a picture that is blurred or small does not tell.
    if (previous.project.paramsJson != next.project.paramsJson || previous.ground.dark != next.ground.dark) pictureOutdated()
    // A still card has no session to send any of it to: it is mounted once more for its new picture.
    if (still && mount == null) maybeMount(force = false)
  }

  /** What [scenery] paints has changed, or this view has moved before it. */
  fun sceneryMoved() {
    veil.invalidate()
    if (mount?.entered == true) groundSurface()
  }

  /** Ends the render session, drops its surface and forgets the project and its callbacks. */
  fun clear() {
    leave()
    removeSurface()
    shown = null
    rollback = null
    listener = null
    actions = null
    touches = null
    scenery = null
    visiblePart = null
    concealed = false
    still = false
    taken = null
    forgetPicture()
  }

  /**
   * A gesture that starts while the card is hidden ends here: neither the card nor what lies behind this view gets it.
   * One that starts where the card is cut off is not on the card, but on what is seen there.
   */
  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    val card = mount?.takeIf { letOut }
    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
      // A picture in a list is touched like the rest of its row.
      if (still) return false
      if (card == null) return true
      if (!opening.contains(event.x.toInt(), event.y.toInt())) return false
    }
    // What a card's window gave back had left the place where it began, and is no tap wherever it ends.
    if (card != null && !HandedOver.has(rootView, event)) card.touches.onTouch(event)
    // Whatever the finger did to the card is done; a gesture handed over ends here as a cancel, with the finger still down.
    if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) pictureOutdated()
    return super.dispatchTouchEvent(event)
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    viewTreeObserver.addOnPreDrawListener(openBeforeDraw)
    if (mount == null) maybeMount(force = true)
  }

  override fun onWindowVisibilityChanged(visibility: Int) {
    super.onWindowVisibilityChanged(visibility)
    if (visibility == View.VISIBLE && isAttachedToWindow && mount == null) maybeMount(force = true)
  }

  /** The user is back at the window whose card another one took, see [onTaken]. */
  override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
    super.onWindowFocusChanged(hasWindowFocus)
    if (hasWindowFocus && taken != null && mount == null && seen && isAttachedToWindow) maybeMount(force = true)
  }

  /** A view that was hidden gave its mount up; see [onFirstFrameDeadline]. */
  override fun onVisibilityAggregated(isVisible: Boolean) {
    super.onVisibilityAggregated(isVisible)
    if (isVisible && isAttachedToWindow && mount == null) maybeMount(force = true) else onSeen()
  }

  /** Tells the mounted project once that it is seen. One given up while nobody saw it is mounted again. */
  private fun onSeen() {
    if (!seen || !isAttachedToWindow) return
    val current = mount ?: return maybeMount(force = true)
    if (current.seen) return
    current.seen = true
    if (!current.drawn) awaitFirstFrame()
    sendToSession(MSG_ON_SCREEN) {}
  }

  override fun onDetachedFromWindow() {
    leave()
    dropSurfacePackage()
    viewTreeObserver.removeOnPreDrawListener(openBeforeDraw)
    super.onDetachedFromWindow()
  }

  /** Only the current mount may change this view; what any other one still sends is let go. */
  private fun onReply(what: Int, data: Bundle) {
    if (what == MSG_MOUNT_REPLY || what == MSG_FIRST_FRAME) ledger.hostHeard()
    // Of a mount that is over, which is why this view waits.
    if (what == MSG_FREE) return onFree(MountIdentity.from(data))
    val current = mount?.takeIf { it.identity == MountIdentity.from(data) }
    if (current == null) {
      data.surfacePackage()?.release()
      if (what == MSG_HOST_ACTION) replyToAction(data.actionRequestId, NshActionReply.refused("CARD_REPLACED", "The card is no longer shown"))
      return
    }
    val ref = current.identity.presentationRef
    when (what) {
      MSG_HOST_ACTION -> {
        pictureOutdated()
        runCardAction(current, data)
      }
      // A card that is hidden by now was touched before that.
      MSG_LONG_PRESS -> if (letOut) touches?.onLongPress()
      MSG_CONTROLS -> {
        val controls = data.getParcelableArrayList("controls", Bundle::class.java).orEmpty().map(CardControl::decode)
        semantics.update(controls)
        surfaceView?.importantForAccessibility = if (controls.isEmpty()) IMPORTANT_FOR_ACCESSIBILITY_AUTO else IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
      }
      MSG_TAP -> {
        pictureOutdated()
        if (letOut) touches?.onTap()
      }
      MSG_CONTENT_SIZE -> {
        pictureOutdated()
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        fun size(key: String, tell: (Int) -> Unit) = data.getInt(key, 0).takeIf { it > 0 }?.let { tell(ceil(it / density).toInt()) }
        size("widthPx") { listener?.onContentWidth(ref, it) }
        size("heightPx") { listener?.onContentHeight(ref, it) }
      }
      MSG_FIRST_FRAME -> if (data.capability >= CAPABILITY_VERSION) onFirstFrame(current)
      MSG_MOUNT_ERROR -> {
        val code = data.getString("code", "RUNTIME_ERROR")
        val message = data.getString("message", "NSH runtime error")
        settleFailure(current, ledger::refused, code, message)
      }
      MSG_MOUNT_REPLY -> onMountReply(current, data)
      MSG_TAKEN -> onTaken(current)
      MSG_PICTURE -> onPicture(current, data)
      // An answer to anything else this view sent, which only matters when the render host has the mount no more.
      else -> when {
        data.getBoolean("ignoredStale") -> onTaken(current)
        !data.getBoolean("ok", true) && data.getString("code") == VIEW_NOT_MOUNTED -> onSessionGone(current)
      }
    }
  }

  /**
   * Another view shows the presentation now: the same Panel is on Home, in the list of Panels and in its detail. This
   * one shows the card's picture, or leaves the space to its owner, until the user turns back to it ([onSeen],
   * [onWindowFocusChanged]) or the other has let go ([onFree]).
   */
  private fun onTaken(current: Mount) {
    val ref = current.identity.presentationRef
    letGo(current)
    taken = current.identity
    if (picture == null) listener?.onWaiting(ref)
  }

  private fun onFree(lost: MountIdentity?) {
    if (lost == null || lost != taken) return
    taken = null
    if (mount == null && seen && isAttachedToWindow) maybeMount(force = true)
  }

  /** The render host ended the session without this view's doing, as when its card was closed there. It is mounted again. */
  private fun onSessionGone(current: Mount) {
    letGo(current)
    if (seen) scheduleMountRetry(REMOUNT_MS)
  }

  private fun onPicture(current: Mount, data: Bundle) {
    current.pictureAsked = false
    val copy = data.getParcelable("picture", Bitmap::class.java)
    if (copy == null) {
      // The card's window had no frame to copy at that moment.
      if (++current.picturesFailed <= MAX_PICTURE_RETRIES && (still || concealed || visiblePart != null)) mainHandler.postDelayed(pictureSoon, PICTURE_RETRY_MS)
      return
    }
    current.picturesFailed = 0
    copy.prepareToDraw()
    picture = copy
    pictureOf = shown
    showVeil()
    if (!still) return
    // All a still card is mounted for. Its owner has the card now, and the render host its memory back.
    listener?.onMounted(current.identity.presentationRef, current.identity.key)
    endSession()
  }

  /** What is seen of the card may be different from here on: its picture is taken anew once that has come to rest. */
  private fun pictureOutdated() {
    pictureAt = 0L
    if (mount?.drawn != true) return
    mainHandler.removeCallbacks(pictureSoon)
    mainHandler.postDelayed(pictureSoon, PICTURE_SETTLE_MS)
  }

  /**
   * The picture is seen in place of the card, or of a part of it. It is taken again when something is known to have
   * changed the card since, and when it is old: a card may change by itself, or under a finger its own window has.
   */
  private fun wantPicture() {
    if (mount?.drawn == true && (pictureAt == 0L || SystemClock.uptimeMillis() - pictureAt >= PICTURE_OLD_MS)) askForPicture()
  }

  private fun askForPicture() {
    mainHandler.removeCallbacks(pictureSoon)
    val current = mount?.takeIf { it.drawn && !it.pictureAsked } ?: return
    current.pictureAsked = true
    // From when it was asked for: what the card does after that is not in it.
    pictureAt = SystemClock.uptimeMillis()
    sendToSession(MSG_PICTURE) {}
  }

  private fun forgetPicture() {
    mainHandler.removeCallbacks(pictureSoon)
    picture = null
    pictureOf = null
    pictureAt = 0L
    showVeil()
  }

  private fun onMountReply(current: Mount, data: Bundle) {
    val ref = current.identity.presentationRef
    val project = shown?.project ?: return
    if (!data.getBoolean("ok", false)) {
      val code = data.getString("code", MOUNT_FAILED)
      val message = data.getString("message", "Unable to mount NSH view")
      if (code == MOUNT_FAILED) return settleFailure(current, ledger::refused, code, message)
      letGo(current)
      if ((code == ARTIFACT_OUTDATED || code == ARTIFACT_NOT_FOUND) && ledger.lost(project) == null) {
        requestRecompilation(project, code, message)
        // The card is only late: it is mounted once it is compiled again.
        if (scheduleMountRetry(delayMs = RECOMPILE_CHECK_MS)) {
          listener?.onWaiting(ref)
          return
        }
      }
      listener?.onFailed(ref, code, message)
      return
    }
    if (data.capability < CAPABILITY_VERSION) {
      // Its first frame proves nothing, so nothing could be said for or against the project.
      data.surfacePackage()?.release()
      endSession()
      refused = true
      listener?.onFailed(ref, "RENDER_HOST_OUTDATED", null)
      return
    }
    val pkg = data.surfacePackage()
    if (pkg == null) {
      letGo(current)
      scheduleMountRetry(delayMs = 150L)
      listener?.onFailed(ref, "NO_SURFACE_PACKAGE", null)
      return
    }
    attempts = Attempts()
    if (Build.VERSION.SDK_INT >= 35) current.inputToken = pkg.inputTransferToken
    surfaceView?.setChildSurfacePackage(pkg)
    current.attached = true
    ledger.attached(project, current.identity.key)
  }

  private fun onFirstFrame(current: Mount) {
    if (current.drawn) return
    current.drawn = true
    mainHandler.removeCallbacks(firstFrameDeadline)
    shown?.project?.let { project ->
      ledger.drawn(project, current.identity.key)
      receipts.send(NshReceipts.Event.DRAWN, project)
    }
    // Once whatever the card plays as it comes in is over.
    mainHandler.removeCallbacks(pictureSoon)
    mainHandler.postDelayed(pictureSoon, if (still) STILL_SETTLE_MS else ENTRANCE_MS + PICTURE_SETTLE_MS)
    enter()
  }

  /**
   * Lets the card out once it has drawn and nothing keeps it out of sight. It makes its entrance once: called back from
   * behind something else it is there at once, with what was before it.
   */
  private fun enter() {
    val current = mount?.takeIf { it.drawn } ?: return
    if (concealed || still) return
    val first = !current.entered
    current.entered = true
    if (scenery != null) groundSurface()
    if (!first) return unveil()
    reveal()
    listener?.onMounted(current.identity.presentationRef, current.identity.key)
  }

  /** What is behind a transparent ground is to be seen, unless [scenery] or the card's picture stands for it. */
  private fun conceal() {
    val ground = shown?.ground?.argb ?: return
    veil.animate().cancel()
    groundVeil(ground)
    veilCovers = true
    veil.setBackgroundColor(veilGround)
    veil.alpha = 1f
    showVeil()
  }

  private fun groundVeil(ground: Int) {
    val opaque = Color.alpha(ground) == 255
    veilGround = if (opaque) ground else Color.TRANSPARENT
    holeGround = if (opaque) Color.TRANSPARENT else ground
  }

  private fun unveil() {
    veil.animate().cancel()
    veilCovers = false
    veil.background = null
    veil.alpha = 1f
    showVeil()
  }

  /** The veil is there for as long as it has something to draw, and drawn again whenever that has changed. */
  private fun showVeil() {
    val draws = if (veilCovers) Color.alpha(veilGround) != 0 || Color.alpha(holeGround) != 0 && !opening.isEmpty || scenery != null || picture != null
    else picture != null && !opening.contains(0, 0, width, height)
    veil.visibility = if (draws) VISIBLE else INVISIBLE
    veil.invalidate()
    postInvalidateOnAnimation()
  }

  /**
   * First goes what stood in for the card, then the veil, so two texts are never read through each other. Where the
   * user turned animations off, the platform gives this no duration and the card is there at once.
   */
  private fun reveal() {
    postInvalidateOnAnimation()
    // A ground that is only painted in the hole is not there before the hole is, in the frame that comes now.
    if (veil.visibility != VISIBLE && Color.alpha(holeGround) == 0) return unveil()
    veil.animate().alpha(0f).setStartDelay(STAND_IN_LEAVES_MS).setDuration(ENTRANCE_MS - STAND_IN_LEAVES_MS).setInterpolator(ENTRANCE_CURVE)
      .withEndAction(::unveil)
  }

  /**
   * Cuts off the layer that holds the card's and the ground below it, along with the frame of the window that is drawn next.
   * The clip bounds of the view alone only cut its hole: the platform applies them to the layer where its flag
   * `clip_surfaceviews` is on, and otherwise makes the layer as large as the view each time that gets another size.
   */
  private fun cropLayer() {
    val view = surfaceView?.takeIf { surfaceReady } ?: return
    val layer = view.surfaceControl?.takeIf(SurfaceControl::isValid) ?: return
    val window = view.rootSurfaceControl ?: return
    SurfaceControl.Transaction().use { window.applyTransactionOnDraw(it.setCrop(layer, if (opening.isEmpty) OUTSIDE else opening)) }
  }

  private fun awaitFirstFrame() {
    mainHandler.removeCallbacks(firstFrameDeadline)
    mainHandler.postDelayed(firstFrameDeadline, FIRST_FRAME_MS)
  }

  /** Counted from when the mount was asked for or seen, so a render host that never answers is noticed too. */
  private fun onFirstFrameDeadline() {
    val current = mount?.takeIf { !it.drawn } ?: return
    // A view nobody sees need not draw, which says nothing about the project. Others may be waiting for it to end.
    if (!seen) return endSession()
    if (current.attached) settleTimeout(current, ledger::failed) else askHost(current)
  }

  private fun settleTimeout(current: Mount, judge: (NshProject, String) -> NshMountLedger.Verdict) =
    settleFailure(current, judge, "FIRST_FRAME_TIMEOUT", "${current.identity.presentationRef} did not draw in $FIRST_FRAME_MS ms")

  /**
   * Asks how the render host is, and to make way for a new one if it hangs. Only then is anything held
   * against the project of [unanswered], the mount it left waiting; without one, it is only asked.
   */
  private fun askHost(unanswered: Mount?) {
    val project = shown?.project ?: return
    val mountId = (unanswered?.identity ?: MountIdentity(project.presentationRef, instanceId, ++mountCount)).key
    val generation = ledger.hostGeneration
    // The process that was given the mount, or the one there is now.
    val instance = hostInstance.takeIf { unanswered != null }
    worker.execute {
      val health = (instance ?: renderHost.instance())?.let { renderHost.restart(it, mountId) } ?: NshRenderHost.Health.UNRESPONSIVE
      mainHandler.post {
        // It may have drawn after all, or been let go of.
        val current = mount?.takeIf { it === unanswered && !it.drawn }
        if (current != null) settleTimeout(current, if (health == NshRenderHost.Health.WELL) ledger::failed else ledger::unanswered)
        ledger.hostSaid(health, generation)
      }
    }
  }

  /** The render host takes no mounts: a new process or its recovery ends that, and one view at a time asks for either. */
  private fun awaitHost(project: NshProject) {
    if (ledger.hostUnresponsive && !attempts.hostAwaited) {
      attempts.hostAwaited = true
      listener?.onWaiting(project.presentationRef)
    }
    if (ledger.hostCheckDue()) askHost(null)
    awaitTurn(HOST_RECOVERY_CHECK_MS)
  }

  /** [current] ended with [code]; [judge] accounts for it and says what becomes of the project. */
  private fun settleFailure(current: Mount, judge: (NshProject, String) -> NshMountLedger.Verdict, code: String, message: String) {
    val project = shown?.project ?: return
    val verdict = if (current.drawn) ledger.rested(project) else judge(project, current.identity.key)
    endSession()
    when (verdict) {
      NshMountLedger.Verdict.REFUSED -> refuse(code, message)
      NshMountLedger.Verdict.REST -> {
        listener?.onWaiting(project.presentationRef)
        scheduleMountRetry(REMOUNT_MS)
      }
      NshMountLedger.Verdict.AGAIN, NshMountLedger.Verdict.KNOWN -> scheduleMountRetry(REMOUNT_MS)
    }
  }

  /** The shown project ended before it drew: the version before it takes its place, or its owner is told. */
  private fun refuse(code: String, message: String) {
    val ended = shown ?: return
    refused = true
    receipts.send(NshReceipts.Event.REFUSED, ended.project, code, message) { answer ->
      mainHandler.post {
        val current = shown?.takeIf { it.mountKey == ended.mountKey } ?: return@post
        val stable = answer?.stable
        if (stable != null) {
          rollback = Rollback(ended.project, stable)
          display(current.copy(project = stable))
          listener?.onRolledBack(code, stable)
        } else {
          listener?.onFailed(ended.project.presentationRef, code, message)
        }
      }
    }
  }

  /** Once for these [attempts], unless Taku Assistant did not take it: then the next answer asks again. */
  private fun requestRecompilation(project: NshProject, code: String, message: String) {
    val requested = attempts.recompilationRequested
    if (!requested.compareAndSet(false, true)) return
    worker.execute {
      when (reports.outdated(project, missing = code == ARTIFACT_NOT_FOUND)) {
        NshProjectReports.Recompilation.UNASKED -> requested.set(false)
        NshProjectReports.Recompilation.COMING -> Unit
        NshProjectReports.Recompilation.IMPOSSIBLE -> mainHandler.post { giveUp(project, code, message) }
      }
    }
  }

  /** Waiting brings [project] no bundle, so its owner has the space at once, now and when the card comes back. */
  private fun giveUp(project: NshProject, code: String, message: String) {
    ledger.lose(project, code)
    if (mount != null || shown?.project?.attemptKey != project.attemptKey) return
    cancelMountRetry()
    listener?.onFailed(project.presentationRef, code, message)
  }

  private val Bundle.capability get() = getInt(KEY_CAPABILITY_VERSION, 1)

  private val Bundle.actionRequestId get() = getString("actionRequestId").orEmpty()

  private fun Bundle.surfacePackage(): SurfaceControlViewHost.SurfacePackage? =
    getParcelable("surfacePackage", SurfaceControlViewHost.SurfacePackage::class.java)

  /**
   * Runs an action the card's script asked for. The script is the card author's code and can ask at
   * any moment, so only the user having just activated this card lets one through.
   */
  private fun runCardAction(card: Mount, data: Bundle) {
    val requestId = data.actionRequestId
    val actionId = data.getString("actionId").orEmpty()
    val valuesJson = data.getString("valuesJson").orEmpty().ifBlank { "{}" }
    val handler = actions
    if (handler == null || actionId.isEmpty()) {
      replyToAction(requestId, NshActionReply.refused("ACTION_UNSUPPORTED", "No host action handler for ${card.identity.presentationRef}"))
      return
    }
    if (!card.entered || !card.touches.admit(UserActivation.from(data))) {
      replyToAction(requestId, NshActionReply.refused("USER_GESTURE_REQUIRED", "A card action needs the user's touch on the card"))
      return
    }
    worker.execute {
      val reply = runCatching { handler.run(actionId, valuesJson) }
        .getOrElse { NshActionReply.refused("ACTION_FAILED", it.message ?: "Action dispatch failed") }
      mainHandler.post { replyToAction(requestId, reply) }
    }
  }

  private fun replyToAction(requestId: String, reply: NshActionReply) = send(MSG_HOST_ACTION_REPLY) {
    putString("actionRequestId", requestId)
    putBoolean("ok", reply.ok)
    putString("code", reply.code)
    putString("message", reply.message)
    putString("resultJson", reply.resultJson)
  }

  /** Gives the gesture that just started to the card's own window; false keeps it in this one. */
  private fun handGestureTo(card: Mount): Boolean {
    if (Build.VERSION.SDK_INT < 35) return false
    val hostToken = surfaceView?.rootSurfaceControl?.inputTransferToken ?: return false
    val childToken = card.inputToken ?: return false
    return runCatching {
      context.getSystemService(WindowManager::class.java)?.transferTouchGesture(hostToken, childToken) == true
    }.getOrDefault(false)
  }

  /**
   * Gives [card] a surface view nobody else has drawn in. One that is attached again for another card keeps
   * cropping its layer to the size of the card before, on Android 16 and later, and leaves the rest black.
   */
  private fun placeSurface(card: Shown) {
    val owner = card.project.presentationRef to card.surface
    if (owner == surfaceCard) return
    removeSurface()
    surfaceCard = owner
    val placed = newSurface()
    surfaceView = placed
    opening = NOTHING
    placed.clipBounds = NOTHING
    addView(placed, 0)
    // React Native lets no layout request through, and the size of this view may never change again.
    if (width > 0 && height > 0) {
      placed.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
      placed.layout(0, 0, width, height)
    }
  }

  private fun removeSurface() {
    val removed = surfaceView ?: return
    dropSurfacePackage()
    // Forgotten first, so what it still reports on its way out is not taken for the next one's.
    surfaceView = null
    surfaceCard = null
    surfaceReady = false
    removeView(removed)
  }

  /**
   * Paints the surface view's own layer, which lies below the card's, in the ground or the [scenery]. The card's layer
   * belongs to another process and can be gone or too small while the window still has the hole: when this view
   * leaves the window, no veil is drawn any more, and the hole would show black. A ground that lets something through
   * is painted nowhere else, see [Shown.behindCard].
   */
  private fun groundSurface() {
    val ground = shown?.ground?.argb ?: return
    val holder = surfaceView?.holder?.takeIf { surfaceReady } ?: return
    val canvas = holder.lockCanvas() ?: return
    canvas.drawColor(ground, PorterDuff.Mode.SRC)
    scenery?.paint(canvas)
    holder.unlockCanvasAndPost(canvas)
  }

  private fun newSurface() = SurfaceView(context).apply {
    holder.setFormat(PixelFormat.TRANSLUCENT)
    setBackgroundColor(Color.TRANSPARENT)
    isClickable = true
    isFocusable = true
    layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    setOnTouchListener { view, event ->
      val card = mount
      if (event.actionMasked != MotionEvent.ACTION_DOWN || card == null) return@setOnTouchListener false
      // The card's window keeps what is meant for the card and gives back what scrolls the page, which begins here anew.
      if (HandedOver.has(rootView, event) || !handGestureTo(card)) return@setOnTouchListener false
      HandedOver.add(rootView, event)
      card.touches.onHandedOver()
      view.parent?.requestDisallowInterceptTouchEvent(true)
      true
    }
    holder.addCallback(SurfaceEvents(this))
  }

  private inner class SurfaceEvents(private val source: SurfaceView) : SurfaceHolder.Callback {
    override fun surfaceCreated(holder: SurfaceHolder) {
      if (source !== surfaceView) return
      surfaceReady = true
      cropLayer()
      groundSurface()
      attempts = Attempts()
      maybeMount(force = true)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
      if (source !== surfaceView || width <= 0 || height <= 0) return
      cropLayer()
      groundSurface()
      if (mount != null) sendRelayout(width, height) else maybeMount(force = false)
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
      if (source !== surfaceView) return
      surfaceReady = false
      endSession(::onceUnseen)
    }
  }

  private fun ensureBound() {
    if (connection != null) return
    val next = Connection().also { connection = it }
    val intent = Intent().setComponent(ComponentName(HOST_PACKAGE, "$HOST_PACKAGE.InlineRenderService"))
    val bound = runCatching {
      context.applicationContext.bindService(intent, next, Context.BIND_AUTO_CREATE)
    }.onFailure { Log.w(TAG, "bindService to $HOST_PACKAGE failed: ${it.message}", it) }.getOrDefault(false)
    if (bound) return
    // A refused bind still registers the connection.
    connection = null
    runCatching { context.applicationContext.unbindService(next) }
    Log.w(TAG, "InlineRenderService of $HOST_PACKAGE is unavailable")
    shown?.let { listener?.onFailed(it.project.presentationRef, "BIND_FAILED", null) }
  }

  private fun unbind() = forgetService()()

  /** What is left to do to be rid of the service this view had. */
  private fun forgetService(): () -> Unit {
    val left = connection
    connection = null
    serviceMessenger = null
    return { if (left != null) runCatching { context.applicationContext.unbindService(left) } }
  }

  /** Ends all this view has in the render host, which goes on with it until nobody sees the card any more. */
  private fun leave() {
    endSession(::onceUnseen)
    if (connection != null) onceUnseen(forgetService())
  }

  /**
   * Runs [end] once the window shows a frame without what has just been taken from it. Until then the screen has the one
   * with the hole, and a card the render host ends meanwhile leaves its bare ground there. A window that draws no more
   * does not keep the card for longer than [UNSEEN_AT_LATEST_MS].
   */
  private fun onceUnseen(end: () -> Unit) {
    val once = AtomicBoolean()
    val run = Runnable { if (once.compareAndSet(false, true)) end() }
    mainHandler.postDelayed(run, UNSEEN_AT_LATEST_MS)
    val window = rootSurfaceControl ?: return
    SurfaceControl.Transaction().use { shown ->
      shown.addTransactionCommittedListener(mainHandler::post) { run.run() }
      window.applyTransactionOnDraw(shown)
    }
  }

  private fun onConnectionLost(lost: Connection, retryDelayMs: Long) {
    if (connection !== lost) return
    unbind()
    val current = mount
    if (current == null) scheduleMountRetry(retryDelayMs)
    else settleFailure(current, ledger::failed, "RENDER_HOST_CRASHED", "The render host ended before ${current.identity.presentationRef} drew")
    ledger.hostGone()
  }

  private fun cancelMountRetry() {
    retryRunnable?.let { mainHandler.removeCallbacks(it) }
    retryRunnable = null
  }

  /** False when the view shows nothing to retry, or has retried enough. */
  private fun scheduleMountRetry(delayMs: Long): Boolean {
    if (!isAttachedToWindow || !surfaceReady || shown == null || refused || attempts.retries >= MAX_MOUNT_RETRIES) return false
    cancelMountRetry()
    attempts.retries += 1
    val task = Runnable {
      retryRunnable = null
      maybeMount(force = true)
    }
    retryRunnable = task
    mainHandler.postDelayed(task, delayMs)
    return true
  }

  private fun maybeMount(force: Boolean) {
    val target = shown ?: return
    val surfaceView = surfaceView ?: return
    if (!surfaceReady || refused || settled) return
    if (ledger.refused(target.project)) return refuse("PROJECT_REFUSED", "This build did not draw before")
    val lost = ledger.lost(target.project)
    if (lost != null) return listener?.onFailed(target.project.presentationRef, lost, null) ?: Unit
    if (serviceMessenger == null) {
      ensureBound()
      if (connection != null) scheduleMountRetry(delayMs = 80L)
      return
    }
    @Suppress("DEPRECATION")
    val hostToken = surfaceView.hostToken
    val hostInputTransferToken = if (Build.VERSION.SDK_INT >= 35) surfaceView.rootSurfaceControl?.inputTransferToken else null
    val width = surfaceView.width
    val height = surfaceView.height
    if ((hostToken == null && hostInputTransferToken == null) || width <= 0 || height <= 0) {
      scheduleMountRetry(delayMs = 60L)
      return
    }
    if (mount != null) {
      if (!force) return
      endSession()
    }
    if (!ledger.hostTakesMounts) return awaitHost(target.project)
    val rest = ledger.rest(target.project)
    if (rest > 0 || !ledger.admits(target.project)) return awaitTurn(rest.coerceAtLeast(TURN_CHECK_MS))
    cancelMountRetry()
    val identity = MountIdentity(target.project.presentationRef, instanceId, ++mountCount)
    val next = Mount(identity).also { it.seen = seen }
    mount = next
    taken = null
    ledger.sent(target.project, identity.key)
    awaitFirstFrame()
    val sent = send(MSG_MOUNT) {
      identity.writeTo(this)
      target.behindCard.writeTo(this)
      putBoolean(KEY_ON_SCREEN, next.seen)
      putBoolean(KEY_REPORTS_TOUCHES, touches != null)
      putString("artifactKey", target.project.artifactKey)
      if (hostToken != null) putBinder("hostToken", hostToken)
      if (hostInputTransferToken != null) putParcelable("hostInputTransferToken", hostInputTransferToken)
      putInt("displayId", display?.displayId ?: Display.DEFAULT_DISPLAY)
      putInt("width", width)
      putInt("height", height)
      putString("projectId", target.project.projectId)
      putLong("projectRevision", target.project.projectRevision)
      putString("buildId", target.project.buildId)
      putString("publication", target.project.publication)
      putString("surface", target.surface.wire)
      putString("paramsJson", target.project.paramsJson)
      putString("grantsJson", target.grantsJson)
    }
    if (sent) return
    // The render host was gone before it was asked, which is not this project's doing.
    letGo(next)
    unbind()
    scheduleMountRetry(delayMs = 150L)
  }

  /** The project may not be mounted yet, for its own rest or another card's turn. This is no failed attempt. */
  private fun awaitTurn(delayMs: Long) {
    cancelMountRetry()
    val task = Runnable {
      retryRunnable = null
      maybeMount(force = true)
    }
    retryRunnable = task
    mainHandler.postDelayed(task, delayMs)
  }

  private fun sendRelayout(width: Int, height: Int) = sendToSession(MSG_RELAYOUT) {
    putInt("width", width)
    putInt("height", height)
  }

  private fun sendData(dataJson: String) = sendToSession(MSG_PUSH_DATA) {
    putLong("dataRevision", System.currentTimeMillis())
    putString("dataJson", dataJson)
  }

  /** Tells the render host to drop this view's session; the service and the project stay. */
  private fun endSession(tell: (() -> Unit) -> Unit = { it() }) {
    cancelMountRetry()
    val identity = mount?.identity
    val messenger = serviceMessenger
    mount?.let(::letGo)
    if (identity != null && messenger != null) tell { send(messenger, MSG_RELEASE, identity::writeTo) }
  }

  /** [current] is over without a word on the project. */
  private fun letGo(current: Mount) {
    mainHandler.removeCallbacks(firstFrameDeadline)
    shown?.let { ledger.released(it.project, current.identity.key) }
    mount = null
    semantics.update(emptyList())
    surfaceView?.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
    conceal()
  }

  private fun dropSurfacePackage() {
    if (Build.VERSION.SDK_INT >= 36) surfaceView?.clearChildSurfacePackage()
  }

  private fun sendToSession(what: Int, fill: Bundle.() -> Unit) {
    val identity = mount?.identity ?: return
    send(what) {
      identity.writeTo(this)
      fill()
    }
  }

  /** False when the service has gone away. */
  private fun send(what: Int, fill: Bundle.() -> Unit): Boolean = serviceMessenger?.let { send(it, what, fill) } ?: false

  private fun send(messenger: Messenger, what: Int, fill: Bundle.() -> Unit): Boolean {
    val message = Message.obtain(null, what).apply {
      // Picture replies go to the request's messenger, not the mount's event channel.
      if (what == MSG_MOUNT || what == MSG_PICTURE) replyTo = replyMessenger
      data = Bundle().apply(fill)
    }
    return runCatching { messenger.send(message) }.onFailure { Log.w(TAG, "message $what was not sent: ${it.message}") }.isSuccess
  }

  companion object {
    private val NOTHING = Rect()
    /** A crop that leaves nothing of a layer: an empty one is none at all to the compositor. */
    private val OUTSIDE = Rect(-1, -1, 0, 0)
    /** How long a card takes to appear once it has drawn. */
    const val ENTRANCE_MS = 180L
    /** How much of [ENTRANCE_MS] whatever stood in for the card has to leave, before anything of the card is seen. */
    const val STAND_IN_LEAVES_MS = 60L
    private val ENTRANCE_CURVE = PathInterpolator(0.22f, 1f, 0.36f, 1f)
    private val worker = Executors.newCachedThreadPool()
    private const val TAG = "NshGenUiHostView"
    private const val HOST_PACKAGE = "org.agentos.nshgenui"
    private const val MAX_MOUNT_RETRIES = 15
    private const val FIRST_FRAME_MS = 8_000L
    private const val UNSEEN_AT_LATEST_MS = 500L
    private const val RECOMPILE_CHECK_MS = 2_000L
    private const val REMOUNT_MS = 200L
    private const val TURN_CHECK_MS = 500L
    private const val HOST_RECOVERY_CHECK_MS = 1_000L
    private const val VIEW_NOT_MOUNTED = "VIEW_NOT_MOUNTED"
    /** How long after the last thing that changed a card its picture is taken, so one is at hand when it is needed. */
    private const val PICTURE_SETTLE_MS = 400L
    /** A picture that is seen is taken again once it is older than this. */
    private const val PICTURE_OLD_MS = 2_000L
    /** What a card plays as it first comes in is over by then; a still picture is of the card at rest. */
    private const val STILL_SETTLE_MS = 500L
    private const val PICTURE_RETRY_MS = 250L
    private const val MAX_PICTURE_RETRIES = 5
  }
}
