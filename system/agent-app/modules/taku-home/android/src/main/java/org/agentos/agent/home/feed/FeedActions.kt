package org.agentos.agent.home.feed

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent as AndroidIntent
import android.content.pm.PackageManager
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.agentos.agent.home.MainThread
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.AssistantSession
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.home.assistant.HomeComposer
import org.json.JSONObject
import java.util.UUID

object FeedActions {
  private const val CONVERSATION = "org.agentos.agent.MainActivity"

  suspend fun dispatch(context: Context, cardId: String, actionId: String, values: JSONObject, origin: FeedOrigin, replaying: Boolean = false): JSONObject {
    val repo = FeedRepository.get(context)
    val captured = FeedSelectionValues.capture(values)
    if (!replaying && org.agentos.agent.home.cards.LiveCards.get(context).enqueue(cardId, actionId, values, origin)) {
      return JSONObject().put("effect", "queued").put("cardId", cardId).put("actionId", actionId)
    }
    val accepted = repo.acceptAction(FeedActionRequest.Declared(cardId, actionId, captured), origin)
    val card = accepted.card
    val action = accepted.action
    val selected = captured.json()
    val intent = action.intent
    val result = when (intent) {
      is Intent.AskTaku -> askTaku(context, draft(intent.prompt, card, selected))
      is Intent.OpenApp -> openApp(context, intent)
      is Intent.OpenUrl -> start(context, AndroidIntent(AndroidIntent.ACTION_VIEW, Uri.parse(intent.url)), "open-url")
      is Intent.ShareText -> shareText(context, intent)
      Intent.ConfirmDiningShare -> if (origin == FeedOrigin.GUI) JSONObject().put("effect", Intent.ConfirmDiningShare.ID)
        else requestDiningShareConfirmation(context, card, accepted.cursor)
      is Intent.Local -> JSONObject().put("effect", "local").put("stateRevision", accepted.stateRevision)
      is Intent.Task -> org.agentos.agent.home.cards.CardTasks.get(context).start(card, action, intent, selected)
      Intent.Dismiss -> repo.remove(cardId, origin).put("effect", "dismiss")
      Intent.None -> JSONObject().put("effect", "none").put("note", "This card has no connected integration; nothing was executed.")
    }
    repo.recordDispatch(accepted, origin)?.let { result.put("dispatchCursor", it.toString()) }
    result.put("eventCursor", accepted.cursor.toString())
    return result.put("cardId", cardId).put("actionId", actionId)
  }

  /** Long-press "Ask Taku": opens the conversation with the card as context. */
  suspend fun askAbout(context: Context, cardId: String, origin: FeedOrigin): JSONObject {
    val accepted = FeedRepository.get(context).acceptAction(FeedActionRequest.AskAbout(cardId), origin)
    val result = askTaku(context, (accepted.action.intent as Intent.AskTaku).prompt)
    return result.put("cardId", cardId).put("eventCursor", accepted.cursor.toString())
  }

  private fun draft(prompt: String, card: FeedCard, values: JSONObject): String {
    if (values.length() == 0) return prompt
    val chosen = values.keys().asSequence().joinToString(", ") { key -> "${key.substringAfterLast('/')}=${values.opt(key)}" }
    return "$prompt\n\n(${card.app} card selections: $chosen)"
  }

  /**
   * Puts [draft] into Taku's conversation, below whatever the person has not sent there yet, and opens it. Nothing is
   * sent, and a reply that is on its way is not touched. Without such a conversation this one becomes it.
   */
  private suspend fun askTaku(context: Context, draft: String): JSONObject {
    if (draft.length > AssistantSession.MAX_TEXT) throw FeedException("INVALID_TEXT", "The Taku draft exceeds ${AssistantSession.MAX_TEXT} characters")
    val threadId = try {
      withContext(Dispatchers.IO) {
        val gateway = AgentGateway(context.contentResolver)
        val target = HomeComposer.mainThread(gateway)?.ifEmpty { null }
          ?: HomeComposer.createThread(gateway).also { runCatching { HomeComposer.claimMainThread(gateway, it) } }
        val composer = HomeComposer(context, gateway, Dispatchers.IO)
        suspend fun add() {
          val now = composer.read(target)
          val both = if (now.text.isBlank()) draft else now.text + "\n\n" + draft
          when {
            now.text == draft || now.text.endsWith("\n\n" + draft) -> Unit
            // No room for both: the older one is kept among the saved drafts.
            both.length > AssistantSession.MAX_TEXT -> composer.handoff(target, UUID.randomUUID().toString(), draft)
            else -> composer.write(now, both)
          }
        }
        try { add() } catch (changed: GatewayException) {
          if (changed.code != "DRAFT_REVISION_CONFLICT") throw changed
          add()
        }
        target
      }
    } catch (failure: GatewayException) {
      throw FeedException(failure.code, failure.message ?: "Taku could not save the draft")
    }
    val intent = AndroidIntent().setComponent(ComponentName(context.packageName, CONVERSATION))
      .addFlags(AndroidIntent.FLAG_ACTIVITY_NEW_TASK or AndroidIntent.FLAG_ACTIVITY_SINGLE_TOP)
      .putExtra("threadId", threadId)
    return start(context, intent, "ask-taku").put("draft", draft).put("threadId", threadId)
  }

  internal fun web(context: Context, capability: String, args: JSONObject): JSONObject = when (capability) {
    "open-app","open-url" -> start(context,navigation(context,capability,args),capability)
    "assistant" -> kotlinx.coroutines.runBlocking { askTaku(context,args.getString("prompt")) }
    else -> throw FeedException("CONFIRMATION_REQUIRED","需在系统中确认，卡片未执行此操作")
  }

  private fun launch(context: Context, name: String): AndroidIntent =
    context.packageManager.getLaunchIntentForPackage(name)
      ?: throw FeedException("APP_NOT_INSTALLED","应用未安装或无法打开")

  internal fun navigation(context: Context, capability: String, args: JSONObject): AndroidIntent {
    if (capability == "open-app") return launch(context,args.optString("package"))
    val url = runCatching { java.net.URI(args.getString("url")) }.getOrNull()
    if (url == null || url.scheme != "https" || url.host.isNullOrBlank() || url.userInfo != null ||
        url.fragment != null || url.port > 65535 || url.port == 0)
      throw FeedException("INVALID_URL","需要有效的 HTTPS 地址，不能包含身份信息或片段")
    val intent = AndroidIntent(AndroidIntent.ACTION_VIEW,Uri.parse(url.toASCIIString())).addCategory(AndroidIntent.CATEGORY_BROWSABLE)
    if (intent.resolveActivity(context.packageManager) == null) throw FeedException("UNAVAILABLE","没有应用可以打开此网址")
    return intent
  }

  private fun openApp(context: Context, target: Intent.OpenApp): JSONObject {
    val intent = if (target.uri != null) AndroidIntent(AndroidIntent.ACTION_VIEW, Uri.parse(target.uri)).setPackage(target.packageName)
    else launch(context,target.packageName)
    return start(context, intent, "open-app").put("package", target.packageName)
  }

  internal fun confirmWebShare(context: Context,id: String,revision: String,name: String,event: String): JSONObject {
    val prompt = AndroidIntent(context,DiningShareConfirmationActivity::class.java)
      .putExtra(DiningShareConfirmationActivity.CARD_ID,id).putExtra("revision",revision)
      .putExtra("webAction",name).putExtra("eventId",event)
    return start(context,prompt,"request-confirmation").put("requiresUserConfirmation",true)
  }

  /** The person chooses where [text] goes, and sends it there. */
  internal fun shareSheet(context: Context, text: String): JSONObject = start(context,
    AndroidIntent.createChooser(AndroidIntent(AndroidIntent.ACTION_SEND).setType("text/plain").putExtra(AndroidIntent.EXTRA_TEXT,text),null),"share-sheet")

  internal fun shareText(context: Context, target: Intent.ShareText): JSONObject {
    val manager = context.packageManager
    try {
      manager.getApplicationInfo(target.packageName, 0)
    } catch (_: PackageManager.NameNotFoundException) {
      throw FeedException("APP_NOT_INSTALLED", "${target.packageName} is not installed")
    }
    val intent = AndroidIntent(AndroidIntent.ACTION_SEND)
      .setType("text/plain")
      .setPackage(target.packageName)
      .putExtra(AndroidIntent.EXTRA_TEXT, target.text)
    if (manager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) == null) {
      throw FeedException("NO_ACTIVITY", "${target.packageName} cannot handle text sharing")
    }
    val result = try {
      start(context, intent, "share-text")
    } catch (_: SecurityException) {
      throw FeedException("PERMISSION_DENIED", "${target.packageName} does not allow text sharing")
    }
    return result.put("package", target.packageName).put("mimeType", "text/plain")
      .put("requiresUserConfirmation", true)
  }

  private fun requestDiningShareConfirmation(context: Context, card: FeedCard, requested: FeedCursor): JSONObject {
    val target = card.actions["share"]?.intent as? Intent.ShareText
      ?: throw FeedException("CARD_CHANGED", "The reservation card has changed")
    val prompt = AndroidIntent(context, DiningShareConfirmationActivity::class.java)
      .putExtra(DiningShareConfirmationActivity.CARD_ID, card.id)
      .putExtra(DiningShareConfirmationActivity.SHARE_TEXT, target.text)
      .putExtra(DiningShareConfirmationActivity.REQUESTED_CURSOR, requested.toString())
    return start(context, prompt, Intent.ConfirmDiningShare.ID).put("requiresUserConfirmation", true)
  }

  private fun start(context: Context, intent: AndroidIntent, effect: String): JSONObject {
    try {
      MainThread.call(onTimeout = { FeedException("TIMEOUT", "main thread busy") }) {
        context.startActivity(intent.addFlags(AndroidIntent.FLAG_ACTIVITY_NEW_TASK))
      }
    } catch (e: ActivityNotFoundException) {
      throw FeedException("NO_ACTIVITY", "nothing can handle $effect: ${e.message}")
    }
    return JSONObject().put("effect", effect)
  }
}
