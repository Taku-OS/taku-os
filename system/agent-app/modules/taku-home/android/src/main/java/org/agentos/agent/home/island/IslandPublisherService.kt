package org.agentos.agent.home.island

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.AssistantState
import org.agentos.agent.home.assistant.EntryMode
import org.agentos.agent.home.assistant.IslandMode
import org.agentos.agent.home.assistant.PollSendReceipt
import org.agentos.agent.home.assistant.PollSendResumeStore
import org.agentos.agent.home.assistant.VoiceState
import org.agentos.agent.home.assistant.candidateOwnsResultPresentation
import org.agentos.agent.home.assistant.candidatePresentationIdentity
import org.json.JSONArray
import org.json.JSONObject

// The initial Android 16 release supports island payloads but lacks the 36.1 promotion API.
private fun Notification.Builder.requestPromotion(enabled: Boolean) = apply {
  if (Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
    setRequestPromotedOngoing(enabled)
  }
}

/** Bound by SystemUI, not an Activity. Backend thread state survives UI/content-host recreation. */
@OptIn(FlowPreview::class)
class IslandPublisherService : Service() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val binder = Binder()
  private val manager by lazy { getSystemService(NotificationManager::class.java) }
  private val prefs by lazy { getSharedPreferences("system_island_session", MODE_PRIVATE) }
  private var fingerprint: String? = null
  private var lastExpansionRequest = 0L
  private var lastRequest = IslandMode.Hidden
  private var lastExpandedCandidate: String? = null
  private var lastExpandedCharacter: String? = null
  private var postedTag: String? = null
  private val pollObservation = MutableStateFlow<PollSendObservation?>(null)
  private data class Presentation(val state: AssistantState, val voice: VoiceState,
    val receipt: PollSendObservation?, val overlayIdentity: String?, val screenUsable: Boolean)
  /** The assistant card SystemUI draws: its payload, with the actions the payload names by ID. */
  internal class AssistantCard(val title: String, val body: String, val shortText: String, val payload: JSONObject,
    val actions: Bundle, val open: PendingIntent)
  /** The hidden state is already applied for [hiddenHandoff]; see [publish]. */
  private var hiddenApplied = false
  private var hiddenHandoff: org.agentos.agent.home.assistant.Handoff? = null

  override fun onCreate() {
    super.onCreate()
    manager.createNotificationChannel(NotificationChannel(CHANNEL, "Taku activities", NotificationManager.IMPORTANCE_LOW))
    val session = AssistantSession.get(this)
    val saved = prefs.getString("thread", null)
    if (session.state.value.threadId == null && !saved.isNullOrBlank() &&
        System.currentTimeMillis() - prefs.getLong("created", 0) in 0..28_800_000) {
      session.resume(saved)
      session.restoreIslandIdentity(prefs.getString("activity", null))
      lastExpansionRequest = session.state.value.expansionRequest
      lastRequest = session.state.value.island // Recovery must not unexpectedly expand over an app.
    } else if (session.state.value.threadId == null) restoreHandoff(session)
    SystemIslandBridge.observe(this)
    watchReveal(session)
    watchPollStatus(session)
    scope.launch {
      combine(session.state, session.voice.state, pollObservation, session.candidateOverlayIdentity, session.screenUsable, ::Presentation)
        .sample(250).collect { snapshot ->
          // Agent readers observe the same state published to the native SystemUI card.
          contentResolver.notifyChange(Uri.parse("content://org.agentos.agent.home-assistant"), null)
          publish(snapshot)
        }
    }
  }

  private fun watchPollStatus(session: AssistantSession) {
    scope.launch {
      val gateway = AgentGateway(contentResolver)
      val demands = session.state.map(PollSendStatusDemand::from).distinctUntilChanged()
      val expansions = session.state.map { it.expansionRequest }.distinctUntilChanged()
      combine(demands, session.screenUsable, expansions, ::Triple).collectLatest { (demand, usable, _) ->
        val owner = demand?.owner
        if (pollObservation.value?.owner != owner) pollObservation.value = null
        if (demand == null || owner == null || pollObservation.value?.receipt?.sent == true) return@collectLatest
        if (!usable) {
          // A missed or deferred USER_PRESENT broadcast leaves screenUsable stale; sync live state so
          // collectLatest restarts immediately when the screen is actually unlocked.
          session.refreshScreenUsable()
          return@collectLatest
        }
        var attempts = 0
        var receipt: PollSendReceipt? = null
        while (isActive && demand.shouldRead(deviceUsable(), receipt, attempts)) {
          val current = try {
            withContext(Dispatchers.IO) {
              val journal = gateway.call("diningPoll", JSONObject().put("action", "status")
                .put("args", JSONObject().put("intentId", owner.intentId)))
              val observed = PollSendObservation.from(owner, journal)
              if (observed?.receipt?.sent == true) owner.executionThreadId?.let {
                runCatching {
                  PollSendResumeStore.rememberConfirmed(this@IslandPublisherService, it, owner.intentId, journal.optLong("sentAt"))
                }.onFailure { failure -> android.util.Log.w("TakuIsland", "Could not update poll resume history", failure) }
              }
              observed
            }
          } catch (cancelled: CancellationException) {
            throw cancelled
          } catch (failure: Exception) {
            val code = (failure as? org.agentos.agent.home.assistant.GatewayException)?.code ?: failure.javaClass.simpleName
            android.util.Log.w("TakuIsland", "Poll status read unavailable: $code")
            null
          }
          if (!owner.owns(session.state.value)) break
          pollObservation.value = retainPollSendObservation(owner, pollObservation.value, current)
          receipt = pollObservation.value?.receipt
          attempts++
          if (!demand.shouldRead(deviceUsable(), receipt, attempts)) break
          delay(1_500)
        }
      }
    }
    scope.launch {
      // Screen off and unlock re-post the capsule at once, with or without its transcript.
      combine(session.liveState, session.liveIsland, session.screenUsable) { live, shown, _ -> live.takeIf { shown } }
        .sample(250).collect(::publishLive)
    }
  }

  private var liveFingerprint: String? = null
  /** The wake call whose Live card was asked to expand, and the watch that folds its overlay with the card. */
  private var wakeCardSession: String? = null
  private var wakeCardWatch: Job? = null
  /** The task confirmation the Live card was last expanded for. */
  private var confirmationShown: String? = null
  private var botAvatarIcon: Icon? = null

  /**
   * Renders the Taku Bot face (Figma 1725:3040, identical to `TakuBotAvatar.tsx`) so the compact
   * island capsule, expanded island call card, and lock-screen call card share the exact same Bot
   * avatar as the in-chat floating call card instead of the app launcher logo.
   */
  private fun liveBotAvatarIcon(): Icon = botAvatarIcon ?: run {
    val size = 192
    val scale = size / 80f
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val facePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = 0xFFF1F1F3.toInt()
      style = Paint.Style.FILL
    }
    val faceRadius = 24f * scale
    canvas.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), faceRadius, faceRadius, facePaint)
    val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = 0xFF1B1B1B.toInt()
      style = Paint.Style.FILL
    }
    // Looking up-right gaze (+11, -8) with two 10x24 pill eyes separated by 8 dp on an 80x80 face.
    val cx = (40f + 11f) * scale
    val cy = (40f - 8f) * scale
    val eyeW = 10f * scale
    val eyeH = 24f * scale
    val gap = 8f * scale
    val radius = 5f * scale
    val left = RectF(cx - gap / 2f - eyeW, cy - eyeH / 2f, cx - gap / 2f, cy + eyeH / 2f)
    val right = RectF(cx + gap / 2f, cy - eyeH / 2f, cx + gap / 2f + eyeW, cy + eyeH / 2f)
    canvas.drawRoundRect(left, radius, radius, eyePaint)
    canvas.drawRoundRect(right, radius, radius, eyePaint)
    Icon.createWithBitmap(bitmap).also { botAvatarIcon = it }
  }

  /** The Live call card: its own notification, posted while Live Talk runs outside chat or locked (Spec B 2.4/2.5). */
  private fun publishLive(live: org.agentos.agent.home.assistant.LiveTalkSnapshot?) {
    if (live == null || !live.open) {
      if (liveFingerprint != null) runCatching { manager.cancel(LiveIslandCard.TAG, ID) }
      liveFingerprint = null
      wakeCardWatch?.cancel(); wakeCardWatch = null
      wakeCardSession = null
      return
    }
    postLive(live)
    if (liveFingerprint == null) return
    presentWakeCard(live.sessionId)
    // The user approves a task in the call's own screen; its card, one tap away from there, opens once to say so.
    val confirmation = live.pendingConfirmation?.id
    if (confirmation != null && confirmation != confirmationShown) SystemIslandBridge.expandLive(this) {}
    confirmationShown = confirmation
  }

  /**
   * A Hey Taku call over an unlocked app opens its Live card expanded at the top of the screen. When
   * SystemUI folds the card (the user, the keyguard, the shade, another card) or cannot show it,
   * the call's edge glow and light field fade with it; the call keeps running in the capsule.
   *
   * The watch alone decides when the overlay folds: it does not rely on the expand request's result
   * (a newer island request supersedes it without one) nor on a snapshot catching a brief expansion.
   * A card not seen expanded within [WAKE_CARD_WAIT_MS] folds the overlay at once.
   */
  private fun presentWakeCard(sessionId: String) {
    val session = AssistantSession.get(this)
    if (session.liveWake.value != sessionId || wakeCardSession == sessionId) return
    wakeCardSession = sessionId
    wakeCardWatch?.cancel()
    val watch = scope.launch {
      val expanded = SystemIslandBridge.snapshots.map { SystemIslandBridge.liveCardExpanded(this@IslandPublisherService, it) }
      if (withTimeoutOrNull(WAKE_CARD_WAIT_MS) { expanded.first { it } } != null) expanded.first { !it }
      if (wakeCardSession == sessionId) session.liveWakeFolded(sessionId)
    }
    wakeCardWatch = watch
    SystemIslandBridge.expandLive(this) { accepted ->
      if (!accepted) scope.launch {
        if (wakeCardSession != sessionId || wakeCardWatch !== watch) return@launch
        watch.cancel()
        session.liveWakeFolded(sessionId)
      }
    }
  }

  private fun postLive(live: org.agentos.agent.home.assistant.LiveTalkSnapshot) {
    val labels = LiveIslandCard.Labels(
      title = getString(org.agentos.agent.home.R.string.live_island_title),
      open = getString(org.agentos.agent.home.R.string.live_island_open),
      share = getString(org.agentos.agent.home.R.string.live_island_share),
      stopShare = getString(org.agentos.agent.home.R.string.live_island_stop_share),
      mute = getString(org.agentos.agent.home.R.string.live_island_mute),
      unmute = getString(org.agentos.agent.home.R.string.live_island_unmute),
      stop = getString(org.agentos.agent.home.R.string.live_island_stop),
    )
    val level = (live.levels.lastOrNull() ?: 0f).coerceIn(0f, 1f)
    val view = LiveIslandCard.View(
      sessionId = live.sessionId,
      lifecycle = live.lifecycle,
      connectedAt = live.connectedAt,
      muted = live.muted,
      speech = live.speech,
      playback = live.playback,
      level = level,
      videoSource = live.video.source,
      videoActive = live.video.active || live.video.phase == "switching",
      screenShareSupported = live.capabilities.screenShare,
      // The lock as the system reports it now: Live Talk's own flag follows it only on its next check, and
      // a card posted in between must not offer screen sharing on the lock screen.
      locked = live.lockScreenMode || !org.agentos.agent.home.ScreenState.usable(this),
      canOpen = AssistantSession.get(this).canOpenLiveConversation(live.sessionId),
      labels = labels,
    )
    val payload = LiveIslandCard.payload(view)
    val actionIds = LiveIslandCard.actions(view)
    val value = payload.toString() + "|" + live.sessionId + "|" + live.threadId
    if (value == liveFingerprint) return
    val open = PendingIntent.getActivity(this, ID + 10, Intent(this, LiveOpenActivity::class.java)
      .setData(Uri.parse("taku-island://live-open/${live.sessionId}"))
      .putExtra(LiveIslandCard.EXTRA_SESSION, live.sessionId)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    // Bound to this session; Mute carries the state its label offers, so a tap never toggles a newer state.
    fun broadcast(kind: String, code: Int) = PendingIntent.getBroadcast(this, ID + code,
      Intent(this, IslandActionReceiver::class.java)
        .setAction(kind)
        .putExtra(LiveIslandCard.EXTRA_SESSION, live.sessionId)
        .apply {
          // Mute and Share carry the state their button shows the user, so a late tap never toggles a newer state.
          if (kind == LiveIslandCard.MUTE) putExtra(LiveIslandCard.EXTRA_MUTED, !live.muted)
          if (kind == LiveIslandCard.SHARE) putExtra(LiveIslandCard.EXTRA_SHARING, !view.sharing)
        }
        .setData(Uri.parse("taku-island://$kind/${live.sessionId}")),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val intents = mapOf(
      LiveIslandCard.OPEN to (LiveIslandCard.actionLabel(view, LiveIslandCard.OPEN) to open),
      LiveIslandCard.SHARE to (LiveIslandCard.actionLabel(view, LiveIslandCard.SHARE) to broadcast(LiveIslandCard.SHARE, 13)),
      LiveIslandCard.MUTE to (LiveIslandCard.actionLabel(view, LiveIslandCard.MUTE) to broadcast(LiveIslandCard.MUTE, 11)),
      LiveIslandCard.STOP to (LiveIslandCard.actionLabel(view, LiveIslandCard.STOP) to broadcast(LiveIslandCard.STOP, 12)),
    )
    val actions = Bundle()
    val smallIcon = Icon.createWithResource(this, applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_dialog_info)
    val avatarIcon = liveBotAvatarIcon()
    val notification = Notification.Builder(this, CHANNEL).setSmallIcon(smallIcon)
      .setContentTitle(labels.title)
      .apply { if (LiveIslandCard.canOpen(view)) setContentIntent(open) }
      .setVisibility(Notification.VISIBILITY_PUBLIC)
      .setOnlyAlertOnce(true).setCategory(Notification.CATEGORY_CALL).setOngoing(true)
      .requestPromotion(true)
    // Exactly the keys the payload declares: one missing action makes SystemUI reject the card.
    for (id in actionIds) intents.getValue(id).let { (label, intent) ->
      val action = Notification.Action.Builder(null as Icon?, label, intent).build()
      actions.putParcelable(id, action)
      notification.addAction(action)
    }
    notification.addExtras(Bundle().apply {
      putString("taku.island.v2", payload.toString())
      putBundle("taku.island.pics", Bundle().apply { putParcelable("taku", avatarIcon) })
      putBundle("taku.island.actions", actions)
    })
    runCatching { manager.notify(LiveIslandCard.TAG, ID, notification.build()) }
      .onSuccess { liveFingerprint = value }
      .onFailure { android.util.Log.w("TakuIsland", "Live capsule unavailable", it) }
  }

  private fun publish(snapshot: Presentation) {
    val (state, voice, observation, overlayIdentity, screenUsable) = snapshot
    state.characterTryOn?.let { character ->
      if (screenUsable && character.useSystemIsland) {
        publishCharacter(CharacterIslandCard(character))
      } else {
        manager.activeNotifications.filter { it.id == ID && it.tag?.startsWith(TAG) == true }
          .forEach { manager.cancel(it.tag, ID) }
        fingerprint = null
        postedTag = null
        lastExpandedCharacter = null
      }
      hiddenApplied = false
      lastRequest = IslandMode.Hidden
      lastExpandedCandidate = null
      return
    }
    lastExpandedCharacter = null
    if (candidateOwnsResultPresentation(state, overlayIdentity)) {
      // A candidate overlay replaces assistant cards only; a detached Live capsule keeps running beside it.
      manager.activeNotifications.filter { it.id == ID && LiveIslandCard.assistantCardCancellable(it.tag) }
        .forEach { manager.cancel(it.tag, ID) }
      hiddenApplied = false
      fingerprint = null
      postedTag = null
      lastRequest = IslandMode.Hidden
      lastExpandedCandidate = null
      return
    }
    if (state.island == IslandMode.Hidden) {
      // A long handed-off turn streams many updates while hidden; nothing to redo unless the
      // handoff itself changed (its awaited turn, or it ended).
      if (hiddenApplied && hiddenHandoff == state.handoff) return
      hiddenApplied = true; hiddenHandoff = state.handoff
      manager.activeNotifications.filter { it.id == ID && LiveIslandCard.assistantCardCancellable(it.tag) }.forEach { manager.cancel(it.tag, ID) }
      val created = prefs.getLong("handoffCreated", 0).takeIf { it > 0 && prefs.getString("handoffThread", null) == state.handoff?.threadId }
      prefs.edit().clear().apply()
      // A handed-off turn draws nothing yet, but must still open its card if this process restarts.
      state.handoff?.let { saveHandoff(it, created ?: System.currentTimeMillis()) }
      fingerprint = null
      postedTag = null
      lastRequest = IslandMode.Hidden
      lastExpandedCandidate = null
      return
    }
    hiddenApplied = false
    val thread = state.threadId ?: "entry"
    val tag = "$TAG:${state.activityId ?: thread}"
    if (postedTag != null && postedTag != tag) manager.cancel(postedTag, ID)
    if (postedTag == null) manager.activeNotifications.filter { it.id == ID && LiveIslandCard.assistantCardCancellable(it.tag, keep = tag) }.forEach { manager.cancel(it.tag, ID) }
    postedTag = tag
    val token = IslandIdentity.token(state.threadId, state.activityId)
    if (prefs.getString("activity", null) != state.activityId) prefs.edit().putLong("created", System.currentTimeMillis()).apply()
    prefs.edit().putString("activity", state.activityId).putString("token", token).apply()
    if (prefs.getString("thread", null) != state.threadId) {
      prefs.edit().putString("thread", state.threadId).putLong("created", System.currentTimeMillis()).apply()
    }
    post(snapshot, tag, assistantCard(state, voice, observation))
  }

  internal fun assistantCard(state: AssistantState, voice: VoiceState, observation: PollSendObservation?): AssistantCard {
    val thread = state.threadId ?: "entry"
    val holdStarting = state.entry == EntryMode.Voice && voice.startingHold
    val poll = pollSendPresentation(state, observation).takeUnless { voice.listening }
    val voiceSetup = VoiceSetupPrompt.of(state.error).takeIf { poll == null }
    val title = when {
      poll != null -> "Taku"
      voiceSetup != null -> voiceSetup.title
      state.error != null -> "Taku couldn’t finish"
      state.needsUser -> "Taku needs your confirmation"
      // Only once the microphone records (Capturing), never while it is still starting.
      voice.listening && !holdStarting -> "Taku is listening..."
      state.working -> "Taku is working"
      else -> "Taku"
    }
    val body = poll?.body ?: assistantCardHeadline(state, voice, zh = resources.configuration.locales[0].language == "zh")
    val listening = assistantCardListening(state, voice)
    val short = if (state.buildingApp) "Building..." else ""
    val actions = Bundle()
    val ids = JSONArray()
    val suggestions = JSONArray()
    fun add(id: String, label: String, intent: PendingIntent) {
      if (ids.length() >= 4) return
      actions.putParcelable(id, Notification.Action.Builder(null as Icon?, label, intent).build())
      ids.put(id)
    }
    if ((poll?.working ?: state.working) || state.needsUser) add("stop", "Stop", action("stop", thread, state.activityId))
    poll?.actions?.forEach { (id, label) ->
      add(id, label, pollAction(id, state, poll.owner))
      if (actions.containsKey(id)) suggestions.put(id)
    }
    // Tapping the prompt (or its button) opens what fixes it: the fal setup page or Android's microphone dialog.
    // SystemUI draws a button only for the actions listed as suggestions.
    val setUp = voiceSetup?.let { prompt ->
      PendingIntent.getActivity(this, ID + 2, when (prompt) {
        VoiceSetupPrompt.FalKey -> org.agentos.agent.home.onboarding.ServiceSetup.intent(this, org.agentos.agent.home.onboarding.OnboardingService.FAL)
        VoiceSetupPrompt.Microphone -> org.agentos.agent.home.assistant.MicrophoneAccessActivity.intent(this)
      }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE).also {
        add(prompt.actionId, prompt.actionLabel, it)
        if (actions.containsKey(prompt.actionId)) suggestions.put(prompt.actionId)
      }
    }
    val open = setUp ?: PendingIntent.getActivity(this, ID, Intent().setClassName(packageName, "org.agentos.agent.MainActivity")
      .putExtra("threadId", state.threadId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    add("open", "Open conversation", action("open", thread, state.activityId))
    val options = state.options?.takeUnless { state.working || state.needsUser || state.abandoned || state.error != null }
    if (options != null && (state.optionsDismissed || state.optionsVisible || state.share != null)) {
      add("options", "View options", action("options", thread, state.activityId, options.replyId))
      if (actions.containsKey("options")) suggestions.put("options")
    }
    if (poll == null && state.error != null && state.retryText != null) add("retry", "Try again", action("retry", thread, state.activityId))
    if (poll == null && ((state.error != null && state.retryText != null) || state.retainedVoice != null)) {
      val input = PendingIntent.getActivity(this, ID + 1,
        Intent(this, org.agentos.agent.home.assistant.AssistantOverlayActivity::class.java)
          .putExtra("mode", "text").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
      add("input", if (state.retainedVoice != null) "Show dictation" else "Edit", input)
    }
    if (poll == null && options == null && !state.working && !listening) state.turn?.suggestions?.take(2)?.forEachIndexed { index, suggestion ->
      val id = "reply_$index"
      add(id, suggestion.label, action("reply", thread, state.activityId, suggestion.id))
      if (actions.containsKey(id)) suggestions.put(id)
    }
    val steps = JSONArray(state.turn?.steps.orEmpty().takeLast(8).map { step ->
      JSONObject().put("kind", step.kind.name.lowercase()).put("text", bounded(step.text, 120)).put("running", step.running)
    })
    val primary = voiceSetup?.actionId ?: "open"
    val payload: JSONObject = JSONObject().put("version", 2).put("timeoutS", 28800)
      .put("expanded", JSONObject().put("template", "assistant")
        .put("title", title).put("body", bounded(body, 1200)).put("steps", if (listening || poll != null) JSONArray() else steps)
        .put("actions", ids).put("primaryAction", primary).put("tapAction", primary)
        .put("assistant", JSONObject().put("token", IslandIdentity.token(state.threadId, state.activityId)).put("phase", if (listening) "listening" else if (poll?.working ?: state.working) "working" else "message")
          .put("suggestions", suggestions)
          .put("heightDp", if (listening) kotlin.math.ceil(68 + 27.9 * resources.configuration.fontScale).toInt().coerceIn(96, 340) else 300)))
    // While an app builds or a task runs or waits for the user, the card folds into a capsule rather
    // than vanishing, so the task keeps an entry at the top of the screen (tap to expand it again).
    AssistantCapsule.payload(state.buildingApp, state.working, state.needsUser, voice.listening && !holdStarting,
      zh = resources.configuration.locales[0].language == "zh")?.let { payload.put("compact", it) }
    // UTF-8, not String.length: leave ample headroom for CJK/emoji and structural overhead.
    while (payload.toString().toByteArray(Charsets.UTF_8).size > 8192 && payload.getJSONObject("expanded").getString("body").isNotEmpty()) {
      val text = payload.getJSONObject("expanded").getString("body")
      payload.getJSONObject("expanded").put("body", bounded(text, (text.codePointCount(0, text.length) / 2)))
    }
    if (payload.toString().toByteArray(Charsets.UTF_8).size > 8192) payload.getJSONObject("expanded").put("steps", JSONArray())
    return AssistantCard(title, body, short, payload, actions, open)
  }

  private fun post(snapshot: Presentation, tag: String, card: AssistantCard) {
    val (state, voice, _, _, screenUsable) = snapshot
    val value = card.payload.toString() + state.working + state.island.name + tag + state.turn?.suggestions?.take(2).toString()
    if (fingerprint != value) {
      val icon = Icon.createWithResource(this, applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_dialog_info)
      val extras = Bundle().apply {
        putString("taku.island.v2", card.payload.toString())
        putBundle("taku.island.pics", Bundle().apply { putParcelable("taku", icon) })
        putBundle("taku.island.actions", card.actions)
      }
      val notification = Notification.Builder(this, CHANNEL).setSmallIcon(icon).setContentTitle(card.title)
        .setContentText(bounded(card.body, 200)).setContentIntent(card.open).setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_SERVICE).setOngoing(state.working || voice.listening)
        .apply { if (Build.VERSION.SDK_INT >= 36) setShortCriticalText(card.shortText) }
        .requestPromotion(state.buildingApp).addExtras(extras)
      val ids = card.payload.getJSONObject("expanded").getJSONArray("actions")
      for (index in 0 until ids.length()) card.actions.getParcelable(ids.getString(index), Notification.Action::class.java)?.let(notification::addAction)
      runCatching { manager.notify(tag, ID, notification.build()) }
        .onSuccess { fingerprint = value }
        .onFailure { android.util.Log.w("TakuIsland", "Notification unavailable", it) }
    }
    // The text input stays open under the expanded card (Figma 1-3): SystemUI's card never takes
    // focus and moves below the status bar while the keyboard shows, so a reply appears at the top
    // as soon as it arrives instead of after the keyboard closes.
    // Let the fallback expand after unlock, and leave WhatsApp's chooser in front until it returns.
    val candidate = state.candidatePresentationIdentity
    val deferCandidateExpansion = candidate != null && (!screenUsable || state.share?.pollPickerId != null)
    if (!deferCandidateExpansion &&
      (state.island != lastRequest || state.expansionRequest != lastExpansionRequest || candidate != lastExpandedCandidate)) {
      if (state.island == IslandMode.Expanded || state.island == IslandMode.Full) requestExpand()
      else if (state.island == IslandMode.Collapsed) SystemIslandBridge.request(this, "collapse")
      lastRequest = state.island
      lastExpansionRequest = state.expansionRequest
      lastExpandedCandidate = candidate
    }
  }

  private fun publishCharacter(card: CharacterIslandCard) {
    val tag = "$TAG:${card.token}"
    val payload = card.payload().toString()
    val value = tag + payload
    if (fingerprint != value) {
      manager.activeNotifications.filter { it.id == ID && it.tag?.startsWith(TAG) == true && it.tag != tag }
        .forEach { manager.cancel(it.tag, ID) }
      val icon = Icon.createWithResource(this, applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_dialog_info)
      val notification = Notification.Builder(this, CHANNEL).setSmallIcon(icon).setContentTitle("Taku")
        .setContentText(card.body).setContentIntent(characterAction(card, "open")).setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_SERVICE).setOngoing(true)
      val actions = Bundle()
      for ((id, label) in card.actions) {
        val action = Notification.Action.Builder(null as Icon?, label, characterAction(card, id)).build()
        actions.putParcelable(id, action)
        notification.addAction(action)
      }
      notification.addExtras(Bundle().apply {
        putString("taku.island.v2", payload)
        putBundle("taku.island.pics", Bundle().apply { putParcelable("taku", icon) })
        putBundle("taku.island.actions", actions)
      })
      runCatching { manager.notify(tag, ID, notification.build()) }.onSuccess {
        fingerprint = value
        postedTag = tag
      }.onFailure { android.util.Log.w("TakuIsland", "Character card unavailable", it) }
    }
    if (fingerprint == value && lastExpandedCharacter != card.token) {
      lastExpandedCharacter = card.token
      SystemIslandBridge.request(this, "expand", card.token)
    }
  }

  private fun characterAction(card: CharacterIslandCard, action: String): PendingIntent =
    PendingIntent.getBroadcast(this, 0, Intent(this, IslandActionReceiver::class.java)
      .setAction(CHARACTER_ISLAND_ACTION).setData(Uri.parse(card.actionIdentity(action)))
      .putExtra("requestId", card.requestId).putExtra("characterAction", action),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

  /**
   * Expansion whose acceptance delivers a pending handed-off reveal. A reveal is only asked for, and
   * only counts as delivered, while the screen is on and unlocked: SystemUI can accept a card on a
   * dark screen, and the keyguard then folds it before anyone sees it.
   */
  private fun requestExpand() {
    val session = AssistantSession.get(this)
    if (session.state.value.characterTryOn != null) return
    if (session.state.value.revealPending && !deviceUsable()) return
    SystemIslandBridge.request(this, "expand") { accepted ->
      if (accepted) scope.launch { if (deviceUsable()) session.revealShown() }
    }
  }

  private fun deviceUsable(): Boolean = org.agentos.agent.home.ScreenState.usable(this)

  /**
   * SystemUI cannot draw a card on the lock screen, with the shade open or in landscape, and the
   * bridge gives up after about 1.5 s. A handed-off result keeps asking until it is drawn or the
   * user moves on: on unlock at once, otherwise every few seconds while the screen is usable.
   */
  private fun watchReveal(session: AssistantSession) {
    val unlocked = object : android.content.BroadcastReceiver() {
      override fun onReceive(context: android.content.Context, intent: Intent) {
        if (session.state.value.revealPending) requestExpand()
      }
    }
    androidx.core.content.ContextCompat.registerReceiver(this, unlocked, android.content.IntentFilter(Intent.ACTION_USER_PRESENT),
      androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
    receivers += unlocked
    scope.launch {
      session.state.map { it.revealPending }.distinctUntilChanged().collectLatest { pending ->
        while (pending) {
          delay(REVEAL_RETRY_MS)
          if (!deviceUsable()) continue
          // Drawn already (its answer was superseded), or no longer wanted: never expand again a
          // card the user has since swiped away. Only judged on a usable screen.
          if (session.state.value.island != IslandMode.Expanded ||
              SystemIslandBridge.presentation(this@IslandPublisherService) == "expanded") { session.revealShown(); break }
          requestExpand()
        }
      }
    }
  }

  private fun saveHandoff(handoff: org.agentos.agent.home.assistant.Handoff, created: Long) {
    prefs.edit().putString("handoffThread", handoff.threadId).putString("handoffTurn", handoff.turnId)
      .putString("handoffTask", handoff.taskId).putLong("handoffCreated", created)
      .putString("handoffKnown", handoff.knownTurnIds?.let { org.json.JSONArray(it.toList()).toString() }).apply()
  }

  /** Follows a handoff saved before this process died, within the same 8 h window as a thread. */
  private fun restoreHandoff(session: AssistantSession) {
    val thread = prefs.getString("handoffThread", null) ?: return
    if (System.currentTimeMillis() - prefs.getLong("handoffCreated", 0) !in 0..28_800_000) return
    runCatching {
      val known = prefs.getString("handoffKnown", null)?.let { org.json.JSONArray(it) }?.let { list -> List(list.length()) { list.opt(it) } }
      session.handoff(thread, prefs.getString("handoffTurn", null), prefs.getString("handoffTask", null),
        org.agentos.agent.home.assistant.IslandHandoff.knownTurns(known))
    }
      .onFailure { android.util.Log.w("TakuIsland", "Handoff not restored: ${it.message}") }
  }

  private fun action(kind: String, thread: String, activity: String?, suggestion: String = ""): PendingIntent {
    val intent = Intent(this, IslandActionReceiver::class.java).setAction(kind)
      .setData(Uri.Builder().scheme("taku-island").authority(kind).appendPath(thread).appendPath(activity ?: "entry").appendPath(suggestion).build())
      .putExtra("thread", thread).putExtra("activity", activity ?: "entry").putExtra("suggestion", suggestion)
    return PendingIntent.getBroadcast(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  }
  private fun pollAction(kind: String, state: AssistantState, owner: PollSendOwner): PendingIntent =
    PendingIntent.getBroadcast(this, 0, Intent(this, IslandActionReceiver::class.java).setAction(kind)
      .setData(Uri.parse(owner.actionIdentity(kind))).putExtra("thread", state.threadId ?: "entry")
      .putExtra("activity", state.activityId ?: "entry"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

  private fun bounded(value: String, count: Int) = value.substring(0, value.offsetByCodePoints(0, minOf(count, value.codePointCount(0, value.length))))
  override fun onBind(intent: Intent?): IBinder = binder
  private val receivers = mutableListOf<android.content.BroadcastReceiver>()
  override fun onDestroy() {
    receivers.forEach { runCatching { unregisterReceiver(it) } }
    scope.cancel(); super.onDestroy()
  } // Do not cancel backend work or its last notification.
  companion object {
    const val CHANNEL = "taku_island"; const val TAG = "taku-island"; const val ID = 2801
    private const val REVEAL_RETRY_MS = 3_000L
    /** The expand request retries for about 1.5 s while the card's notification lands; then SystemUI reports it. */
    private const val WAKE_CARD_WAIT_MS = 4_000L
  }
}
