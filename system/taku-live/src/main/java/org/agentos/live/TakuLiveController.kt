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
import org.agentos.live.handoff.Handoff
import org.agentos.live.handoff.LiveFacts
import org.agentos.live.handoff.Quiet
import org.agentos.live.handoff.quiet
import org.agentos.live.handoff.LiveHandoff
import org.agentos.live.handoff.macRelay
import org.agentos.live.handoff.ownerName
import org.agentos.live.handoff.acceptsStandbyConsent
import org.agentos.live.handoff.readyForTransfer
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
import org.agentos.live.skydive.AndroidSkydiveSession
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
        app, settings, backgroundSince,
        canUseMic = { microphoneProblem() == null },
        onMute = { muted -> mutableSession.value = mutableSession.value.copy(micMuted = muted) },
        endFromPeer = { endSession() },
        rejected = { activeSession?.notices?.trySend("[Taku] The selected device declined the transfer. Do not retry. Ask the user how to proceed.") },
    )
    val waitingForHandoff get() = handoff.standby && isSessionActive()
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
                relaying = handoff.relaying,
            ),
        )
    }

    fun startOrFollowUp(
        prompt: String?,
        standbyOwner: String? = null,
        returnToSharedApp: () -> Unit,
    ) {
        val clean = prompt?.trim().orEmpty()
        if (handoff.standby && isSessionActive()) {
            if (clean.isEmpty()) returnToSharedApp() else refuse("STANDBY_TEXT", "请先切回这台手机，再发送文字。")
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
        val group = Handoff.state.value
        val joinStandby = standbyOwner != null
        if (joinStandby && !group.acceptsStandbyConsent(standbyOwner, clean)) {
            refuse("STANDBY_OWNER_CHANGED", "控制设备已变更，请重新确认加入待命。")
            return
        }
        if (!joinStandby && group.enabled && !group.readyForTransfer) {
            // The phone is not the one in control. Say who is, and why this phone cannot simply start.
            val why = group.quiet(LiveFacts())
            refuse(why.code, "${why.detail}请点右上角的设备状态，切回本机或加入 Live 待命。")
            return
        }
        if (group.inviting || group.connecting) {
            refuse("PAIRING", "请先完成配对或取消邀请。")
            return
        }
        if (Handoff.state.value.enabled && settings.current.backend != LiveBackend.SKYDIVE) {
            refuse("BACKEND", "多设备交接需要在设置中选用 Skydive。")
            return
        }
        if (!hasAccount) {
            refuse("NO_ACCOUNT", if (settings.current.backend == LiveBackend.QWEN) "请先在设置里填写百炼 API Key。" else "请先登录 ChatGPT。")
            return
        }
        settings.current.overLimit(LocalDate.now())?.let {
            refuse("OVER_LIMIT", it)
            return
        }
        val blocked = SystemTakuLive.blocked(app)
        if (blocked != null || !TakuLiveScreenService.available() || activeJob?.isActive == true) {
            val message = when (blocked) {
                "DEVICE_LOCKED" -> "请先解锁手机。"
                "VOICE_BUSY" -> "请先结束其他语音会话。"
                else -> "请检查系统屏幕授权，或等待上次会话结束。"
            }
            refreshScreenReady()
            refuse(blocked ?: if (activeJob?.isActive == true) "PREVIOUS_SESSION_ENDING" else "SCREEN_ACCESS", message)
            return
        }
        val pressed = SystemClock.elapsedRealtime()
        warmUp(connect = true)
        SystemTakuLive.changed(true)
        handoff.start(scope, joinStandby)
        mutableSession.value =
            SessionUiState(
                active = true,
                phase = SessionPhase.CONNECTING,
                statusLine = "正在连接 Taku Live…",
                micMuted = true,
            )
        val log = openLog()
        log.mode(if (joinStandby) "standby" else "host")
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
                        mutableSession.value =
                            SessionUiState(
                                active = false,
                                errorBanner = "系统未允许后台运行 Taku Live。",
                            )
                        return@launch
                    }
                    // A user-approved standby only holds the foreground service. No capture,
                    // microphone, film or model session exists until ownership actually arrives.
                    val consent = if (joinStandby) null else askToFilm()
                    var first = !joinStandby
                    var result: SessionResult
                    var goal = if (joinStandby) {
                        returnToSharedApp()
                        handoff.next() ?: return@launch
                    } else clean
                    while (true) {
                        ran = true
                        val session = createSession(log, resumed = !first)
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
                                mutableSession.value =
                                    mutableSession.value.copy(
                                        active = true,
                                        phase = progress.phase,
                                        statusLine = progress.statusLine,
                                        latestReply = progress.latestReply ?: mutableSession.value.latestReply,
                                        steps = progress.steps,
                                        effects = progress.effects,
                                    )
                            }
                        if (!handoff.standby) break
                        // SkydiveAgent.run has closed the old peer. Keep only the user's
                        // foreground service and optional microphone alive during standby.
                        stopFilm(keep = ready)
                        activeSession = null
                        activeAgent = null
                        goal = handoff.next() ?: break
                        if (!SystemTakuLive.acceptingInput()) break
                        ready = false
                        mutableSession.value = SessionUiState(active = true, micMuted = true)
                    }
                    ended = result
                    mutableSession.value =
                        SessionUiState(
                            active = false,
                            latestReply = result.latestReply ?: mutableSession.value.latestReply,
                            steps = result.steps,
                            effects = result.effects,
                            lastResult = result,
                            errorBanner =
                                result.summary.takeIf {
                                    result.outcome == SessionOutcome.FAILED ||
                                        result.outcome == SessionOutcome.UNKNOWN
                                },
                        )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    mutableSession.value = SessionUiState(errorBanner = "无法启动 Taku Live，请检查屏幕授权和网络。")
                } finally {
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
                    handoff.finish()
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
        handoff.pause()
    }

    fun toggleMute() {
        handoff.toggleMute()
        activeSession?.toggleMute()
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
                    remote.error == "uncertain" -> "Taku Live · 控制权待确认"
                    remote.role == "standby" -> "Taku Live · ${remote.ownerName().ifBlank { "其他设备" }} 正在操作"
                    else -> "Taku Live · 正在交接"
                },
                details = if (state.micMuted || paused || !remote.macRelay || !wantsMicrophone())
                    quiet().detail else "仅转发手机麦克风至已配对的 Mac",
                pausedInApp = paused,
                micMuted = paused || state.micMuted || !remote.macRelay || !wantsMicrophone(),
                canToggleMic = remote.macRelay && wantsMicrophone(),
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
                else -> state.latestReply ?: state.statusLine.ifBlank { "正在与 Taku Live 共享屏幕。" }
            } + if (settings.current.backend == LiveBackend.LOCAL) "\n本机局域网模型 · 免费 · ¥0" else ""
        return NotificationSnapshot(
            title = title,
            details = details,
            pausedInApp = paused,
            micMuted = state.micMuted,
            canToggleMic = settings.current.liveMic && hasMicPermission(),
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

    private fun createSession(log: SessionLog, resumed: Boolean): AndroidSkydiveSession {
        val current = settings.current
        val screen = TakuLiveScreenService.transport()
        val model =
            when (current.backend) {
                LiveBackend.SKYDIVE ->
                    SkydiveBackend(
                        webRtcFactory,
                        SkydiveSignaling(
                            access = SubscriptionAccess(accountStore),
                            effort = current.effort,
                            replies = SkydiveSignaling.Replies.OVERLAY,
                        ),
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
            microphone = ::microphoneProblem,
            initiallyMuted = handoff.muted,
            resumed = resumed,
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
            },
        )
    }

}
