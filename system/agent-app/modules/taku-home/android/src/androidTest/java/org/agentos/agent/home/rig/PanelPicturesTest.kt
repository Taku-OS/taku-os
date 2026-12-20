package org.agentos.agent.home.rig

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.test.platform.app.InstrumentationRegistry
import org.agentos.live.SessionUiState
import org.agentos.live.auth.ChatGptAccount
import org.agentos.live.auth.SignInState
import org.agentos.live.data.LiveBackend
import org.agentos.live.data.SettingsSnapshot
import org.agentos.live.data.SpeechVoice
import org.agentos.live.data.ThemeMode
import org.agentos.live.handoff.HandoffPeer
import org.agentos.live.handoff.HandoffRoute
import org.agentos.live.handoff.HandoffState
import org.agentos.live.skydive.PhoneActionStep
import org.agentos.live.recording.RecordingState
import org.agentos.live.skydive.SessionPhase
import org.agentos.live.ui.PanelActions
import org.agentos.live.ui.PanelState
import org.agentos.live.ui.TakuLivePanel
import org.agentos.agent.home.design.TakuTheme
import org.junit.Test
import java.io.File

/** An empty window for [PanelPicturesTest]. */
class PictureActivity : ComponentActivity() {
  override fun attachBaseContext(base: android.content.Context) {
    val args = InstrumentationRegistry.getArguments()
    val language = args.getString("locale")
    val scale = args.getString("fontScale")?.toFloatOrNull()?.takeIf { it in 0.85f..2f }
    if (language.isNullOrBlank() && scale == null) return super.attachBaseContext(base)
    val config = android.content.res.Configuration(base.resources.configuration).apply {
      if (!language.isNullOrBlank()) setLocale(java.util.Locale.forLanguageTag(language))
      if (scale != null) fontScale = scale
    }
    super.attachBaseContext(base.createConfigurationContext(config))
  }

  override fun onCreate(savedInstanceState: android.os.Bundle?) {
    enableEdgeToEdge()
    window.isNavigationBarContrastEnforced = false
    super.onCreate(savedInstanceState)
  }
}

/** Every state of the Taku Live panel as a picture, light and dark, in the target app's files/pictures. For the eye: nothing here can fail. */
class PanelPicturesTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()

  private object Nothing : PanelActions {
    override fun submit(text: String?) = Unit
    override fun agree(alwaysOnLongPress: Boolean) = Unit
    override fun decline() = Unit
    override fun dictate() = Unit
    override fun resume() = Unit
    override fun end() = Unit
    override fun dismissError() = Unit
    override fun openSettings() = Unit
    override fun openHandoff() = Unit
    override fun setSingleSession(enabled: Boolean) = Unit
    override fun setHandoffMuted(muted: Boolean) = Unit
    override fun switchTo(route: HandoffRoute) = Unit
    override fun confirmSwitch(id: String, muted: Boolean) = Unit
    override fun cancelSwitch(id: String) = Unit
    override fun toggleMute() = Unit
    override fun stopGroup() = Unit
    override fun openMicAccess() = Unit
    override fun closeSettings() = Unit
    override fun openScreenAccess() = Unit
    override fun startSignIn() = Unit
    override fun cancelSignIn() = Unit
    override fun signOut() = Unit
    override fun setLiveMic(on: Boolean) = Unit
    override fun setLongPressStart(on: Boolean) = Unit
    override fun setSpeech(on: Boolean) = Unit
    override fun setSpeechVoice(voice: SpeechVoice) = Unit
    override fun setSpeechSpeed(speed: Float) = Unit
    override fun setFishKey(key: String?) = true
    override fun setBackend(backend: LiveBackend) = Unit
    override fun setQwenKey(key: String?) = true
    override fun setQwenWorkspace(text: String) = true
    override fun setLocalUrl(text: String) = true
    override fun setDailyLimit(yuan: Int) = Unit
    override fun setRecordSession(on: Boolean) = Unit
    override fun setFishWhole(on: Boolean) = Unit
    override fun togglePreview() = Unit
    override fun setEffort(effort: String) = Unit
    override fun setThemeMode(mode: ThemeMode) = Unit
  }

  private val qwen = SettingsSnapshot(backend = LiveBackend.QWEN, qwenKeySavedAt = 1, qwenWorkspace = "ws-example")
  private val plus = ChatGptAccount(null, "plus")
  private val ready = PanelState(account = plus, screenReady = true)
  private val first = HandoffPeer("zero", "Phone", 0, muted = false, singleSession = true, canAnchor = true)
  private val second = HandoffPeer("two", "Phone", 2, muted = true, singleSession = true)
  private val computer = HandoffPeer("mac", "Computer", 3, muted = false)
  private val held = HandoffState(
    enabled = true, connected = true, role = "host", listening = true, selfSlot = 1, selfId = "one",
    ownerId = "one", selfName = "Phone", ownerMuted = false, canAnchor = true, peers = listOf(first, second, computer),
  )
  private val active = ready.copy(
    settings = SettingsSnapshot(continuity = true, continuityConsent = true),
    session = SessionUiState(active = true, phase = SessionPhase.LISTENING),
    micPermission = true, canToggleMic = true, group = held,
  )
  private val steps = listOf("打开「计算器」", "点按 7", "点按 +", "点按 8").mapIndexed { i, s -> PhoneActionStep(i + 1, "tap", s, if (i == 2) "not_dispatched" else "ok") }
  private val states = mapOf(
    "handoff-stay" to active.copy(
      group = held.copy(role = "standby", ownerId = first.id, bodyId = held.selfId), canToggleMic = false,
    ),
    "handoff-follow" to active.copy(group = held.copy(singleSession = false), settings = active.settings.copy(singleSession = false)),
    "handoff-muted" to active.copy(group = held.copy(selfMuted = true, ownerMuted = true), mutedByChoice = true),
    "handoff-confirm" to active.copy(group = held.copy(
      selfMuted = true, ownerMuted = true, confirmationId = "offer", confirmationTargetId = computer.id, canCancel = true,
    )),
    "handoff-resume" to active.copy(group = held.copy(
      role = "transferring", ownerId = first.id, listening = false, pendingTargetId = held.selfId, canCancel = true,
    ), waitingForHandoff = true, canToggleMic = false),
    "handoff-watch" to ready.copy(group = held.copy(role = "standby", ownerId = first.id, bodyId = second.id)),
    "handoff-settings" to ready.copy(settingsOpen = true, settings = active.settings),
    "handoff-retry" to active.copy(group = held.copy(
      error = "denied", refusal = "screen_locked", refusalDeviceId = second.id,
    )),
    "handoff-paused" to ready.copy(group = held.copy(role = "paused", ownerId = "", listening = false)),
    "setup" to PanelState(),
    "setup-half" to PanelState(account = plus),
    "ready" to ready,
    "ready-again" to ready.copy(settings = SettingsSnapshot(longPressStart = true, longPressConsent = true),
      session = SessionUiState(latestReply = "计算器的结果是 15。要我把它复制到剪贴板吗？")),
    "ready-problem" to ready.copy(session = SessionUiState(errorBanner = "账号额度已用完，请稍后再试（HTTP 429）。")),
    "no-mic" to ready.copy(settings = SettingsSnapshot(liveMic = false)),
    "consent" to ready.copy(confirming = true),
    "connecting" to ready.copy(session = SessionUiState(active = true)),
    "paused" to ready.copy(session = SessionUiState(active = true, phase = SessionPhase.LISTENING, steps = steps, latestReply = "已经打开计算器。")),
    "filming" to ready.copy(session = SessionUiState(active = true, phase = SessionPhase.LISTENING),
      recording = RecordingState.Running(System.currentTimeMillis() - 83_000)),
    "settings" to ready.copy(settingsOpen = true, settings = SettingsSnapshot(speech = false, recordSession = true),
      recording = RecordingState.Saved("Movies/TakuLive/taku_live_20261217_200500.mp4")),
    "qwen-setup" to PanelState(settings = qwen.copy(qwenKeySavedAt = 0)),
    "qwen-ready" to PanelState(settings = qwen, screenReady = true),
    "qwen-consent" to PanelState(settings = qwen, screenReady = true, confirming = true),
    "qwen-settings" to PanelState(settings = qwen, screenReady = true, settingsOpen = true),
    "qwen-settings-new" to PanelState(settings = qwen.copy(qwenKeySavedAt = 0, qwenWorkspace = ""), screenReady = true, settingsOpen = true),
    "settings-fish" to ready.copy(settingsOpen = true, settings = SettingsSnapshot(speechVoice = SpeechVoice.RADIO_HOST, fishKeySavedAt = 1)),
  )

  @Test fun pictures() {
    val only = InstrumentationRegistry.getArguments().getString("only")?.split(",")
    val folder = File(instrumentation.targetContext.filesDir, "pictures").apply { deleteRecursively(); mkdirs() }
    val activity = instrumentation.startActivitySync(
      Intent(instrumentation.targetContext, PictureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    ) as PictureActivity
    for (dark in listOf(false, true)) for ((name, state) in states) {
      if (only != null && name !in only) continue
      instrumentation.runOnMainSync {
        WindowCompat.getInsetsController(activity.window, activity.window.decorView).run {
          isAppearanceLightStatusBars = !dark
          isAppearanceLightNavigationBars = !dark
        }
        activity.setContent { TakuTheme(dark) { TakuLivePanel(state, Nothing) } }
      }
      SystemClock.sleep(900)
      instrumentation.uiAutomation.takeScreenshot()?.let { image ->
        File(folder, "$name${if (dark) "-dark" else ""}.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
      }
    }
    activity.finish()
  }
}
