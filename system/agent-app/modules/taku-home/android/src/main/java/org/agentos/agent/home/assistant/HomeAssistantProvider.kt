package org.agentos.agent.home.assistant

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.agentos.agent.home.DeviceSetup
import org.agentos.agent.home.TakuCallerAccess
import org.agentos.agent.home.snapshot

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
      if (HomeAssistantAccess.requiresReadyPhone(method, parsed)) requireReadyPhone(ctx)
      val p = parsed ?: JSONObject(arg)
      val onUiThread = Looper.myLooper() == Looper.getMainLooper()
      if (method == "assistant/outfit-mcp") {
        if (extras?.isEmpty == false || onUiThread || !showContent)
          throw AssistantException("INVALID_ARGUMENT", "Expected a local MCP request")
        val response = OutfitTool.handle(p) { target ->
          android.util.Log.i("TakuOutfit", "native tool received")
          runBlocking(Dispatchers.Main.immediate) {
            when (val outcome = AssistantSession.get(ctx).requestOutfitTool(target)) {
              is CharacterTryOn.RequestResult.Confirming -> "confirming"
              is CharacterTryOn.RequestResult.Unavailable -> outcome.code
            }
          }
        }
        // An MCP notification has no response. Never return a session projection here.
        if (response != null) out.putString("mcp", response.toString())
        return out
      }
      val writesDraft = method == "assistant/draft" || method == "assistant/release"
      // live-text waits for Taku Audio to accept the text, so the caller never sees a false success.
      val awaitsLive = method == "assistant/live-text" || method == "assistant/live-open"
      val outfitRequest = method == "assistant/outfit-request"
      val tryOnRequest = outfitRequest || method == "assistant/character-request"
      val result = if (method == LiveWake.METHOD) {
        // Checked on the Binder thread; the call starts on the main thread, which owns the session.
        // A queue timeout means it never started, so the engine may drop its capture.
        val request = LiveWake.parse(parsed, extras?.isEmpty != false)
        val started = try {
          org.agentos.agent.home.MainThread.mutate {
            requireReadyPhone(ctx)
            AssistantSession.get(ctx).wakeLiveTalk(request)
          }
        } catch (_: org.agentos.agent.home.feed.FeedException) {
          throw AssistantException("TIMEOUT", "home did not respond")
        }
        JSONObject().put("sessionId", started.sessionId).put("lockScreenMode", started.lockScreenMode)
      } else if (writesDraft || awaitsLive || tryOnRequest || (method == "assistant/get" && !onUiThread)) {
        if (onUiThread) throw AssistantException("BUSY", "This command must be called off the UI thread")
        runBlocking {
          withContext(Dispatchers.Main.immediate) {
            val session = AssistantSession.get(ctx)
            if (tryOnRequest) {
              val invocationId = if (outfitRequest) {
                val id = p.requiredString("invocationId")
                if (extras?.isEmpty == false || p.keys().asSequence().any { it != "invocationId" && it != "target" } || id.isBlank())
                  throw AssistantException("INVALID_ARGUMENT", "outfit-request accepts only invocationId and optional target")
                id
              } else null
              val label = if (outfitRequest) null else p.characterRequestLabel(extras)
              val target = if (outfitRequest && p.has("target")) {
                val name = p.requiredString("target")
                OutfitTarget.entries.firstOrNull { it.name.lowercase() == name }
                  ?: throw AssistantException("INVALID_ARGUMENT", "Unknown outfit target")
              } else OutfitTarget.Top
              when (val outcome = session.requestTryOn(label, invocationId, target)) {
                is CharacterTryOn.RequestResult.Confirming -> JSONObject()
                  .put("requestId", outcome.requestId)
                  .put("phase", "confirming")
                  .put("sourcePackage", outcome.sourcePackage)
                  .put("label", outcome.label ?: JSONObject.NULL)
                  .put("message", "Wait for the user to review the selection and tap Try on.")
                is CharacterTryOn.RequestResult.Unavailable -> throw AssistantException(outcome.code, outcome.message)
              }
            } else {
              when (method) {
                "assistant/draft" -> session.commitDraft(p.requiredString("text"))
                "assistant/release" -> session.releaseSubmission()
                "assistant/live-open" -> session.openLiveConversation(p.requiredString("sessionId"))
                "assistant/live-text" -> session.sendLiveText(p.requiredString("sessionId"), p.requiredString("text"))
                else -> try { session.readDraftProjection() } catch (_: GatewayException) { }
              }
              session.toJson()
            }
          }
        }
      } else onMain {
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
          "assistant/voice-continue" -> session.keepTalking()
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
            // Outside text entry: a press with no finger to lift; assistant/voice-finish releases and sends.
            if (session.state.value.entry != EntryMode.Text) session.open(EntryMode.Voice)
            else session.startDictation()
          }
          "assistant/voice-finish" -> if (session.voice.state.value.target == VoiceTarget.Dictation) session.stopDictation() else session.finishVoice()
          "assistant/voice-cancel" -> session.cancelVoice()
          "assistant/voice-to-text" -> session.voiceToText()
          "assistant/outfit-select" -> {
            if (p.length() != 5 || extras?.isEmpty == false)
              throw AssistantException("INVALID_ARGUMENT", "Expected requestId, left, top, right and bottom")
            fun pixel(key: String) = p.opt(key) as? Int ?: throw AssistantException("INVALID_ARGUMENT", "Expected integer pixels")
            session.selectOutfit(p.requiredString("requestId"), android.graphics.Rect(
              pixel("left"), pixel("top"), pixel("right"), pixel("bottom")))
          }
          "assistant/outfit-confirm", "assistant/character-confirm" -> throw AssistantException(
            "USER_CONFIRMATION_REQUIRED", "Tap Try on on the confirmation card",
          )
          "assistant/outfit-cancel", "assistant/character-cancel" -> {
            val requestId = p.characterRequestId(extras)
            if (session.state.value.characterTryOn?.outfit != (method == "assistant/outfit-cancel"))
              throw AssistantException("STALE_REQUEST", "There is no matching preview")
            session.cancelCharacter(requestId)
          }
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
      out.putString("result", JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT").put("message", e.message ?: e.javaClass.simpleName).toString())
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

  private fun requireReadyPhone(ctx: Context) {
    if (!DeviceSetup.isReady(ctx)) throw AssistantException("PHONE_NOT_READY", "Complete phone setup and unlock the user first")
  }

  /** Session and voice state are main-thread owned, as in the GUI. */
  private fun <T> onMain(block: () -> T) =
    org.agentos.agent.home.MainThread.call(onTimeout = { AssistantException("TIMEOUT", "home did not respond") }, block = block)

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
