package org.agentos.agent.home.cards

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.home.feed.CardAction
import org.agentos.agent.home.feed.FeedCard
import org.agentos.agent.home.feed.FeedException
import org.agentos.agent.home.feed.FeedOrigin
import org.agentos.agent.home.feed.FeedRepository
import org.agentos.agent.home.feed.Intent
import org.json.JSONObject
import java.util.UUID

/**
 * A card hands work to the assistant and shows how it is going. The card is the front: it holds the choices and says
 * what is wanted. The assistant is the back: it does the work in other apps, in the background, as one task of a
 * conversation kept for that card. In between is the state object the action names ([Intent.Task.into]):
 *
 * - `status`: `running` from the slide on, then `done`, `failed`, or `needs_user` when only the user can go on
 *   (a payment to confirm). The assistant may set it itself; what it leaves at `running` is settled here when its
 *   task ends.
 * - `message`: a short line for the user, from the assistant while it works and its answer at the end.
 *
 * The assistant writes there with `feed/input`, the same call any Agent has. Nothing is shown as done that has not
 * happened: a task that cannot be followed ends as `failed` with the reason.
 */
internal class CardTasks(
  private val repo: FeedRepository,
  private val call: (String, JSONObject) -> JSONObject,
  private val threads: Threads,
  private val scope: CoroutineScope,
  private val pollMs: Long = POLL_MS,
  private val limitMs: Long = LIMIT_MS,
) {
  /** The conversation of each card, kept across restarts. */
  interface Threads {
    operator fun get(card: String): String?
    operator fun set(card: String, thread: String)
  }

  /** Blocking: sends the task before it returns, so a press that could not be handed over says so. */
  fun start(card: FeedCard, action: CardAction, intent: Intent.Task, values: JSONObject): JSONObject {
    val into = intent.into
    val state = repo.cardState(card.id).optJSONObject("state") ?: JSONObject()
    if (at(state, "$into/status") == "running") throw FeedException("BUSY", "this is already being done")
    val message = words(card, action, intent, values, state)
    if (message.length > MAX_MESSAGE) throw FeedException("INVALID_CARD", "the task of ${action.id} is too long to hand over")
    report(card.id, into, "running", "")
    val thread: String
    val task = try {
      thread = thread(card)
      val receipt = call("sendMessage", JSONObject().put("threadId", thread).put("requestId", UUID.randomUUID().toString()).put("text", message))
      (receipt.opt("taskId") as? String)?.takeIf(String::isNotBlank) ?: throw GatewayException("TASK_NOT_STARTED", "the assistant did not start the task")
    } catch (refused: GatewayException) {
      report(card.id, into, "failed", "The assistant did not take it (${refused.code}).")
      throw FeedException("TASK_NOT_STARTED", refused.message ?: refused.code)
    }
    scope.launch { follow(card.id, into, thread, task) }
    return JSONObject().put("effect", "task").put("taskId", task).put("into", into)
  }

  private suspend fun follow(card: String, into: String, thread: String, task: String) {
    var waited = 0L
    while (true) {
      delay(pollMs)
      waited += pollMs
      val detail = try { call("readTaskDetail", JSONObject().put("taskId", task)) } catch (failure: GatewayException) {
        if (failure.code == "TASK_NOT_FOUND") return settle(card, into, "failed", "The assistant's task is gone.") else null
      }
      when (detail?.optString("state")) {
        "completed" -> return settle(card, into, "done", answer(thread, task))
        "needs_user" -> return settle(card, into, "needs_user", detail.optString("message").take(MAX_SHOWN))
        "failed", "cancelled" -> return settle(card, into, "failed", detail.optString("message").take(MAX_SHOWN).ifEmpty { "The assistant stopped." })
      }
      if (waited >= limitMs) return settle(card, into, "failed", "The assistant took longer than ${limitMs / 60_000} minutes.")
    }
  }

  /** The assistant's own word stands: only what it left at `running` is settled, and its message is kept. */
  private fun settle(card: String, into: String, status: String, message: String) {
    val state = runCatching { repo.cardState(card).optJSONObject("state") }.getOrNull() ?: return
    if (at(state, "$into/status") != "running") return
    report(card, into, status, (at(state, "$into/message") as? String)?.takeIf { it.isNotBlank() && status == "done" && message.isBlank() } ?: message)
  }

  private fun answer(thread: String, task: String): String = try {
    call("manageAssistant", JSONObject().put("operation", "taskFiles/read").put("threadId", thread).put("taskId", task).put("path", "result.txt"))
      .optString("text").trim().take(MAX_SHOWN)
  } catch (_: GatewayException) { "" }

  private fun report(card: String, into: String, status: String, message: String) {
    try {
      repo.cardInput(card, "$into/message", message, FeedOrigin.GUI)
      repo.cardInput(card, "$into/status", status, FeedOrigin.GUI)
    } catch (gone: FeedException) { Log.w(TAG, "card $card: ${gone.code} while reporting $status") }
  }

  private fun thread(card: FeedCard): String {
    threads[card.id]?.let { saved ->
      val rows = runCatching { call("listThreads", JSONObject()).optJSONArray("data") }.getOrNull()
      if (rows == null || (0 until rows.length()).any { rows.optJSONObject(it)?.optString("id") == saved }) return saved
    }
    val created = call("createThread", JSONObject()).optJSONObject("thread")?.optString("id")?.takeIf(String::isNotEmpty)
      ?: throw GatewayException("THREAD_UNAVAILABLE", "the assistant's conversation could not be created")
    threads[card.id] = created
    runCatching { call("manageAssistant", JSONObject().put("operation", "thread/name/set").put("threadId", created).put("name", card.pin.label.ifBlank { "Card" })) }
    return created
  }

  companion object {
    private const val TAG = "TakuCardTasks"
    private const val POLL_MS = 2_000L
    private const val LIMIT_MS = 15 * 60_000L
    private const val MAX_MESSAGE = 16_000
    private const val MAX_SHOWN = 200
    private const val PROVIDER = "content://org.agentos.agent.home-feed"

    private fun at(state: JSONObject, path: String): Any? =
      path.split('/').filter(String::isNotEmpty).fold(state as Any?) { node, key -> (node as? JSONObject)?.opt(key) }

    /** What the assistant is asked. The user's words come first: the chat list previews the start of the message. */
    fun words(card: FeedCard, action: CardAction, intent: Intent.Task, values: JSONObject, state: JSONObject): String = buildString {
      append(intent.prompt).append("\n\n")
      append("I confirmed this by sliding \"").append(action.label).append("\" on my home card \"").append(card.pin.label).append("\" (id ").append(card.id).append("). ")
      append("I am using the phone: work in the background and do not take over the main display. ")
      append("Stop before paying or confirming anything that cannot be undone: never pay, never enter a password, never confirm a purchase yourself. ")
      append("If what you find differs from the card (price, availability, options), stop and tell me instead of going on.\n\n")
      if (values.length() > 0) append("My choices on the card: ").append(values).append("\n")
      append("The card's state: ").append(state).append("\n\n")
      append("Tell me how it is going on the card itself, with one short line in my language each time something changes:\n")
      append("content call --uri ").append(PROVIDER).append(" --method feed/input --arg '{\"id\":\"").append(card.id).append("\",\"path\":\"")
        .append(intent.into).append("/message\",\"value\":\"…\"}'\n")
      append("When only I can go on (the payment is waiting for me), write the same way \"needs_user\" to ").append(intent.into).append("/status after the message. ")
      append("When it is all done write \"done\", and when it cannot be done write \"failed\", each after a message that says what happened. ")
      append("Your last message here is shown on the card as well: keep it to one short sentence.")
    }

    @Volatile private var instance: CardTasks? = null

    fun get(context: Context): CardTasks = instance ?: synchronized(this) {
      instance ?: run {
        val app = context.applicationContext
        val store = app.getSharedPreferences("live-cards", Context.MODE_PRIVATE)
        CardTasks(
          FeedRepository.get(app),
          { action, params -> AgentGateway(app.contentResolver).call(action, params) },
          object : Threads {
            override fun get(card: String) = store.getString("task-thread:$card", null)
            override fun set(card: String, thread: String) { store.edit().putString("task-thread:$card", thread).apply() }
          },
          CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ).also { instance = it }
      }
    }
  }
}
