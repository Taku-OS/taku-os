package org.agentos.agent.home.assistant

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.ScreenState
import org.agentos.agent.home.island.SystemIslandBridge
import org.agentos.agent.home.island.characterIslandToken
import org.json.JSONArray
import org.json.JSONObject
import org.agentos.agent.home.menuscan.MenuCapture
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/** The bottom AI entry's open input: none, press-and-hold voice (1-1) or the text field (1-3). */
enum class EntryMode { None, Voice, Text }

/** Dynamic Island: hidden, expanded (≤ ⅓ screen, 1-1/1-4), full reply, or the camera pill (1-6). */
enum class IslandMode { Hidden, Expanded, Full, Collapsed }

/** A pending hold or deferred start owns audio even before the engine reports capture. */
internal fun assistantVoiceInUse(
  live: LiveTalkSnapshot?,
  gesture: VoiceGesture,
  startPending: Boolean,
  input: VoiceState,
  chatBusy: Boolean,
): Boolean = live?.open == true || gesture.held || startPending || input.listening || chatBusy

data class AssistantState(
  val entry: EntryMode = EntryMode.None,
  val voiceContinuous: Boolean = false,
  val voicePaused: Boolean = false,
  val hintExpanded: Boolean = false,
  val voiceFailure: String? = null,
  val holdZone: VoiceGesture.Zone = VoiceGesture.Zone.None,
  val island: IslandMode = IslandMode.Hidden,
  /** Explicit user presentation request; survives sampled Expanded -> Expanded updates. */
  val expansionRequest: Long = 0,
  val threadId: String? = null,
  val activityId: String? = null,
  /** Text accepted for sending whose turn has not appeared yet. */
  val pending: String? = null,
  val sending: Boolean = false,
  val turn: TurnView? = null,
  /** Broker task state (`queued`, `running`, `needs_user`, `failed`, `cancelled`, `completed`). */
  val task: String? = null,
  val taskId: String? = null,
  /** Explicit app-development workflow, scoped to one authoritative active turn. */
  val appBuildTurnId: String? = null,
  val error: String? = null,
  /** Unsent text in the field (restored after a rejected send or a failed task). */
  val draft: String = "",
  val draftAttachmentNames: List<String> = emptyList(),
  /** The request that last failed (rejected send, failed task or turn), kept for edit / retry. */
  val failedText: String? = null,
  /** The device has a default network with internet capability. */
  val online: Boolean = true,
  /**
   * The home stopped waiting for the current request (offline past the grace period, issue #25
   * F3): the work was asked to stop and the text given back. A late broker/stream state for it
   * no longer makes the session "working" or replaces the error.
   */
  val abandoned: Boolean = false,
  /** A successful dictation too long to join the draft, kept whole for reading and copying. */
  val retainedVoice: RetainedVoiceResult? = null,
  val characterTryOn: CharacterTryOnState? = null,
  val requestGeneration: Long = 0,
  val optionsItemId: String? = null,
  val optionsDismissed: Boolean = false,
  val optionShare: OptionShare? = null,
  val pollPreparation: Boolean = false,
  val pollSource: PollPreparationSource? = null,
  internal val pollRetryOperation: String? = null,
  /** A turn the full chat left running; its result opens the card once (BUG-0027). */
  val handoff: Handoff? = null,
  /** A handed-off result is waiting for SystemUI to draw its card (locked, shade, landscape). */
  val revealPending: Boolean = false,
  /** The voice surface is following a submitted request and no longer owns a recording. */
  internal val voiceEntrySubmitted: Boolean = false,
) {
  val working: Boolean get() = !abandoned && (sending || pending != null || turn?.active == true || task == "queued" || task == "running")
  val buildingApp: Boolean get() = appBuildTurnId != null && turn?.turnId == appBuildTurnId &&
    turn.active && !turn.failed && !abandoned && error == null && !needsUser &&
    task !in setOf("completed", "failed", "cancelled")

  fun withAppBuild(thread: String, turnId: String, active: Boolean): AssistantState {
    if (thread.isBlank() || turnId.isBlank()) throw AssistantException("INVALID_ARGUMENT", "threadId and turnId are required")
    if (threadId != thread || turn?.turnId != turnId) throw AssistantException("STALE_TURN", "not the current conversation turn")
    if (active && (turn.active != true || turn.failed || abandoned || error != null || needsUser ||
        task in setOf("completed", "failed", "cancelled"))) throw AssistantException("NOT_WORKING", "turn is not running")
    return copy(appBuildTurnId = if (active) turnId else null)
  }
  val options: ReplyOptions? get() = turn?.options
  val share: OptionShare? get() = optionShare?.takeIf { it.belongsTo(this) }
  val optionsVisible: Boolean get() = entry == EntryMode.None && options != null && !working && !needsUser && !abandoned && error == null
    && !optionsDismissed && island in setOf(IslandMode.Expanded, IslandMode.Full)
  internal fun optionsFor(replyId: String): ReplyOptions = options?.takeIf {
    it.replyId == replyId && !working && !needsUser && !abandoned && error == null
  } ?: throw AssistantException("REQUEST_EXPIRED", "These options no longer belong to the current reply")
  val needsUser: Boolean get() = task == "needs_user"
  internal val idle: Boolean get() = !working && !needsUser && !sending
  internal val hasSettledTurn: Boolean get() = idle && turn != null && !turn.active
  /** Closing temporary input must not dismiss its pending result, reply or error. */
  val overlayVisible: Boolean get() = entry != EntryMode.None || characterTryOn != null || optionsVisible || share != null

  /**
   * What "Try again" sends: the draft (restored or edited), else the failed request. Nothing for a refused Live task:
   * it was for the agent's own conversation, and one that may have arrived must not be sent twice.
   */
  val retryText: String? get() = if (TaskRefusal.of(error) != null) null
    else draft.ifBlank { failedText }?.takeIf { it.isNotBlank() }

  /**
   * Marks [text] as failed with [code]: it becomes the draft unless the user already typed a
   * new one, which is never overwritten; [failedText] keeps all of it either way.
   */
  fun failedWith(code: String, text: String?): AssistantState {
    val lost = text?.trim()?.takeIf { it.isNotEmpty() }
    return copy(sending = false, pending = null, error = code, failedText = lost ?: failedText,
      draft = if (draft.isBlank() && lost != null && lost.length <= AssistantSession.MAX_TEXT) lost else draft)
  }
}

/**
 * The home's conversation with Taku: one authority for the AI entry GUI and for Agents
 * (`content://org.agentos.agent.home-assistant`). Messages go through the system gateway's
 * `createThread` / `sendMessage` / `steer`; replies stream from `subscribeSession`. A home
 * session uses one thread until the island is dismissed while idle; "Open conversation"
 * continues it in the full chat.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AssistantSession private constructor(private val context: Context, private val gateway: AgentGateway) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val worker = Dispatchers.IO.limitedParallelism(1)
  private val flow = MutableStateFlow(AssistantState())
  val state: StateFlow<AssistantState> = flow.asStateFlow()
  private val usableScreen = MutableStateFlow(ScreenState.usable(context))
  internal val screenUsable = usableScreen.asStateFlow()
  private data class CandidateOverlay(val owner: Any, val identity: String)
  private val candidateOverlay = MutableStateFlow<CandidateOverlay?>(null)
  internal val candidateOverlayIdentity = candidateOverlay.map { it?.identity }.distinctUntilChanged()

  /**
   * Cross-app overlay windows ([AssistantOverlayActivity]) presenting this session. While one does,
   * Home leaves the entry to it: two windows each drawing the composer both asked for the keyboard,
   * and the one that lost it read the keyboard leaving as a dismissal and closed the entry, taking
   * the overlay down ~170 ms after a power-key invocation on Home (BUG-0047).
   */
  private val overlayHostCount = MutableStateFlow(0)
  val overlayHosts: StateFlow<Int> = overlayHostCount.asStateFlow()
  fun overlayHostStarted() = overlayHostCount.update { it + 1 }
  fun overlayHostEnded() = overlayHostCount.update { (it - 1).coerceAtLeast(0) }

  /** Speech recognition: the shared Audio Engine, scoped to the desktop entry's saved settings. */
  var voice: VoiceInput = EngineVoiceInput(context, settingsScope = DESKTOP_SCOPE)
    set(value) { field.cancel(); field.releasePrewarm(); field = value; watchVoice() }

  /** One recording's result may be delivered once; this machine keeps that ownership. */
  private val delivery = VoiceDeliveryMachine(MAX_TEXT)
  private var heldMenu: MenuCapture.Review? = null

  private val streamLock = Any()
  private var stream: SessionStreamState? = null
  private var baseline: Set<String> = emptySet()
  /** The adopted TAKU thread's first snapshot becomes [baseline]: its earlier turns are not this session's. */
  private var adoptBaseline = false
  private var streamJob: Job? = null
  private var pollJob: Job? = null
  /** Waits for the figurine reminder of [reminderHandoff]; any other handoff, or none, cancels it. */
  private var reminderJob: Job? = null
  /** Turns of the agent's conversation that are not news any more; see [watchAgent]. */
  private val knownTurns = KnownTurns()
  /**
   * Since when (`elapsedRealtime`) the agent's conversation may have worked with nobody here watching: since Home
   * started, or since Home last read that another conversation was the agent's.
   */
  private var unwatchedSince = android.os.SystemClock.elapsedRealtime()
  private val refusedTasks = Channel<Pair<String, TaskRefusal>>(Channel.UNLIMITED)
  /** The card of a refused task is up, or about to be: the agent's turns wait for it ([takeOver]). */
  private val refusalUp = MutableStateFlow(false)
  /** Raised when the agent may have got another conversation: the chat closed, or a voice task made one. */
  private val agentThreadCheck = MutableStateFlow(0)
  private val voiceTasks = TakuLiveTasks.store(context)
  private var createdVoiceTasks: String? = null
  /** Held here: the preferences keep only a weak reference. */
  private val voiceTasksListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { store, key ->
    if (key == TakuLiveTasks.CONVERSATION) { createdVoiceTasks = store.getString(key, null); agentThreadCheck.update { it + 1 } }
  }
  /** The turn [watchHandoff] saw last. */
  private var noticedTurn: String? = null
  /** The running turn the chat took back to show itself ([reclaim]); it gets no capsule until the chat hands it off again. */
  private var quietTurn: String? = null
  private var reminderHandoff: Handoff? = null
  private var voiceJob: Job? = null
  private var liveLaunchJob: Job? = null
  private var handoffOperation: Long? = null
  private var handoffActivityLaunched = false
  private var handoffEditor: Editor? = null
  private val startedChats = mutableSetOf<android.app.Activity>()
  private var screenOffHandled = false
  private val liveFlow = MutableStateFlow<LiveTalkSnapshot?>(null)
  internal val liveState = liveFlow.asStateFlow()
  private val liveIslandFlow = MutableStateFlow(false)
  /** Live Talk is open and its chat is not on screen: the island's Live capsule hosts it. */
  internal val liveIsland = liveIslandFlow.asStateFlow()
  /**
   * The Live session a Hey Taku wake started over an unlocked app, while its presentation lasts: the
   * expanded Live card with the edge glow and the bottom light field. It ends when the card folds,
   * the chat opens or the call ends; null otherwise.
   */
  private val liveWakeFlow = MutableStateFlow<String?>(null)
  internal val liveWake = liveWakeFlow.asStateFlow()
  /** The Live session a wake started: it runs without a chat from its first connection on. */
  private var wakeSessionId: String? = null
  /** A wake session whose card folded: its glow stays off while the island hosts it. */
  private var wakeFolded: String? = null
  private val liveGlowFoldedFlow = MutableStateFlow(false)
  /** The open Live call is a wake call whose card folded: no surface draws its edge glow, Home included. */
  internal val liveGlowFolded = liveGlowFoldedFlow.asStateFlow()
  private val liveDelivery = LiveTalkDelivery(context, gateway, worker)
  /**
   * Taku Audio's `live.allowLockedReads`, read when Live Talk opens and whenever the phone locks. Until the
   * first read, and after a failed one, locked reads are refused (see [LiveTalkSetup.allowLockedReads]).
   */
  @Volatile private var liveLockedReads = false
  private var liveLockedReadsJob: Job? = null
  private val live = LiveTalk(context, scope, liveDelivery, { snapshot ->
    val paused = snapshot.open && snapshot.muted
    if (flow.value.voiceContinuous != snapshot.open || flow.value.voicePaused != paused)
      flow.update { it.copy(voiceContinuous = snapshot.open, voicePaused = paused) }
    val previous = liveFlow.value
    liveFlow.value = snapshot
    // Audio levels and captions publish many times a second; the island and the glow follow only these.
    if (previous == null || previous.open != snapshot.open || previous.lifecycle != snapshot.lifecycle ||
      previous.generation != snapshot.generation || previous.threadId != snapshot.threadId) refreshLiveIsland()
  }, { text -> handoffEditor?.let { recoverFailure(it, "VOICE_UNAVAILABLE", text) } }, { entry -> LiveStartCue.play(context, entry) },
    // The model's stop takes the close button's path: island hidden, voice and microphone released.
    endRequested = { endLiveTalk() },
    allowLockedRead = { liveLockedReads },
    refreshLockedRead = { readLiveLockedReads() },
    assistScreenshotsEnabled = ::assistScreenshotsEnabled)
  private var voiceStartSequence = 0L
  internal var voiceStartPending = false
    private set
  private val liveEndpoint = LiveTalkEndpoint()
  private val threadCreation = SessionThreadCreation()
  private var expansionSequence = 0L
  private val composer = HomeComposer(context, gateway, worker)
  private val composerLock = Mutex()
  private class Edit(val text: String, var baseText: String)
  private class Editor(var threadId: String) {
    var saved: HomeComposer.Draft? = null
    var edit: Edit? = null
    var menuSubmission: HomeComposer.MenuSubmission? = null
    var stagingMenu = false
    var writing = false
  }
  private var editor = Editor("")
  private var openingConversation = false

  private val gesturePrefs = context.getSharedPreferences("voice-gesture", 0)
  private val boot = android.provider.Settings.Global.getInt(context.contentResolver, "boot_count", -1)
  val gesture = VoiceGesture({ start ->
    gesturePrefs.edit().putInt("boot", boot).putLong("start", start).commit()
  }, if (gesturePrefs.getInt("boot", -2) == boot) gesturePrefs.getLong("start", -1) else -1)

  init {
    watchVoice(); watchNetwork(); watchHandoff(); watchAgent(); watchRefusedTasks()
    // A very fast completed reply may arrive before its send receipt. Present only once
    // both the canonical candidate and the settled delivery are visible in the same state.
    androidx.core.content.ContextCompat.registerReceiver(context, object : android.content.BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent) {
        usableScreen.value = intent.action != Intent.ACTION_SCREEN_OFF && ScreenState.usable(context)
        if (intent.action == Intent.ACTION_SCREEN_OFF) interruptVoiceForScreenOff()
        // The Live capsule and Live Talk follow the lock at once, not at the next 500 ms check.
        live.refreshLock(); refreshLiveIsland()
      }
    }, android.content.IntentFilter().apply {
      addAction(Intent.ACTION_SCREEN_OFF)
      addAction(Intent.ACTION_SCREEN_ON)
      addAction(Intent.ACTION_USER_PRESENT)
    }, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    scope.launch {
      combine(state.map { it.candidatePresentationIdentity }, screenUsable) { identity, usable ->
        identity.takeIf { usable }
      }.distinctUntilChanged().collect { identity ->
        if (identity != null) presentOptions(identity)
      }
    }
    // Activity start precedes the previous activity's stop. This preserves capture during
    // Home → chat, while leaving the visible chat still releases the microphone. React's
    // shared host onPause/AppState signal is too early for this cross-activity handoff.
    (context.applicationContext as? android.app.Application)?.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
      override fun onActivityStarted(activity: android.app.Activity) {
        if (activity.javaClass.name == CHAT_ACTIVITY) { startedChats.add(activity); refreshLiveIsland() }
      }
      override fun onActivityStopped(activity: android.app.Activity) {
        if (activity.javaClass.name != CHAT_ACTIVITY) return
        startedChats.remove(activity)
        if (!activity.isChangingConfigurations && startedChats.isEmpty()) releaseLiveHost()
        agentThreadCheck.update { it + 1 } // The chat is where TAKU is started afresh.
        refreshLiveIsland()
      }
      override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) = Unit
      override fun onActivityResumed(activity: android.app.Activity) {
        if (activity.javaClass.name == CHAT_ACTIVITY) {
          startedChats.add(activity)
          onChatVoiceFocus(ChatVoiceSession.get(context).visibleThread)
        }
        if (activity is AssistantOverlayActivity || activity.javaClass.name == "org.agentos.agent.home.HomeActivity") {
          if (flow.value.entry == EntryMode.Text) refreshDraft()
        }
      }
      override fun onActivityPaused(activity: android.app.Activity) = Unit
      override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) = Unit
      override fun onActivityDestroyed(activity: android.app.Activity) { startedChats.remove(activity); refreshLiveIsland() }
    })
    scope.launch {
      while (isActive) {
        delay(500)
        // Screen-off can precede Activity.onStop; also cover a missed broadcast or a
        // keyguard transition before attempting any automatic microphone restart.
        live.refreshLock()
        refreshLiveIsland()
        if (voiceDeviceUnavailable()) {
          // Once per screen-off: a kept Live Talk session must not reset Home's voice state every tick.
          if (!screenOffHandled) { screenOffHandled = true; interruptVoiceForScreenOff() }
          continue
        }
        screenOffHandled = false
        if ((gesture.source == "system" && gesture.expired(android.os.SystemClock.uptimeMillis())) ||
            (gesture.held && android.os.SystemClock.uptimeMillis() - gesture.startedAt > 120_000)) cancelVoice()
        val s = flow.value
        val v = voice.state.value
        // Hold to talk records only while held: a pause never sends, and releasing finalizes and
        // sends (releaseHold). A release that heard nothing leaves nothing to show, so the voice
        // page closes instead of listening again.
        if (s.entry == EntryMode.Voice && gesture.phase == VoiceGesture.Phase.Listening &&
            v.emptySuccess && delivery.current?.state == VoiceDeliveryState.Consumed && !s.working && s.error == null) {
          closeEntry()
        }
        if (live.handingOff && v.ready && liveEndpoint.shouldFinish(android.os.SystemClock.uptimeMillis())) finishVoice()
      }
    }
  }

  /**
   * The island follows the agent itself, not whoever asked. While this session follows another conversation, or none,
   * the turns of the agent's own ([agentThread]) are read from its event stream here. One that is running, or has
   * finished without being seen, is taken over like a turn the chat handed off ([handoff]); from then on, and for any
   * turn of the conversation this session already follows, [watchHandoff] alone decides what the island shows.
   */
  private fun watchAgent() {
    val target = MutableStateFlow<AgentThread?>(null)
    val news = MutableStateFlow<AgentTurn?>(null)
    val followed = flow.map { it.threadId }.distinctUntilChanged()
    voiceTasks.registerOnSharedPreferenceChangeListener(voiceTasksListener)
    var checked = unwatchedSince
    scope.launch {
      combine(agentThreadCheck, followed, usableScreen) { check, id, usable -> Triple(check, id, usable) }.collectLatest {
        var retry = 400L
        while (true) {
          val asked = android.os.SystemClock.elapsedRealtime()
          // A failed read is no answer: whatever was followed stays, and it is asked again.
          val read = runCatching { withContext(Dispatchers.IO) { agentThread() } }
          (read.exceptionOrNull() as? kotlinx.coroutines.CancellationException)?.let { throw it }
          if (read.isSuccess) {
            val thread = read.getOrNull()
            if (thread?.id != target.value?.id) unwatchedSince = checked
            checked = asked
            target.value = thread
            delay(AGENT_THREAD_CHECK_MS)
          } else { delay(retry); retry = (retry * 2).coerceAtMost(30_000L) }
        }
      }
    }
    scope.launch {
      combine(target, followed) { thread, id -> thread?.takeIf { it.id != id } }.distinctUntilChanged().collectLatest { thread ->
        news.value = null
        if (thread != null) coroutineScope {
          var dating: Job? = null
          followTurns(gateway, thread) { seen ->
            dating?.cancel()
            val first = !knownTurns.knows(thread.id)
            // A turn that ends before it could be taken over still gets its one chance, as a finished one.
            news.value = knownTurns.news(thread, seen.ids, seen.active)
              ?: news.value?.takeIf { it.turnId == seen.ids.lastOrNull() }?.copy(active = false)
            // Finished at first sight: history, unless it ended while Home was up but not subscribed yet.
            if (first && seen.answered && news.value == null) dating = launch {
              if (endedUnwatched(thread.id, seen.at)) news.value = AgentTurn(thread.id, seen.ids.last(), active = false)
            }
          }
        }
      }
    }
    scope.launch {
      combine(news, flow, SystemIslandBridge.snapshots, refusalUp) { turn, _, _, _ -> turn }.collect { turn ->
        // A running turn waits for Home to be free; an answer that came while Home was busy stays in the chat.
        if (turn != null && (takeOver(turn) || !turn.active)) news.compareAndSet(turn, null)
      }
    }
  }

  /**
   * Whether the answer seen finished at [seenAt] came after [unwatchedSince]. One from before is history; a later one
   * than [seenAt] belongs to a newer turn, which the stream reports itself.
   */
  private suspend fun endedUnwatched(threadId: String, seenAt: Long): Boolean {
    // As the clock stands now: it may have been set since.
    val since = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - unwatchedSince)
    var retry = 400L
    while (true) {
      try {
        return withContext(Dispatchers.IO) { answeredUnread(gateway, threadId, since..seenAt) }
      } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
      }
      delay(retry)
      retry = (retry * 2).coerceAtMost(30_000L)
    }
  }

  /**
   * A task Taku Live handed over was refused after the voice session had ended, so no turn and no voice will ever tell.
   * The island's ordinary error card does, once Home is free.
   */
  internal fun showRefusedTask(request: String, why: TaskRefusal) { refusedTasks.trySend(request to why) }

  private fun watchRefusedTasks() {
    scope.launch {
      for ((request, why) in refusedTasks) {
        combine(flow, SystemIslandBridge.snapshots) { s, _ -> s }.first(::freeForRefusal)
        val activity = UUID.randomUUID().toString()
        refusalUp.value = true
        // A card of its own: nothing of the conversation Home followed belongs on it.
        reset()
        flow.update { it.copy(error = why.code, failedText = request, island = IslandMode.Expanded, revealPending = true,
          activityId = activity, expansionRequest = ++expansionSequence) }
        // Up until the user puts it away, or moves on. SystemUI only shows that in its snapshots.
        flow.first { it.activityId != activity || !it.revealPending }
        val card = combine(flow, SystemIslandBridge.snapshots) { s, _ ->
          if (s.activityId != activity) null else SystemIslandBridge.presentation(context) == "expanded"
        }
        if (withTimeoutOrNull(REFUSAL_CARD_WAIT_MS) { card.first { it != false } } == true) card.first { it != true }
        refusalUp.value = false
      }
    }
  }

  private fun freeForRefusal(s: AssistantState): Boolean {
    val home = homeNow(s)
    return !(home.working || home.needsUser || home.cardExpanded || home.entryOpen || home.microphoneBusy ||
      home.liveTalk || home.preparingSubmission || s.handoff != null || s.revealPending || s.overlayVisible)
  }

  /** TAKU's conversation, or the voice-task one while TAKU has none; null when there is neither. Throws when it cannot be read. */
  private fun agentThread(): AgentThread? {
    HomeComposer.mainThread(gateway)?.takeIf(String::isNotEmpty)?.let { return AgentThread(it) }
    return voiceTasks.getString(TakuLiveTasks.CONVERSATION, null)?.let { AgentThread(it, created = it == createdVoiceTasks) }
  }

  /** Whatever Home is doing or showing wins, as for any handoff. */
  private fun takeOver(turn: AgentTurn): Boolean {
    val s = flow.value
    if (s.threadId == turn.threadId || chatVisible(turn.threadId)) return false
    if (s.working || s.needsUser || s.handoff != null || s.revealPending || s.overlayVisible || refusalUp.value) return false
    return try {
      handoff(turn.threadId, turn.turnId, null)
      true
    } catch (busy: AssistantException) { false }
  }

  /**
   * Applies [IslandHandoff] to every state change: a handed-off turn opens the card once with its
   * reply, question or failure. Any new Home input means the user moved on, so it cancels. A turn
   * nobody handed off is taken up here as well ([adopt]), so this is the one place that decides.
   */
  private fun watchHandoff() {
    scope.launch {
      flow.collect { s ->
        followReminder(s.handoff)
        val fresh = s.turn != null && s.turn.turnId != noticedTurn
        if (s.turn != null) noticedTurn = s.turn.turnId
        val movedOn = s.entry != EntryMode.None || live.snapshot?.open == true
        if (s.revealPending && movedOn) flow.update { it.copy(revealPending = false) }
        val handoff = s.handoff
        if (handoff == null) {
          if (!movedOn) adopt(s, fresh)
          return@collect
        }
        if (movedOn) {
          flow.update { if (it.handoff == handoff) it.copy(handoff = null) else it }
          return@collect
        }
        // Status polling stops when the stream first shows an older, finished turn; a question
        // asked later in this turn only arrives through it.
        if (s.working && s.threadId == handoff.threadId) ensurePolling(handoff.threadId)
        val step = IslandHandoff.step(handoff, s.threadId, s.turn, s.task, s.taskId, s.error, android.os.SystemClock.elapsedRealtime())
        when (step.outcome) {
          IslandHandoff.Outcome.WAIT -> flow.update { current ->
            if (current.handoff != handoff) current
            // Keep the task reachable without expanding its result before it is ready.
            else current.copy(handoff = step.handoff,
              island = if (current.island == IslandMode.Hidden && (current.working || current.needsUser))
                IslandMode.Collapsed else current.island)
          }
          else -> settleHandoff(handoff, step.outcome)
        }
      }
    }
  }

  /**
   * Awaits a turn of the followed conversation that nothing on screen shows, as if the chat had handed it off: one that
   * is running, or one first seen ([fresh]) when it had already finished. The chat needs no capsule for the turn it
   * shows ([quietTurn], [chatVisible]).
   */
  private fun adopt(s: AssistantState, fresh: Boolean) {
    val turn = s.turn ?: return
    val thread = s.threadId ?: return
    if (!turn.active && !fresh || turn.turnId == quietTurn) return
    if (s.island != IslandMode.Hidden || s.sending || s.abandoned || s.revealPending || chatVisible(thread)) return
    flow.update { current ->
      // Other fields may have moved on since [s]; only these decide.
      if (current.handoff != null || current.threadId != thread || current.turn?.turnId != turn.turnId ||
          current.island != IslandMode.Hidden || current.entry != EntryMode.None) current
      else current.copy(activityId = current.activityId ?: UUID.randomUUID().toString(),
        handoff = Handoff(thread, turn.turnId, current.taskId.takeIf { current.task == "queued" || current.task == "running" }, current.error))
    }
  }

  /**
   * Ends [handoff] with [outcome] (drop or reveal) unless another handoff, or none, replaced it
   * meanwhile. A handoff waiting for a reminder reveals only while the session still shows the reply
   * it waits for; otherwise it ends with nothing opened.
   */
  private fun settleHandoff(handoff: Handoff, outcome: IslandHandoff.Outcome) = flow.update { current ->
    when {
      current.handoff != handoff -> current
      outcome == IslandHandoff.Outcome.REVEAL && (handoff.reminder == null || current.awaitsReminder(handoff)) ->
        current.copy(handoff = null, revealPending = true, island = IslandMode.Expanded, expansionRequest = ++expansionSequence)
      else -> current.copy(handoff = null)
    }
  }

  private fun AssistantState.awaitsReminder(handoff: Handoff) =
    this.handoff == handoff && IslandHandoff.awaitsReminder(handoff, threadId, turn)

  /**
   * Starts waiting for [handoff]'s figurine reminder once it has one, and stops the wait of any
   * handoff that is no longer the session's. The wait asks, and claims, only while the session still
   * holds that exact handoff (thread, turn and package) and shows its finished reply, and its answer
   * settles only that handoff, so a late one changes nothing after a reclaim, a new request or a new
   * handoff.
   */
  private fun followReminder(handoff: Handoff?) {
    val waiting = handoff?.takeIf { it.reminder != null }
    if (waiting == reminderHandoff) return
    reminderJob?.cancel()
    reminderHandoff = waiting
    val reminder = waiting?.reminder ?: return
    reminderJob = scope.launch {
      val outcome = awaitIslandReminder(reminder, { flow.value.awaitsReminder(waiting) },
        { claim -> askIsland(reminder.packageName, claim) }, android.os.SystemClock::elapsedRealtime)
      settleHandoff(waiting, outcome)
    }
  }

  /** The Assistant's `figurine/island` for [packageName]; failures come back as their gateway code. */
  private suspend fun askIsland(packageName: String, claim: Boolean): IslandHandoff.IslandAnswer = withContext(Dispatchers.IO) {
    val params = JSONObject().put("package", packageName)
    if (claim) params.put("claim", true)
    try {
      IslandHandoff.IslandAnswer.Island(gateway.call("figurine/island", params).optString("island"))
    } catch (e: GatewayException) {
      Log.w(TAG, "figurine island: ${e.code}")
      IslandHandoff.IslandAnswer.Failure(e.code)
    } catch (e: java.io.IOException) {
      // A large answer's result stream that could not be read: the gateway may serve the next one.
      IslandHandoff.IslandAnswer.Failure("GATEWAY_UNAVAILABLE")
    } catch (e: org.json.JSONException) {
      IslandHandoff.IslandAnswer.Failure("INVALID_RESPONSE")
    }
  }

  /**
   * The full chat left [threadId] running (Home, Back or Recents): keep its compact status,
   * and open the card once when it has a result. See docs/dynamic-island-chat-handoff-spec.md.
   */
  fun handoff(threadId: String, turnId: String?, taskId: String?, knownTurnIds: Set<String>? = null): JSONObject {
    val admission = IslandHandoff.admit(homeNow(flow.value), threadId)
    val result = JSONObject().put("handedOff", admission == IslandHandoff.Admission.HANDED_OFF).put("reason", admission.name)
    if (admission == IslandHandoff.Admission.ALREADY_SHOWN) return result
    quietTurn = null
    follow(threadId)
    flow.update { it.copy(island = IslandMode.Hidden, entry = EntryMode.None, revealPending = false,
      activityId = UUID.randomUUID().toString(),
      handoff = Handoff(threadId, turnId?.ifBlank { null }, taskId?.ifBlank { null }, it.error, knownTurnIds)) }
    ensureStream(threadId)
    ensurePolling(threadId)
    refreshDraft()
    return result
  }

  private fun homeNow(s: AssistantState) = IslandHandoff.Home(
    threadId = s.threadId, islandRequested = s.island != IslandMode.Hidden,
    cardExpanded = s.island != IslandMode.Hidden && SystemIslandBridge.presentation(context) == "expanded",
    working = s.working, needsUser = s.needsUser, entryOpen = s.entry != EntryMode.None,
    microphoneBusy = gesture.held || voice.state.value.listening || s.voiceContinuous,
    liveTalk = live.snapshot?.open == true, preparingSubmission = editor.stagingMenu)

  /**
   * The full chat shows [threadId] again: nothing is revealed for it, and a card or capsule for the
   * same conversation goes away. The thread stays, so the Home entry still continues it.
   */
  fun reclaim(threadId: String): Boolean {
    if (!IslandHandoff.validThread(threadId)) throw AssistantException("INVALID_ARGUMENT", "threadId must be a conversation id")
    return showInChat(threadId)
  }

  private fun showInChat(threadId: String): Boolean {
    val before = flow.value
    if (before.threadId != threadId) return false
    quietTurn = before.turn?.takeIf { it.active }?.turnId
    flow.update { it.viewedInChat() }
    return flow.value != before
  }

  private fun AssistantState.viewedInChat() =
    consumeSettledTurn().copy(handoff = null, revealPending = false, island = IslandMode.Hidden)

  /**
   * Hides the finished turn from this session's card: it joins [baseline], so the stream never
   * projects it again, and only a newer turn appears. The thread continues, so the next message
   * keeps its context; the reply stays in the conversation.
   */
  private fun AssistantState.consumeSettledTurn(): AssistantState {
    val old = turn?.takeIf { hasSettledTurn } ?: return this
    synchronized(streamLock) { baseline = baseline + old.turnId }
    return copy(turn = null, task = null, taskId = null, appBuildTurnId = null, activityId = null,
      requestGeneration = requestGeneration + 1, voiceEntrySubmitted = false,
      optionsItemId = null, optionsDismissed = false, optionShare = null, pollPreparation = false,
      pollSource = null, failedText = null, error = null)
  }

  /** SystemUI drew the expanded card: a pending reveal is delivered. */
  fun revealShown() {
    if (flow.value.revealPending) flow.update { it.copy(revealPending = false) }
  }

  private fun voiceDeviceUnavailable(): Boolean = !org.agentos.agent.home.ScreenState.usable(context)

  /** Checked on main, immediately before SystemTakuLive reserves the session. */
  internal fun takuLiveVoiceBusy(): Boolean =
    assistantVoiceInUse(live.snapshot, gesture, voiceStartPending, voice.state.value, ChatVoiceSession.audioBusy())

  internal fun requireVoiceAvailable() {
    if (SystemTakuLive.active.value) throw AssistantException("VOICE_BUSY", "Taku Live is already active")
  }

  /** Home and the composer invoke these actions directly, without the provider's exception handler. */
  private fun voiceEntryBlocked(): Boolean {
    if (!SystemTakuLive.active.value) return false
    flow.update { it.copy(error = it.error ?: "VOICE_BUSY", voiceFailure = "VOICE_BUSY") }
    return true
  }

  private fun interruptVoiceForScreenOff() {
    // While another phone of the group is the one in use, this one only listens, and goes on listening with its screen off.
    if (SystemTakuLive.active.value && !org.agentos.live.handoff.Handoff.body.away) SystemTakuLive.stop()
    val hadCharacterInput = activeCharacterInvocation != null || flow.value.characterTryOn != null
    clearCharacterInvocation()
    ChatVoiceSession.interrupt()
    // A connected Live Talk session keeps listening with the screen off or locked; the Audio Engine
    // masks shared video until the phone is unlocked.
    val keepLive = liveDetached()
    if (!keepLive) endLiveTalk()
    // voiceContinuous mirrors Live Talk; it only means a hold to cancel when Live Talk is not kept.
    if (hadCharacterInput || gesture.held || gesture.phase == VoiceGesture.Phase.Listening ||
        !keepLive && flow.value.voiceContinuous || voice.state.value.listening) cancelVoice()
  }

  /** A hidden voice page releases capture; rotation and the Continuous handoff retain it. */
  fun onVoiceSurfaceStopped(gestureId: String, changingConfigurations: Boolean) {
    if (!changingConfigurations && gesture.id == gestureId &&
        (gesture.held || gesture.phase == VoiceGesture.Phase.Listening ||
          gesture.phase == VoiceGesture.Phase.Continuous && !handoffActivityLaunched)) cancelVoice()
  }

  /** Automatic retries have no RPC caller to receive failures; never throw on the main loop. */
  private fun restartVoice() {
    try {
      startVoice(VoiceTarget.Hold, VoiceDestination.Submit)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
      throw cancelled
    } catch (error: Exception) {
      if (error is AssistantException && error.code == "DEVICE_LOCKED") {
        cancelVoice()
      } else {
        val code = (error as? AssistantException)?.code ?: "VOICE_UNAVAILABLE"
        revokeVoice()
        flow.update { it.copy(error = voiceError(code), voiceFailure = code) }
      }
    }
  }

  private fun publishGesture() = flow.update { it.copy(holdZone = gesture.zone) }

  private class CharacterInvocation(val id: String) {
    val capture = CompletableDeferred<Unit>()
  }

  private var activeCharacterInvocation: CharacterInvocation? = null
  private var stagedCharacterTextInvocation: String? = null
  private var characterTextInvocation: String? = null
  private var pendingCharacterInputRequest: String? = null

  private val characterTryOn by lazy {
    CharacterTryOn(context, scope,
      eligible = { id -> activeCharacterInvocation?.id == id },
      unlocked = { !voiceDeviceUnavailable() },
      publish = { value ->
        flow.update { it.copy(characterTryOn = value, island = if (value != null) IslandMode.Hidden else it.island) }
      },
      handedOff = {
        flow.update { it.copy(island = IslandMode.Hidden) }
        closeEntry()
      },
    )
  }

  /** The gesture owns the input immediately; its optional screenshot can follow on a worker. */
  internal fun beginCharacterInvocation(id: String?, forSystemText: Boolean) {
    clearCharacterInvocation()
    activeCharacterInvocation = id?.let(::CharacterInvocation)
    stagedCharacterTextInvocation = id.takeIf { forSystemText }
  }

  internal fun finishCharacterCapture(id: String, source: String?, invoked: Long, captured: Long, jpeg: ByteArray?) {
    val invocation = activeCharacterInvocation
    if (invocation?.id != id || invocation.capture.isCompleted) {
      jpeg?.fill(0)
      return
    }
    if (source != null && jpeg != null) characterTryOn.offer(id, source, invoked, captured, jpeg)
    else jpeg?.fill(0)
    invocation.capture.complete(Unit)
  }

  /** The exported overlay can only claim a system capture once, then retain it across rotation. */
  internal fun openOverlayText(id: String?, restoring: Boolean): String? {
    if (restoring && id != null && characterTextInvocation == id && flow.value.entry == EntryMode.Text) return id
    val authorized = id?.takeIf { stagedCharacterTextInvocation == it && activeCharacterInvocation?.id == it }
    open(EntryMode.Text)
    characterTextInvocation = authorized
    return authorized
  }

  internal fun onCharacterTextStopped(id: String) {
    if (characterTextInvocation != id) return
    clearCharacterTextInput()
    discardPendingCharacterInputRequest()
    discardCharacterReference(id)
  }

  private fun clearCharacterTextInput() {
    stagedCharacterTextInvocation = null
    characterTextInvocation = null
  }

  internal fun discardCharacterReference(id: String) {
    if (activeCharacterInvocation?.id == id) clearCharacterInvocation()
  }

  private fun clearCharacterInvocation() {
    pendingCharacterInputRequest = null
    clearCharacterTextInput()
    val previous = activeCharacterInvocation
    activeCharacterInvocation = null
    previous?.capture?.complete(Unit)
    characterTryOn.clear()
  }

  private fun discardPendingCharacterInputRequest() {
    val invocation = pendingCharacterInputRequest ?: return
    pendingCharacterInputRequest = null
    discardCharacterReference(invocation)
  }

  internal suspend fun requestCharacterTryOn(label: String?): CharacterTryOn.RequestResult {
    val result = characterTryOn.request(label)
    if (result is CharacterTryOn.RequestResult.Confirming &&
        flow.value.characterTryOn?.takeIf { it.requestId == result.requestId }?.useSystemIsland == false) {
      runCatching {
        context.startActivity(Intent(context, AssistantOverlayActivity::class.java)
          .putExtra("mode", "character")
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
      }.onFailure { Log.w(TAG, "Character confirmation overlay unavailable: ${it.javaClass.simpleName}") }
    }
    return result
  }

  internal fun confirmCharacter(requestId: String) = characterTryOn.confirm(requestId)

  fun cancelCharacter(requestId: String) {
    characterTryOn.cancel(requestId)
    closeEntry()
  }

  fun prepareHold(id: String, source: String, startedAt: Long): Boolean {
    if (id == gesture.id) return false
    requireVoiceAvailable()
    if (live.snapshot?.open == true) throw AssistantException("VOICE_BUSY", "Live Talk is already active")
    if (voice.state.value.listening) throw AssistantException("VOICE_BUSY", "voice is already active")
    val changed = gesture.prepare(id, source, startedAt, android.os.SystemClock.uptimeMillis())
    if (changed) {
      discardPendingCharacterInputRequest()
      clearCharacterTextInput()
      heldMenu = if (source == "system") MenuCapture.currentReview() else null
      flow.update { it.copy(holdZone = gesture.zone, voiceEntrySubmitted = false) }
    }
    return changed
  }

  internal fun hasMenuForHold(id: String?): Boolean =
    id != null && gesture.id == id && gesture.held && heldMenu != null

  /** UI handshake: a terminal event received during cold start prevents any later microphone open. */
  fun activateHold(id: String) {
    if (gesture.source == "system" && gesture.expired(android.os.SystemClock.uptimeMillis())) { cancelVoice(); return }
    if (!gesture.activate(id)) return
    publishGesture()
    flow.update { it.copy(expansionRequest = ++expansionSequence) }
    startVoice(VoiceTarget.Hold, VoiceDestination.AwaitGesture)
  }

  /**
   * A hold may follow (the home is in front, a finger is on the entry): connect to the Audio Engine
   * now, so the press only waits for the microphone. Never opens a session or the microphone.
   */
  fun prewarmVoice() {
    if (SystemTakuLive.active.value || live.snapshot?.open == true || voiceDeviceUnavailable()) return
    voice.prewarm()
  }

  /** The home left the foreground: stop keeping the Engine connection for a hold. */
  fun releaseVoicePrewarm() = voice.releasePrewarm()

  fun beginDesktopHold() {
    if (voiceEntryBlocked()) return
    if (gesture.held || gesture.phase == VoiceGesture.Phase.Listening || gesture.phase == VoiceGesture.Phase.Continuous) return
    val now = android.os.SystemClock.uptimeMillis()
    if (prepareHold(UUID.randomUUID().toString(), "desktop", now)) activateHold(gesture.id)
  }

  fun moveHold(x: Float, y: Float, width: Float, height: Float): Boolean {
    if (!x.isFinite() || !y.isFinite() || !width.isFinite() || !height.isFinite() || width <= 0 || height <= 0)
      throw AssistantException("INVALID_ARGUMENT", "coordinates must be finite and dimensions positive")
    val zone = org.agentos.agent.home.ui.assistant.VoiceArcs(width, height, context.resources.displayMetrics.density)
      .zone(androidx.compose.ui.geometry.Offset(x, y), width * 16f / 412f)
    val changed = zone != gesture.zone
    gesture.move(zone); publishGesture()
    return changed
  }

  fun releaseHold() {
    if (!gesture.held) return // The latched page / Live Talk owns subsequent taps.
    if (gesture.phase == VoiceGesture.Phase.Pending) return cancelVoice()
    when (gesture.zone) {
      VoiceGesture.Zone.Cancel -> cancelVoice()
      VoiceGesture.Zone.KeepTalking -> keepTalking()
      // Release to send: recognition stops here and its complete transcript is sent once. A
      // backend that already finalized while the pointer was held sends that result.
      VoiceGesture.Zone.None -> finishVoice()
    }
  }

  fun keepTalking() {
    if (voiceEntryBlocked()) return
    if (!gesture.keepTalking()) return
    val gestureId = gesture.id
    val currentEditor = editor
    handoffEditor = currentEditor
    handoffActivityLaunched = false
    live.begin(flow.value.threadId, handoff = true, entry = "keep_talking")
    // Bind and handshake the engine while the dictation lease is handed over and the chat opens.
    live.prewarm()
    publishGesture()
    handoffOperation = delivery.handoff()
    apply(delivery.settle(voice.state.value, flow.value.draft))
    if (handoffOperation == null && !voiceStartPending) live.finishHandoff(null)
    liveLaunchJob = scope.launch {
      try {
        // The microphone lease handoff (handingOff) and the visible-chat HOST_REQUIRED contract gate
        // the connection; no fixed wait is needed before opening the chat.
        val started = android.os.SystemClock.elapsedRealtime()
        val id = flow.value.threadId ?: liveDelivery.createThread()
        if (live.snapshot?.open != true || gesture.id != gestureId) return@launch
        live.snapshot?.sessionId?.let { live.noteConnectStage(it, "createThreadMs", android.os.SystemClock.elapsedRealtime() - started) }
        live.bindHandoff(id)
        flow.update { it.copy(entry = EntryMode.None, island = IslandMode.Hidden) }
        handoffActivityLaunched = true
        context.startActivity(Intent().setClassName(context.packageName, CHAT_ACTIVITY)
          .putExtra("threadId", id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        connectLiveTalk()
        delay(10_000)
        if (live.snapshot?.generation == 0L && !chatVisible(id)) {
          live.failHandoff("HOST_REQUIRED")
          revokeVoice()
        }
      } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        if (live.snapshot?.open == true && gesture.id == gestureId) {
          live.failHandoff("THREAD_UNAVAILABLE")
          revokeVoice()
          flow.update { it.copy(error = "THREAD_UNAVAILABLE") }
        }
      }
    }
  }

  fun startLiveTalk(threadId: String) {
    val id = threadId.trim().ifEmpty { null }
    requireLiveHost(id)
    val snapshot = live.snapshot
    if (snapshot?.open == true && snapshot.threadId == id && snapshot.lifecycle in setOf("connecting", "active")) return
    if (snapshot?.open == true && snapshot.threadId != id)
      throw AssistantException("SESSION_CHANGED", "Live Talk belongs to another conversation")
    revokeVoice(cancelCapture = false)
    if (voice !is EngineVoiceInput) voice.cancel()
    flow.update { it.copy(entry = EntryMode.None, island = IslandMode.Hidden) }
    live.begin(id)
    connectLiveTalk()
  }

  /**
   * Hey Taku: Taku Audio heard the wake word and keeps what followed under [LiveWake.Request.wakeId].
   * This starts a Live call with the user's Live provider (the engine's selection; none is named
   * here) in a new conversation, and never opens the chat. Unlocked, the call shows over the current
   * app ([liveWake]); locked, it is the locked Live call with the locked card. The engine decides
   * between answering the captured speech and greeting, so no greeting is asked for here.
   */
  internal fun wakeLiveTalk(request: LiveWake.Request): LiveTalkSnapshot {
    val current = live.snapshot
    val voiceBusy = live.handingOff || gesture.held || voiceStartPending || voice.state.value.listening
    LiveWake.refusal(current?.open == true, current?.lifecycle, voiceBusy)?.let {
      throw AssistantException(it, "Voice is already active")
    }
    if (!EngineVoiceInput.available(context)) throw AssistantException("VOICE_UNAVAILABLE", "The Taku Audio Engine is not installed")
    liveLaunchJob?.cancel(); liveLaunchJob = null
    revokeVoice(cancelCapture = false)
    flow.update { it.copy(entry = EntryMode.None, island = IslandMode.Hidden) }
    val sessionId = live.beginWake(request.wakeId) ?: throw AssistantException("VOICE_BUSY", "Live Talk is already active")
    wakeSessionId = sessionId
    wakeFolded = null
    liveWakeFlow.value = sessionId.takeIf { LiveWake.overApp(request.locked, !voiceDeviceUnavailable()) }
    // No chat host and no video: the island hosts the call from its first connection.
    live.connect(sessionId)
    refreshLiveIsland()
    return live.snapshot ?: throw AssistantException("SESSION_CHANGED", "Live Talk has changed")
  }

  /** The wake card of [sessionId] folded (or could not be shown): the overlay goes with it. */
  internal fun liveWakeFolded(sessionId: String) {
    if (liveWakeFlow.value != sessionId) return
    liveWakeFlow.value = null
    wakeFolded = sessionId
    refreshLiveIsland()
  }

  fun stopLiveTalk(threadId: String? = null, sessionId: String? = null) {
    requireLiveSession(threadId, sessionId)
    endLiveTalk()
  }

  fun toggleLiveMic(threadId: String? = null) {
    val current = requireLiveSession(threadId, null)?.takeIf { it.open } ?: return
    setLiveMic(current.sessionId, !current.muted)
  }

  fun setLiveMic(sessionId: String, muted: Boolean) {
    val current = requireLiveSession(null, sessionId) ?: return
    if (!current.open || current.muted == muted) return
    if (!muted) {
      // Spec B 2.1 & 2.5: muting and unmuting an established Live call works directly from
      // the lock-screen card or Dynamic Island without unlocking or returning to chat.
      if (!liveDetached()) requireLiveHost(current.threadId)
    }
    live.setMuted(muted)
    if (muted && live.handingOff) {
      cancelPendingVoiceStart()
      delivery.revoke()
      voice.cancel()
      handoffOperation = null
      live.finishHandoff(null)
      connectLiveTalk()
    }
  }

  private fun assistScreenshotsEnabled(): Boolean =
    android.provider.Settings.Secure.getInt(context.contentResolver, "assist_screenshot_enabled", 1) != 0

  /** Shares `screen` frames in the open Live Talk session, or stops with `none`. Unlocked devices only. */
  fun setLiveVideo(sessionId: String, source: String) {
    if (source !in LiveTalk.VIDEO_SOURCES) throw AssistantException("INVALID_ARGUMENT", "source must be none or screen")
    val current = requireLiveSession(null, sessionId)?.takeIf { it.open } ?: throw AssistantException("SESSION_CHANGED", "Live Talk has changed")
    if (source != "none" && voiceDeviceUnavailable()) throw AssistantException("DEVICE_LOCKED", "Unlock the device before sharing the screen")
    if (source != "none" && !assistScreenshotsEnabled()) throw AssistantException("SCREENSHOTS_OFF", "Assistant screenshots are turned off")
    if (source != "none" && current.video.source == source && current.video.active) return
    live.setVideo(source)
  }

  /** Returns once Taku Audio accepted the text; a refusal (e.g. `LIVE_CONNECTING` while reconnecting) is thrown. */
  suspend fun sendLiveText(sessionId: String, text: String) {
    requireLiveSession(null, sessionId)?.takeIf { it.open } ?: throw AssistantException("SESSION_CHANGED", "Live Talk has changed")
    live.sendText(text)
  }

  private fun requireLiveSession(threadId: String?, sessionId: String?): LiveTalkSnapshot? {
    val current = live.snapshot
    if (sessionId != null && sessionId.isBlank()) throw AssistantException("INVALID_ARGUMENT", "sessionId must be nonempty")
    if ((sessionId != null && current?.sessionId != sessionId) ||
        (threadId != null && (current == null || current.threadId.orEmpty() != threadId)))
      throw AssistantException("SESSION_CHANGED", "Live Talk has changed")
    return current
  }

  private fun chatVisible(threadId: String?) = startedChats.isNotEmpty() &&
    ChatVoiceSession.get(context).visibleThread == threadId.orEmpty()

  private fun requireLiveHost(threadId: String?) {
    if (voiceDeviceUnavailable()) throw AssistantException("DEVICE_LOCKED", "Wake and unlock the device before opening Live Talk")
    requireVoiceAvailable()
    if (!chatVisible(threadId)) throw AssistantException("HOST_REQUIRED", "Open the target chat first")
    if (!EngineVoiceInput.available(context)) throw AssistantException("VOICE_UNAVAILABLE", "The Taku Audio Engine is not installed")
  }

  internal fun onChatVoiceFocus(threadId: String?, previousThreadId: String? = null) {
    if (!threadId.isNullOrBlank() && flow.value.hasSettledTurn) showInChat(threadId)
    try { focusLive(threadId, previousThreadId) } finally { refreshLiveIsland() }
  }

  private fun refreshLiveIsland() {
    val current = live.snapshot
    val inChat = startedChats.isNotEmpty() && !voiceDeviceUnavailable()
    liveIslandFlow.value = current != null && current.open && !live.handingOff &&
      current.generation > 0L && !inChat
    // A wake call whose chat opened is an ordinary Live call from then on.
    if (current == null || !current.open || current.sessionId != wakeSessionId || current.threadId != null && chatVisible(current.threadId)) {
      wakeSessionId = null; wakeFolded = null; liveWakeFlow.value = null
    }
    val running = liveIslandFlow.value && current?.lifecycle in setOf("connecting", "active") && !voiceDeviceUnavailable()
    val wakeShown = running && current != null && liveWakeFlow.value == current.sessionId
    liveGlowFoldedFlow.value = current != null && current.sessionId == wakeFolded
    val overlay = org.agentos.agent.home.ui.assistant.WorkingGlowOverlay.get(context)
    // Spec B 2.6: screen-edge-glow is only for active delegated background tasks outside fullscreen Live.
    val activeDelegatedTask = current != null && current.open &&
      (listOfNotNull(current.task) + current.tasks).any { it.state in setOf("queued", "running", "needs_user") }
    overlay.request(this, wakeShown || (running && activeDelegatedTask && !liveGlowFoldedFlow.value))
    overlay.requestLightField(this, wakeShown, current?.takeIf { it.capturing }?.levels?.lastOrNull() ?: 0f)
  }

  /**
   * The island's Live card actions. Each acts only on the session the card was posted for, and Mute and
   * Share set the state their button showed (Spec B 2.4).
   */
  fun liveIslandAction(action: String, sessionId: String?, muted: Boolean?, sharing: Boolean? = null) {
    val current = live.snapshot?.takeIf { it.open } ?: return
    val tap = org.agentos.agent.home.island.LiveIslandCard.tap(action, sessionId, muted, current.sessionId, sharing) ?: return
    when (tap.action) {
      org.agentos.agent.home.island.LiveIslandCard.SHARE -> {
        val share = tap.sharing ?: return
        if (share && (!current.capabilities.screenShare || voiceDeviceUnavailable())) return
        try {
          setLiveVideo(tap.sessionId, if (share) "screen" else "none")
        } catch (e: AssistantException) {
          if (e.code == "SCREENSHOTS_OFF") {
            Toast.makeText(context, org.agentos.agent.home.R.string.live_screen_share_disabled, Toast.LENGTH_SHORT).show()
          }
        }
      }
      org.agentos.agent.home.island.LiveIslandCard.MUTE -> setLiveMic(tap.sessionId, tap.muted ?: return)
      org.agentos.agent.home.island.LiveIslandCard.STOP -> stopLiveTalk(sessionId = tap.sessionId)
    }
  }

  private fun focusLive(threadId: String?, previousThreadId: String?) {
    val current = live.snapshot?.takeIf { it.open } ?: return
    if (handoffEditor != null && current.generation == 0L && current.threadId.orEmpty() != threadId) return
    if (threadId == null) {
      if (previousThreadId == null) return
      if (previousThreadId.isNotEmpty() || current.threadId == null) { releaseLiveHost(); return }
      // React releases the empty chat owner immediately before adopting the new thread.
      scope.launch {
        delay(150)
        val latest = live.snapshot
        if (latest?.sessionId == current.sessionId && !chatVisible(latest.threadId)) releaseLiveHost()
      }
    } else if (threadId != current.threadId.orEmpty()) {
      releaseLiveHost()
    } else {
      connectLiveTalk()
    }
  }

  /** Reads the locked-read setting off the main thread; the newest read wins, and a failed read refuses locked reads. */
  private fun readLiveLockedReads() {
    liveLockedReadsJob?.cancel()
    liveLockedReadsJob = scope.launch {
      liveLockedReads = withContext(Dispatchers.IO) { LiveTalkSetup.allowLockedReads(context) }
    }
  }

  private fun connectLiveTalk() {
    val current = live.snapshot ?: return
    if (handoffEditor != null && !handoffActivityLaunched) return
    if (live.handingOff || current.lifecycle != "connecting" || !chatVisible(current.threadId)) return
    val chat = ChatVoiceSession.get(context)
    chat.releaseForLive { released ->
      if (live.snapshot?.sessionId != current.sessionId || live.snapshot?.lifecycle != "connecting" ||
          voiceDeviceUnavailable() || !chatVisible(current.threadId)) return@releaseForLive
      if (released) live.connect(current.sessionId) else live.failHandoff("RESOURCE_BUSY")
    }
  }

  /**
   * A Live Talk session that has connected outside a handoff keeps running when its chat leaves
   * the screen or another conversation opens; the island's Live capsule hosts it until it is
   * stopped. That includes an established conversation that is reconnecting automatically. A chat
   * session still making its first connection or
   * handing off needs its chat and ends instead.
   */
  private fun liveDetached(): Boolean {
    val current = live.snapshot ?: return false
    return current.open && !live.handingOff && current.generation > 0L &&
      (current.lifecycle in DETACHABLE || current.lifecycle == "connecting" &&
        (current.connection.phase == "reconnecting" || current.sessionId == wakeSessionId))
  }

  private fun releaseLiveHost() { if (!liveDetached()) endLiveTalk() }

  private fun endLiveTalk() {
    if (live.snapshot?.open != true) return
    liveLaunchJob?.cancel(); liveLaunchJob = null
    live.close()
    handoffOperation = null
    handoffActivityLaunched = false
    handoffEditor = null
    revokeVoice()
    flow.update { it.copy(entry = EntryMode.None, island = IslandMode.Hidden) }
  }

  fun gestureEvent(p: JSONObject) {
    val action = p.getString("action")
    if (action !in listOf("prepare", "move", "heartbeat", "end", "cancel"))
      throw AssistantException("INVALID_ARGUMENT", "unknown gesture action")
    val id = p.getString("id")
    if (action == "prepare") { prepareHold(id, p.optString("source", "system"), p.getLong("time")); return }
    if (!gesture.event(id, p.getLong("sequence"), p.getLong("time"), android.os.SystemClock.uptimeMillis())) return
    when (action) {
      "move" -> moveHold(p.getDouble("x").toFloat(), p.getDouble("y").toFloat(), p.getDouble("width").toFloat(), p.getDouble("height").toFloat())
      "end" -> releaseHold()
      "cancel" -> cancelVoice()
    }
  }

  private var hintJob: Job? = null
  fun setHint(expanded: Boolean) {
    if (expanded && state.value.entry != EntryMode.None) throw AssistantException("BUSY", "an input is already open")
    hintJob?.cancel()
    flow.update { it.copy(hintExpanded = expanded) }
    if (expanded) hintJob = scope.launch { delay(4_000); flow.update { it.copy(hintExpanded = false) } }
  }

  // ---- Entry and island ---------------------------------------------------------------

  /** Opening another text entry must not discard a recording or its pending final result. */
  val canOpenText: Boolean get() = !voice.state.value.listening && !gesture.held

  /** Text input alone does not reopen a hidden conversation. Sending requests its own expansion. */
  fun open(mode: EntryMode) {
    if (mode == EntryMode.None) return closeEntry()
    if (mode == EntryMode.Voice) { requireVoiceAvailable(); beginDesktopHold(); return }
    if (mode == EntryMode.Text && !canOpenText) return
    discardPendingCharacterInputRequest()
    clearCharacterTextInput()
    if (mode == EntryMode.Text && flow.value.entry != EntryMode.Text) revokeVoice()
    flow.update { current ->
      val s = if (current.island == IslandMode.Hidden) current.consumeSettledTurn() else current
      val island = when {
        s.island == IslandMode.Hidden && s.idle && s.threadId != null -> IslandMode.Hidden
        s.island == IslandMode.Full -> IslandMode.Full
        else -> IslandMode.Expanded
      }
      s.copy(entry = mode, activityId = s.activityId ?: UUID.randomUUID().toString(),
        hintExpanded = false, voiceFailure = null, island = island, error = null)
    }
    refreshDraft()
    adoptMainThread()
  }

  /**
   * BUG-0063: an entry that opens with no conversation of its own (the bottom entry, the side-key
   * overlay in another app) continues TAKU, the main conversation the chat shows (gateway
   * `readMainThread`), so what is sent here lands there and never in a new Task. TAKU's earlier
   * turns stay out of the island ([adoptBaseline]): it opens on its greeting and then shows the
   * reply to what is sent from here. Words already waiting in the new-conversation draft go along
   * once (a handoff); a draft holding attachments stays put, and the first message then starts a
   * conversation as before. With no TAKU thread yet, [ensureComposerThread] creates and claims one.
   */
  private fun adoptMainThread() {
    val current = editor
    if (current.threadId.isNotEmpty() || flow.value.threadId != null || flow.value.sending) return
    scope.launch {
      try {
        composerLock.withLock {
          if (editor !== current || flow.value.threadId != null || flow.value.sending) return@withLock
          val main = withContext(worker) { HomeComposer.mainThread(gateway) }
          if (main.isNullOrEmpty() || editor !== current || flow.value.threadId != null) return@withLock
          val waiting = composer.read("")
          if (waiting.attachments.isNotEmpty() || waiting.pending != null || current.edit != null || editor !== current) return@withLock
          if (waiting.text.isNotBlank()) {
            composer.handoff(main, UUID.randomUUID().toString(), waiting.text)
            composer.write(waiting, "")
          }
          if (editor !== current || flow.value.threadId != null) return@withLock
          replaceEditor(Editor(main))
          synchronized(streamLock) { adoptBaseline = true }
          flow.update { it.copy(threadId = main) }
          ensureStream(main)
        }
      } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        Log.w(TAG, "main conversation: ${(failure as? GatewayException)?.code ?: failure.message}")
      }
      refreshDraft()
    }
  }

  /**
   * Closes the input; an undelivered result loses eligibility. The island stays while there is
   * something to show, including a handed-off result still waiting to be drawn.
   */
  fun closeEntry() {
    SystemInvocation.end()
    discardPendingCharacterInputRequest()
    clearCharacterTextInput()
    if (flow.value.characterTryOn == null && activeCharacterInvocation != null) clearCharacterInvocation()
    releaseLiveHost()
    revokeVoice()
    flow.update { s ->
      val keep = s.working || s.turn != null || s.error != null || s.revealPending
      s.copy(entry = EntryMode.None, voiceEntrySubmitted = false, island = if (keep) s.island else IslandMode.Hidden)
    }
  }

  fun setAppBuild(thread: String, turnId: String, active: Boolean) { flow.update { it.withAppBuild(thread, turnId, active) } }

  fun setDraft(text: String) {
    val current = editor
    current.edit = Edit(text.take(MAX_TEXT), current.edit?.baseText ?: current.saved?.text ?: flow.value.draft)
    showDraft(current)
    saveDraft(current)
  }

  suspend fun commitDraft(text: String) {
    if (text.length > MAX_TEXT) throw AssistantException("INVALID_TEXT", "text must be at most $MAX_TEXT characters")
    val current = editor
    composerLock.withLock {
      if (editor !== current) throw AssistantException("THREAD_CHANGED", "The Home conversation changed")
      current.edit?.let { writeDraft(current, it) }
      val saved = composer.read(current.threadId)
      if (editor !== current) throw AssistantException("THREAD_CHANGED", "The Home conversation changed")
      val written = composer.write(saved, text)
      if (current.edit?.baseText == saved.text) current.edit?.baseText = written.text
      acceptDraft(current, written)
    }
  }

  suspend fun readDraftProjection() {
    val current = editor
    composerLock.withLock {
      if (editor === current) acceptDraft(current, composer.read(current.threadId))
    }
  }

  private fun showDraft(current: Editor) {
    if (editor === current) flow.update {
      it.copy(draft = current.edit?.text ?: current.saved?.text.orEmpty(),
        draftAttachmentNames = current.saved?.attachments?.map(HomeComposer.Attachment::name).orEmpty())
    }
  }

  private fun acceptDraft(current: Editor, saved: HomeComposer.Draft, written: Edit? = null) {
    current.saved = saved
    if (written != null && current.edit === written) current.edit = null
    else if (written != null) current.edit?.baseText = saved.text
    showDraft(current)
  }

  private suspend fun writeDraft(current: Editor, edit: Edit): HomeComposer.Draft {
    var saved = current.saved ?: composer.read(current.threadId).also { acceptDraft(current, it) }
    if (edit.text != saved.text) {
      if (edit.baseText != saved.text) throw draftConflict(current, edit, saved)
      saved = try {
        composer.write(saved, edit.text)
      } catch (failure: GatewayException) {
        if (failure.code != "DRAFT_REVISION_CONFLICT") throw failure
        val fresh = composer.read(current.threadId).also { acceptDraft(current, it) }
        when (fresh.text) {
          edit.text -> fresh
          edit.baseText -> composer.write(fresh, edit.text)
          else -> throw draftConflict(current, edit, fresh)
        }
      }
    }
    acceptDraft(current, saved, edit)
    return saved
  }

  /**
   * The shared draft changed under an unsaved edit. The conflict is reported once and the edit
   * is rebased onto the draft that is saved now: the user's text stays in the field, and if they
   * keep it, their next keystroke or send replaces the other draft. Without the rebase every
   * later save and send would fail on the same stale base.
   */
  private fun draftConflict(current: Editor, edit: Edit, saved: HomeComposer.Draft): GatewayException {
    edit.baseText = saved.text
    current.edit?.baseText = saved.text
    return GatewayException("DRAFT_REVISION_CONFLICT", "The shared draft changed")
  }

  private fun saveDraft(current: Editor) {
    if (current.writing) return
    current.writing = true
    scope.launch {
      try {
        while (current.edit != null) composerLock.withLock { current.edit?.let { writeDraft(current, it) } }
      } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        if (editor === current) flow.update { it.copy(error = composerError(failure)) }
      } finally {
        current.writing = false
      }
    }
  }

  private fun refreshDraft() = scope.launch {
    val current = editor
    try {
      composerLock.withLock {
        if (current !== editor) return@withLock
        val saved = composer.read(current.threadId)
        acceptDraft(current, saved)
        if (!flow.value.sending) pendingRequest(saved)?.let { reconcile(current, it) }
      }
    } catch (failure: Exception) {
      if (failure is kotlinx.coroutines.CancellationException) throw failure
      if (current === editor) flow.update { it.copy(error = composerError(failure)) }
    }
  }

  private fun pendingRequest(saved: HomeComposer.Draft) = composer.savedRequest(saved.threadId) ?: saved.pending

  private fun composerError(failure: Exception) = when (failure) {
    is GatewayException -> failure.code
    is AssistantException -> failure.code
    else -> "DRAFT_SAVE_FAILED"
  }

  /** Starter chips create an editable draft; they never submit a request. */
  fun choosePrompt(text: String) {
    if (text.isBlank() || text.length > MAX_TEXT) throw AssistantException("INVALID_ARGUMENT", "prompt must contain 1..$MAX_TEXT characters")
    cancelVoice()
    val current = editor
    val handoffId = UUID.randomUUID().toString()
    scope.launch {
      try {
        composerLock.withLock {
          if (editor !== current) return@withLock
          current.edit?.let { writeDraft(current, it) }
          val saved = composer.handoff(current.threadId, handoffId, text)
          current.edit?.baseText = saved.text
          acceptDraft(current, saved)
          if (editor !== current) return@withLock
          open(EntryMode.Text)
          context.startActivity(Intent(context, AssistantOverlayActivity::class.java)
            .putExtra("mode", "text").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
      } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        if (editor === current) flow.update { it.copy(error = composerError(failure)) }
      }
    }
  }

  fun expand(full: Boolean) {
    flow.update { if (it.island == IslandMode.Hidden && it.turn == null && !it.working) it else it.copy(island = if (full) IslandMode.Full else IslandMode.Expanded, expansionRequest = ++expansionSequence) }
  }

  fun collapseIsland() {
    flow.update { if (it.island == IslandMode.Hidden) it else it.copy(island = IslandMode.Collapsed) }
    org.agentos.agent.home.island.SystemIslandBridge.request(context, "collapse")
  }

  /**
   * The user followed the "fal API key missing" prompt to the fal setup page: the prompt has done
   * its job, so it leaves the island. Anything else on show (a reply, work in progress) stays. Once
   * a key is saved, the next voice input simply works.
   */
  fun clearVoiceSetupError() {
    if (flow.value.error != VOICE_FAL_KEY_MISSING) return
    revokeVoice()
    flow.update { s ->
      if (s.error != VOICE_FAL_KEY_MISSING) s
      else s.copy(error = null, voiceFailure = null, entry = EntryMode.None,
        island = if (s.working || s.turn != null) s.island else IslandMode.Hidden)
    }
  }

  /** Explicit assistant dismissal; outside card taps are owned by SystemUI and never call this. */
  fun dismiss() {
    SystemInvocation.end()
    releaseLiveHost()
    org.agentos.agent.home.island.SystemIslandBridge.request(context, "collapse")
    val s = flow.value
    if (s.working || s.needsUser) { revokeVoice(); flow.update { it.copy(island = IslandMode.Collapsed, entry = EntryMode.None, handoff = null, revealPending = false) }; return }
    reset()
  }

  /** Ends this home conversation; the thread stays in the full chat history. */
  fun reset() = reset(Editor(""))

  private fun reset(next: Editor) {
    SystemInvocation.end()
    // A Live Talk session that already runs on its own (island capsule) survives a reset of this card.
    releaseLiveHost()
    clearCharacterInvocation()
    liveLaunchJob?.cancel(); liveLaunchJob = null
    revokeVoice()
    replaceEditor(next)
    flow.value = AssistantState(online = flow.value.online, requestGeneration = flow.value.requestGeneration + 1)
  }

  private fun replaceEditor(next: Editor) {
    threadCreation.invalidate()
    editor = next
    openingConversation = false
    val jobs = listOfNotNull(streamJob, pollJob)
    streamJob = null; pollJob = null
    scope.launch { jobs.forEach { it.cancelAndJoin() } }
    synchronized(streamLock) {
      // What this session has followed is not news to [watchAgent].
      stream?.takeIf { it.turns.isNotEmpty() }?.let { knownTurns.saw(it.threadId, it.turns.keys) }
      stream = next.threadId.takeIf(String::isNotEmpty)?.let(::SessionStreamState)
      baseline = emptySet()
      adoptBaseline = false
    }
  }

  // ---- Voice ---------------------------------------------------------------------------

  /**
   * Releasing the hold (or an Agent's `assistant/voice-finish`, its release) or, in Keep Talking,
   * a measured utterance boundary: finalize and send exactly once. Released before capture
   * started, nothing was heard and the operation is dropped.
   */
  fun finishVoice() {
    // Released while the start still waits for a reply reader to stop: latch now, as a release
    // after the start would, so the deferred start aims at Submit (finalize on silence, send once)
    // instead of waiting for a release that already happened.
    if (voiceStartPending && voice.state.value.phase == VoicePhase.Idle && flow.value.entry == EntryMode.Voice) {
      if (!live.handingOff && gesture.latch()) publishGesture()
      return
    }
    val v = voice.state.value
    // No recording: a recycled or repeated finish must not close an unrelated open input.
    if (v.target != VoiceTarget.Hold || v.phase == VoicePhase.Idle || (flow.value.entry != EntryMode.Voice && !flow.value.voiceContinuous)) return
    // Released before capture: drop the operation instead of finishing nothing.
    if (v.phase == VoicePhase.Preparing) return cancelVoice()
    if (!live.handingOff) { gesture.latch(); publishGesture(); delivery.aim(VoiceDestination.Submit) }
    voice.finish()
    apply(delivery.settle(voice.state.value, flow.value.draft))
  }

  /** Slide to "Cancel" and release (1-1-2): revoke first, so no late result can be delivered. */
  fun cancelVoice() {
    closeEntry()
  }

  /**
   * Slide to "Text": the field opens immediately on the existing draft, the same capture finishes,
   * and its complete result is joined once to the draft as it is then. Never sends.
   */
  fun voiceToText() {
    heldMenu = null
    gesture.end(false); publishGesture()
    val v = voice.state.value
    if (v.phase == VoicePhase.Idle || v.phase == VoicePhase.Preparing) {
      // Nothing was captured yet: do not let a delayed start open a recorder; keep the draft.
      revokeVoice()
      flow.update { it.copy(entry = EntryMode.Text, island = if (it.island == IslandMode.Hidden) IslandMode.Expanded else it.island, error = null) }
      refreshDraft()
      return
    }
    flow.update { it.copy(entry = EntryMode.Text, island = if (it.island == IslandMode.Hidden) IslandMode.Expanded else it.island, error = null) }
    refreshDraft()
    delivery.aim(VoiceDestination.Draft)
    voice.finish()
    apply(delivery.settle(voice.state.value, flow.value.draft))
  }

  /** Microphone in the text field (1-5); stopping joins the complete result to the draft once. */
  fun startDictation() {
    if (!voiceEntryBlocked()) startVoice(VoiceTarget.Dictation, VoiceDestination.Draft)
  }
  fun stopDictation() {
    if (voiceStartPending) { cancelPendingVoiceStart(); return }
    delivery.aim(VoiceDestination.Draft)
    voice.finish()
    apply(delivery.settle(voice.state.value, flow.value.draft))
  }

  /**
   * Cancel arc: revoke delivery and stop the microphone now. The dissolve animation that follows
   * is presentation only, so it can never cancel a newer recording. Returns the revoked operation.
   */
  fun beginCancelledVoice(): Long? {
    heldMenu = null
    gesture.end(true); publishGesture()
    val operation = delivery.revoke()
    if (handoffEditor != null && live.snapshot?.generation == 0L) endLiveTalk()
    if (voice.state.value.phase != VoicePhase.Idle) voice.cancel()
    return operation
  }

  /** After the dissolve: close the input unless a newer recording already owns it. */
  fun endCancelledVoice(operation: Long?) {
    val current = delivery.lastOperationId
    if (operation != null && current != null && current != operation) return
    if (voice.state.value.phase != VoicePhase.Idle) return
    closeEntry()
  }

  private fun startVoice(target: VoiceTarget, destination: VoiceDestination) {
    requireVoiceAvailable()
    if (live.snapshot?.open == true) throw AssistantException("VOICE_BUSY", "Live Talk is already active")
    if (voiceDeviceUnavailable())
      throw AssistantException("DEVICE_LOCKED", "Wake and unlock the device before starting voice input")
    if (voiceStartPending) return
    if (voice.state.value.phase != VoicePhase.Idle) voice.cancel()
    flow.update { current ->
      val s = if (target == VoiceTarget.Hold) current.consumeSettledTurn() else current
      s.copy(
        entry = if (target == VoiceTarget.Hold) EntryMode.Voice else EntryMode.Text,
        voiceEntrySubmitted = false,
        activityId = s.activityId ?: UUID.randomUUID().toString(),
        island = if (s.island == IslandMode.Hidden || s.island == IslandMode.Collapsed) IslandMode.Expanded else s.island,
        hintExpanded = false, voiceFailure = null, error = null, retainedVoice = null,
      )
    }
    liveEndpoint.reset()
    val sequence = ++voiceStartSequence
    voiceStartPending = true
    val chat = ChatVoiceSession.get(context)
    chat.cancelDictation()
    chat.afterSpeech {
      if (sequence != voiceStartSequence) return@afterSpeech
      voiceStartPending = false
      if (voiceDeviceUnavailable()) { interruptVoiceForScreenOff(); return@afterSpeech }
      voice.start(target)
      val operation = voice.state.value.operationId ?: return@afterSpeech
      val settledDestination = when {
        live.handingOff -> VoiceDestination.Live
        destination == VoiceDestination.AwaitGesture && !gesture.held -> VoiceDestination.Submit
        else -> destination
      }
      if (settledDestination == VoiceDestination.Live) handoffOperation = operation
      delivery.begin(operation, settledDestination)
      apply(delivery.settle(voice.state.value, flow.value.draft))
    }
  }

  private fun cancelPendingVoiceStart() {
    voiceStartSequence++
    voiceStartPending = false
  }

  /** Any conversation boundary: an undelivered result may no longer touch the session. */
  private fun revokeVoice(cancelCapture: Boolean = true) {
    heldMenu = null
    cancelPendingVoiceStart()
    gesture.end(true); publishGesture()
    delivery.newGeneration()
    if (cancelCapture && voice.state.value.phase != VoicePhase.Idle) voice.cancel()
  }

  private fun watchVoice() {
    voiceJob?.cancel()
    voiceJob = scope.launch { voice.state.collect { v ->
      if (v.ready) liveEndpoint.observe(v.levels.lastOrNull() ?: 0f, android.os.SystemClock.uptimeMillis())
      apply(delivery.settle(v, flow.value.draft))
    } }
  }

  private fun openTikTokInputConfirmation(text: String, mode: EntryMode, invocation: String?): Boolean {
    val current = flow.value
    if (invocation == null || current.entry != mode || current.voiceContinuous || current.working ||
        current.sending || current.needsUser || current.pollRetryOperation != null || openingConversation ||
        current.draftAttachmentNames.isNotEmpty() || pendingCharacterInputRequest != null ||
        (current.characterTryOn != null && current.characterTryOn.phase != CharacterTryOnPhase.Failed)) return false
    val characterInvocation = activeCharacterInvocation?.takeIf { it.id == invocation } ?: return false
    if (!CharacterTryOnPolicy.isPointingCommand(text) ||
        (characterInvocation.capture.isCompleted && characterTryOn.reference()?.id != invocation)) return false
    val inputEditor = editor
    val submittedEdit = inputEditor.edit?.takeIf { it.text == text }
    if (composer.savedRequest(inputEditor.threadId) != null || inputEditor.saved?.pending != null) return false

    pendingCharacterInputRequest = invocation
    fun ownsInput(): Boolean = pendingCharacterInputRequest == invocation &&
      editor === inputEditor && flow.value.entry == mode &&
      (mode != EntryMode.Text || characterTextInvocation == invocation)
    fun submitNormally() {
      pendingCharacterInputRequest = null
      clearCharacterTextInput()
      try { sendRequest(text, keepVoiceEntry = mode == EntryMode.Voice) }
      catch (failure: AssistantException) { recoverFailure(inputEditor, failure.code, text) }
    }
    scope.launch {
      // Only pointing commands wait briefly for the independently encoded reference.
      withTimeoutOrNull(1_000L) { characterInvocation.capture.await() }
      if (!ownsInput()) {
        if (pendingCharacterInputRequest == invocation) discardPendingCharacterInputRequest()
        return@launch
      }
      val reference = characterTryOn.reference()
      if (reference == null ||
          !CharacterTryOnPolicy.matchesTikTokCommand(text, reference.source, reference.id, invocation)) {
        submitNormally()
        return@launch
      }
      if (mode == EntryMode.Text) {
        // Draft attachments can change outside this surface. Read the actual revision before
        // intercepting its send, and leave attached or already-pending submissions to the composer.
        val intercepted = try {
          composerLock.withLock {
            if (!ownsInput()) return@withLock null
            val saved = composer.read(inputEditor.threadId)
            if (!ownsInput()) return@withLock null
            acceptDraft(inputEditor, saved)
            if (saved.attachments.isNotEmpty() || pendingRequest(saved) != null) return@withLock false
            // Clear only the submitted draft. A newer editor change or a different durable
            // draft still belongs to the user, even if it arrived while we read the revision.
            if (inputEditor.edit == null || inputEditor.edit === submittedEdit) {
              val remaining = if (saved.text == text) composer.write(saved, "") else saved
              if (remaining !== saved && submittedEdit == null) {
                inputEditor.edit?.takeIf { it.baseText == saved.text }?.baseText = remaining.text
              }
              acceptDraft(inputEditor, remaining, submittedEdit)
            }
            true
          }
        } catch (failure: Exception) {
          if (failure is kotlinx.coroutines.CancellationException) throw failure
          if (ownsInput()) {
            pendingCharacterInputRequest = null
            flow.update { it.copy(error = composerError(failure)) }
          }
          return@launch
        }
        if (!ownsInput()) {
          if (pendingCharacterInputRequest == invocation) discardPendingCharacterInputRequest()
          return@launch
        }
        if (intercepted != true) {
          submitNormally()
          return@launch
        }
      } else {
        gesture.end(false)
        publishGesture()
        voice.cancel()
      }
      // This command has been consumed locally. Later composer sends cannot claim its screenshot.
      SystemInvocation.end()
      val result = requestCharacterTryOn(null)
      if (pendingCharacterInputRequest != invocation) return@launch
      pendingCharacterInputRequest = null
      closeEntry()
      // The native card handles configuration failures. An expired reference may leave no card.
      if (result is CharacterTryOn.RequestResult.Unavailable && flow.value.characterTryOn == null) {
        Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
      }
    }
    return true
  }

  private fun apply(effect: VoiceEffect) {
    if (live.handingOff && effect is VoiceEffect.Failed) {
      live.finishHandoff(null)
      handoffOperation = null
      voice.cancel()
      connectLiveTalk()
      return
    }
    when (effect) {
      VoiceEffect.None -> Unit
      is VoiceEffect.Live -> {
        if (!live.handingOff || handoffOperation != effect.operationId) return
        handoffOperation = null
        live.finishHandoff(effect.text)
        voice.cancel()
        connectLiveTalk()
      }
      is VoiceEffect.Draft -> {
        setDraft(effect.text)
        flow.update { it.copy(retainedVoice = null) }
      }
      is VoiceEffect.Retained -> flow.update {
        it.copy(retainedVoice = effect.result, island = if (it.island == IslandMode.Hidden) IslandMode.Expanded else it.island)
      }
      is VoiceEffect.Send -> {
        val menu = heldMenu
        heldMenu = null
        if (menu == null) {
          val systemHold = gesture.id.takeIf {
            gesture.source == "system" && gesture.phase == VoiceGesture.Phase.Listening && voice.state.value.target == VoiceTarget.Hold
          }
          if (openTikTokInputConfirmation(effect.text, EntryMode.Voice, systemHold)) return
          try { send(effect.text, keepVoiceEntry = true) }
          catch (e: AssistantException) { recoverFailure(editor, e.code, effect.text) }
        } else {
          val text = effect.text.trim()
          val submission = HomeComposer.MenuSubmission(text, menu.photo, menu.scan.toJson(), SystemInvocation.latest)
          try { sendRequest(text, keepVoiceEntry = true, menu = submission) }
          catch (e: AssistantException) {
            // Refused before anything was staged: keep what was said for Edit, as a failed menu
            // delivery does, and a menu refused only for being busy for Retry once the turn ends.
            if (e.code == "BUSY" && editor.menuSubmission == null) editor.menuSubmission = submission
            recoverFailure(editor, e.code, text)
          }
        }
      }
      is VoiceEffect.Failed -> {
        heldMenu = null
        // Errors stop recognition, but never silently navigate away from the listening page.
        flow.update { it.copy(error = voiceError(effect.code), voiceFailure = effect.code,
          island = if (it.voiceContinuous) IslandMode.Hidden else if (it.island == IslandMode.Hidden) IslandMode.Expanded else it.island) }
      }
      VoiceEffect.CloseEntry -> if (flow.value.entry != EntryMode.Voice && !flow.value.voiceContinuous) closeEntry()
    }
  }

  fun selectOption(replyId: String, itemId: String) {
    if (flow.value.share?.busy == true) throw AssistantException("BUSY", "The poll action is in progress.")
    val options = flow.value.optionsFor(replyId)
    if (options.items.none { it.id == itemId }) throw AssistantException("INVALID_ARGUMENT", "Unknown option")
    flow.update { if (it.options?.sourceIdentity != options.sourceIdentity) it else it.copy(optionsItemId = itemId) }
  }

  fun dismissOptions(replyId: String) {
    if (flow.value.share?.busy == true) throw AssistantException("BUSY", "The poll action is in progress.")
    val options = flow.value.optionsFor(replyId)
    flow.update { if (it.options?.sourceIdentity != options.sourceIdentity) it else it.copy(optionsDismissed = true, optionShare = null, island = IslandMode.Collapsed, entry = EntryMode.None) }
  }

  fun showOptions(replyId: String) {
    val before = flow.value
    if (before.share?.busy == true) throw AssistantException("BUSY", "The poll action is in progress.")
    val options = before.optionsFor(replyId)
    flow.update {
      if (it.options?.sourceIdentity != options.sourceIdentity) it
      else it.copy(optionsDismissed = false, island = if (it.share == null) IslandMode.Expanded else IslandMode.Full)
    }
    // A visible result may still be awaiting a successful overlay launch.
    before.candidatePresentationIdentity?.let(::presentOptions)
  }

  fun openOptionShare(replyId: String) {
    val id = UUID.randomUUID().toString()
    flow.update { current ->
      val options = current.optionsFor(replyId)
      if (!current.optionsVisible) throw AssistantException("REQUEST_EXPIRED", "Open the current options first.")
      if (current.share != null) current
      else {
        val share = OptionShare(id = id, generation = current.requestGeneration, threadId = current.threadId, options = options)
        share.validatePollOptions()
        current.copy(optionShare = share, island = IslandMode.Full)
      }
    }
  }

  private fun shareFor(replyId: String): OptionShare = flow.value.share?.takeIf { it.options.replyId == replyId }
    ?: throw AssistantException("REQUEST_EXPIRED", "This share no longer belongs to the current request.")

  fun cancelOptionShare(replyId: String) {
    if (shareFor(replyId).busy) throw AssistantException("BUSY", "The poll action is in progress.")
    flow.update { it.copy(optionShare = null, optionsDismissed = false, island = IslandMode.Expanded) }
  }

  /** Selection is reversible and grants no send authorization. */
  fun pickOptionPollRecipient(replyId: String) {
    val share = shareFor(replyId)
    if (share.busy) throw AssistantException("INVALID_STATE", "The poll editor is not open.")
    val pickerId = UUID.randomUUID().toString()
    flow.update { it.copy(optionShare = share.copy(busy = true, pollPickerId = pickerId, error = null)) }
    try {
      context.startActivity(Intent(context, AssistantOverlayActivity::class.java).putExtra("mode", "poll-recipient").putExtra("pickerId", pickerId)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: Exception) {
      completePollRecipient(pickerId, null, "WhatsApp could not open. The poll has not been sent.")
    }
  }

  internal fun completePollRecipient(pickerId: String, recipient: PollRecipient?, error: String? = null) {
    val share = flow.value.share ?: return
    val selected = share.completeRecipient(pickerId, recipient, error) ?: return
    flow.update { current ->
      if (current.share?.pollPickerId != pickerId) current else current.copy(
        optionShare = selected,
        island = IslandMode.Full)
    }
    flow.value.takeIf { it.options?.sourceIdentity == share.options.sourceIdentity }
      ?.candidatePresentationIdentity?.let(::presentOptions)
  }

  fun setOptionPoll(replyId: String, question: String) {
    val share = shareFor(replyId)
    if (share.busy) throw AssistantException("INVALID_STATE", "The poll editor is busy.")
    if (!validPollQuestionInput(question)) {
      flow.update { it.copy(optionShare = share.copy(error = "Enter a poll question of 1–120 characters.")) }
      throw AssistantException("INVALID_POLL_QUESTION", "Enter a poll question of 1–120 characters.")
    }
    flow.update { it.copy(optionShare = share.copy(pollQuestion = question, error = null)) }
  }

  fun prepareOptionPoll(replyId: String) {
    val share = shareFor(replyId)
    if (share.busy) throw AssistantException("INVALID_STATE", "The poll editor is not open.")
    share.validatePoll()
    val source = try {
      flow.value.pollPreparationSource(share)
    } catch (e: AssistantException) {
      flow.update { it.failCandidateShare(share.id, e.message ?: "The poll could not be prepared.") }
      throw e
    }
    val request = pollSendRequest(source, false)
    flow.update { it.copy(optionShare = share.copy(busy = true, error = null)) }
    scope.launch(worker) {
      try {
        val registered = gateway.call("diningPoll", JSONObject().put("action", "register").put("args", PollSendRestoration.binding(source)))
        if (registered.optString("intentId") != share.id || registered.optString("status") != "registered" ||
          registered.opt("sent") != false || registered.optString("wireQuestion") != share.wireQuestion ||
          !PollSendRestoration.matches(source, registered))
          throw AssistantException("POLL_SEND_UNVERIFIED", "The request could not be verified. Sending has not started.")
        withContext(Dispatchers.Main.immediate) {
          val latest = flow.value
          if (latest.share?.id != share.id) return@withContext
          latest.pollPreparationSource(share)
          // A separate execution conversation cannot steer or rewrite the source reply.
          reset()
          flow.update { it.copy(pollPreparation = true, pollSource = source, island = IslandMode.Expanded) }
          sendRequest(request, pollSendIntentId = source.sendIntentId)
        }
      } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        val message = (failure as? AssistantException)?.message
          ?: when ((failure as? GatewayException)?.code) {
            "POLL_INVALID_NAME", "POLL_OPTIONS_INVALID" -> "A native poll needs 2–12 different restaurant options."
            "POLL_INVALID_QUESTION" -> "Enter a poll question of 1–120 characters."
            "POLL_INVALID_GROUPNAME" -> "The selected group could not be read. Choose it again. The poll has not been sent."
            else -> "Could not start sending the poll. Try again shortly."
          }
        flow.update {
          if (it.pollSource == source) it.copy(error = "POLL_STATUS_UNAVAILABLE")
          else it.failCandidateShare(share.id, message)
        }
      }
    }
  }

  fun retryPollSend(inspectOnly: Boolean) {
    val owner = flow.value.pollSendContinuation()
    val operation = UUID.randomUUID().toString()
    flow.update {
      if (it.pollSendContinuation() != owner)
        throw AssistantException("POLL_REQUEST_EXPIRED", "This poll no longer belongs to the current request.")
      it.copy(sending = true, pollRetryOperation = operation, error = null)
    }
    scope.launch {
      var submitting = false
      try {
        val request = withContext(worker) {
          val journal = gateway.call("diningPoll", JSONObject().put("action", "status").put("args", JSONObject().put("intentId", owner.intentId)))
          val envelope = JSONObject().put("ok", true).put("result", journal)
          val execution = gateway.call("readSession", JSONObject().put("threadId", owner.executionThreadId).put("statusOnly", true))
          owner.request(envelope, execution, inspectOnly)
        }
        val current = flow.value
        if (current.pollRetryOperation != operation || !owner.owns(current)) return@launch
        flow.update { it.finishPollRetry(operation) }
        submitting = true
        sendRequest(request, pollSendIntentId = owner.intentId)
      } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        flow.update {
          if (!owner.owns(it) || (!submitting && it.pollRetryOperation != operation)) it
          else it.copy(error = (failure as? AssistantException)?.code ?: "POLL_STATUS_UNAVAILABLE")
        }
      } finally {
        flow.update { it.finishPollRetry(operation) }
      }
    }
  }

  internal fun acknowledgeCandidateOverlay(owner: Any, identity: String) {
    if (flow.value.candidatePresentationIdentity == identity) candidateOverlay.value = CandidateOverlay(owner, identity)
  }

  internal fun releaseCandidateOverlay(owner: Any, identity: String) {
    candidateOverlay.compareAndSet(CandidateOverlay(owner, identity), null)
  }

  private fun presentOptions(identity: String) {
    val state = flow.value
    if (state.candidatePresentationIdentity != identity || candidateOverlay.value?.identity == identity || !ScreenState.usable(context)) return
    runCatching {
      context.startActivity(Intent(context, AssistantOverlayActivity::class.java)
        .putExtra("mode", "options").putExtra("threadId", state.threadId).putExtra("replyId", state.options?.replyId)
        .putExtra("requestGeneration", state.requestGeneration).putExtra("candidateIdentity", identity)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }.onFailure { Log.w(TAG, "options presentation unavailable: ${it.javaClass.simpleName}") }
  }

  // ---- Messages ------------------------------------------------------------------------

  /** Sends the current shared draft or hands off a new text request. */
  fun send(text: String, keepVoiceEntry: Boolean = false) {
    if (!keepVoiceEntry && characterTextInvocation != null && pendingCharacterInputRequest != null)
      throw AssistantException("BUSY", "a character preview is already opening")
    if (!keepVoiceEntry && openTikTokInputConfirmation(text, EntryMode.Text, characterTextInvocation)) return
    sendRequest(text, keepVoiceEntry)
  }

  private fun sendRequest(
    text: String, keepVoiceEntry: Boolean = false, pollSendIntentId: String? = null,
    menu: HomeComposer.MenuSubmission? = null,
  ) {
    val message = text.trim()
    if (text.length > MAX_TEXT)
      throw AssistantException("INVALID_TEXT", "The message is too long")
    if (message.isEmpty() && flow.value.draftAttachmentNames.isEmpty())
      throw AssistantException("INVALID_TEXT", "Enter a message or select an attachment")
    val now = flow.value
    val current = editor
    val poll = now.pollSource?.takeIf { it.sendIntentId == pollSendIntentId }
    if (pollSendIntentId != null && (poll == null || now.working || now.needsUser || now.hasUnrelatedPollDraft()))
      throw AssistantException("POLL_REQUEST_EXPIRED", "The poll request can no longer be submitted.")
    if (now.sending || current.stagingMenu) throw AssistantException("BUSY", "a message is already being sent")
    if (openingConversation) throw AssistantException("BUSY", "the conversation is opening")
    val waiting = composer.savedRequest(current.threadId) ?: current.saved?.pending
    if (menu != null && (now.working || now.needsUser || live.snapshot?.open == true ||
        waiting != null && menu.threadId != current.threadId))
      throw AssistantException("BUSY", "Finish the current turn before submitting a menu")
    if (waiting != null) return checkDelivery(current, waiting)
    discardPendingCharacterInputRequest()
    clearCharacterTextInput()
    if (menu == null) current.menuSubmission = null
    current.stagingMenu = menu != null && menu.threadId != current.threadId
    val edit = current.edit?.takeIf { menu == null && it.text == text }
    val generation = threadCreation.generation
    // Never steer into a turn the home already gave up on (it may still read active until the interrupt lands).
    val steerTurn = if (menu == null) now.turn?.takeIf { it.active && !now.abandoned }?.turnId else null
    // Read before closing the entry can end the invocation. A menu names the invocation it was
    // spoken in, and the separate poll execution conversation cannot claim an invocation image.
    val invocationId = if (poll != null) null
      else SystemInvocation.forSubmit(if (menu == null) SystemInvocation.latest else menu.invocationId)
    flow.update { it.copy(requestGeneration = it.requestGeneration + 1, optionsDismissed = false, optionShare = null,
      pollPreparation = pollSendIntentId != null, pollSource = it.pollSource.takeIf { pollSendIntentId != null },
      voiceEntrySubmitted = keepVoiceEntry && it.entry == EntryMode.Voice,
      expansionRequest = if (keepVoiceEntry || it.voiceContinuous) it.expansionRequest else ++expansionSequence, sending = true, pending = message, error = null, failedText = null, abandoned = false, entry = if (it.entry == EntryMode.Voice && !keepVoiceEntry) EntryMode.None else it.entry,
      // The visible voice card keeps its notification identity through capture → reply.
      activityId = if (steerTurn == null && !(keepVoiceEntry && it.entry == EntryMode.Voice)) UUID.randomUUID().toString() else it.activityId,
      island = if (it.voiceContinuous) IslandMode.Hidden else if (it.island == IslandMode.Full) IslandMode.Full else IslandMode.Expanded,
      task = if (menu == null && steerTurn == null) null else it.task,
      turn = if (menu == null && steerTurn == null) null else it.turn,
      // A Home request is the user moving on: a handed-off reply no longer opens, nor claims the island.
      handoff = null) }
    scope.launch {
      var target = current
      try {
        composerLock.withLock {
          if (editor !== current || !flow.value.sending || flow.value.abandoned) return@withLock
          var saved = if (menu != null) {
            current.menuSubmission = menu
            val staged = menu.prepare(
              create = { withContext(worker) { HomeComposer.createThread(gateway) } },
              handoff = composer::handoff,
              attach = composer::attachMenuPhoto,
            )
            if (editor !== current || !flow.value.sending) return@withLock
            if (staged.threadId != current.threadId) {
              requireIdleBeforeMenu(current.threadId)
              if (editor !== current || !flow.value.sending) return@withLock
              target = Editor(staged.threadId).apply { menuSubmission = menu }
              replaceEditor(target)
              flow.update { it.copy(threadId = staged.threadId, pending = message,
                turn = null, task = null, taskId = null, appBuildTurnId = null) }
            }
            staged.also { acceptDraft(target, it) }
          } else {
            val id = ensureComposerThread(generation, current)
            if (poll != null) {
              // Freeze the source/execution reference durably before any poll submission.
              withContext(worker) { PollSendResumeStore.save(context, id, poll) }
              if (editor !== current || flow.value.abandoned) return@withLock
              composer.read(id).also { acceptDraft(current, it) }
            } else current.saved ?: composer.read(id).also { acceptDraft(current, it) }
          }
          val previous = pendingRequest(saved)
          if (previous != null) {
            flow.update { it.copy(pending = null) }
            reconcile(target, previous)
            return@withLock
          }
          if (poll != null) {
            if (current.edit != null || saved.attachments.isNotEmpty() || !isPollDraft(saved.text, poll))
              throw AssistantException("DRAFT_PRESENT", "The conversation has another unsent draft.")
            if (saved.text != text) saved = composer.write(saved, text).also { acceptDraft(current, it) }
          } else if (edit != null) saved = writeDraft(current, edit)
          else if (menu == null && saved.text != text) {
            saved = composer.handoff(saved.threadId, UUID.randomUUID().toString(), text)
            current.edit?.baseText = saved.text
            acceptDraft(current, saved)
          }
          if (editor !== target || flow.value.abandoned) return@withLock
          val request = HomeComposer.Request.new(saved, steerTurn,
            pollSendIntentId = pollSendIntentId, invocationId = invocationId)
          composer.remember(request)
          if (editor !== target || flow.value.abandoned) {
            composer.forget(request)
            return@withLock
          }
          if (steerTurn == null) synchronized(streamLock) { baseline = stream?.turns?.keys?.toSet() ?: emptySet() }
          ensureStream(request.threadId)
          val receipt = try {
            composer.submit(request)
          } catch (failure: Exception) {
            if (!HomeComposer.deliveryCouldBeUnknown(failure)) {
              composer.forget(request)
              throw failure
            }
            reconcile(target, request, allowPollSubmit = poll != null)
            return@withLock
          }
          if (receipt.terminal) finishDelivery(target, request, receipt)
          else reconcile(target, request, allowPollSubmit = poll != null)
        }
      } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        Log.w(TAG, "composer submission failed: ${composerError(failure)}")
        if (flow.value.sending) deliveryError(target, composerError(failure), message.takeIf { poll == null })
      } finally { current.stagingMenu = false }
    }
  }

  private suspend fun requireIdleBeforeMenu(threadId: String) {
    val status = if (threadId.isEmpty()) JSONObject() else withContext(worker) {
      gateway.call("readSession", JSONObject().put("threadId", threadId).put("statusOnly", true))
    }
    val state = flow.value
    val active = status.optJSONObject("native")?.optString("activeTurnId").orEmpty()
    val task = status.optJSONObject("task")?.optString("state") ?: state.task
    if (state.turn?.active == true || state.needsUser || active.isNotBlank() ||
        task in setOf("queued", "running", "needs_user") || live.snapshot?.open == true || openingConversation)
      throw AssistantException("BUSY", "Finish the current turn before submitting a menu")
  }

  private suspend fun reconcile(current: Editor, request: HomeComposer.Request, allowPollSubmit: Boolean = false) {
    var receipt = composer.receipt(request)
    if (receipt.state == "missing" && request.pollSendIntentId != null &&
      (!allowPollSubmit || flow.value.abandoned || flow.value.pollSource?.sendIntentId != request.pollSendIntentId)) {
      composer.forget(request)
      deliveryError(current, "POLL_REQUEST_EXPIRED", null)
      return
    }
    if (receipt.state == "missing") {
      // The gateway never reserved this request. Its ID makes submitting it again idempotent,
      // so settle it now instead of asking about the same unsent request on every later send.
      receipt = try {
        composer.submit(request)
      } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        val after = try { composer.receipt(request) } catch (lookup: Exception) {
          if (lookup is kotlinx.coroutines.CancellationException) throw lookup
          null
        }
        if (after?.state == "missing") {
          // Refused again and still unreserved: it was not sent. The caller reports why and keeps the text.
          composer.forget(request)
          throw failure
        }
        after ?: return deliveryError(current, "UNKNOWN_DELIVERY", request.text)
      }
    }
    if (receipt.terminal) {
      val saved = composer.read(request.threadId)
      if (saved.pending?.id == request.id) composer.settle(request)
      finishDelivery(current, request, receipt, saved.takeUnless { it.pending?.id == request.id })
    } else deliveryError(current, "UNKNOWN_DELIVERY", request.text)
  }

  private suspend fun finishDelivery(current: Editor, request: HomeComposer.Request, receipt: HomeComposer.Receipt,
    snapshot: HomeComposer.Draft? = null) {
    val saved = snapshot ?: composer.read(request.threadId)
    if (receipt.state != "notSent" && saved.text.isEmpty() && current.saved?.revision == request.revision)
      current.edit?.baseText = saved.text
    acceptDraft(current, saved)
    composer.forget(request)
    if (editor !== current) return
    if (receipt.state == "notSent") {
      deliveryError(current, receipt.code, request.text)
      return
    }
    if (flow.value.abandoned) {
      receipt.taskId?.let { task ->
        withContext(worker) { runCatching { gateway.call("cancelQueued", JSONObject().put("threadId", request.threadId).put("taskId", task)) } }
      }
      return
    }
    flow.update { s -> s.copy(sending = false, pending = if (s.sending) s.pending else null,
      error = if (s.error == "UNKNOWN_DELIVERY") null else s.error,
      taskId = receipt.taskId ?: s.taskId, task = if (receipt.taskId != null && s.turn == null) "queued" else s.task) }
    ensureStream(request.threadId)
    ensurePolling(request.threadId)
    if (current.menuSubmission?.threadId == request.threadId) {
      current.menuSubmission = null
      openConversation()
    }
  }

  private fun deliveryError(current: Editor, code: String, text: String?) {
    if (editor === current && !flow.value.abandoned) {
      if (current.menuSubmission?.canRetryAfter(code) == false) {
        // The photo is gone, so the menu cannot be sent again, but what was said stays for Edit.
        current.menuSubmission = null
        flow.update { it.copy(sending = false, pending = null, error = code,
          failedText = text ?: it.failedText) }
        recoverFailure(current, code, text)
        return
      }
      flow.update { it.copy(sending = false, pending = null, error = code,
        failedText = text ?: it.failedText) }
    }
  }

  private fun recoverFailure(current: Editor, code: String, text: String?, taskId: String? = null) {
    if (editor !== current) return
    val lost = text?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_TEXT }
    flow.update { it.copy(error = code, failedText = lost ?: it.failedText) }
    if ((lost == null && taskId == null) || current.edit != null) return
    scope.launch {
      try {
        composerLock.withLock {
          if (editor !== current || current.edit != null || flow.value.error != code) return@withLock
          val saved = composer.read(current.threadId)
          if (editor !== current || current.edit != null || flow.value.error != code) return@withLock
          val recovered = when {
            saved.text.isNotEmpty() || pendingRequest(saved) != null -> saved
            taskId != null -> composer.restoreTask(saved, taskId)
            lost != null -> composer.write(saved, lost)
            else -> saved
          }
          if (current.edit?.baseText == saved.text) current.edit?.baseText = recovered.text
          acceptDraft(current, recovered)
          if (taskId != null && editor === current && flow.value.error == code && flow.value.failedText == null)
            flow.update { it.copy(failedText = recovered.text.takeIf(String::isNotBlank)) }
        }
      } catch (failure: GatewayException) {
        Log.w(TAG, "could not recover the shared draft: ${failure.code}")
      }
    }
  }

  fun retry() {
    if (flow.value.pollPreparation) {
      retryPollSend(inspectOnly = false)
      return
    }
    val current = editor
    val request = composer.savedRequest(current.threadId) ?: current.saved?.pending
    if (request != null) return checkDelivery(current, request)
    current.menuSubmission?.let { return sendRequest(it.text, keepVoiceEntry = true, menu = it) }
    val text = flow.value.retryText ?: throw AssistantException("NOTHING_TO_RETRY", "there is no failed request or draft to send")
    send(text)
  }

  private fun checkDelivery(current: Editor, request: HomeComposer.Request) {
    if (flow.value.sending) throw AssistantException("BUSY", "a message is already being sent")
    flow.update { it.copy(sending = true) }
    scope.launch {
      try {
        composerLock.withLock { if (editor === current) reconcile(current, request) }
      } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        deliveryError(current, composerError(failure), request.text)
      } finally {
        if (editor === current) flow.update { it.copy(sending = false) }
      }
    }
  }

  suspend fun releaseSubmission() {
    val current = editor
    composerLock.withLock {
      if (editor !== current) throw AssistantException("THREAD_CHANGED", "The Home conversation changed")
      val saved = composer.read(current.threadId).also { acceptDraft(current, it) }
      val request = pendingRequest(saved) ?: throw AssistantException("REQUEST_UNAVAILABLE", "No submission is awaiting release")
      if (editor !== current) throw AssistantException("THREAD_CHANGED", "The Home conversation changed")
      if (saved.pending?.id != request.id && composer.receipt(request).state == "missing") {
        val retained = if (saved.text.isEmpty() && current.edit == null) composer.write(saved, request.text) else saved
        acceptDraft(current, retained)
        composer.archive(request)
      } else {
        acceptDraft(current, composer.release(request))
        composer.forget(request)
      }
      if (editor === current && flow.value.error == "UNKNOWN_DELIVERY") flow.update { it.copy(error = null) }
    }
  }

  /** Sends a reply the agent offered. */
  fun reply(suggestionId: String) {
    val suggestion = flow.value.turn?.suggestions?.firstOrNull { it.id == suggestionId }
      ?: throw AssistantException("SUGGESTION_NOT_FOUND", "no suggestion $suggestionId on the current reply")
    send(suggestion.reply)
  }

  /** Stops the current work: interrupt a started turn, or cancel a queued task. */
  fun stop() {
    if (editor.stagingMenu) {
      flow.update { it.copy(sending = false, pending = null) }
      return
    }
    requestStop(flow.value, reportErrors = true)
  }

  private fun requestStop(s: AssistantState, reportErrors: Boolean) {
    val threadId = s.threadId ?: throw AssistantException("NOT_WORKING", "Taku is not working on anything")
    val turnId = s.turn?.takeIf { it.active }?.turnId
    val taskId = s.taskId
    if (turnId == null && taskId == null) throw AssistantException("NOT_WORKING", "Taku is not working on anything")
    val current = editor
    scope.launch(worker) {
      try {
        if (turnId != null) gateway.call("interrupt", JSONObject().put("threadId", threadId).put("turnId", turnId))
        else gateway.call("cancelQueued", JSONObject().put("threadId", threadId).put("taskId", taskId))
      } catch (e: GatewayException) {
        if (reportErrors) withContext(Dispatchers.Main.immediate) {
          if (editor === current) flow.update { it.copy(error = e.code) }
        } else Log.w(TAG, "stop after giving up: ${e.code}")
      }
    }
  }

  // ---- Connectivity ---------------------------------------------------------------------

  /**
   * Offline, the runtime keeps retrying and the task stays running with no end (issue #25 F3).
   * Track the default network; while Taku is working without one for [OFFLINE_GRACE_MS], stop
   * the work and give the request back with NETWORK_UNAVAILABLE. A brief drop resets the wait.
   * Internet capability (not "validated") is used so networks whose validation probe is
   * blocked but which work through the proxy are never treated as offline.
   */
  private fun watchNetwork() {
    val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return
    fun hasInternet(caps: NetworkCapabilities?) = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    flow.update { it.copy(online = hasInternet(connectivity.getNetworkCapabilities(connectivity.activeNetwork))) }
    runCatching {
      connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { flow.update { it.copy(online = hasInternet(caps)) } }
        override fun onLost(network: Network) { flow.update { it.copy(online = false) } }
      })
    }.onFailure { Log.w(TAG, "network callback unavailable", it) }
    scope.launch {
      flow.map { !it.online && it.working }.distinctUntilChanged().collectLatest { stalled ->
        if (stalled) { delay(OFFLINE_GRACE_MS); giveUpOffline() }
      }
    }
  }

  private fun giveUpOffline() {
    val s = flow.value
    if (s.online || !s.working) return
    Log.w(TAG, "offline for ${OFFLINE_GRACE_MS / 1000}s while working; stopping and restoring the request")
    val menu = editor.menuSubmission
    if (menu != null && editor.stagingMenu) {
      flow.update { it.copy(sending = false, pending = null,
        error = "NETWORK_UNAVAILABLE", failedText = menu.text) }
      return
    }
    runCatching { requestStop(s, reportErrors = false) } // nothing started yet is fine: the receipt path cancels it
    flow.update { it.copy(sending = false, pollRetryOperation = null, pending = null, abandoned = true) }
    recoverFailure(editor, "NETWORK_UNAVAILABLE", s.pending ?: s.turn?.userText)
  }

  /** Continues this conversation in the full chat (the island's expand button). */
  fun openConversation() {
    if (openingConversation) return
    if (TaskRefusal.of(flow.value.error) != null) {
      // A refused Live task has no conversation here, and none is made for it: the chat opens on its own.
      context.startActivity(Intent().setClassName(context.packageName, CHAT_ACTIVITY)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
      reset()
      return
    }
    releaseLiveHost()
    liveLaunchJob?.cancel(); liveLaunchJob = null
    revokeVoice()
    val generation = threadCreation.generation
    val current = editor
    openingConversation = true
    scope.launch {
      try {
        composerLock.withLock {
          if (editor !== current) return@withLock
          val id = ensureComposerThread(generation, current)
          while (current.edit != null && editor === current) current.edit?.let { writeDraft(current, it) }
          if (editor !== current) return@withLock
          context.startActivity(Intent().setClassName(context.packageName, CHAT_ACTIVITY)
            .putExtra("threadId", id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
          // The chat is about to show this turn; it is not started yet, so [chatVisible] cannot say so.
          quietTurn = flow.value.turn?.takeIf { it.active }?.turnId
          flow.update { it.viewedInChat().copy(entry = EntryMode.None, voicePaused = false) }
        }
      } catch (failure: Exception) {
        if (failure is kotlinx.coroutines.CancellationException) throw failure
        if (editor === current) flow.update { it.copy(error = composerError(failure)) }
      } finally {
        if (editor === current) openingConversation = false
      }
    }
  }

  /**
   * The full chat collapses back into the island (2-1 → 1-1): the expanded island shows
   * [threadId]'s latest turn (or the greeting when it has none), and the next message from the
   * entry continues that thread. Turns already in the thread count as this session's, so the
   * island shows the reply the chat just showed. A blank [threadId] (a new chat with nothing
   * sent yet) opens the island's greeting on a fresh session.
   */
  fun resume(threadId: String) {
    releaseLiveHost()
    val id = threadId.trim()
    liveLaunchJob?.cancel(); liveLaunchJob = null
    revokeVoice()
    if (id.isEmpty()) {
      reset()
      flow.update { it.copy(island = IslandMode.Expanded, expansionRequest = ++expansionSequence) }
      refreshDraft()
      return
    }
    follow(id)
    // Same-thread collapse can reuse a live subscription that will not send another snapshot.
    val current = flow.value
    val latest = if (current.idle && current.turn == null) synchronized(streamLock) {
      adoptBaseline = false
      baseline = emptySet()
      stream?.let { ThreadProjection.latest(it, baseline) }
    } else null
    flow.update {
      it.withPublishedTurn(latest).copy(island = IslandMode.Expanded, entry = EntryMode.None,
        error = null, handoff = null, revealPending = false, voicePaused = false,
        expansionRequest = ++expansionSequence, activityId = it.activityId ?: UUID.randomUUID().toString())
    }
    ensureStream(id)
    ensurePolling(id)
    refreshDraft()
    restorePollPreparation(id)
  }

  private fun restorePollPreparation(threadId: String) {
    val before = flow.value
    if (before.pollPreparation || before.threadId != threadId) return
    scope.launch(worker) {
      val record = PollSendResumeStore.read(context, threadId) ?: return@launch
      val restored = try {
        val intent = gateway.call("diningPoll", JSONObject().put("action", "status")
          .put("args", JSONObject().put("intentId", record.getString("intentId"))))
        val canonicalReply = gateway.call("mainReply", PollSendRestoration.replyQuery(record).put("action", "read"))
        val execution = gateway.call("readSession", JSONObject().put("threadId", threadId).put("statusOnly", true))
        PollSendRestoration.restore(record, JSONObject().put("ok", true).put("result", intent), canonicalReply, execution) to execution
      } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        Log.w(TAG, "Poll preparation could not be verified: ${failure.javaClass.simpleName}")
        return@launch
      }
      flow.update { current ->
        if (!PollSendRestoration.owns(before, current, restored.second)) current
        else current.copy(pollPreparation = true, pollSource = restored.first)
      }
    }
  }

  /** Makes [id] this session's thread; turns already in it count as this session's. */
  private fun follow(id: String) {
    if (flow.value.threadId == id) return
    reset(Editor(id))
    flow.update { it.copy(threadId = id) }
  }

  /** Restores presentation identity only; the thread/turn/task data still come from the gateway. */
  fun restoreIslandIdentity(id: String?) {
    if (!id.isNullOrBlank()) flow.update { it.copy(activityId = id) }
  }


  private suspend fun ensureComposerThread(generation: Long, current: Editor): String {
    return threadCreation.resolve(generation, current = { flow.value.threadId }, create = {
      val source = if (flow.value.pollPreparation) null else composer.read("").also { acceptDraft(current, it) }
      // Whether TAKU has a conversation yet: when it has none, this one becomes it (BUG-0063).
      val main = runCatching { withContext(worker) { HomeComposer.mainThread(gateway) } }
      val id = withContext(worker) { HomeComposer.createThread(gateway) }
      if (main.isSuccess && main.getOrNull().isNullOrEmpty())
        runCatching { withContext(worker) { HomeComposer.claimMainThread(gateway, id) } }
      if (editor !== current) throw kotlinx.coroutines.CancellationException("Assistant session changed")
      current.threadId = id
      if (source != null) {
        acceptDraft(current, composer.move(source, id))
      }
      id
    }, bind = { id ->
      synchronized(streamLock) { stream = SessionStreamState(id); baseline = emptySet() }
      flow.update { it.copy(threadId = id) }
    })
  }

  // ---- Session stream and task status --------------------------------------------------

  private fun ensureStream(threadId: String) {
    if (streamJob?.isActive == true) return
    val current = editor
    synchronized(streamLock) { if (stream?.threadId != threadId) stream = SessionStreamState(threadId) }
    streamJob = scope.launch(Dispatchers.IO) {
      var backoff = 400L
      while (isActive && flow.value.threadId == threadId) {
        var subscription = ""
        var input: InputStream? = null
        var closer: Job? = null
        try {
          val params = JSONObject().put("threadId", threadId)
          synchronized(streamLock) { stream?.cursor() }?.let { (epoch, seq) -> params.put("brokerEpoch", epoch).put("afterSeq", seq) }
          val lease = gateway.call("subscribeSession", params)
          subscription = lease.optString("subscriptionId")
          input = gateway.openStream(lease.getString("streamUri"))
          closer = closeWhenCancelled(input)
          backoff = 400L
          input.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            while (isActive) {
              val line = runInterruptible { reader.readLine() } ?: break
              if (line.isEmpty()) continue
              val event = JSONObject(line)
              var applied = false
              var turn: TurnView? = null
              val changed = synchronized(streamLock) {
                val st = stream ?: return@synchronized false
                if (st.threadId != threadId) return@synchronized false
                applied = st.apply(event)
                if (applied && adoptBaseline) { baseline = st.turns.keys.toSet(); adoptBaseline = false }
                if (applied) turn = ThreadProjection.latest(st, baseline)
                st.needsResync
              }
              if (applied) withContext(Dispatchers.Main.immediate) { if (editor === current) publish(turn) }
              if (changed) break
            }
          }
        } catch (e: Exception) {
          if (!isActive) break
          Log.w(TAG, "session stream: ${(e as? GatewayException)?.code ?: e.message}")
        } finally {
          closer?.cancel()
          runCatching { input?.close() }
          if (subscription.isNotEmpty()) runCatching { gateway.call("unsubscribeSession", JSONObject().put("subscriptionId", subscription)) }
        }
        if (!isActive) break
        delay(backoff)
        backoff = (backoff * 2).coerceAtMost(5_000L)
      }
    }
  }

  private fun publish(turn: TurnView?) {
    // The worker may have projected this turn just before the user read it on the main thread.
    if (turn == null || synchronized(streamLock) { turn.turnId in baseline }) return
    val before = flow.value
    val inChat = before.island == IslandMode.Hidden && before.handoff == null && chatVisible(before.threadId)
    flow.update {
      val next = it.withPublishedTurn(turn)
      if (inChat && next.hasSettledTurn) next.viewedInChat() else next
    }
    if (turn.failed && flow.value.turn != null && before.error != "TURN_FAILED" && !before.abandoned && !before.sending)
      recoverFailure(editor, "TURN_FAILED", turn.userText ?: before.pending)
  }

  /** `readSession(statusOnly)` while working: queued/approval/failed states the stream does not carry. */
  private fun ensurePolling(threadId: String) {
    if (pollJob?.isActive == true) return
    val current = editor
    pollJob = scope.launch(Dispatchers.IO) {
      while (isActive && flow.value.threadId == threadId) {
        try {
          val read = gateway.call("readSession", JSONObject().put("threadId", threadId).put("statusOnly", true))
          val task = read.optJSONObject("task")
          val taskState = task?.optString("state")?.ifEmpty { null }
          val taskId = task?.optString("id")?.ifEmpty { null }
          withContext(Dispatchers.Main.immediate) {
            if (editor !== current) return@withContext
            val before = flow.value
            if (before.sending || before.abandoned) return@withContext
            flow.update { s -> s.copy(task = taskState ?: s.task, taskId = taskId ?: s.taskId,
              pending = if (taskState in setOf("failed", "cancelled") && s.turn?.active != true) null else s.pending) }
            if (taskState == "failed" && before.turn?.active != true && before.error != "TASK_FAILED")
              recoverFailure(current, "TASK_FAILED", before.pending ?: before.turn?.userText, taskId)
          }
        } catch (e: GatewayException) {
          Log.w(TAG, "status read: ${e.code}")
        }
        if (!flow.value.working && !flow.value.needsUser) break
        delay(POLL_MS)
      }
    }
  }

  // ---- Agent view ----------------------------------------------------------------------

  internal fun liveSnapshotJson(): JSONObject {
    val snapshot = live.snapshot
    return JSONObject().put("liveTalk", snapshot?.json() ?: JSONObject.NULL)
      .put("liveTalkDisclosure", snapshot?.disclosure ?: LiveTalk.DISCLOSURE)
  }

  fun toJson(): JSONObject {
    val s = flow.value
    val candidateShown = candidateOwnsResultPresentation(s, candidateOverlay.value?.identity)
    val liveSnapshot = live.snapshot
    val v = voice.state.value
    val session = v.session
    val voiceJson = JSONObject()
      .put("source", "engine")
      .put("operationId", v.operationId ?: JSONObject.NULL)
      .put("sessionId", v.sessionId ?: JSONObject.NULL)
      .put("target", v.target?.name?.lowercase() ?: JSONObject.NULL)
      .put("phase", v.phase.name)
      .put("ready", v.ready).put("listening", v.listening).put("final", v.final)
      .put("enginePrewarmed", voice.prewarmed)
      .put("transcript", v.transcript).put("preview", v.preview)
      .put("levels", JSONArray(v.levels.takeLast(VoiceState.LEVEL_HISTORY).map { it.toDouble() }))
      .put("levelSource", VoiceState.LEVEL_SOURCE)
      .put("outcome", v.outcome?.toJson() ?: JSONObject.NULL)
      .put("error", v.error ?: s.voiceFailure ?: JSONObject.NULL)
      .put("settingsScope", session?.settingsScope ?: JSONObject.NULL)
      .put("settingsRevision", session?.settingsRevision ?: JSONObject.NULL)
      .put("requestedProfileId", session?.requestedProfileId ?: JSONObject.NULL)
      .put("profileId", session?.profileId ?: JSONObject.NULL)
      .put("language", session?.language ?: JSONObject.NULL)
      .put("processing", session?.processing ?: JSONObject.NULL)
      .put("fallbackUsed", session?.fallbackUsed ?: false)
      .put("fallbackReason", session?.fallbackReason ?: JSONObject.NULL)
      .put("maxCaptureMs", session?.maxCaptureMs ?: JSONObject.NULL)
      .put("drainTimeoutMs", session?.drainTimeoutMs ?: JSONObject.NULL)
      .put("drainDeadlineMonotonicMs", session?.drainDeadlineMonotonicMs ?: JSONObject.NULL)
      .put("delivery", delivery.current?.let { JSONObject().put("target", it.destination.name).put("state", it.state.name) } ?: JSONObject.NULL)
      .put("retainedResult", s.retainedVoice?.toJson() ?: JSONObject.NULL)
    return JSONObject()
      .put("entry", s.entry.name.lowercase())
      .put("island", if (candidateShown) s.island.name.lowercase() else
        SystemIslandBridge.presentation(context, s.characterTryOn?.let { characterIslandToken(it.requestId) }))
      .put("expansionRequest", s.expansionRequest)
      .put("islandRequest", s.island.name.lowercase()).put("islandHost", if (candidateShown) "agent-options" else "systemui")
      .put("listeningHeaderHost", if (context.packageManager.resolveContentProvider("com.android.systemui.island", 0) == null) "unavailable" else "systemui-native")
      .put("options", s.options?.json()?.put("selectedItemId", s.optionsItemId ?: JSONObject.NULL)
        ?.put("visible", s.optionsVisible)?.put("dismissed", s.optionsDismissed) ?: JSONObject.NULL)
      .put("share", s.share?.json() ?: JSONObject.NULL)
      .put("pollPreparation", s.pollPreparation).put("pollSource", s.pollSource?.json() ?: JSONObject.NULL)
      .put("sending", s.sending).put("abandoned", s.abandoned)
      .put("hintExpanded", s.hintExpanded).put("voiceContinuous", s.voiceContinuous).put("voicePaused", s.voicePaused).put("holdZone", s.holdZone.name.lowercase())
      .put("gesture", JSONObject().put("id", gesture.id).put("source", gesture.source)
        .put("phase", gesture.phase.name.lowercase()).put("sequence", gesture.sequence)
        .put("startedAt", gesture.startedAt).put("updatedAt", gesture.updatedAt))
      .put("threadId", s.threadId ?: JSONObject.NULL).put("activityId", s.activityId ?: JSONObject.NULL)
      .put("buildingApp", s.buildingApp).put("appBuildTurnId", s.appBuildTurnId ?: JSONObject.NULL)
      .put("handoff", s.handoff != null).put("handoffTurnId", s.handoff?.turnId ?: JSONObject.NULL)
      .put("handoffReminder", s.handoff?.reminder?.packageName ?: JSONObject.NULL)
      .put("revealPending", s.revealPending)
      .put("working", s.working).put("needsUser", s.needsUser).put("online", s.online)
      .put("pending", s.pending ?: JSONObject.NULL).put("task", s.task ?: JSONObject.NULL).put("error", s.error ?: JSONObject.NULL)
      .put("draft", s.draft).put("failedText", s.failedText ?: JSONObject.NULL)
      .put("draftAttachmentNames", JSONArray(s.draftAttachmentNames))
      .put("turn", s.turn?.let { t ->
        JSONObject().put("turnId", t.turnId).put("active", t.active).put("failed", t.failed)
          .put("userText", t.userText ?: JSONObject.NULL).put("headline", t.headline ?: JSONObject.NULL).put("reply", t.reply ?: JSONObject.NULL)
          .put("steps", JSONArray(t.steps.map { JSONObject().put("id", it.id).put("kind", it.kind.name.lowercase()).put("text", it.text).put("running", it.running) }))
          .put("suggestions", JSONArray(t.suggestions.map { JSONObject().put("id", it.id).put("label", it.label).put("reply", it.reply) }))
      } ?: JSONObject.NULL)
      .put("voice", voiceJson)
      .put("characterReference", characterTryOn.reference()?.let { reference -> JSONObject()
        .put("input", "system").put("sourcePackage", reference.source)
        .put("expiresAtElapsedMs", reference.expiresAtElapsedMs) } ?: JSONObject.NULL)
      .put("characterTryOn", s.characterTryOn?.let { request -> JSONObject()
        .put("requestId", request.requestId).put("phase", request.phase.name.lowercase())
        .put("label", request.label ?: JSONObject.NULL)
        .put("message", request.message ?: JSONObject.NULL) } ?: JSONObject.NULL)
      .put("liveTalk", liveSnapshot?.json() ?: JSONObject.NULL)
      .put("liveTalkDisclosure", liveSnapshot?.disclosure ?: LiveTalk.DISCLOSURE)
  }

  companion object {
    /** How long Home relies on an answer to "which conversation is the agent's" when nothing hints at a change. */
    private const val AGENT_THREAD_CHECK_MS = 300_000L
    /** SystemUI accepted a refused task's card but never showed it: it does not hold the island any longer than this. */
    private const val REFUSAL_CARD_WAIT_MS = 5_000L
    private const val CHAT_ACTIVITY = "org.agentos.agent.MainActivity"
    /** Retain active, disconnected and failed sessions across chat focus changes so errors stay inspectable and actionable. */
    private val DETACHABLE = setOf("active", "disconnected", "failed")
    const val MAX_TEXT = 16_000
    /** Saved dictation settings the desktop entry and its field microphone share. */
    const val DESKTOP_SCOPE = "assistant-entry"
    /** Engine reason → the session error the island explains. */
    fun voiceError(code: String): String = when (code) {
      "POLICY_DISABLED", "POLICY_REVOKED", "CONSUMER_NOT_AUTHORIZED" -> "VOICE_DISABLED"
      "PERMISSION_DENIED" -> "VOICE_PERMISSION_REQUIRED"
      "VOICE_BUSY", "RESOURCE_BUSY", "CAPTURE_SILENCED" -> "VOICE_BUSY"
      "NETWORK_FAILED" -> "VOICE_NETWORK_FAILED"
      "PROVIDER_TIMEOUT", "PROCESSING_TIMEOUT" -> "VOICE_TIMEOUT"
      "PROVIDER_AUTH_FAILED" -> "VOICE_AUTH_FAILED"
      "PROVIDER_UNAVAILABLE", "PROVIDER_RATE_LIMITED" -> "VOICE_PROVIDER_UNAVAILABLE"
      // The chosen dictation backend runs on fal and no fal key is saved (skipped in onboarding).
      "PROVIDER_NOT_CONFIGURED" -> VOICE_FAL_KEY_MISSING
      else -> "VOICE_UNAVAILABLE"
    }
    /** Voice input needs a fal API key; the island's tap opens the fal setup page (Figma 1379:2782). */
    const val VOICE_FAL_KEY_MISSING = "VOICE_FAL_KEY_MISSING"
    const val EXTRA_DRAFT = "org.agentos.agent.extra.DRAFT"
    private const val POLL_MS = 1_500L
    /** How long Taku may keep "working" with no network before the home stops it (issue #25 F3). */
    const val OFFLINE_GRACE_MS = 30_000L
    private const val TAG = "TakuAssistant"
    @Volatile private var instance: AssistantSession? = null
    fun get(context: Context): AssistantSession = instance ?: synchronized(this) {
      instance ?: AssistantSession(context.applicationContext, AgentGateway(context.applicationContext.contentResolver)).also { instance = it }
    }
  }
}
