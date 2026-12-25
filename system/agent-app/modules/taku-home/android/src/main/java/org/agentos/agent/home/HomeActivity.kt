package org.agentos.agent.home

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.IntSize
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.facebook.react.modules.core.DefaultHardwareBackBtnHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.agentos.agent.home.onboarding.OnboardingRules
import org.agentos.agent.home.ui.onboarding.FirstRunMotion
import org.agentos.agent.home.apps.HomePanelAnchor
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.EntryMode
import org.agentos.agent.home.assistant.SystemAssistantEntry
import org.agentos.agent.home.panels.PanelDirectory
import org.agentos.agent.home.panels.PanelNavigation
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.design.Backdrop
import org.agentos.agent.home.design.TakuTheme
import org.agentos.agent.home.ui.HomeController
import org.agentos.agent.home.ui.HomeScreen
import org.agentos.agent.home.ui.PAGE_HOME
import org.agentos.agent.home.ui.PAGE_FEED
import org.agentos.agent.home.ui.ReactCardPool
import org.agentos.agent.home.ui.HomeGesturePolicy
import android.view.View
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * The TakuOS home (HOME intent). Native Compose shell; feed card bodies are React Native
 * surfaces from the app's shared ReactHost. After unlock (or the Home button) home page 0
 * (widgets + apps) is shown; the feed is the page to its left, further home pages to its right.
 */
class HomeActivity : AppCompatActivity(), DefaultHardwareBackBtnHandler {
  private lateinit var pool: ReactCardPool
  private var homeSignal by mutableIntStateOf(0)
  /**
   * `OPEN_PANEL`: the Panel to select once the directory holds it, with a counter so asking
   * twice still scrolls. The registry validated the id before starting us; the desktop checks
   * its own projection and stops at `PANEL_NOT_FOUND` rather than inventing a page.
   */
  private var panelRequest by mutableStateOf<Pair<String, Int>?>(null)
  /** `OPEN_MY_PROJECTS` (the Feed card's Open Panel): bumped per request so asking twice still scrolls. */
  private var myProjectsRequest by mutableIntStateOf(0)
  private var openAttempt = 0
  private var resetOnResume = false
  /** The pending home reset comes from resuming after screen-off, not from a Home press. */
  private var resetAfterScreenOff = false
  /** The session's card request when the screen went dark; a later one is not that reset's to dismiss. */
  private var expansionAtScreenOff = 0L
  private val gestures = HomeGesturePolicy()
  private var gesturePointer = -1
  /**
   * Plain desktop browsing (nothing Back would close, no AI input, no onboarding takeover): the
   * left/right back gesture is excluded over the full edge height, so an edge swipe always moves
   * the pages instead of sometimes going Back. As the home activity, Home is exempt from
   * Android's 200 dp exclusion cap. Anything Back would close brings the gesture back.
   */
  private var sideEdgesOwned = false
  private val edgeExclusion = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyEdgeExclusion() }

  private fun applyEdgeExclusion() {
    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return
    val view = window.decorView
    val zones = ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.systemGestures())
    view.systemGestureExclusionRects = if (!sideEdgesOwned || zones == null || view.width == 0) emptyList() else listOfNotNull(
      android.graphics.Rect(0, 0, zones.left, view.height).takeIf { zones.left > 0 },
      android.graphics.Rect(view.width - zones.right, 0, view.width, view.height).takeIf { zones.right > 0 },
    )
  }

  private fun setSideEdgesOwned(owned: Boolean) {
    if (owned == sideEdgesOwned) return
    sideEdgesOwned = owned
    applyEdgeExclusion()
  }

  private val screenOff = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      resetOnResume = true
      expansionAtScreenOff = org.agentos.agent.home.assistant.AssistantSession.get(context).state.value.expansionRequest
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge(
      statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
      navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
    )
    super.onCreate(savedInstanceState)
    if (rejectAssistantLaunch(intent)) return
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) window.isNavigationBarContrastEnforced = false
    pool = ReactCardPool(this)
    ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
    val repo = FeedRepository.get(this)
    // Start the first account read now rather than at the first composition.
    org.agentos.agent.home.onboarding.OnboardingRepository.get(this)
    requestPanel(intent)
    requestMyProjects(intent)
    if (savedInstanceState == null) requestAssistant(intent)
    HomeRole.claim(this)
    window.decorView.addOnLayoutChangeListener(edgeExclusion)
    setContent {
      val scope = rememberCoroutineScope()
      val controller = remember { HomeController(applicationContext, repo, pool, scope) }
      DisposableEffect(controller) { onDispose { controller.dispose() } }
      LaunchedEffect(controller) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { controller.watchWorkspaceScreens() }
      }
      // The first-run route comes from local state (stored step, test mode, setup flags). Only
      // "is AI already available?" needs the broker: a quick answer routes straight into the
      // intro, whose entrance starts from the wallpaper. Past the short bound the normal desktop
      // shows and a card confirmed later takes over with its own entrance. Component builds
      // without the assistant have no onboarding decision to wait for.
      val onboarding by controller.onboarding.state.collectAsStateWithLifecycle()
      val hasAccountSource = remember {
        packageManager.resolveContentProvider(AgentGateway.AUTHORITY, 0) != null
      }
      var routeResolved by remember {
        mutableStateOf(!hasAccountSource || !OnboardingRules.awaitsInitialRoute(onboarding.facts))
      }
      var routeTimedOut by remember { mutableStateOf(false) }
      LaunchedEffect(routeResolved) {
        // A slow, missing or hung account RPC never holds Home on the wallpaper for long.
        if (!routeResolved) {
          delay(OnboardingRules.INITIAL_ROUTE_WAIT_MS)
          routeTimedOut = true
        }
      }
      val ready = routeResolved || routeTimedOut || !OnboardingRules.awaitsInitialRoute(onboarding.facts)
      // INTRO and the greeting both enter on the Feed side of Home.
      val pager = rememberPagerState(
        initialPage = if (!routeResolved || onboarding.step != null) PAGE_FEED else PAGE_HOME,
      ) { controller.pageCount }
      val feedList = rememberLazyListState()
      val homeScroll = rememberScrollState()
      val metrics = resources.displayMetrics
      val backdrop by produceState<Backdrop?>(null) {
        value = withContext(Dispatchers.Default) {
          runCatching { Backdrop.load(applicationContext, IntSize(metrics.widthPixels, metrics.heightPixels), 16f * metrics.density) }.getOrNull()
        }
      }
      LaunchedEffect(homeSignal) {
        if (homeSignal == 0) return@LaunchedEffect
        controller.closeMenu(); controller.editingPins = false; controller.assistantExpanded = false
        // Home: close the AI input; a running task stays in the camera pill.
        controller.assistant.closeEntry()
        // A handed-off reply waiting for unlock, or opened since the screen went dark, stays.
        val assistant = controller.assistant.state.value
        if (org.agentos.agent.home.assistant.IslandHandoff.homeResetDismisses(
            islandRequested = assistant.island != org.agentos.agent.home.assistant.IslandMode.Hidden,
            revealPending = assistant.revealPending, afterScreenOff = resetAfterScreenOff,
            expansionAtScreenOff = expansionAtScreenOff, expansionRequest = assistant.expansionRequest)) controller.assistant.dismiss()
        controller.drag.menu = null; controller.openFolderId = null
        controller.dismissWorkspaceTakeover()
        controller.setHomeEditing(false)
        // "You’re all set" keeps Home on the Feed until onboarding is done.
        val home = if (OnboardingRules.overFeed(controller.onboarding.state.value.step)) org.agentos.agent.home.ui.PAGE_FEED else PAGE_HOME
        if (pager.currentPage != home) pager.animateScrollToPage(home) else homeScroll.animateScrollTo(0)
      }
      // A card confirmed once the desktop is already on screen (a broker slower than the route
      // wait, or an Agent reset) takes over from a clean desktop: no menu, folder, drag, edit mode
      // or AI input stays above its entrance.
      val takesOver = OnboardingRules.takesOverHome(onboarding.step)
      var tookOver by remember { mutableStateOf(takesOver) }
      LaunchedEffect(takesOver) {
        if (takesOver && !tookOver) {
          controller.closeMenu(); controller.editingPins = false; controller.assistantExpanded = false
          controller.assistant.closeEntry()
          controller.drag.menu = null; controller.openFolderId = null
          controller.dismissWorkspaceTakeover()
          controller.setHomeEditing(false)
        }
        tookOver = takesOver
      }
      LaunchedEffect(panelRequest, controller.panelsLoaded, controller.directoryReads) {
        val request = panelRequest ?: return@LaunchedEffect
        if (!controller.panelsLoaded) return@LaunchedEffect
        controller.closeMenu(); controller.drag.menu = null; controller.openFolderId = null; controller.editingPins = false
        controller.dismissWorkspaceTakeover()
        val page = controller.panelPage(request.first)
        if (page != null) {
          pager.animateScrollToPage(page)
          panelRequest = null
          return@LaunchedEffect
        }
        if (openAttempt++ > 0 || controller.panelsUpdateRequired) {
          Log.w(TAG, "PANEL_NOT_FOUND: ${request.first} is not in the current directory")
          panelRequest = null
          return@LaunchedEffect
        }
        // The id was valid when navigation was accepted; our projection may just be behind.
        controller.refreshPanels()
      }
      LaunchedEffect(myProjectsRequest) {
        if (myProjectsRequest == 0) return@LaunchedEffect
        controller.closeMenu(); controller.drag.menu = null; controller.openFolderId = null; controller.editingPins = false
        controller.dismissWorkspaceTakeover()
        controller.assistant.closeEntry()
        pager.animateScrollToPage(controller.myProjectsPage)
      }
      // Selection is an ID: a directory change re-anchors the pager on the same Panel, or on a
      // surviving neighbour when it is gone. Nothing is reported until the pager settles on it.
      val selection = remember { PanelPagerTracker() }
      LaunchedEffect(Unit) {
        snapshotFlow { pager.settledPage to controller.directoryRevision }
          .collect { (page, revision) ->
            if (selection.revision < 0) { selection.revision = revision; selection.order = controller.panelIds }
            if (revision != selection.revision) {
              val previous = selection.order
              val next = controller.panelIds
              selection.order = next
              selection.revision = revision
              var settled = true
              var selected: String? = null
              when (val target = HomePanelAnchor.afterDirectoryChange(selection.anchorPanelId, previous, next)) {
                HomePanelAnchor.Target.Stay ->
                  if (page >= controller.pageCount) { settled = false; pager.scrollToPage((controller.pageCount - 1).coerceAtLeast(0)) }
                HomePanelAnchor.Target.Home -> { settled = false; pager.scrollToPage(PAGE_HOME) }
                is HomePanelAnchor.Target.Panel -> {
                  val targetPage = controller.panelPage(target.panelId)
                  when {
                    targetPage == null -> { settled = false; pager.scrollToPage(PAGE_HOME) }
                    targetPage == page -> selected = target.panelId
                    else -> { settled = false; pager.scrollToPage(targetPage) }
                  }
                }
              }
              selection.settled = settled
              if (settled) {
                selection.page = page
                selection.anchorPanelId = selected ?: controller.panelAt(page)
                controller.selectPanel(selection.anchorPanelId)
              } else controller.selectPanel(null)
              return@collect
            }
            if (!selection.settled || page != selection.page) {
              selection.settled = true
              selection.page = page
              selection.anchorPanelId = controller.panelAt(page)
              controller.selectPanel(selection.anchorPanelId)
            }
          }
      }
      val assistantState by controller.assistant.state.collectAsStateWithLifecycle()
      val browsing = !controller.backTargetOpen && assistantState.entry == org.agentos.agent.home.assistant.EntryMode.None
      LaunchedEffect(browsing) { setSideEdgesOwned(browsing) }
      TakuTheme {
        if (ready) {
          // Request the destination before its first layout, including normal launcher for an
          // existing account whose status was still loading when this Activity started.
          SideEffect {
            if (!routeResolved) {
              pager.requestScrollToPage(if (onboarding.step != null) PAGE_FEED else PAGE_HOME)
              routeResolved = true
            }
          }
          FirstRunMotion { HomeScreen(controller, backdrop, pager, feedList, homeScroll, gestures) }
        } else {
          // At most INITIAL_ROUTE_WAIT_MS: the intro's first frame, still announced to TalkBack.
          val canvas = TakuTheme.colors.canvas
          Canvas(Modifier.fillMaxSize().semantics { contentDescription = "Taku Home is loading" }) {
            backdrop?.let { drawImage(it.sharp, dstSize = IntSize(size.width.toInt(), size.height.toInt())) }
              ?: drawRect(canvas)
          }
        }
      }
    }
  }

  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        val view = window.decorView
        val insets = ViewCompat.getRootWindowInsets(view)?.getInsets(
          WindowInsetsCompat.Type.systemGestures() or WindowInsetsCompat.Type.mandatorySystemGestures(),
        ) ?: androidx.core.graphics.Insets.NONE
        gesturePointer = event.getPointerId(0)
        gestures.down(event.x, event.y, HomeGesturePolicy.Region(view.width, view.height,
          insets.left, insets.top, insets.right, insets.bottom), ViewConfiguration.get(this).scaledTouchSlop.toFloat(),
          sideEdgesOwned = sideEdgesOwned)
      }
      MotionEvent.ACTION_MOVE -> {
        val index = event.findPointerIndex(gesturePointer)
        if (index >= 0) gestures.move(event.getX(index), event.getY(index))
      }
      MotionEvent.ACTION_UP -> gestures.end(false)
      MotionEvent.ACTION_CANCEL -> gestures.end(true)
      // Keep the original start/owner on pointer handoff; never reclassify an edge gesture.
      MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == gesturePointer) gesturePointer = -1
    }
    return super.dispatchTouchEvent(event)
  }

  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    if (!hasFocus) gestures.end(true)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    if (rejectAssistantLaunch(intent)) return
    setIntent(intent)
    if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_HOME)
      && intent.getBooleanExtra(RETURN_FROM_WORKSPACE, false)) {
      intent.removeExtra(RETURN_FROM_WORKSPACE)
      resetOnResume = false
      return
    }
    val assistantEntry = requestAssistant(intent)
    if (requestMyProjects(intent)) { resetOnResume = false; return }
    if (!requestPanel(intent) && !assistantEntry && intent.hasCategory(Intent.CATEGORY_HOME)) { resetAfterScreenOff = false; homeSignal++ }
  }

  // Never finish an ordinary HOME launch: Android would immediately start the launcher again.
  private fun rejectAssistantLaunch(intent: Intent?): Boolean {
    if (assistantMode(intent) == EntryMode.None || DeviceSetup.isReady(this)) return false
    finish()
    return true
  }

  private fun assistantMode(intent: Intent?): EntryMode = when {
    intent == null -> EntryMode.None
    intent.action == SystemAssistantEntry.ACTION_VOICE_ASSIST || intent.action == Intent.ACTION_VOICE_COMMAND -> EntryMode.Voice
    intent.action == Intent.ACTION_ASSIST || intent.getBooleanExtra(SystemAssistantEntry.EXTRA_OPEN, false) -> EntryMode.Text
    else -> EntryMode.None
  }

  private fun requestAssistant(intent: Intent?): Boolean {
    if (intent == null) return false
    val mode = assistantMode(intent)
    if (mode == EntryMode.None) return false
    if (getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) return false
    // While onboarding takes over Home there is no usable AI; the card stays the only surface.
    // "You’re all set" already has AI, and introduces the entry, so it lets the assistant open.
    if (org.agentos.agent.home.onboarding.OnboardingRules.takesOverHome(org.agentos.agent.home.onboarding.OnboardingRepository.get(this).state.value.step)) return false
    resetOnResume = false
    intent.removeExtra(SystemAssistantEntry.EXTRA_OPEN)
    val session = org.agentos.agent.home.assistant.AssistantSession.get(this)
    if (mode == EntryMode.Voice) {
      session.beginDesktopHold()
      session.keepTalking()
    } else session.open(mode)
    return true
  }

  private fun requestMyProjects(intent: Intent?): Boolean {
    if (intent?.action != org.agentos.agent.home.steward.MyProjectsHome.ACTION_OPEN) return false
    intent.action = null
    myProjectsRequest++
    return true
  }

  private fun requestPanel(intent: Intent?): Boolean {
    if (intent == null) return false
    val opens = intent.action == PanelNavigation.ACTION_OPEN_PANEL || intent.hasExtra(PanelNavigation.EXTRA_PANEL_ID)
    val id = intent.getStringExtra(PanelNavigation.EXTRA_PANEL_ID)?.trim()
    intent.removeExtra(PanelNavigation.EXTRA_PANEL_ID)
    if (intent.action == PanelNavigation.ACTION_OPEN_PANEL) intent.action = null
    if (!opens || id.isNullOrBlank()) return false
    openAttempt = 0
    panelRequest = id to ((panelRequest?.second ?: 0) + 1)
    return true
  }

  override fun onStart() {
    super.onStart()
    // STARTED, not RESUMED: the translucent chat pauses the desktop but still shows it, so the
    // mounted Panel pages keep their readers while both activities are visible.
    PanelNavigation.setForeground(true)
    org.agentos.agent.home.widgets.HomeWidgetHost.get(this).start()
    PanelDirectory.get(this).start()
    // The entry is on screen: a hold should only wait for the microphone, not the Engine connection.
    org.agentos.agent.home.assistant.AssistantSession.get(this).prewarmVoice()
  }
  override fun onStop() {
    val session = org.agentos.agent.home.assistant.AssistantSession.get(this)
    session.releaseVoicePrewarm()
    if (session.gesture.source == "desktop")
      session.onVoiceSurfaceStopped(session.gesture.id, isChangingConfigurations)
    PanelNavigation.setForeground(false)
    org.agentos.agent.home.widgets.HomeWidgetHost.get(this).stop()
    super.onStop()
  }

  override fun onResume() {
    super.onResume()
    FeedRepository.get(this).onHomeResume()
    pool.host?.onHostResume(this, this)
    org.agentos.agent.home.onboarding.OnboardingRepository.get(this).setForeground(true)
    // Invalidation is only a hint; a resume reads the revision again.
    PanelDirectory.get(this).refresh()
    // Start can run behind the keyguard, where voice is refused; resuming after unlock renews it.
    org.agentos.agent.home.assistant.AssistantSession.get(this).prewarmVoice()
    ensureWakeListening()
    if (resetOnResume) { resetOnResume = false; resetAfterScreenOff = true; homeSignal++ }
  }

  /**
   * Hey Taku resumes from here after boot: Android 15 lets no boot receiver start a microphone
   * foreground service, and Home is in front after the first unlock. Taku Audio's settings read (off
   * the main thread) says whether listening is on but not running yet ([LiveWake.ensureNeeded]); only
   * then, and while Home is still in front, is the engine started as a foreground service. With
   * Hey Taku off (the default) nothing is started.
   */
  private fun ensureWakeListening() {
    if (!DeviceSetup.isReady(this)) return
    val wake = org.agentos.agent.home.assistant.LiveWake
    lifecycleScope.launch {
      val settings = withContext(Dispatchers.IO) { org.agentos.agent.home.assistant.LiveTalkSetup.readAudioSettings(applicationContext) }
      if (!wake.ensureNeeded(settings) || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
        !DeviceSetup.isReady(applicationContext)) return@launch
      try {
        val intent = Intent(wake.ACTION_ENSURE_WAKE).setClassName(wake.ENGINE_PACKAGE, wake.ENGINE_SERVICE)
        if (startForegroundService(intent) == null) Log.i("TakuWake", "Taku Audio is not installed")
      } catch (e: Exception) {
        Log.w("TakuWake", "Hey Taku listener not resumed (${e.javaClass.simpleName})")
      }
    }
  }

  override fun onPause() {
    pool.host?.onHostPause(this)
    org.agentos.agent.home.onboarding.OnboardingRepository.get(this).setForeground(false)
    super.onPause()
  }

  override fun onDestroy() {
    if (!::pool.isInitialized) {
      super.onDestroy()
      return
    }
    window.decorView.removeOnLayoutChangeListener(edgeExclusion)
    unregisterReceiver(screenOff)
    panelRequest = null
    PanelNavigation.publish(PanelNavigation.Snapshot())
    pool.destroy()
    pool.host?.onHostDestroy(this)
    super.onDestroy()
  }

  /** React Native asks us to perform the default back action: the home stays put. */
  override fun invokeDefaultOnBackPressed() {}

  /** Pager bookkeeping for the selected Panel; plain fields, touched only by the pager observer. */
  private class PanelPagerTracker {
    var anchorPanelId: String? = null
    var revision = -1
    var order: List<String> = emptyList()
    var page = -1
    var settled = true
  }

  private companion object {
    const val TAG = "TakuHomePanels"
    const val RETURN_FROM_WORKSPACE = "org.agentos.agent.home.extra.RETURN_FROM_WORKSPACE"
  }
}
