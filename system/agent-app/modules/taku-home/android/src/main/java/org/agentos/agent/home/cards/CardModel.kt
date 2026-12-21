package org.agentos.agent.home.cards

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.agentos.agent.home.assistant.AgentGateway
import org.agentos.agent.home.assistant.GatewayException
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/** Something that writes a card: it is told what a card may contain and what is wanted, and answers with the card as text. */
internal fun interface CardModel {
  /** Throws [IOException] with a reason a person can be told. Cancellation ends the request. */
  suspend fun write(instructions: String, prompt: String): String
}

/**
 * The fast model for drafts, through OpenRouter with the user's own key: `openai/gpt-oss-120b` on the hosts that were
 * quickest for it. A whole card takes about a second (measured 2026-12-21, see CONTRACT.md).
 */
internal class OpenRouterCardModel(
  private val key: String,
  private val client: OkHttpClient = CLIENT,
  private val url: String = URL,
) : CardModel {
  override suspend fun write(instructions: String, prompt: String): String {
    val body = JSONObject().put("model", MODEL).put("temperature", 0.2).put("max_tokens", 6_000)
      .put("reasoning", JSONObject().put("effort", "low"))
      .put("provider", JSONObject().put("order", JSONArray(HOSTS)))
      .put("messages", JSONArray()
        .put(JSONObject().put("role", "system").put("content", instructions))
        .put(JSONObject().put("role", "user").put("content", prompt)))
    val call = client.newCall(Request.Builder().url(url).header("Authorization", "Bearer $key").post(body.toString().toRequestBody(JSON)).build())
    val response = call.await()
    return withContext(Dispatchers.IO) {
      response.use {
        val text = it.body?.string().orEmpty()
        if (!it.isSuccessful) throw IOException(refusal(it.code, text))
        val answer = runCatching { JSONObject(text) }.getOrNull() ?: throw IOException("the draft model answered something unreadable")
        answer.optJSONObject("error")?.let { error -> throw IOException("the draft model failed: " + error.optString("message").take(120)) }
        answer.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty()
      }
    }
  }

  internal companion object {
    const val URL = "https://openrouter.ai/api/v1/chat/completions"
    const val MODEL = "openai/gpt-oss-120b"
    private val HOSTS = listOf("Cerebras", "Groq")
    private val JSON = "application/json".toMediaType()
    private val CLIENT by lazy {
      OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
    }

    fun refusal(code: Int, body: String): String {
      val message = runCatching { JSONObject(body).optJSONObject("error")?.optString("message") }.getOrNull().orEmpty().take(120)
      return when (code) {
        401, 403 -> "the draft model's key was refused"
        402 -> "the draft model's account has no credit left"
        429 -> "the draft model is rate limited"
        else -> "the draft model answered HTTP $code $message".trim()
      }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { waiting ->
      waiting.invokeOnCancellation { cancel() }
      enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          if (waiting.isActive) waiting.resumeWith(Result.failure(IOException("the draft model could not be reached")))
        }

        override fun onResponse(call: Call, response: Response) {
          if (waiting.isActive) waiting.resume(response) else response.close()
        }
      })
    }
  }
}

/**
 * The phone's own text model: the one bound to interface generation in Taku AI (`generateUi` in
 * system/assistant/agent-gateway.md). It writes one interface at a time and a request cannot be withdrawn, so a
 * request that replaces another waits for it.
 */
internal class SystemCardModel(private val call: (String, JSONObject) -> JSONObject) : CardModel {
  constructor(context: Context) : this({ action, params -> AgentGateway(context.applicationContext.contentResolver).call(action, params) })

  override suspend fun write(instructions: String, prompt: String): String = turn.withLock {
    var waited = 0L
    while (true) {
      try {
        return@withLock withContext(Dispatchers.IO) {
          call("generateUi", JSONObject().put("requestId", UUID.randomUUID().toString()).put("instructions", instructions)
            .put("prompt", prompt).put("catalogVersion", "taku-feed-1"))
        }.optString("text")
      } catch (refused: GatewayException) {
        if (!busy(refused) || waited >= BUSY_LIMIT_MS) throw IOException(reason(refused))
        delay(BUSY_RETRY_MS)
        waited += BUSY_RETRY_MS
      }
    }
    @Suppress("UNREACHABLE_CODE")
    ""
  }

  internal companion object {
    const val BUSY_RETRY_MS = 300L
    const val BUSY_LIMIT_MS = 6_000L
    private val turn = Mutex()

    private fun busy(refused: GatewayException) = refused.code.equals("rate_limited", ignoreCase = true) || refused.message.orEmpty().contains("in progress")

    fun reason(refused: GatewayException): String {
      val said = refused.message.orEmpty()
      return when {
        busy(refused) -> "the phone's model is busy writing something else"
        said.contains("Bind a Magpie routing group") ->
          "no model is chosen for writing interfaces. The user picks one in Taku AI settings, after signing in to a Taku account or adding a model service"
        refused.code == "GATEWAY_UNAVAILABLE" -> "the phone's model service is not answering"
        else -> "the phone's model did not write it (${refused.code}: ${said.take(100)})"
      }
    }
  }
}

/**
 * The main assistant as the one who finalises: the corrected card is the answer of one task in a conversation kept
 * for this. It reads what a card may contain from `feed/describe` itself, since a message has room for the draft and
 * the check but not for the catalog.
 */
internal class AssistantCardModel(
  private val call: (String, JSONObject) -> JSONObject,
  private val conversation: SavedConversation,
) : CardModel {
  interface SavedConversation {
    var id: String?
  }

  constructor(context: Context) : this(
    { action, params -> AgentGateway(context.applicationContext.contentResolver).call(action, params) },
    object : SavedConversation {
      private val store = context.applicationContext.getSharedPreferences("live-cards", Context.MODE_PRIVATE)
      override var id: String?
        get() = store.getString("conversation", null)
        set(value) { store.edit().putString("conversation", value).apply() }
    },
  )

  /** [instructions] are not sent: the assistant reads them from the Feed provider. */
  override suspend fun write(instructions: String, prompt: String): String = turn.withLock {
    val message = (NOTE + "\n\n" + prompt).also { if (it.length > MAX_MESSAGE) throw IOException("the card is too long to hand to the assistant") }
    withContext(Dispatchers.IO) {
      val thread = thread()
      val request = JSONObject().put("threadId", thread).put("requestId", UUID.randomUUID().toString()).put("text", message)
      val receipt = try { call("sendMessage", request) } catch (refused: GatewayException) {
        throw IOException("the assistant did not take it (${refused.code})")
      }
      val task = (receipt.opt("taskId") as? String)?.takeIf(String::isNotBlank) ?: throw IOException("the assistant did not start the task")
      val deadline = System.currentTimeMillis() + LIMIT_MS
      while (true) {
        delay(POLL_MS)
        val detail = try { call("readTaskDetail", JSONObject().put("taskId", task)) } catch (failure: GatewayException) {
          if (failure.code == "TASK_NOT_FOUND") throw IOException("the assistant's task is gone") else null
        }
        when (detail?.optString("state")) {
          "completed" -> return@withContext try {
            call("manageAssistant", JSONObject().put("operation", "taskFiles/read").put("threadId", thread).put("taskId", task).put("path", "result.txt")).optString("text")
          } catch (failure: GatewayException) { throw IOException("the assistant's answer could not be read (${failure.code})") }
          "failed", "cancelled", "needs_user" -> throw IOException("the assistant stopped: " + detail.optString("message").take(120).ifEmpty { detail.optString("state") })
        }
        if (System.currentTimeMillis() > deadline) throw IOException("the assistant took longer than ${LIMIT_MS / 1000} seconds")
      }
      @Suppress("UNREACHABLE_CODE")
      ""
    }
  }

  private fun thread(): String {
    conversation.id?.let { saved ->
      val rows = runCatching { call("listThreads", JSONObject()).optJSONArray("data") }.getOrNull()
      if (rows == null || (0 until rows.length()).any { rows.optJSONObject(it)?.optString("id") == saved }) return saved
    }
    val created = try { call("createThread", JSONObject()).optJSONObject("thread")?.optString("id")?.takeIf(String::isNotEmpty) }
      catch (_: GatewayException) { null } ?: throw IOException("the assistant's conversation could not be created")
    conversation.id = created
    runCatching { call("manageAssistant", JSONObject().put("operation", "thread/name/set").put("threadId", created).put("name", TITLE)) }
    return created
  }

  internal companion object {
    const val MAX_MESSAGE = 16_000
    const val TITLE = "Panels"
    private const val POLL_MS = 1_000L
    private const val LIMIT_MS = 150_000L
    private val turn = Mutex()

    const val NOTE = "A draft of one of my home-screen cards needs to be finalised. This is not a conversation: answer with the corrected card " +
      "as one JSON object ({summary, ui:{catalog,spec,state}, actions}) and nothing else, no prose and no code fence. " +
      "What a card may contain is in the `finalizeInstructions` of `content call --uri content://org.agentos.agent.home-feed --method feed/describe`; " +
      "read that first. Do not change anything on the phone, do not open apps and do not ask me questions."
  }
}
