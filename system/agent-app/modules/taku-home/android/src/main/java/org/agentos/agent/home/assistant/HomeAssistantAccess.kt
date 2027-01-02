package org.agentos.agent.home.assistant

import org.json.JSONObject

/**
 * Scopes for `content://org.agentos.agent.home-assistant`, matching the Agent gateway
 * (`AgentOpenAccessPolicy`): `taku.control` covers showing and hiding the home entry and island.
 * Anything that sends to the Agent, captures the screen, records audio, speaks, stops work or
 * reads conversation content needs `taku.root`. Methods missing from [CONTROL_METHODS], including
 * future ones, default to `taku.root`.
 */
internal object HomeAssistantAccess {
  const val CONTROL = "taku.control"
  const val ROOT = "taku.root"

  private val CONTROL_METHODS = setOf(
    "assistant/get", "system/open", "assistant/hint", "assistant/expand", "assistant/collapse",
    "assistant/dismiss", "assistant/close-input", "assistant/open-conversation",
  )

  /**
   * Unparseable arguments fall back to the stricter scope. A call with `"content":true` asks
   * for the full session state and therefore needs `taku.root`; without it, a third-party
   * caller gets [uiState]. One Permission Center check per call either way.
   */
  fun requiredScope(method: String, params: JSONObject?): String = when {
    params != null && params.optBoolean("content", false) -> ROOT
    method in CONTROL_METHODS -> CONTROL
    method == "assistant/open" && params != null && params.optString("mode", "text") == "text" -> CONTROL
    else -> ROOT
  }

  // Block new work by default, but keep state inspection and teardown available. Finishing a
  // gesture may submit a recording, so only an explicit cancellation bypasses setup.
  fun requiresReadyPhone(method: String, params: JSONObject?): Boolean = when (method) {
    "assistant/get", "assistant/chat-voice-get", "assistant/live-get",
    "assistant/voice-cancel", "assistant/chat-voice-cancel", "assistant/character-cancel",
    "assistant/stop", "assistant/live-stop", "assistant/live-confirm", "assistant/reply-stop", "assistant/collapse",
    "assistant/dismiss", "assistant/close-input", "assistant/reset", "assistant/release",
    "assistant/reclaim", "options/dismiss", "options/share/cancel" -> false
    "gesture/event" -> params?.optString("action") != "cancel"
    else -> true
  }

  /** Who called, as Binder named it before the provider took its own identity. [trusted]: see `TakuCallerAccess.isTrusted`. */
  class Caller(val uid: Int, val trusted: Boolean)
  /**
   * Whose the current Live call is: it runs in this app, in the Android user of [hostUid], and [startedBy] asked for
   * it. The two can be of different users, because root and system start calls in any of them.
   */
  class LiveOwner(val hostUid: Int, val startedBy: Int, val sessionId: String)

  /** `UserHandle.PER_USER_RANGE`. */
  private const val PER_USER = 100_000
  /** Root and system act for every Android user; they have their UIDs in the first one only. */
  private val EVERY_USER = setOf(0, 1000)
  private fun userOf(uid: Int) = uid / PER_USER

  /**
   * Whether [caller] may read or operate the Live call of [owner], or with no call start one. Trusted callers may, in
   * the Android user the call runs in, which without a call is that of this app ([ownUid]); any other app only a call
   * that was started for itself. No Permission Center grant changes any of this.
   */
  fun ownsLive(caller: Caller, owner: LiveOwner?, ownUid: Int): Boolean = when {
    caller.uid in EVERY_USER -> true
    userOf(caller.uid) != userOf(owner?.hostUid ?: ownUid) -> false
    else -> caller.trusted || caller.uid == owner?.startedBy
  }

  /**
   * Why [caller] may not call [method], or null. Someone else's app names the very call it means, so it cannot reach
   * a later one. Approving a task a model heard is a tap in the call's own screen: no other caller stands in for it.
   */
  fun liveRefusal(method: String, params: JSONObject?, caller: Caller, owner: LiveOwner?, ownUid: Int): String? {
    if (!method.startsWith("assistant/live-") || method == LiveWake.METHOD) return null
    if (!ownsLive(caller, owner, ownUid) || !caller.trusted && params?.opt("sessionId") != owner?.sessionId) return "PERMISSION_DENIED"
    return if (method == "assistant/live-confirm" && params?.opt("approved") == true && caller.uid != ownUid) "USER_CONFIRMATION_REQUIRED" else null
  }

  /** [state] without the Live call when it is not [caller]'s to see. */
  fun withoutForeignLive(state: JSONObject, caller: Caller, owner: LiveOwner?, ownUid: Int): JSONObject =
    if (!state.has("liveTalk") || ownsLive(caller, owner, ownUid)) state else state.put("liveTalk", JSONObject.NULL)

  private val UI_FIELDS = listOf(
    "entry", "expansionRequest", "islandRequest", "islandHost", "listeningHeaderHost", "sending", "abandoned",
    "hintExpanded", "voiceContinuous", "voicePaused", "holdZone", "threadId", "activityId", "buildingApp",
    "handoff", "revealPending", "working", "needsUser", "online", "error", "liveTalkDisclosure",
  )

  /**
   * The session state a control-only caller may read: visibility and progress, without the
   * draft, prompt, reply, steps, suggestions, transcripts, island text or task details.
   */
  fun uiState(full: JSONObject): JSONObject {
    val out = JSONObject()
    for (key in UI_FIELDS) if (full.has(key)) out.put(key, full.get(key))
    val turn = full.optJSONObject("turn")
    out.put("turn", turn?.let {
      JSONObject().put("turnId", it.opt("turnId")).put("active", it.opt("active")).put("failed", it.opt("failed"))
    } ?: JSONObject.NULL)
    val voice = full.optJSONObject("voice")
    out.put("voice", voice?.let {
      JSONObject().put("phase", it.opt("phase")).put("listening", it.opt("listening")).put("ready", it.opt("ready"))
    } ?: JSONObject.NULL)
    out.put("contentRedacted", true)
    return out
  }
}
