package org.agentos.live

import android.Manifest
import android.content.Context
import org.agentos.agent.home.R
import org.agentos.agent.home.assistant.SystemTakuLive
import org.agentos.agent.home.assistant.TakuLiveScreenService
import org.agentos.agent.home.assistant.TakuLiveApps
import org.agentos.agent.home.assistant.TakuLiveEars
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import org.agentos.live.auth.ChatGptAccount
import org.agentos.live.auth.ChatGptAccountStore
import org.agentos.live.auth.ChatGptSignIn
import org.agentos.live.auth.SignInState
import org.agentos.live.auth.SubscriptionAccess
import org.agentos.live.data.TakuLiveSettings
import org.agentos.live.data.LiveBackend
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.agentos.live.handoff.BodyClient
import org.agentos.live.handoff.Handoff
import org.agentos.live.handoff.LiveFacts
import org.agentos.live.handoff.Quiet
import org.agentos.live.handoff.quiet
import org.agentos.live.handoff.LiveHandoff
import org.agentos.live.handoff.canClaim
import org.agentos.live.handoff.claimNeedsMic
import org.agentos.live.handoff.switching
import org.agentos.live.handoff.compactStatus
import org.agentos.live.handoff.ownerName
import org.agentos.live.data.Spending
import org.agentos.live.data.SpeechVoice
import org.agentos.live.local.LocalBackend
import org.agentos.live.log.SessionLog
import org.agentos.live.log.SessionLogFiles
import org.agentos.live.qwen.QwenBackend
import org.agentos.live.service.TakuLiveService
import org.agentos.live.service.LiveCue
import org.agentos.live.service.NotificationSnapshot
import org.agentos.live.service.SessionNotice
import org.agentos.live.skydive.AnchorBackend
import org.agentos.live.skydive.AndroidSkydiveSession
import org.agentos.live.skydive.BodyBackend
import org.agentos.live.skydive.PhoneActionStep
import org.agentos.live.skydive.ScreenWebRtcFactory
import org.agentos.live.skydive.SessionOutcome
import org.agentos.live.skydive.SessionPhase
import org.agentos.live.skydive.SessionResult
import org.agentos.live.skydive.SkydiveAgent
import org.agentos.live.skydive.SkydiveBackend
import org.agentos.live.skydive.SkydiveSignaling
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZonedDateTime
import android.content.Intent
import android.os.Build
import org.agentos.live.local.LanPermission
import org.agentos.live.recording.FilmConsent
import org.agentos.live.recording.RecordingState
import org.agentos.live.recording.SessionRecorder

data class SessionUiState(
    val active: Boolean = false,
    val phase: SessionPhase = SessionPhase.CONNECTING,
    val statusLine: String = "",
    val latestReply: String? = null,
    val steps: List<PhoneActionStep> = emptyList(),
    val effects: Int = 0,
    val micMuted: Boolean = false,
    val lastResult: SessionResult? = null,
    val errorBanner: String? = null,
)

class TakuLiveController(
    private val app: Context,
    val settings: TakuLiveSettings,
    val accountStore: ChatGptAccountStore,
    private val webRtcFactory: ScreenWebRtcFactory,
    private val logs: SessionLogFiles,
    val backgroundSince: StateFlow<Long?>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val signInHelper = ChatGptSignIn(save = accountStore::save)
    private var signInJob: Job? = null

    private val mutableSession = MutableStateFlow(SessionUiState())
    val sessionState: StateFlow<SessionUiState> = mutableSession.asStateFlow()

    /** The user has the screen service switched on. */
    private val mutableScreenReady = MutableStateFlow(false)
    val screenReady: StateFlow<Boolean> = mutableScreenReady.asStateFlow()

    val account: StateFlow<ChatGptAccount?> = accountStore.account
    val signInState: StateFlow<SignInState> = signInHelper.state

    private var activeJob: Job? = null
    private var activeAgent: SkydiveAgent? = null
    private var activeSession: AndroidSkydiveSession? = null
    private val handoff = LiveHandoff(
        app, backgroundSince,
        problem = { startProblem(arriving = true, listens = !Handoff.sessionMuted)?.first },
        bodyProblem = { startProblem(arriving = true, listens = false)?.first },
        continuity = { settings.current.continuity },
        hearing = { hearing() },
        launch = { SystemTakuLive.takeOver(app) },
        endFromPeer = { endSession() },
        rejected = { activeSession?.notices?.trySend("[Taku] The selected device declined the transfer. Do not retry. Ask the user how to proceed.") },
    )
    init {
        Handoff.body.single = { settings.current.singleSession }
        Handoff.bindMute({ settings.current.handoffMuted }, settings::setHandoffMuted)
        // The model's words are said by the phone that listens, whichever phone it operates.
        Handoff.body.speak = { text -> activeSession?.speak(text) ?: "Speech is unavailable." }
    }

    val waitingForHandoff get() = handoff.standby && isSessionActive()
    /** A panel pause silences this session temporarily. It never changes the user's mute choice. */
    val mutedByChoice get() = if (handoff.participating) handoff.muted else activeSession?.isMicrophoneMuted ?: true
    val canToggleMic get() = activeSession != null && !handoff.standby && !handoff.asBody && wantsMicrophone()

    fun setSingleSession(enabled: Boolean) {
        settings.setSingleSession(enabled)
        Handoff.optionsChanged()
    }

    /** A saved preference cannot change the microphone during a session or a pending decision. */
    fun setHandoffMuted(muted: Boolean): Boolean {
        val state = Handoff.state.value
        if (isSessionActive() || state.switching || state.confirmationId.isNotEmpty()) return false
        Handoff.setMuted(muted)
        return true
    }
    val visibleMarkCount get() = activeSession?.markCount ?: 0
    val micSignal get() = activeSession?.hasMicSignal == true

    /** The session that already told the user to talk. Pausing and resuming it stays quiet. */
    private var cued: AndroidSkydiveSession? = null

    private val mutableRecording = MutableStateFlow<RecordingState>(RecordingState.Off)

    /** The last film, or the one being made. */
    val recording: StateFlow<RecordingState> = mutableRecording.asStateFlow()
    private var recorder: SessionRecorder? = null
    private var films = 0

    /** The user's switch. Android has to be asked before a session, so on counts from the next one. Off ends the film now. */
    fun setRecordSession(on: Boolean) {
        settings.setRecordSessionByUser(on)
        if (!on) stopFilm(keep = true)
    }

    /** Null when there will be no film. Then the user has been told why, unless they did not want one. */
    private suspend fun askToFilm(): Intent? {
        if (!settings.current.recordSession) return null
        // The film before may still be on its way to the gallery. From here on it is only good for its notice.
        val number = ++films
        mutableRecording.value = RecordingState.Off
        val consent = if (Build.VERSION.SDK_INT >= 30) FilmConsent.ask(app) else null
        val problem =
            when {
                Build.VERSION.SDK_INT < 30 -> "需要 Android 11 或更新的系统"
                consent == null -> "没有录屏授权"
                !TakuLiveService.film() -> "系统不允许在后台录屏"
                else -> return consent
            }
        filmed(number, RecordingState.Failed(problem))
        return null
    }

    private fun film(
        session: AndroidSkydiveSession,
        consent: Intent,
    ) {
        if (Build.VERSION.SDK_INT < 30) return
        val number = films
        recorder = SessionRecorder.start(app, session.sound, consent) { state -> scope.launch { filmed(number, state) } }
    }

    private fun stopFilm(keep: Boolean) {
        recorder?.stop(keep)
        recorder = null
    }

    private fun filmed(
        number: Int,
        state: RecordingState,
    ) {
        if (number == films) mutableRecording.value = state
        when (state) {
            is RecordingState.Saved -> SessionNotice.show(app, (state.cut?.let { "$it。" } ?: "") + "录屏已保存到 ${state.path}", SessionNotice.LONG_MS)
            is RecordingState.Failed -> SessionNotice.show(app, "未录屏：${state.reason}", SessionNotice.LONG_MS)
            else -> return
        }
        if (number != films) return
        recorder = null
        // The next change of the notification must not ask for what has ended.
        TakuLiveService.filmed()
    }

    fun refreshScreenReady() {
        mutableScreenReady.value = TakuLiveScreenService.available()
    }

    /**
     * Loads what a start would otherwise wait for. It costs memory and records nothing. With [connect], for when a
     * session is likely soon, it also renews an expired sign-in and opens the connection to the service.
     */
    fun warmUp(connect: Boolean) {
        if (!hasAccount || mutableSession.value.active) return
        TakuLiveApps.prepare(app)
        if (settings.current.backend != LiveBackend.SKYDIVE) {
            scope.launch(Dispatchers.Default) { runCatching { webRtcFactory.load() } }
            return
        }
        val listening = microphoneProblem() == null
        scope.launch(Dispatchers.Default) { runCatching { webRtcFactory.warm(listening) } }
        if (!connect) return
        scope.launch(Dispatchers.IO) {
            SkydiveSignaling.openEarly()
            // The session itself reports a failure.
            runCatching { accountStore.current() }
        }
    }

    fun startSignIn() {
        if (signInJob?.isActive == true) return
        signInJob = scope.launch { signInHelper.run() }
    }

    fun cancelSignIn() {
        signInJob?.cancel()
        signInJob = null
        signInHelper.reset()
    }

    fun signOut() {
        cancelSignIn()
        if (settings.current.backend == LiveBackend.SKYDIVE) withdraw()
        accountStore.clear()
    }

    /** False when this cannot be a key. Null removes it. */
    fun setQwenKey(key: String?): Boolean {
        if (key == null && settings.current.backend == LiveBackend.QWEN) withdraw()
        return settings.setQwenKey(key)
    }

    /** The consent was to spend this account's quota. The power button opens the assistant again. */
    private fun withdraw() {
        endSession()
        settings.setLongPressStartByUser(false)
    }

    /** The chosen backend has what it bills, if it bills anything. */
    val hasAccount: Boolean
        get() =
            when (settings.current.backend) {
                LiveBackend.SKYDIVE -> accountStore.signedIn
                LiveBackend.QWEN -> settings.current.qwenKeySavedAt != 0L
                LiveBackend.LOCAL -> true
            }

    fun clearErrorBanner() {
        mutableSession.value = mutableSession.value.copy(errorBanner = null)
    }

    /** Why a long press opened the panel instead of starting. */
    fun showProblem(message: String) {
        mutableSession.value = mutableSession.value.copy(errorBanner = message)
    }

    /** A start that did not happen leaves its reason where an agent can read it, not only on a banner. */
    private fun refuse(
        code: String,
        message: String,
    ) {
        Handoff.journal.note("start_refused", "why" to code, "role" to Handoff.state.value.role.takeIf { Handoff.state.value.enabled })
        showProblem(message)
    }

    /** Why this phone would not react to speech right now. */
    internal fun quiet(): Quiet {
        val state = mutableSession.value
        return Handoff.state.value.quiet(
            LiveFacts(
                live = state.active,
                waiting = handoff.standby && state.active,
                screenUsable = org.agentos.agent.home.ScreenState.usable(app),
                panelInFront = state.active && backgroundSince.value == null,
                connecting = state.active && state.phase == SessionPhase.CONNECTING,
                micMuted = state.micMuted,
            ),
        )
    }

    /**
     * Why a Live session cannot start on this phone now: a short code for the group and the journal, and the
     * sentence for the user. Null when it can. [arriving]: asked on behalf of another device, which may hand
     * control over only to a phone that will be able to hear the user.
     */
    internal fun startProblem(
        arriving: Boolean = false,
        listens: Boolean = arriving,
    ): Pair<String, String>? {
        val group = Handoff.state.value
        val blocked = SystemTakuLive.blocked(app)
        return when {
            group.inviting || group.connecting -> "pairing" to "请先完成配对或取消邀请。"
            group.enabled && settings.current.backend != LiveBackend.SKYDIVE -> "wrong_backend" to "跨设备交接需要在设置中选用 Skydive。"
            !hasAccount -> "no_account" to
                if (settings.current.backend == LiveBackend.QWEN) "请先在设置里填写百炼 API Key。" else "请先登录 ChatGPT。"
            settings.current.overLimit(LocalDate.now()) != null -> "over_limit" to settings.current.overLimit(LocalDate.now()).orEmpty()
            blocked == "DEVICE_LOCKED" -> "screen_locked" to "请先解锁手机。"
            blocked == "VOICE_BUSY" -> "voice_busy" to "请先结束其他语音会话。"
            !TakuLiveScreenService.available() -> "screen_access_off" to "请检查系统屏幕授权。"
            activeJob?.isActive == true -> "previous_session_ending" to "请等待上次会话结束。"
            // A muted turn, or just being operated, does not require the microphone.
            listens && microphoneProblem() != null -> "microphone_off" to microphoneProblem().orEmpty()
            arriving && !TakuLiveService.notificationsEnabled(app) -> "notifications_off" to TakuLiveService.NOTIFICATION_REQUIRED
            else -> null
        }
    }

    fun startOrFollowUp(
        prompt: String?,
        returnToSharedApp: () -> Unit,
    ) {
        val clean = prompt?.trim().orEmpty()
        if (handoff.standby && isSessionActive()) {
            if (clean.isEmpty()) returnToSharedApp() else refuse("STANDBY_TEXT", "正在切换控制设备，请稍候再发送文字。")
            return
        }
        val runningAgent = activeAgent
        if (runningAgent != null && mutableSession.value.active) {
            if (!SystemTakuLive.acceptingInput()) return
            if (clean.isNotEmpty()) {
                runningAgent.sendFollowUp(clean)
            }
            returnToSharedApp()
            return
        }
        startProblem()?.let { (code, message) ->
            refreshScreenReady()
            handoff.failed(code)
            refuse(code, message)
            return
        }
        // In a group, starting here means this phone should be the one that listens. If another
        // device holds control, or Live is off for the group, the session first asks for it.
        val group = Handoff.state.value
        // Unless the holder has just asked to see and operate this phone: then it keeps control and this phone is its body.
        val forBody = handoff.bodyPending
        val claim = !forBody && group.enabled && group.role != "host" && group.role != "waiting"
        // Keep the panel up while consent is pending. Starting a service here would also
        // hide the decision and leave a session waiting for a transfer nobody requested.
        if (claim && (!group.canClaim || !Handoff.requestClaim())) return
        if (claim && group.claimNeedsMic) {
            microphoneProblem()?.let { reason ->
                handoff.failed("microphone_off")
                refuse("microphone_off", reason)
                return
            }
        }
        val pressed = SystemClock.elapsedRealtime()
        // A phone that is only seen and operated opens no connection of its own.
        if (!forBody) warmUp(connect = true)
        SystemTakuLive.changed(true)
        handoff.start(scope, claim)
        val waits = handoff.awaiting
        mutableSession.value =
            SessionUiState(
                active = true,
                phase = SessionPhase.CONNECTING,
                statusLine = "正在连接 Taku Live…",
                micMuted = true,
            )
        val log = openLog()
        log.mode(if (forBody) "body" else if (waits) "takeover" else "host")
        // The session's own log tells the whole story: who took control, who refused, who stopped it.
        val unlisten = Handoff.journal.listen { event ->
            runCatching { log.handoff(Json.parseToJsonElement(event.toString()).jsonObject) }
        }
        activeJob =
            scope.launch {
                var ended: SessionResult? = null
                var ready = false
                var ran = false
                try {
                    val promoted = TakuLiveService.ensureStarted(app)
                    if (!promoted) {
                        handoff.failed("background_start_refused")
                        mutableSession.value =
                            SessionUiState(
                                active = false,
                                errorBanner = "系统未允许后台运行 Taku Live。",
                            )
                        return@launch
                    }
                    // A session that waits for control holds only the foreground service. No capture,
                    // microphone, film or model session exists until this phone holds control.
                    val consent = if (waits || forBody) null else askToFilm()
                    var first = !waits
                    var result: SessionResult
                    var goal = if (waits) {
                        returnToSharedApp()
                        handoff.next() ?: return@launch
                    } else clean
                    while (true) {
                        ran = true
                        heard = false
                        val part = handoff.takeBody()
                        val session = createSession(log, resumed = !first || part != null, body = part)
                        val agent = SkydiveAgent(session, log = log)
                        activeSession = session
                        activeAgent = agent
                        handoff.running(agent, session::pauseAudio)
                        if (first) {
                            consent?.let { film(session, it) }
                            returnToSharedApp()
                            first = false
                        }
                        result =
                            agent.run(goal) { progress ->
                                if (!ready && progress.phase == SessionPhase.LISTENING) {
                                    ready = true
                                    val took = SystemClock.elapsedRealtime() - pressed
                                    Log.i("TakuLive", "ready $took ms after the start")
                                    log.ready(took)
                                }
                                if (progress.phase == SessionPhase.LISTENING) heard = true
                                mutableSession.value =
                                    mutableSession.value.copy(
                                        active = true,
                                        phase = progress.phase,
                                        statusLine = progress.statusLine,
                                        latestReply = progress.latestReply ?: mutableSession.value.latestReply,
                                        steps = progress.steps,
                                        effects = progress.effects,
                                    )
                                announceListening()
                            }
                        if (!handoff.standby) break
                        // SkydiveAgent.run has closed the old peer. Keep only the user's
                        // foreground service and optional microphone alive during standby.
                        stopFilm(keep = ready)
                        activeSession = null
                        activeAgent = null
                        mutableSession.value = SessionUiState(active = true, micMuted = true, statusLine = "正在切换控制设备…")
                        goal = handoff.next() ?: break
                        if (!SystemTakuLive.acceptingInput()) break
                        ready = false
                        heard = false
                    }
                    // Handed on and heard from: that is how this session ended, whatever the cancelled run reported.
                    ended = result.takeUnless { handoff.released }
                    mutableSession.value =
                        SessionUiState(
                            active = false,
                            latestReply = result.latestReply ?: mutableSession.value.latestReply,
                            steps = result.steps,
                            effects = result.effects,
                            lastResult = result,
                            errorBanner =
                                result.summary.takeIf {
                                    !handoff.released && !handoff.asBody && (result.outcome == SessionOutcome.FAILED ||
                                        result.outcome == SessionOutcome.UNKNOWN)
                                },
                        )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    handoff.failed("session_failed")
                    mutableSession.value = SessionUiState(errorBanner = "无法启动 Taku Live，请检查屏幕授权和网络。")
                } finally {
                    if (!ran && handoff.claimProblem != null && mutableSession.value.errorBanner == null) {
                        mutableSession.value = mutableSession.value.copy(errorBanner = handoff.claimProblem)
                    }
                    val last = ended
                    if (last != null) {
                        log.close(last.outcome.name, last.summary, last.effects)
                    } else {
                        val (outcome, reason) = handoff.unfinished(ran, mutableSession.value.errorBanner)
                        log.close(outcome, reason, null)
                    }
                    unlisten()
                    tellFailedStart()
                    stopFilm(keep = ready)
                    activeSession = null
                    activeAgent = null
                    activeJob = null
                    handoff.finish(failed = !handoff.asBody && (last?.outcome == SessionOutcome.FAILED || last?.outcome == SessionOutcome.UNKNOWN))
                    SystemTakuLive.changed(false)
                    SessionNotice.drop(app.getString(R.string.assistant_taku_live_starting))
                    mutableSession.value = mutableSession.value.copy(active = false)
                    TakuLiveService.stop(app)
                    refreshScreenReady()
                }
            }
    }

    /** With the panel out of sight, its banner cannot explain why nothing happened. */
    private fun tellFailedStart() {
        val reason = mutableSession.value.errorBanner ?: return
        val session = activeSession
        if ((session != null && session === cued) || TakuLiveHost.current?.panelVisible == true) return
        SessionNotice.show(app, reason, SessionNotice.LONG_MS)
    }

    private fun cueWhenHeard() {
        val session = activeSession ?: return
        if (session === cued) return
        cued = session
        scope.launch {
            val heard =
                LiveCue.await(
                    live = { activeSession === session && !mutableSession.value.micMuted },
                    signal = { session.hasMicSignal },
                )
            // Paused before it could be told: the resume tells it.
            if (heard == LiveCue.Heard.GONE && cued === session) cued = null
            if (heard == LiveCue.Heard.YES) session.vibrating()
            LiveCue.show(app, heard)
        }
    }

    fun endSession() {
        SystemTakuLive.revokeScreen()
        handoff.end()
        activeSession?.pauseAudio()
        activeAgent?.cancel()
        if (activeAgent == null && mutableSession.value.active) {
            activeJob?.cancel()
            mutableSession.value = mutableSession.value.copy(active = false)
            TakuLiveService.stop(app)
        }
    }

    fun pauseAudio() {
        activeSession?.pauseAudio()
    }

    fun toggleMute() {
        val session = activeSession ?: return
        if (!canToggleMic || (mutedByChoice && !org.agentos.agent.home.ScreenState.usable(app))) return
        if (session.toggleMute()) handoff.toggleMute()
    }

    /** The live session reached its listening phase, whether the user wants audio or silence. */
    private var heard = false

    private fun hearing(): Boolean {
        val state = mutableSession.value
        return heard && state.active && !handoff.asBody && (!state.micMuted || handoff.muted) &&
            backgroundSince.value != null && activeSession != null
    }

    /** A muted turn is ready too. The audible cue still requires a real microphone signal. */
    private fun announceListening() {
        if (hearing()) handoff.listening()
    }

    fun interruptSession(reason: String) {
        endSession()
        mutableSession.value = mutableSession.value.copy(active = false, errorBanner = reason)
    }

    fun isSessionActive(): Boolean = mutableSession.value.active

    fun wantsMicrophone(): Boolean = settings.current.liveMic && hasMicPermission() && mutableSession.value.active

    fun notificationSnapshot(): NotificationSnapshot {
        val state = mutableSession.value
        val paused = backgroundSince.value == null
        val remote = Handoff.state.value
        if (handoff.standby) {
            return NotificationSnapshot(
                title = when {
                    remote.role == "standby" -> "Taku Live · ${remote.ownerName().ifBlank { "其他设备" }} 接手中"
                    remote.role == "host" -> "Taku Live · 本机接手中"
                    else -> "Taku Live · 正在切换"
                },
                details = quiet().detail,
                pausedInApp = paused,
                micMuted = true,
                canToggleMic = false,
            )
        }
        val title =
            when {
                paused -> "Taku Live · 已暂停"
                state.phase == SessionPhase.CONNECTING -> "Taku Live · 连接中"
                state.phase == SessionPhase.ACTING -> "Taku Live · 正在执行"
                state.micMuted -> "Taku Live · 已静音"
                else -> "Taku Live · 正在聆听"
            }
        val details =
            when {
                paused -> state.latestReply ?: "已暂停画面和语音共享。"
                remote.connected -> remote.compactStatus(app)
                else -> state.latestReply ?: state.statusLine.ifBlank { "正在与 Taku Live 共享屏幕。" }
            } + if (settings.current.backend == LiveBackend.LOCAL) "\n本机局域网模型 · 免费 · ¥0" else ""
        return NotificationSnapshot(
            title = title,
            details = details,
            pausedInApp = paused,
            micMuted = state.micMuted,
            canToggleMic = canToggleMic,
            recordingSince = (recording.value as? RecordingState.Running)?.since,
        )
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun microphoneProblem(): String? =
        when {
            !settings.current.liveMic -> "麦克风已在设置里关闭。"
            !hasMicPermission() -> "请先允许使用麦克风。"
            TakuLiveService.microphoneRefused -> "系统不允许在后台使用麦克风。"
            else -> null
        }

    private fun spend(billionths: Long) {
        val today = LocalDate.now()
        val before = settings.current.spending.on(today)
        settings.spend(billionths, today)
        val limit = settings.current.dailyLimit
        if (!Spending.nearly(limit, before, before + billionths)) return
        scope.launch { SessionNotice.show(app, "今天已花约 ${Spending.yuan(before + billionths)}，到 ¥$limit 会话会自动结束。", SessionNotice.LONG_MS) }
    }

    private fun openLog(): SessionLog {
        val current = settings.current
        val id = checkNotNull(SystemTakuLive.sessionId)
        return SessionLog(
            sessionId = id,
            backend = current.backend.name,
            model = current.backend.model,
            effort = current.effort.takeIf { current.backend == LiveBackend.SKYDIVE },
            speech =
                if (current.speech) {
                    SessionLog.Speech(if (current.speechVoice == SpeechVoice.PHONE) "local" else "fish_audio", current.speechVoice.name, current.speechSpeed)
                } else {
                    null
                },
            rates = current.backend.rates,
            write = logs.begin(ZonedDateTime.now(), id) { listOfNotNull(settings.qwenKey(), settings.fishKey(), current.qwenWorkspace) },
            spend = ::spend,
        )
    }

    private fun createSession(log: SessionLog, resumed: Boolean, body: BodyClient? = null): AndroidSkydiveSession {
        val current = settings.current
        val screen = TakuLiveScreenService.transport()
        val model =
            if (body != null) BodyBackend(body) else when (current.backend) {
                LiveBackend.SKYDIVE ->
                    // The one connection of the group while this phone holds control. Another phone may borrow it.
                    AnchorBackend(
                        SkydiveBackend(
                            webRtcFactory,
                            SkydiveSignaling(
                                access = SubscriptionAccess(accountStore),
                                effort = current.effort,
                                replies = SkydiveSignaling.Replies.OVERLAY,
                            ),
                        ),
                        Handoff.body,
                    )
                LiveBackend.QWEN -> QwenBackend(settings, webRtcFactory::load)
                LiveBackend.LOCAL ->
                    LocalBackend(
                        current.localUrl,
                        { listener, speaking -> TakuLiveEars(app, listener, speaking) },
                        { LanPermission.granted(app) },
                        webRtcFactory::load,
                    )
            }
        return AndroidSkydiveSession(
            context = app,
            model = model,
            screen = screen,
            settings = settings,
            log = log,
            backgroundSince = backgroundSince,
            microphone = if (body != null) ({ "由正在聆听的设备收音。" }) else ::microphoneProblem,
            initiallyMuted = handoff.muted,
            resumed = resumed,
            away = { Handoff.body.away },
            body = body,
            unavailable = {
                when {
                    current.backend == LiveBackend.SKYDIVE && !accountStore.signedIn -> "已退出 ChatGPT，会话结束。"
                    current.backend == LiveBackend.QWEN && settings.current.qwenKeySavedAt == 0L -> "已移除百炼 API Key，会话结束。"
                    else -> settings.current.overLimit(LocalDate.now())
                }
            },
            onMuteChanged = { muted ->
                mutableSession.value = mutableSession.value.copy(micMuted = muted)
                if (!muted) cueWhenHeard()
                announceListening()
            },
        )
    }

}
