package org.agentos.agent.home.assistant

import org.agentos.live.data.SpeechVoice
import org.agentos.live.service.TakuLiveService
import org.json.JSONObject

/** What a long press of the power button does while the user lets it start Taku Live. Pure: every fact is passed in. */
internal object TakuLiveLongPress {
  enum class Action {
    /** Not this feature's press: the assistant opens as it always did. */
    ASSISTANT,
    START,
    PANEL,
    BUSY,
  }

  /** The first thing a session still needs, with what the panel says when its own cards do not cover it. */
  enum class Missing(val notice: String? = null) {
    SIGN_IN,
    SCREEN_SERVICE,
    LIVE_VOICE("长按电源键直接开始需要麦克风。请先在设置里打开「麦克风」。"),
    MICROPHONE("尚未允许使用麦克风。点一下圆形按钮，然后允许录音。"),
    NOTIFICATIONS(TakuLiveService.NOTIFICATION_REQUIRED),
  }

  fun missing(signedIn: Boolean, screenService: Boolean, liveVoice: Boolean, microphone: Boolean, notifications: Boolean): Missing? = when {
    !signedIn -> Missing.SIGN_IN
    !screenService -> Missing.SCREEN_SERVICE
    !liveVoice -> Missing.LIVE_VOICE
    !microphone -> Missing.MICROPHONE
    !notifications -> Missing.NOTIFICATIONS
    else -> null
  }

  /** [voiceBusy] and [missing] are asked only for a press that may start, so the switch costs nothing while off. */
  fun action(enabled: Boolean, physical: Boolean, usable: Boolean, voiceBusy: () -> Boolean, missing: () -> Missing?): Action = when {
    !enabled || !physical || !usable -> Action.ASSISTANT
    voiceBusy() -> Action.BUSY
    missing() != null -> Action.PANEL
    else -> Action.START
  }

  /**
   * Whether a hand held the power button for this invocation. This opens the microphone, so only Android's own record of
   * a power-button long press counts, as for [SystemAssistantEntry.autoScreenshot]. A navigation gesture, a
   * `cmd voiceinteraction show` or an app's launch carries no such type and never starts a session.
   */
  fun physical(trigger: String?, invocationType: Int): Boolean =
    trigger.isNullOrEmpty() && invocationType == SystemAssistantEntry.POWER_BUTTON_LONG_PRESS
}

/** `assistant/taku-live-configure`. All of it is checked before any of it is written. */
internal data class TakuLiveOptions(
  val longPressStart: Boolean?,
  val speech: Boolean?,
  val speechVoice: SpeechVoice? = null,
  val continuity: Boolean? = null,
  val singleSession: Boolean? = null,
) {
  companion object {
    private const val LONG_PRESS_START = "longPressStart"
    private const val SPEECH = "speech"
    private const val SPEECH_VOICE = "speechVoice"
    private const val CONTINUITY = "continuity"
    private const val SINGLE_SESSION = "singleSession"
    private val KNOWN = setOf(LONG_PRESS_START, SPEECH, SPEECH_VOICE, CONTINUITY, SINGLE_SESSION, "content")

    fun parse(args: JSONObject): TakuLiveOptions {
      val unknown = args.keys().asSequence().filter { it !in KNOWN }.toList()
      if (unknown.isNotEmpty()) throw AssistantException("INVALID_ARGUMENT", "Unknown setting ${unknown.first()}")
      val options = TakuLiveOptions(args.flag(LONG_PRESS_START), args.flag(SPEECH), args.voice(), args.flag(CONTINUITY), args.flag(SINGLE_SESSION))
      if (options == TakuLiveOptions(null, null))
        throw AssistantException("INVALID_ARGUMENT", "longPressStart, speech, speechVoice, continuity or singleSession required")
      return options
    }

    private fun JSONObject.flag(key: String): Boolean? = if (!has(key)) null else opt(key) as? Boolean
      ?: throw AssistantException("INVALID_ARGUMENT", "$key must be a boolean")

    private fun JSONObject.voice(): SpeechVoice? = if (!has(SPEECH_VOICE)) null else SpeechVoice.named(opt(SPEECH_VOICE) as? String)
      ?: throw AssistantException("INVALID_ARGUMENT", "$SPEECH_VOICE must be one of ${SpeechVoice.entries.joinToString()}")
  }
}
