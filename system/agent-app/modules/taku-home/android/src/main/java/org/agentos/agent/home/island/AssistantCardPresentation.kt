package org.agentos.agent.home.island

import org.agentos.agent.home.assistant.*
import org.agentos.localapp.LocalAppKind

/** A retained hold page can show a completed reply; it is not itself a listening state. */
fun assistantCardListening(s: AssistantState, v: VoiceState): Boolean =
  s.entry == EntryMode.Voice && s.error == null && !s.working &&
    (v.phase in setOf(VoicePhase.Idle, VoicePhase.Preparing, VoicePhase.Capturing) || v.emptySuccess)

/** Status line for the island and its collapsed pill; never invented beyond what the session reports. */
fun assistantCardHeadline(s: AssistantState, v: VoiceState, zh: Boolean = false): String = when {
  TaskRefusal.of(s.error) != null -> refusedTask(TaskRefusal.of(s.error)!!, s.failedText.orEmpty(), zh)
  s.error != null -> errorText(s.error)
  s.needsUser -> "Taku needs your confirmation to continue."
  v.target == VoiceTarget.Hold && v.phase == VoicePhase.Finalizing -> "Taku is finishing that, one moment."
  s.entry == EntryMode.Voice && v.startingHold -> "Starting microphone…"
  assistantCardListening(s, v) -> "Taku is listening..."
  s.turn?.reply?.isNotBlank() == true && !s.working -> s.turn.reply
  s.turn?.localApp != null && !s.working -> localAppReady(s.turn.localApp.kind, zh)
  s.turn?.headline != null -> s.turn.headline
  s.working -> s.pending?.let { "“$it”" } ?: s.turn?.userText?.let { "“$it”" } ?: "Taku is working"
  s.entry == EntryMode.Voice -> "Taku is listening..."
  else -> "Taku is here, how can I help you?"
}

/** A task from Taku Live that the agent never started: which one, and why. */
private fun refusedTask(why: TaskRefusal, request: String, zh: Boolean): String {
  val line = request.replace(Regex("\\s+"), " ")
  val task = if (line.codePointCount(0, line.length) <= 80) line else line.substring(0, line.offsetByCodePoints(0, 79)) + "…"
  return if (zh) "“$task”" + when (why) {
    TaskRefusal.NoAnswer -> "没有开始：手机上的 Agent 服务没有响应。请稍后再说一次。"
    TaskRefusal.Unconfirmed -> "不确定有没有送到。请先看看对话，再决定要不要重说。"
    TaskRefusal.AgentMissing -> "没有开始：这台手机没有安装 agy（Antigravity CLI）。"
    TaskRefusal.SignInNeeded -> "没有开始：还没有登录 Gemini。请在 Taku AI 的“账号与模型服务”里登录，再说一次。"
    TaskRefusal.Rejected -> "没有开始：Agent 服务没有接受。请稍后再说一次。"
  } else "“$task” " + when (why) {
    TaskRefusal.NoAnswer -> "didn’t start: the agent service on this phone isn’t answering. Ask again in a moment."
    TaskRefusal.Unconfirmed -> "may not have arrived. Check the conversation before you ask again."
    TaskRefusal.AgentMissing -> "didn’t start: agy (the Antigravity CLI) isn’t installed on this phone."
    TaskRefusal.SignInNeeded -> "didn’t start: Gemini isn’t signed in. Sign in under Taku AI, Accounts and model services, then ask again."
    TaskRefusal.Rejected -> "didn’t start: the agent service didn’t accept it. Ask again in a moment."
  }
}

// The chat card's names for the app kinds, with the figurine reminder's "is ready".
private fun localAppReady(kind: LocalAppKind, zh: Boolean) = when (kind) {
  LocalAppKind.Menu -> if (zh) "菜单 App 已就绪" else "Menu App is ready"
  LocalAppKind.Figurine -> if (zh) "3D 手办 已就绪" else "3D Figurine is ready"
}

private fun errorText(code: String) = when (code) {
  "THREAD_BUSY", "THREAD_QUEUED", "BUSY" -> "Taku is still finishing the last request. Try again in a moment."
  "TASK_FAILED", "TURN_FAILED" -> "Taku couldn’t finish that."
  "GATEWAY_UNAVAILABLE" -> "Taku isn’t available right now."
  "NETWORK_UNAVAILABLE" -> "No network connection, so Taku stopped. Your request is kept."
  "VOICE_DISABLED" -> "Voice input is turned off in Taku AI settings."
  "VOICE_PERMISSION_REQUIRED" -> "Allow microphone access in Taku Audio to use voice input."
  "VOICE_BUSY" -> "The microphone is in use. Try again in a moment."
  "VOICE_NETWORK_FAILED" -> "Voice recognition lost its connection. Please try again."
  "VOICE_TIMEOUT" -> "Voice recognition took too long. Please try again."
  "VOICE_AUTH_FAILED" -> "Check your voice service credentials in Taku Audio settings."
  "VOICE_PROVIDER_UNAVAILABLE" -> "The voice service is temporarily unavailable. Please try again."
  AssistantSession.VOICE_FAL_KEY_MISSING -> "Voice input needs a fal API key, and none is set up yet. Tap here to add your key."
  "VOICE_UNAVAILABLE" -> "Voice input isn’t available right now."
  else -> "Taku couldn’t send that. Try again."
}
