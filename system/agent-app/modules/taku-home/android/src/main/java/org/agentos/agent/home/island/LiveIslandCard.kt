package org.agentos.agent.home.island

import org.json.JSONArray
import org.json.JSONObject

/**
 * The island capsule that hosts Live Talk while its chat is off screen. It is a separate
 * notification ([TAG]) from the assistant card, so a text task and a live conversation never
 * replace each other. Pure JSON so host tests check it against SystemUI's `IslandPayload`.
 */
internal object LiveIslandCard {
  const val TAG = "taku-island:live"

  /**
   * Whether an assistant-card cleanup may cancel the island notification tagged [tag]: any `taku-island`
   * card except [keep] (the card being posted) and the Live capsule, which outlives assistant cards and
   * is removed only when its Live Talk session ends.
   */
  fun assistantCardCancellable(tag: String?, keep: String? = null): Boolean =
    tag != null && tag.startsWith("taku-island") && tag != TAG && tag != keep
  const val OPEN = "live_open"
  const val MUTE = "live_mute"
  const val STOP = "live_stop"
  /** The session a capsule action was posted for, and the microphone state Mute asks for. */
  const val EXTRA_SESSION = "sessionId"
  const val EXTRA_MUTED = "muted"
  private val PROTECTED = setOf("FLAG_SECURE", "SENSITIVE_APP")

  /** A capsule tap, bound to the session it was posted for; Mute names the state it sets. */
  data class Tap(val action: String, val sessionId: String, val muted: Boolean?)

  /**
   * What a tap does now: null when the capsule was posted for another session than the one open now (a
   * stale capsule never stops or unmutes a newer call), or a Mute names no state. Mute sets the state its
   * label showed, never toggles whatever is current.
   */
  fun tap(action: String, postedSession: String?, postedMuted: Boolean?, openSession: String?): Tap? {
    if (postedSession.isNullOrBlank() || postedSession != openSession) return null
    return when (action) {
      MUTE -> postedMuted?.let { Tap(action, postedSession, it) }
      STOP -> Tap(action, postedSession, null)
      else -> null
    }
  }
  /** Connection phases of a reconnect the Audio Engine runs by itself while the conversation stays active. */
  private val ENGINE_RECONNECT_PHASES = setOf("reconnecting", "connecting", "handshaking")

  data class View(
    val lifecycle: String,
    val muted: Boolean,
    val speech: Boolean,
    val playback: String,
    val input: String?,
    val output: String?,
    val task: String?,
    /** Shared video: `none` or `screen`; [videoMasked] means frames are withheld. */
    val videoSource: String = "none",
    val videoActive: Boolean = false,
    val videoMasked: Boolean = false,
    val videoReason: String? = null,
    val connectionPhase: String = "connected",
    val error: String? = null,
    val locked: Boolean = false,
    /**
     * The conversation can be opened: unlocked and this Live already has its thread. Every action key the
     * payload declares must have a matching `Notification.Action`, and the publisher has no open intent
     * without a thread, so SystemUI would otherwise reject the whole capsule (`missing_action`).
     */
    val canOpen: Boolean,
    /** The system language is Chinese: the capsule, card and buttons are shown in Simplified Chinese. */
    val zh: Boolean = false,
  ) {
    /** The screen is being sent right now; the capsule must always say so (D1). */
    val sharing get() = !locked && videoActive && !videoMasked && videoSource != "none"
    /**
     * The conversation is reconnecting: Live Talk's own retry (`connecting`, phase `reconnecting`) or a
     * reconnect inside the Audio Engine, which keeps the conversation `active` and reports it only as
     * [connectionPhase] — back-off, then the new connection's socket and handshake, until `connected`.
     * The first connection of a session stays `connecting`.
     */
    val reconnecting get() = when (lifecycle) {
      "connecting" -> connectionPhase == "reconnecting"
      "active" -> connectionPhase in ENGINE_RECONNECT_PHASES
      else -> false
    }
  }

  /** Short capsule text (SystemUI allows 1–16 characters). */
  fun status(view: View): String = view.text(when {
    view.reconnecting -> "Reconnecting" to "重连中"
    view.lifecycle == "connecting" -> "Connecting" to "连接中"
    view.lifecycle == "disconnected" || view.lifecycle == "failed" -> "Disconnected" to "已断开"
    view.sharing -> "Sharing" to "共享中"
    view.muted -> "Muted" to "已静音"
    view.playback == "speaking" -> "Speaking" to "说话中"
    view.speech -> "Listening" to "聆听中"
    else -> "Live" to "实时"
  })

  fun title(view: View): String = view.text(when {
    view.reconnecting -> "Taku Live · reconnecting" to "Taku 实时语音 · 重连中"
    view.lifecycle == "disconnected" || view.lifecycle == "failed" -> "Taku Live disconnected" to "Taku 实时语音已断开"
    view.sharing -> "Taku Live · sharing screen" to "Taku 实时语音 · 正在共享屏幕"
    view.videoMasked && view.videoReason in PROTECTED -> "Taku Live · protected screen" to "Taku 实时语音 · 受保护画面"
    view.muted -> "Taku Live · microphone paused" to "Taku 实时语音 · 麦克风已暂停"
    else -> "Taku Live" to "Taku 实时语音"
  })

  /** The latest spoken caption, else the delegated task state, else a hint. */
  fun body(view: View): String = when {
    view.locked && view.lifecycle in setOf("failed", "disconnected") -> view.text(
      "Live Talk unavailable (${view.error ?: "ENGINE_UNAVAILABLE"}). Unlock to check Taku Audio." to
        "实时语音不可用（${view.error ?: "ENGINE_UNAVAILABLE"}）。解锁后到 Taku Audio 查看。")
    view.locked -> view.text("Voice only while locked. Unlock to view the conversation." to "锁屏时仅限语音。解锁后可查看对话。")
    view.reconnecting -> view.text("Reconnecting to Live Talk…" to "正在重新连接实时语音…")
    view.lifecycle == "disconnected" || view.lifecycle == "failed" -> view.text(when (view.error) {
      "PROVIDER_BILLING" -> "Insufficient Live credits. Open Taku Audio to check your account." to "实时语音额度不足。请到 Taku Audio 查看账户。"
      "PROVIDER_AUTH_FAILED" -> "Live API key was rejected. Open Taku Audio to update your key." to "实时语音 API 密钥被拒绝。请到 Taku Audio 更新密钥。"
      "PROVIDER_NOT_CONFIGURED" -> "Add a key for the selected Live provider in Taku Audio." to "请在 Taku Audio 中为所选的实时语音服务添加密钥。"
      "POLICY_DISABLED", "POLICY_REVOKED" -> "Voice AI is paused. Enable it in Taku Audio." to "语音 AI 已暂停。请在 Taku Audio 中开启。"
      "FOREGROUND_REQUIRED" -> "Android could not start the microphone. Open Taku Audio and retry." to "Android 无法启动麦克风。请打开 Taku Audio 后重试。"
      "DEVICE_LOCKED" -> "Unlock the phone, then open the conversation to reconnect." to "请解锁手机，然后打开对话重新连接。"
      else -> "Open the conversation to reconnect." to "打开对话以重新连接。"
    })
    view.videoMasked && view.videoReason == "FLAG_SECURE" -> view.text("Screen sharing is paused for protected content." to "当前内容受保护，屏幕共享已暂停。")
    view.videoMasked && view.videoReason == "SENSITIVE_APP" -> view.text(
      "Screen sharing is paused while a protected app is open." to "受保护的应用打开期间，屏幕共享已暂停。")
    view.videoReason == "NETWORK_THROTTLED" && !view.videoActive -> view.text("Video paused due to slow network; audio continues." to "网络较慢，视频已暂停，语音继续。")
    view.sharing && view.input.isNullOrBlank() && view.output.isNullOrBlank() -> view.text(
      "Taku sees your screen. Open the conversation to stop." to "Taku 正在看你的屏幕。打开对话可停止。")
    !view.output.isNullOrBlank() && view.playback == "speaking" -> view.output
    !view.input.isNullOrBlank() -> view.input
    !view.output.isNullOrBlank() -> view.output
    view.task != null -> view.text("Task ${view.task}" to "任务 ${view.task}")
    view.muted -> view.text("Resume the microphone to keep talking." to "恢复麦克风即可继续对话。")
    else -> view.text("Keep talking while you use other apps." to "使用其他应用时也能继续对话。")
  }

  /**
   * Action ids in display order; resume is offered only when the session can still talk. This is the only
   * list the payload may name, and the publisher attaches exactly these actions to the notification.
   */
  fun actions(view: View): List<String> = buildList {
    if (canOpen(view)) add(OPEN)
    if (!view.locked && view.lifecycle == "active") add(MUTE)
    add(STOP)
  }

  fun canOpen(view: View) = view.canOpen && !view.locked

  fun muteLabel(view: View) = view.text(if (view.muted) "Resume mic" to "恢复麦克风" else "Pause mic" to "暂停麦克风")

  /**
   * The expanded card's button labels. Kept short so all three fit side by side on a Pixel 9 width
   * without the last one reaching the card's rounded edge.
   */
  fun actionLabel(view: View, id: String): String = when (id) {
    OPEN -> view.text("Open chat" to "打开对话")
    MUTE -> muteLabel(view)
    STOP -> view.text("End" to "结束")
    else -> throw IllegalArgumentException("unknown Live island action $id")
  }

  private fun View.text(choice: Pair<String, String>) = if (zh) choice.second else choice.first

  fun payload(view: View): JSONObject {
    // Nothing is heard while the connection is being rebuilt, so the capsule does not animate as listening.
    val listening = view.lifecycle == "active" && !view.muted && !view.reconnecting
    val body = bounded(body(view), 600)
    return JSONObject().put("version", 2).put("timeoutS", 28800)
      .put("compact", JSONObject()
        .put("a", if (listening) JSONObject().put("type", "animation").put("name", "ai-listening")
          else JSONObject().put("type", "icon").put("pic", "taku"))
        .put("b", JSONObject().put("type", "text").put("text", status(view))))
      .put("expanded", JSONObject().put("template", "basic").put("title", title(view))
        .put("body", body).put("actions", JSONArray(actions(view)))
        .apply { if (canOpen(view)) put("primaryAction", OPEN).put("tapAction", OPEN) })
  }

  private fun bounded(value: String, count: Int) =
    value.substring(0, value.offsetByCodePoints(0, minOf(count, value.codePointCount(0, value.length))))
}
