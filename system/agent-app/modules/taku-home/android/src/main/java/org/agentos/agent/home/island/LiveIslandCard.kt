package org.agentos.agent.home.island

import org.json.JSONArray
import org.json.JSONObject

/**
 * The island call card that hosts Live Talk while its chat is off screen or the phone is locked
 * (Spec B 2.4 & 2.5).
 *
 * Pure JSON + localized strings supplied by Android XML resources so host tests validate it
 * directly against SystemUI's `IslandPayload` with zero hardcoded text status in Kotlin.
 */
internal object LiveIslandCard {
  const val TAG = "taku-island:live"

  /**
   * Whether an assistant-card cleanup may cancel the island notification tagged [tag]: any `taku-island`
   * card except [keep] (the card being posted) and the Live card, which outlives assistant cards and
   * is removed immediately when its Live Talk session ends.
   */
  fun assistantCardCancellable(tag: String?, keep: String? = null): Boolean =
    tag != null && tag.startsWith("taku-island") && tag != TAG && tag != keep

  const val OPEN = "live_open"
  const val SHARE = "live_share"
  const val MUTE = "live_mute"
  const val STOP = "live_stop"

  data class Labels(
    val title: String = "Live Talk",
    val open: String = "Open",
    val share: String = "Share screen",
    val stopShare: String = "Stop sharing",
    val mute: String = "Mute",
    val unmute: String = "Unmute",
    val stop: String = "Hang up",
  )
  /** The session a card action was posted for, and the state Mute or Share asks for. */
  const val EXTRA_SESSION = "sessionId"
  const val EXTRA_MUTED = "muted"
  const val EXTRA_SHARING = "sharing"

  /** A card tap, bound to the session it was posted for; Mute and Share name the state they set. */
  data class Tap(val action: String, val sessionId: String, val muted: Boolean? = null, val sharing: Boolean? = null)

  /**
   * What a tap does now: null when the card was posted for another session than the one open now (a
   * stale card never stops, unmutes or shares a newer call), or Mute or Share names no state. Mute and
   * Share set the state their button showed, never toggle whatever is current.
   */
  fun tap(action: String, postedSession: String?, postedMuted: Boolean?, openSession: String?, postedSharing: Boolean? = null): Tap? {
    if (postedSession.isNullOrBlank() || postedSession != openSession) return null
    return when (action) {
      MUTE -> postedMuted?.let { Tap(action, postedSession, muted = it) }
      SHARE -> postedSharing?.let { Tap(action, postedSession, sharing = it) }
      STOP -> Tap(action, postedSession)
      else -> null
    }
  }

  data class View(
    val sessionId: String = "",
    val lifecycle: String = "active",
    /** Wall-clock epoch ms when the call first connected (0 while connecting). */
    val connectedAt: Long = 0L,
    val muted: Boolean = false,
    val speech: Boolean = false,
    val playback: String = "stopped",
    /** Live normalized audio level [0..1] for the card waveform animation. */
    val level: Float = 0f,
    /** Shared video: `none` or `screen`; [videoActive] reflects live screen share. */
    val videoSource: String = "none",
    val videoActive: Boolean = false,
    val screenShareSupported: Boolean = false,
    val locked: Boolean = false,
    /** Unlocked and thread exists so tapping the blank card opens chat fullscreen Live. */
    val canOpen: Boolean = true,
    val labels: Labels = Labels(),
  ) {
    val sharing get() = !locked && videoSource == "screen" && videoActive
    val speaking get() = playback == "speaking"
  }

  /**
   * Action ids in display order; every declared action has a matching `Notification.Action`
   * carrying `sessionId` so SystemUI validates cleanly and ignores stale clicks.
   *
   * - Unlocked: [OPEN (if canOpen), SHARE (if screenShareSupported), MUTE, STOP]
   * - Locked (Spec B 2.5): [MUTE, STOP] only (no screen share, no open).
   */
  fun actions(view: View): List<String> = buildList {
    if (canOpen(view)) add(OPEN)
    if (!view.locked && view.screenShareSupported) add(SHARE)
    add(MUTE)
    add(STOP)
  }

  fun canOpen(view: View) = view.canOpen && !view.locked

  fun actionLabel(view: View, id: String): String = when (id) {
    OPEN -> view.labels.open
    SHARE -> if (view.sharing) view.labels.stopShare else view.labels.share
    MUTE -> if (view.muted) view.labels.unmute else view.labels.mute
    STOP -> view.labels.stop
    else -> throw IllegalArgumentException("unknown Live island action $id")
  }

  /**
   * Builds the canonical `taku.island.v2` `template = "call"` payload:
   * - Compact capsule: left disc = Bot avatar (`taku`), right pill = live call timer (`startEpochMs`)
   *   when connected (or subtle listening animation while connecting). Zero text status.
   * - Expanded card (and Lockscreen card): `template = "call"`, zero body text status; button state
   *   is conveyed strictly via `call.{muted,sharing,screenShareSupported,speaking,level,connectedAt}`.
   */
  fun payload(view: View): JSONObject {
    val compactB = if (view.connectedAt > 0L) {
      JSONObject().put("type", "timer").put("startEpochMs", view.connectedAt)
    } else {
      JSONObject().put("type", "animation").put("name", "ai-listening")
    }
    val call = JSONObject()
      .put("connectedAt", view.connectedAt.coerceAtLeast(0L))
      .put("muted", view.muted)
      .put("sharing", view.sharing)
      .put("screenShareSupported", !view.locked && view.screenShareSupported)
      .put("speaking", view.speaking || (!view.muted && view.speech))
      .put("level", view.level.coerceIn(0f, 1f).toDouble())
    return JSONObject()
      .put("version", 2)
      .put("timeoutS", 28800)
      .put("compact", JSONObject()
        .put("a", JSONObject().put("type", "icon").put("pic", "taku"))
        .put("b", compactB))
      .put("expanded", JSONObject()
        .put("template", "call")
        .put("title", view.labels.title)
        .put("actions", JSONArray(actions(view)))
        .put("call", call)
        .apply { if (canOpen(view)) put("tapAction", OPEN) })
  }
}
