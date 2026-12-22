package org.agentos.agent.home.cards

import android.content.Context
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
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

  suspend fun writeJson(instructions: String, prompt: String, stats: JSONObject): String = write(instructions,prompt)

  /** It answers in free text piece by piece, so a layout can be shown while it is written. Others answer whole, as JSON. */
  val streams: Boolean get() = false

  /** Its instructions offer the design library's components. */
  val components: Boolean get() = false

  /** How long an answer may take before it counts as stalled and is asked for again. Null waits for the job's deadline. */
  val patienceMs: Long? get() = null

  /** The whole answer, after telling [piece] every part of it as it arrives. */
  suspend fun stream(instructions: String, prompt: String, stats: JSONObject, piece: (String) -> Unit): String =
    writeJson(instructions,prompt,stats).also(piece)

  suspend fun logic(instructions: String, prompt: String, line: suspend (String) -> Unit) {
    write(instructions, prompt).lineSequence().filter(String::isNotBlank).forEach { line(it) }
  }
}

/**
 * The fast model for drafts, through OpenRouter with the user's own key: `openai/gpt-oss-120b` on the hosts that were
 * quickest for it. A whole card takes about a second (measured 2026-12-21, see CONTRACT.md).
 */
internal class OpenRouterCardModel(
  private val key: String,
  private val client: OkHttpClient = CLIENT,
  private val url: String = URL,
  private val route: AuthorRoute? = null,
  private val model: String = route?.model ?: MODEL,
  private val schema: JSONObject? = null,
) : CardModel {
  override suspend fun write(instructions: String, prompt: String) = request(instructions, prompt, null)

  override suspend fun logic(instructions: String, prompt: String, line: suspend (String) -> Unit) {
    val pending = StringBuilder()
    request(instructions, prompt, { piece ->
      pending.append(piece)
      while ('\n' in pending) {
        val end = pending.indexOf("\n")
        val chunk = pending.substring(0, end).trim()
        pending.delete(0, end + 1)
        if (chunk.isNotEmpty()) line(chunk)
      }
    })
    if (pending.isNotBlank()) line(pending.toString())
  }

  override val streams get() = route?.reply == "html"
  override val components get() = route?.components == true
  override val patienceMs get() = route?.patienceMs

  override suspend fun stream(instructions: String, prompt: String, stats: JSONObject, piece: (String) -> Unit) =
    request(instructions,prompt,{ piece(it) },stats)

  override suspend fun writeJson(instructions: String, prompt: String, stats: JSONObject) =
    request(instructions,prompt,null,stats)

  private suspend fun request(instructions: String, prompt: String, piece: (suspend (String) -> Unit)?, stats: JSONObject? = null): String {
    val body = JSONObject().put("stream", piece != null).put("model", model).put("temperature", 0.2).put("max_tokens", 6_000)
      .apply { if (stats != null && piece == null) put("response_format", if (schema == null) JSONObject().put("type","json_object")
        else JSONObject().put("type","json_schema").put("json_schema",JSONObject()
          .put("name","Document").put("strict",true).put("schema",schema))) }
      .put("reasoning", JSONObject().put("effort", route?.effort ?: "low"))
      .apply {
        val provider = JSONObject()
        if (route != null) {
          route.provider?.let { provider.put("only",JSONArray().put(it)) }
          if (schema != null) provider.put("require_parameters",true)
        } else if (model == MODEL) provider.put("order",JSONArray(HOSTS))
        if (provider.length() > 0) put("provider",provider)
      }
      .put("messages", JSONArray()
        .put(JSONObject().put("role", "system").put("content", instructions))
        .put(JSONObject().put("role", "user").put("content", prompt)))
    val call = client.newCall(Request.Builder().url(url).header("Authorization", "Bearer $key").post(body.toString().toRequestBody(JSON)).build())
    val started = System.nanoTime()
    return withContext(Dispatchers.IO) {
      call.await().use { response ->
        // await() returns on headers. Keep cancellation wired while Okio waits for the next event.
        val finished = java.util.concurrent.atomic.AtomicBoolean()
        val reader = launch(start = CoroutineStart.UNDISPATCHED) {
          try { awaitCancellation() } finally { if (!finished.get()) call.cancel() }
        }
        try {
          if (piece != null && response.isSuccessful) {
            val source = response.body!!.source()
            val whole = StringBuilder()
            while (true) {
              val event = source.readUtf8Line() ?: throw IOException("incomplete stream")
              if (!event.startsWith("data:")) continue
              val payload = event.substringAfter(':').trim()
              if (payload == "[DONE]") break
              val frame = JSONObject(payload)
              frame.optJSONObject("error")?.let { throw refused(stats,it) }
              if (frame.has("error")) throw IOException("stream error")
              if (stats != null) account(stats,frame)
              val text = frame.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta")?.opt("content") as? String
              if (text.isNullOrEmpty()) continue
              if (whole.isEmpty()) stats?.put("firstTextMs",(System.nanoTime() - started) / 1_000_000)
              whole.append(text)
              piece(text)
            }
            if (whole.isBlank()) throw IOException("the model did not answer")
            android.util.Log.i("TakuLiveCards", "$model streamed in ${(System.nanoTime() - started) / 1_000_000} ms")
            return@withContext whole.toString()
          }
          val text = response.body?.string().orEmpty()
          if (!response.isSuccessful) {
            stats?.put("httpStatus",response.code)
            throw IOException(refusal(response.code, text))
          }
          val answer = runCatching { JSONObject(text) }.getOrNull() ?: throw IOException("the draft model answered something unreadable")
          answer.optJSONObject("error")?.let { throw refused(stats,it) }
          if (stats != null) account(stats,answer)
          val content = answer.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content").orEmpty()
          if (content.isBlank()) throw IOException("the model did not answer")
          android.util.Log.i("TakuLiveCards", "$model answered in ${(System.nanoTime() - started) / 1_000_000} ms")
          content
        } finally {
          finished.set(true)
          reader.cancel()
        }
      }
    }
  }

  /** A failure told inside a reply that began well. Its code is the HTTP status it would have had. */
  private fun refused(stats: JSONObject?, error: JSONObject): IOException {
    stats?.put("httpStatus",error.opt("code"))
    return IOException("the draft model failed: " + error.optString("message").take(120))
  }

  /** Which model answered, and what it used. A stream says the usage in its last event. */
  private fun account(stats: JSONObject, answer: JSONObject) {
    stats.put("model",model).put("provider",answer.opt("provider")).put("generationId",answer.opt("id"))
    val usage = answer.optJSONObject("usage") ?: return
    stats.put("completionTokens",usage.opt("completion_tokens"))
      .put("reasoningTokens",usage.optJSONObject("completion_tokens_details")?.opt("reasoning_tokens"))
      .put("costUsd",usage.opt("cost"))
  }

  internal companion object {
    const val URL = "https://openrouter.ai/api/v1/chat/completions"
    const val HELIUM = "google/gemini-helium"
    const val MODEL = "openai/gpt-oss-120b"
    private val HOSTS = listOf("Cerebras", "Groq")
    val JSON = "application/json".toMediaType()
    val CLIENT by lazy {
      // All calls share one HTTP/2 connection. When the network goes away it stays open and swallows every later request,
      // because a call given up by its author says nothing about the connection. An unanswered ping closes it.
      OkHttpClient.Builder().pingInterval(2, TimeUnit.SECONDS).connectTimeout(5, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS).build()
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

    suspend fun Call.await(): Response = suspendCancellableCoroutine { waiting ->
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

/** A decision model through OpenRouter's Decisions API, with the same key. */
internal class OpenRouterDecisionModel(private val key: String, private val route: AuthorRoute, private val client: OkHttpClient = OpenRouterCardModel.CLIENT) : DecisionModel {
  override suspend fun decide(state: JSONObject, questions: JSONObject, stats: JSONObject): JSONObject {
    val body = JSONObject().put("model",route.model).put("state",state).put("questions",questions)
    route.provider?.let { body.put("provider",JSONObject().put("only",JSONArray().put(it))) }
    val call = client.newCall(Request.Builder().url("https://openrouter.ai/api/v1/decisions").header("Authorization","Bearer $key").post(body.toString().toRequestBody(OpenRouterCardModel.JSON)).build())
    return with(OpenRouterCardModel) { call.await() }.use { response ->
      val text = withContext(Dispatchers.IO) { response.body?.string().orEmpty() }
      if (!response.isSuccessful) throw IOException(OpenRouterCardModel.refusal(response.code,text))
      val answer = runCatching { JSONObject(text) }.getOrNull() ?: throw IOException("the decision model answered something unreadable")
      stats.put("model",route.model).put("provider",answer.opt("provider")).put("costUsd",answer.optJSONObject("usage")?.opt("cost"))
      answer.optJSONObject("answers") ?: throw IOException("the decision model did not answer")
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
