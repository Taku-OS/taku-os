package org.agentos.agent.home.assistant

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import android.os.ParcelFileDescriptor
import org.agentos.live.TakuLiveHost
import org.agentos.live.log.SessionLogFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.agentos.agent.home.TakuCallerAccess
import org.agentos.agent.home.snapshot
import java.io.FileNotFoundException
import java.io.IOException

/**
 * Agent access to the home AI entry and Dynamic Island:
 * `content call --uri content://org.agentos.agent.home-assistant --method assistant/get`.
 * Every method acts on the same [AssistantSession] the GUI renders.
 */
class HomeAssistantProvider : ContentProvider() {
  override fun onCreate() = true

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    val out = Bundle()
    val callerUid = Binder.getCallingUid()
    val appCtx = context
    // The scope is chosen and checked before any parsing for execution or clearing identity.
    val parsed = try { if (arg.isNullOrBlank()) JSONObject() else JSONObject(arg) } catch (_: Exception) { null }
    val scope = HomeAssistantAccess.requiredScope(method, parsed)
    // The Home session, drafts and character reference are global, not caller-owned.
    // Fail closed when the provider is not attached; a wake is accepted only from the
    // platform-signed Audio Engine, never via a grant.
    val allowed = appCtx != null && allowsHomeAssistantCall(method,
      systemGesture = { TakuCallerAccess.canDeliverSystemGesture(appCtx, callerUid, Binder.getCallingPid(), callingPackage) },
      permitted = { TakuCallerAccess.isTrusted(appCtx, callerUid) },
      audioEngine = {
        LiveWake.callerAllowed(callingPackage, appCtx.packageManager.getPackagesForUid(callerUid)) {
          appCtx.packageManager.checkSignatures("android", LiveWake.ENGINE_PACKAGE) == android.content.pm.PackageManager.SIGNATURE_MATCH
        }
      },
    )
    if (!allowed) {
      out.putString("result", JSONObject().put("ok", false).put("code", "PERMISSION_DENIED").put("message", "Assistant access denied by App Permission Center").toString())
      return out
    }
    // Only trusted callers or an authenticated system gesture reach the shared session.
    val showContent = scope == HomeAssistantAccess.ROOT || TakuCallerAccess.isTrusted(appCtx, callerUid)
    val identity = Binder.clearCallingIdentity()
    try {
      val ctx = context ?: throw AssistantException("UNAVAILABLE", "provider not attached")
      val p = parsed ?: JSONObject(arg.orEmpty())
      val onUiThread = Looper.myLooper() == Looper.getMainLooper()
      val writesDraft = method == "assistant/draft" || method == "assistant/release"
      // live-text waits for Taku Audio to accept the text, so the caller never sees a false success.
      val awaitsEngine = method == "assistant/live-text"
      val characterRequest = method == "assistant/character-request"
      val result = if (method == LiveWake.METHOD) {
        // Checked on the Binder thread; the call starts on the main thread, which owns the session.
        // A queue timeout means it never started, so the engine may drop its capture.
        val request = LiveWake.parse(parsed, extras?.isEmpty != false)
        val started = try {
          org.agentos.agent.home.MainThread.mutate { AssistantSession.get(ctx).wakeLiveTalk(request) }
        } catch (_: org.agentos.agent.home.feed.FeedException) {
          throw AssistantException("TIMEOUT", "home did not respond")
        }
        JSONObject().put("sessionId", started.sessionId).put("lockScreenMode", started.lockScreenMode)
      } else if (writesDraft || awaitsEngine || characterRequest || (method == "assistant/get" && !onUiThread)) {
        if (onUiThread) throw AssistantException("BUSY", "This command must be called off the UI thread")
        runBlocking {
          withContext(Dispatchers.Main.immediate) {
            val session = AssistantSession.get(ctx)
            if (characterRequest) {
              val label = p.characterRequestLabel(extras)
              when (val outcome = session.requestCharacterTryOn(label)) {
                is CharacterTryOn.RequestResult.Confirming -> JSONObject()
                  .put("requestId", outcome.requestId)
                  .put("phase", "confirming")
                  .put("sourcePackage", outcome.sourcePackage)
                  .put("label", outcome.label ?: JSONObject.NULL)
                  .put("message", "Confirmation card is shown on screen. Wait for the user to tap Try on.")
                is CharacterTryOn.RequestResult.Unavailable -> throw AssistantException(outcome.code, outcome.message)
              }
            } else {
              when (method) {
                "assistant/draft" -> session.commitDraft(p.requiredString("text"))
                "assistant/release" -> session.releaseSubmission()
                "assistant/live-text" -> session.sendLiveText(p.requiredString("sessionId"), p.requiredString("text"))
                else -> try { session.readDraftProjection() } catch (_: GatewayException) { }
              }
              session.toJson()
            }
          }
        }
      } else onMain {
        if (method.startsWith("assistant/taku-live-")) return@onMain SystemTakuLive.call(ctx, method, p)
        if (method.startsWith("assistant/chat-voice-") || method.startsWith("assistant/reply-")) {
          val chat = ChatVoiceSession.get(ctx)
          when (method) {
            "assistant/chat-voice-get" -> Unit
            "assistant/chat-voice-start" -> chat.start(p.threadId())
            "assistant/chat-voice-finish" -> chat.finish(p.operationId())
            "assistant/chat-voice-cancel" -> chat.cancel(p.operationId())
            "assistant/reply-speak" -> chat.speak(p.threadId(), p.requiredString("replyId"), p.requiredString("text"))
            "assistant/reply-stop" -> chat.stopSpeech(p.threadId(), p.requiredString("replyId"))
            else -> throw AssistantException("UNKNOWN_METHOD", "unknown method $method")
          }
          return@onMain JSONObject()
            .put("dictation", chat.dictation.value?.let { JSONObject(it.snapshot()) } ?: JSONObject.NULL)
            .put("speech", chat.speech.value?.let { JSONObject(it.snapshot()) } ?: JSONObject.NULL)
        }
        val session = AssistantSession.get(ctx)
        // The full chat hands a running turn to the island when the user leaves it, and takes it
        // back when it shows the conversation again (BUG-0027).
        when (method) {
          "assistant/handoff" -> return@onMain session.handoff(p.threadId(), p.optionalString("turnId"), p.optionalString("taskId"),
            IslandHandoff.knownTurns(p.optJSONArray("knownTurnIds")?.let { list -> List(list.length()) { list.opt(it) } }))
          "assistant/reclaim" -> return@onMain JSONObject().put("reclaimed", session.reclaim(p.threadId()))
        }
        when (method) {
          "assistant/get" -> {}
          "options/select" -> session.selectOption(p.requiredString("replyId"), p.requiredString("itemId"))
          "options/dismiss" -> session.dismissOptions(p.requiredString("replyId"))
          "options/open" -> session.showOptions(p.requiredString("replyId"))
          "options/share/open" -> session.openOptionShare(p.requiredString("replyId"))
          "options/share/cancel" -> session.cancelOptionShare(p.requiredString("replyId"))
          "options/share/set-poll" -> session.setOptionPoll(p.requiredString("replyId"), p.requiredString("question"))
          "options/share/pick-group" -> session.pickOptionPollRecipient(p.requiredString("replyId"))
          "options/share/send-poll" -> session.prepareOptionPoll(p.requiredString("replyId"))
          "options/share/continue-poll" -> session.retryPollSend(false)
          "options/share/check-poll" -> session.retryPollSend(true)
          "system/open" -> ctx.startActivity(SystemAssistantEntry.home(ctx).putExtra(SystemAssistantEntry.EXTRA_OPEN, true))
          "system/capture" -> SystemAssistantService.requestCapture(p.getString("token"), p.optBoolean("manual", false))
          "assistant/hint" -> session.setHint(p.getBoolean("expanded"))
          "gesture/event" -> session.gestureEvent(p)
          "gesture/activate" -> session.activateHold(p.getString("id"))
          "assistant/voice-continue" -> { session.requireVoiceAvailable(); session.keepTalking() }
          "assistant/live-start" -> session.startLiveTalk(p.optionalString("threadId").orEmpty())
          "assistant/live-stop" -> session.stopLiveTalk(p.optionalString("threadId"), p.optionalString("sessionId"))
          "assistant/live-toggle-mic" -> session.toggleLiveMic(p.optionalString("threadId"))
          "assistant/live-set-video" -> session.setLiveVideo(p.requiredString("sessionId"), p.requiredString("source"))
          "assistant/live-get" -> Unit
          "assistant/live-set-mic" -> session.setLiveMic(p.requiredString("sessionId"), p.opt("muted") as? Boolean
            ?: throw AssistantException("INVALID_ARGUMENT", "muted must be a boolean"))
          "assistant/open" -> {
            val mode = when (p.optString("mode", "text")) {
              "text" -> EntryMode.Text
              "voice" -> EntryMode.Voice
              else -> throw AssistantException("INVALID_ARGUMENT", "mode must be text or voice")
            }
            // Voice opens held, as a press does: it records until assistant/voice-finish (the
            // release, which sends) or assistant/voice-cancel. A pause never sends.
            session.open(mode)
          }
          "assistant/close-input" -> session.closeEntry()
          "assistant/choose-prompt" -> session.choosePrompt(p.optString("text"))
          "assistant/app-build" -> session.setAppBuild(p.getString("threadId"), p.getString("turnId"), p.getBoolean("active"))
          "assistant/ask" -> session.send(p.optString("text"))
          "assistant/retry" -> {
            if (session.state.value.pollPreparation && !org.agentos.agent.home.TakuCallerAccess.isAllowed(ctx, callerUid, "taku.root")) {
              throw AssistantException("PERMISSION_DENIED", "Poll send access denied by App Permission Center")
            }
            session.retry()
          }
          "assistant/reply" -> session.reply(p.optString("suggestionId"))
          "assistant/stop" -> session.stop()
          "assistant/expand" -> session.expand(p.optBoolean("full", false))
          "assistant/collapse" -> session.collapseIsland()
          "assistant/dismiss" -> session.dismiss()
          "assistant/reset" -> session.reset()
          "assistant/open-conversation" -> session.openConversation()
          // The full chat's collapse button (2-1 → 1-1). home=false when the caller shows Home itself.
          "assistant/resume" -> {
            session.resume(p.optString("threadId"))
            if (p.optBoolean("home", true)) ctx.startActivity(Intent().setClassName(ctx.packageName, HOME_ACTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
          }
          "assistant/voice-start" -> {
            session.requireVoiceAvailable()
            // Outside text entry: a press with no finger to lift; assistant/voice-finish releases and sends.
            if (session.state.value.entry != EntryMode.Text) session.open(EntryMode.Voice)
            else session.startDictation()
          }
          "assistant/voice-finish" -> if (session.voice.state.value.target == VoiceTarget.Dictation) session.stopDictation() else session.finishVoice()
          "assistant/voice-cancel" -> session.cancelVoice()
          "assistant/voice-to-text" -> session.voiceToText()
          "assistant/character-confirm" -> throw AssistantException(
            "USER_CONFIRMATION_REQUIRED", "Tap Try on on the character confirmation card",
          )
          "assistant/character-cancel" -> session.cancelCharacter(p.characterRequestId(extras))
          else -> throw AssistantException("UNKNOWN_METHOD", "unknown method $method")
        }
        session.toJson()
      }
      val visible = if (showContent) result else HomeAssistantAccess.uiState(result)
      out.putString("result", JSONObject().put("ok", true).put("result", visible).toString())
    } catch (e: AssistantException) {
      out.putString("result", JSONObject().put("ok", false).put("code", e.code).put("message", e.message).toString())
    } catch (e: GatewayException) {
      out.putString("result", JSONObject().put("ok", false).put("code", e.code).put("message", e.message).toString())
    } catch (e: Exception) {
      // Android JSON errors may include the raw input. Pairing arguments can carry credentials.
      val detail = if (method == "assistant/taku-live-handoff") "Invalid handoff request" else e.message ?: e.javaClass.simpleName
      out.putString("result", JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT").put("message", detail).toString())
    } finally {
      Binder.restoreCallingIdentity(identity)
    }
    return out
  }

  private fun JSONObject.requiredString(key: String): String = opt(key) as? String
    ?: throw AssistantException("INVALID_ARGUMENT", "$key must be a string")

  private fun JSONObject.optionalString(key: String): String? = if (has(key)) requiredString(key) else null

  private fun JSONObject.threadId(): String = requiredString("threadId")

  private fun JSONObject.characterRequestLabel(extras: Bundle?): String? {
    if (extras?.isEmpty == false || length() > 1) {
      throw AssistantException("INVALID_ARGUMENT", "character-request accepts only an optional label field")
    }
    if (length() == 0) return null
    val raw = opt("label")
    if (raw == JSONObject.NULL) return null
    if (raw !is String || raw.length > 60) {
      throw AssistantException("INVALID_ARGUMENT", "label must be a string of at most 60 characters")
    }
    return CharacterTryOnPolicy.sanitizeLabel(raw)
  }

  private fun JSONObject.characterRequestId(extras: Bundle?): String {
    val id = opt("requestId") as? String
    if (length() != 1 || extras?.isEmpty == false || id == null || !CHARACTER_REQUEST_ID.matches(id))
      throw AssistantException("INVALID_ARGUMENT", "Expected a single 32-character lowercase hexadecimal requestId")
    return id
  }

  private fun JSONObject.operationId(): Long = when (val value = opt("operationId")) {
    is Long -> value
    is Int -> value.toLong()
    else -> throw AssistantException("INVALID_ARGUMENT", "operationId must be an integer")
  }

  /** Session and voice state are main-thread owned, as in the GUI. */
  private fun <T> onMain(block: () -> T) =
    org.agentos.agent.home.MainThread.call(onTimeout = { AssistantException("TIMEOUT", "home did not respond") }, block = block)

  /**
   * Taku Live's session logs, which hold what the user said: `content read --uri content://…/taku-live-logs` lists their
   * names, the newest first. `…/taku-live-logs/latest` and `…/taku-live-logs/<name>` are the files.
   */
  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    val ctx = context ?: throw FileNotFoundException("UNAVAILABLE")
    if (!TakuCallerAccess.isAllowed(ctx, Binder.getCallingUid(), HomeAssistantAccess.ROOT))
      throw FileNotFoundException("PERMISSION_DENIED: denied by App Permission Center")
    val path = uri.pathSegments
    if (mode != "r" || path.firstOrNull() != SessionLogFiles.DIRECTORY || path.size > 2) throw FileNotFoundException("INVALID_ARGUMENT")
    val logs = TakuLiveHost.logs(ctx)
    val name = path.getOrNull(1)
    val file = if (name == null) null else logs.file(if (name == "latest") logs.names().firstOrNull().orEmpty() else name)
      ?: throw FileNotFoundException("NOT_FOUND: no such log")
    // Through a pipe: the caller may not open this app's files, not even handed to it.
    return openPipeHelper(uri, "application/x-ndjson", null, file) { out, _, _, _, source ->
      try {
        ParcelFileDescriptor.AutoCloseOutputStream(out).use { stream ->
          if (source == null) stream.write(logs.names().joinToString("") { "$it\n" }.toByteArray()) else source.inputStream().use { it.copyTo(stream) }
        }
      } catch (_: IOException) { /* The reader has left. */ }
    }
  }

  override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
  override fun getType(uri: Uri): String? = null
  override fun insert(uri: Uri, values: ContentValues?): Uri? = null
  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
  override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

  private companion object {
    const val HOME_ACTIVITY = "org.agentos.agent.home.HomeActivity"
    val CHARACTER_REQUEST_ID = Regex("[0-9a-f]{32}")
  }
}

internal fun allowsHomeAssistantCall(method: String, systemGesture: () -> Boolean, permitted: () -> Boolean,
  audioEngine: () -> Boolean = { false }): Boolean =
  if (method == LiveWake.METHOD) audioEngine() else method == "gesture/event" && systemGesture() || permitted()
