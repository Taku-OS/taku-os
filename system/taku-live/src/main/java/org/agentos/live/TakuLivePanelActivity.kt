package org.agentos.live

import android.Manifest
import org.agentos.agent.home.assistant.TakuLiveVoice
import org.agentos.agent.home.assistant.SystemTakuLive
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import org.agentos.live.data.LiveBackend
import org.agentos.live.data.SpeechVoice
import org.agentos.live.data.ThemeMode
import org.agentos.live.local.LanPermission
import org.agentos.live.handoff.Handoff
import org.agentos.live.handoff.HandoffConnectionService
import org.agentos.live.handoff.HandoffPairing
import org.agentos.live.handoff.canClaim
import org.agentos.live.handoff.acceptsCancellation
import org.agentos.live.handoff.acceptsDecision
import org.agentos.live.handoff.claimNeedsMic
import org.agentos.live.handoff.switchPeer
import org.agentos.live.ui.HandoffDialog
import org.agentos.live.handoff.HandoffRoute
import org.agentos.live.handoff.returnRoute
import org.agentos.live.handoff.route
import org.agentos.agent.home.R
import org.agentos.live.recording.FilmConsent
import org.agentos.live.service.TakuLiveService
import org.agentos.live.ui.DictateSpeech
import org.agentos.live.ui.DictationResult
import org.agentos.live.ui.PanelActions
import org.agentos.live.ui.PanelState
import org.agentos.live.ui.TakuLivePanel
import org.agentos.agent.home.design.TakuTheme

class TakuLivePanelActivity : ComponentActivity() {
    /** Null [text] starts by voice. */
    private class Start(
        val text: String?,
        val route: HandoffRoute? = null,
        val confirmationId: String? = null,
        val keepMuted: Boolean = false,
    )

    private val live by lazy { TakuLiveHost.get(this) }
    private var settingsOpen by mutableStateOf(false)
    private var devicesOpen by mutableStateOf(false)
    private var pendingStart: Start? = null
    private var awaitingMicPermission = false
    private var dictating = false
    private var resumeOnHide = false
    private var waitingForNotification = false
    private var micAllowed by mutableStateOf(false)
    private var startPending by mutableStateOf(false)

    /** Waiting for the user to agree to this start. */
    private var confirming by mutableStateOf<Start?>(null)
    private var preview: TakuLiveVoice? = null
    private var previewing by mutableStateOf(false)

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val waiting = awaitingMicPermission
            val start = pendingStart
            awaitingMicPermission = false
            pendingStart = null
            if (!waiting || start == null) return@registerForActivityResult
            micAllowed = granted
            if (!granted && start.text == null) {
                toast("请允许麦克风访问，或输入文字指令。")
            } else if (requireSessionNotification()) {
                dispatch(start)
            }
        }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!waitingForNotification) return@registerForActivityResult
            waitingForNotification = false
            val start = pendingStart
            pendingStart = null
            if (granted && start != null) beginApproved(start) else toast("请允许会话通知，便于随时结束共享。")
        }

    /** A refusal does not stop anything: an address in a VPN works without this, and the session says what is missing. */
    private val lanPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            val next = afterLanPermission
            afterLanPermission = null
            next?.invoke()
        }
    private var afterLanPermission: (() -> Unit)? = null

    private val dictation =
        registerForActivityResult(DictateSpeech()) { result ->
            dictating = false
            when (result) {
                is DictationResult.Heard -> submit(result.text)
                DictationResult.Cancelled -> Unit
                is DictationResult.Failed -> toast(result.reason)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!org.agentos.agent.home.ScreenState.usable(this)) { finish(); return }
        // The ordinary controls must work on a mirrored display. The login code
        // lives in a separate, always-secure window, never in this window.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        if (opensSettings(intent)) settingsOpen = true
        devicesOpen = intent.getBooleanExtra(EXTRA_DEVICES, false)
        val controller = live.controller
        setContent {
            val settings by controller.settings.state.collectAsState()
            val session by controller.sessionState.collectAsState()
            val account by controller.account.collectAsState()
            val signIn by controller.signInState.collectAsState()
            val screenReady by controller.screenReady.collectAsState()
            val recording by controller.recording.collectAsState()
            val handoff by Handoff.state.collectAsState()
            LaunchedEffect(handoff.confirmationId) {
                if (handoff.confirmationId.isNotEmpty()) {
                    devicesOpen = false
                    settingsOpen = false
                    confirming = null
                }
            }
            val dark =
                when (settings.themeMode) {
                    ThemeMode.SYSTEM -> isSystemInDarkTheme()
                    ThemeMode.LIGHT -> false
                    ThemeMode.DARK -> true
                }
            // The panel's own theme may differ from the phone's, so the status bar icons follow the panel.
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).run {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            TakuTheme(dark) {
                TakuLivePanel(
                    PanelState(
                        session = session,
                        settings = settings,
                        account = account,
                        signIn = signIn,
                        screenReady = screenReady,
                        settingsOpen = settingsOpen,
                        confirming = confirming != null,
                        starting = startPending,
                        previewing = previewing,
                        recording = recording,
                        group = handoff,
                        micPermission = micAllowed,
                        canToggleMic = controller.canToggleMic,
                        mutedByChoice = controller.mutedByChoice,
                        waitingForHandoff = controller.waitingForHandoff,
                    ),
                    actions,
                )
                if (devicesOpen) {
                    HandoffDialog(
                        handoff, session.active,
                        endSession = actions::stopGroup,
                        continuity = settings.continuity,
                        setContinuity = { on ->
                            if (on) withPairingPermission { HandoffPairing.setContinuity(this, true, byUser = true) }
                            else HandoffPairing.setContinuity(this, false, byUser = true)
                        },
                        connect = { code -> withPairingPermission { HandoffPairing.activate(this, code) } },
                        invite = { withPairingPermission { HandoffPairing.invite(this) } },
                        dismiss = { devicesOpen = false },
                    )
                }
            }
        }
    }

    private val actions =
        object : PanelActions {
            private val controller get() = live.controller
            private val settings get() = live.settings

            override fun submit(text: String?) = this@TakuLivePanelActivity.submit(text)

            override fun agree(alwaysOnLongPress: Boolean) {
                val start = confirming ?: return
                afterTaps {
                    confirming = null
                    if (!inFront()) return@afterTaps
                    if (alwaysOnLongPress) settings.setLongPressStartByUser(true)
                    beginApproved(start)
                }
            }

            override fun decline() {
                if (!startPending) confirming = null
            }

            override fun dictate() = launchDictation()

            override fun resume() = returnToSharedApp()

            override fun end() = controller.endSession()

            override fun dismissError() = controller.clearErrorBanner()

            override fun openSettings() {
                settingsOpen = true
            }

            override fun openHandoff() { devicesOpen = true }

            override fun setSingleSession(enabled: Boolean) = controller.setSingleSession(enabled)

            override fun setHandoffMuted(muted: Boolean) {
                if (!controller.setHandoffMuted(muted)) unavailable()
            }

            override fun switchTo(route: HandoffRoute) {
                val group = Handoff.state.value
                if (!inFront() || group.route(route.target) != route) return unavailable()
                if (route.target == group.selfId) {
                    if (group.returnRoute() != route) return unavailable()
                    when {
                        controller.isSessionActive() -> Handoff.reclaim()
                        route.mic == group.selfId && route.muted == false && !settings.current.liveMic -> openSettings()
                        group.role == "paused" -> this@TakuLivePanelActivity.submit(null, route)
                        else -> afterTaps { if (inFront()) beginApproved(Start(text = null, route = route)) }
                    }
                } else if (group.switchPeer(route.target) == null || !Handoff.transfer(targetId = route.target)) unavailable()
            }

            override fun confirmSwitch(id: String, muted: Boolean) {
                val group = Handoff.state.value
                if (!inFront() || id.isBlank() || id != group.confirmationId) return unavailable()
                if (group.confirmationTargetId == group.selfId) {
                    // Both choices still need a visible session notification. Only one uses the mic.
                    afterTaps { if (inFront()) beginApproved(Start(text = null, confirmationId = id, keepMuted = muted)) }
                } else if (!Handoff.confirm(muted, id)) unavailable()
            }

            override fun cancelSwitch(id: String) {
                if (!inFront() || !Handoff.state.value.acceptsCancellation(id) || !Handoff.cancel()) return unavailable()
                toast(getString(R.string.live_handoff_cancelled))
            }

            override fun toggleMute() = controller.toggleMute()

            override fun stopGroup() {
                val state = Handoff.state.value
                if (state.connected && state.role != "paused") Handoff.stop()
                else controller.endSession()
            }

            override fun closeSettings() {
                settingsOpen = false
            }

            override fun openScreenAccess() {
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    toast("请从系统设置打开无障碍服务。")
                }
            }

            override fun openMicAccess() {
                try {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", packageName, null)))
                } catch (_: ActivityNotFoundException) {
                    unavailable()
                }
            }

            override fun startSignIn() = controller.startSignIn()

            override fun cancelSignIn() = controller.cancelSignIn()

            override fun signOut() = controller.signOut()

            override fun setLiveMic(on: Boolean) {
                settings.setLiveMic(on)
                controller.clearErrorBanner()
            }

            override fun setLongPressStart(on: Boolean) = settings.setLongPressStartByUser(on)

            override fun setSpeech(on: Boolean) = settings.setSpeech(on)

            override fun setSpeechVoice(voice: SpeechVoice) = settings.setSpeechVoice(voice)

            override fun setSpeechSpeed(speed: Float) = settings.setSpeechSpeed(speed)

            override fun setFishKey(key: String?) = settings.setFishKey(key)

            override fun setBackend(backend: LiveBackend) {
                settings.setBackendByUser(backend)
                controller.clearErrorBanner()
                controller.warmUp(connect = true)
                withLanPermission {}
            }

            override fun setQwenKey(key: String?) = controller.setQwenKey(key)

            override fun setQwenWorkspace(text: String) = settings.setQwenWorkspace(text)

            override fun setLocalUrl(text: String) = settings.setLocalUrlByUser(text)

            override fun setDailyLimit(yuan: Int) {
                settings.setDailyLimitByUser(yuan)
                controller.clearErrorBanner()
            }

            override fun setRecordSession(on: Boolean) = controller.setRecordSession(on)

            override fun setFishWhole(on: Boolean) = settings.setFishWhole(on)

            override fun togglePreview() = this@TakuLivePanelActivity.togglePreview()

            override fun setEffort(effort: String) = settings.setEffort(effort)

            override fun setThemeMode(mode: ThemeMode) = settings.setThemeMode(mode)
        }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun unavailable() = toast(getString(R.string.live_handoff_unable))

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val group = Handoff.state.value
        val manage = group.confirmationId.isEmpty() && intent.getBooleanExtra(EXTRA_DEVICES, false)
        if (devicesOpen && !manage && group.inviting) Handoff.cancelInvite()
        devicesOpen = manage
        settingsOpen = group.confirmationId.isEmpty() && opensSettings(intent)
    }

    override fun onStart() {
        super.onStart()
        live.panelStart = { beginApproved(Start(null)) }
        live.panelLeave = ::returnToSharedApp
        resumeOnHide = false
        SystemTakuLive.pause()
    }

    override fun onResume() {
        super.onResume()
        micAllowed = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        // With handoff on, look for the remembered computer whenever the panel opens.
        if (!live.controller.isSessionActive()) runCatching { HandoffPairing.restore(applicationContext) }
        if (Handoff.state.value.connected) HandoffConnectionService.start(applicationContext)
        if (live.controller.isSessionActive() && requireSessionNotification()) {
            TakuLiveService.retryUpgrade(this)
        }
        live.controller.refreshScreenReady()
        live.controller.warmUp(connect = true)
    }

    override fun onStop() {
        live.panelStart = null
        live.panelLeave = null
        stopPreview()
        if (devicesOpen && Handoff.state.value.inviting && !isChangingConfigurations) Handoff.cancelInvite()
        if (!isChangingConfigurations && !awaitingMicPermission && !waitingForNotification &&
            Handoff.state.value.confirmationId.isNotBlank()
        ) Handoff.cancel()
        if (resumeOnHide && !dictating && live.controller.isSessionActive()) {
            if (requireSessionNotification()) SystemTakuLive.share()
        } else if (!dictating && !FilmConsent.asking && !isChangingConfigurations && live.controller.isSessionActive()) {
            // Leaving a paused panel by Back/Home must never resume capture.
            live.controller.endSession()
        }
        resumeOnHide = false
        super.onStop()
    }

    // A wake gesture, an IPC open and a notification tap may only open this panel. A fresh session needs a visible,
    // local confirmation, or the standing one the user gave for the power button.
    private fun submit(text: String?, route: HandoffRoute? = null) {
        if (live.controller.isSessionActive()) {
            if (requireSessionNotification()) live.controller.startOrFollowUp(text, returnToSharedApp = ::returnToSharedApp)
            return
        }
        // Without the question, a second tap must still land here and not on the app underneath.
        val start = Start(text, route ?: Handoff.state.value.returnRoute())
        if (live.settings.current.longPressStart) return afterTaps { if (inFront()) beginApproved(start) }
        confirming = start
    }

    private fun afterTaps(action: () -> Unit) {
        if (startPending) return
        startPending = true
        window.decorView.postDelayed({
            startPending = false
            if (!isDestroyed && !isFinishing) action()
        }, SECOND_TAP_MS)
    }

    /** The chosen voice the way a reply uses it, so a wrong key or a missing network shows up here first. */
    private fun togglePreview() {
        if (previewing) return stopPreview()
        stopPreview()
        val voice = TakuLiveVoice(this, live.settings, onAudible = {}) { previewing = it }
        preview = voice
        previewing = true
        val problem = voice.say(PREVIEW) ?: return
        stopPreview()
        toast("手机现在无法朗读：$problem")
    }

    private fun stopPreview() {
        preview?.close()
        preview = null
        previewing = false
    }

    private fun inFront() =
        lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED && org.agentos.agent.home.ScreenState.usable(this)

    private fun withPairingPermission(operation: () -> Boolean) {
        fun connect() {
            if (!devicesOpen || isFinishing || isDestroyed || !org.agentos.agent.home.ScreenState.usable(this)) return
            if (!LanPermission.granted(this)) toast(getString(R.string.live_handoff_lan_needed))
            else if (!operation()) toast(getString(R.string.live_handoff_pair_failed))
        }
        if (LanPermission.granted(this)) connect() else {
            afterLanPermission = ::connect
            lanPermission.launch(LanPermission.NAME)
        }
    }

    private fun beginApproved(start: Start) = withLanPermission { begin(start) }

    private fun withLanPermission(next: () -> Unit) {
        if (live.settings.current.backend != LiveBackend.LOCAL || LanPermission.granted(this)) return next()
        afterLanPermission = next
        lanPermission.launch(LanPermission.NAME)
    }

    private fun begin(start: Start) {
        val controller = live.controller
        val group = Handoff.state.value
        if (!current(start)) return unavailable()
        // Decide whether this phone will use its mic before requesting any system permission.
        val claim = !controller.isSessionActive() && group.canClaim
        if (claim && start.confirmationId == null && !Handoff.requestClaim()) return
        val listensHere = if (start.confirmationId != null) !start.keepMuted else group.claimNeedsMic
        if (claim && listensHere && !live.settings.current.liveMic && start.text == null) {
            toast(getString(R.string.live_handoff_mic_blocked))
            settingsOpen = true
            return
        }
        if (!controller.isSessionActive() && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingStart = start
            waitingForNotification = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        if (!requireSessionNotification()) return
        val needsMic =
            listensHere && !controller.sessionState.value.active &&
                controller.settings.current.liveMic &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        if (needsMic) {
            pendingStart = start
            awaitingMicPermission = true
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            dispatch(start)
        }
    }

    /** A permission result may arrive after an invitation, holder or confirmation has changed. */
    private fun current(start: Start): Boolean {
        val group = Handoff.state.value
        return !isDestroyed && !isFinishing && org.agentos.agent.home.ScreenState.usable(this) &&
            (start.route == null || group.returnRoute() == start.route) &&
            (start.confirmationId == null || group.acceptsDecision(start.confirmationId, group.selfId))
    }

    private fun dispatch(start: Start) {
        if (!current(start)) return unavailable()
        val id = start.confirmationId
        if (id == null) live.controller.startOrFollowUp(start.text, ::returnToSharedApp)
        else if (!Handoff.confirm(start.keepMuted, id)) unavailable()
    }

    private fun launchDictation() {
        dictating = true
        try {
            dictation.launch("你想在手机上做什么？")
        } catch (_: ActivityNotFoundException) {
            dictating = false
            toast("系统听写暂不可用。")
        }
    }

    private fun requireSessionNotification(): Boolean {
        if (TakuLiveService.notificationsEnabled(this)) return true
        resumeOnHide = false
        if (live.controller.isSessionActive()) live.controller.endSession()
        toast(TakuLiveService.NOTIFICATION_REQUIRED)
        return false
    }

    private fun returnToSharedApp() {
        if (isDestroyed || isFinishing) {
            live.controller.endSession()
            return
        }
        if (!requireSessionNotification()) return
        resumeOnHide = true
        if (!moveTaskToBack(true)) {
            resumeOnHide = false
            live.controller.endSession()
            toast("无法切换到目标应用，会话已结束。")
        }
    }

    /** A plain MAIN is how Android's accessibility page opens a service's own settings. The icon on the desktop adds LAUNCHER. */
    private fun opensSettings(intent: Intent?) =
        intent != null &&
            (intent.action == Intent.ACTION_MAIN && !intent.hasCategory(Intent.CATEGORY_LAUNCHER) || intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false))

    companion object {
        const val EXTRA_DEVICES = "org.agentos.live.OPEN_DEVICES"
        private const val PREVIEW = "你好，我是你的手机助手。会议改到周五下午三点，需要我提醒你吗？"
        private val SECOND_TAP_MS = android.view.ViewConfiguration.getDoubleTapTimeout().toLong() + 250L
        const val EXTRA_OPEN_SETTINGS = "org.agentos.live.OPEN_SETTINGS"
    }
}
