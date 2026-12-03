package org.agentos.agent.home.tests

import android.app.Instrumentation
import android.os.Bundle
import android.os.SystemClock
import org.agentos.agent.home.assistant.AssistantException
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.ChatVoiceSession
import org.json.JSONArray
import org.json.JSONObject

/**
 * Real AssistantSession, real asynchronous admission path, no provider connection.
 * Requires installed Taku Audio and a fresh, unlocked, disposable Taku AVD with no chat open.
 * All starts are cancelled on the main thread before the settings IO continuation can connect.
 */
class SystemLiveAdmissionProbe : Instrumentation() {
  override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

  override fun onStart() {
    val cases = mutableListOf<String>()
    var failure: Throwable? = null
    var cancelledId = ""
    runOnMainSync {
      val session = AssistantSession.get(targetContext)
      val chat = ChatVoiceSession.get(targetContext)
      val owner = "system-live-admission-probe"
      fun live() = session.toJson().getJSONObject("liveTalk")
      try {
        check(chat.visibleThread == null) { "Close all chats before this disposable-device probe" }
        check(session.toJson().optJSONObject("liveTalk")?.getString("lifecycle").let { it == null || it == "closed" })
        val refused = runCatching { session.startLiveTalk("") }.exceptionOrNull() as? AssistantException
        check(refused?.code == "HOST_REQUIRED")
        cases += "ordinary start still requires a visible chat"

        session.toggleSystemLiveTalk()
        val first = live()
        val firstId = first.getString("sessionId")
        check(first.getString("lifecycle") == "connecting" && first.getLong("generation") == 0L)
        check(first.isNull("threadId") && !first.getBoolean("capturing"))
        check(session.toJson().getString("entry") == "none")
        cases += "power toggle starts fresh pending session without host"

        chat.enter(owner, "unrelated-probe-thread")
        chat.leave(owner)
        check(live().getString("sessionId") == firstId && live().getString("lifecycle") == "connecting")
        cases += "pending detached admission survives unrelated chat focus and release"

        session.toggleSystemLiveTalk()
        check(live().getString("sessionId") == firstId && live().getString("lifecycle") == "closed")
        cases += "second power toggle cancels pending admission"

        session.startLiveTalk("", detached = true)
        val secondId = live().getString("sessionId")
        check(secondId != firstId)
        session.startLiveTalk("", detached = true)
        check(live().getString("sessionId") == secondId)
        val stale = runCatching { session.stopLiveTalk(sessionId = firstId) }.exceptionOrNull() as? AssistantException
        check(stale?.code == "SESSION_CHANGED" && live().getString("lifecycle") == "connecting")
        session.stopLiveTalk(sessionId = secondId)
        check(live().getString("lifecycle") == "closed")
        cancelledId = secondId
        cases += "detached start idempotent and stop scoped to session"
      } catch (error: Throwable) { failure = error }
      finally {
        chat.leave(owner)
        if (session.toJson().optJSONObject("liveTalk")?.getString("lifecycle").let { it != null && it != "closed" })
          session.stopLiveTalk()
      }
    }
    // Let any queued settings response reach Main after cancellation.
    if (failure == null) {
      SystemClock.sleep(1500)
      runOnMainSync {
        try {
          val live = AssistantSession.get(targetContext).toJson().getJSONObject("liveTalk")
          check(live.getString("sessionId") == cancelledId && live.getString("lifecycle") == "closed")
          check(!live.getBoolean("capturing") && live.getJSONObject("video").getString("source") == "none")
          cases += "late admission cannot reopen cancelled session"
        } catch (error: Throwable) { failure = error }
      }
    }
    val report = JSONObject().put("passed", failure == null).put("cases", JSONArray(cases))
    failure?.let { report.put("error", it.toString()) }
    finish(if (failure == null) -1 else 0, Bundle().apply { putString("report", report.toString()) })
  }
}
