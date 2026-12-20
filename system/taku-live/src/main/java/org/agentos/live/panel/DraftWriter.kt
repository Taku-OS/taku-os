package org.agentos.live.panel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation

/**
 * The fast model that writes drafts. It gets the words of the request and the draft so far, never the screen or the
 * microphone. Chosen for the time to a whole fragment: see the README for the measurements.
 */
internal class DraftWriter(
    private val key: String,
    private val client: OkHttpClient = CLIENT,
    private val url: String = URL,
) : DraftPanel.Writer {
    override suspend fun write(
        ask: DraftPanel.Ask,
        heard: (String) -> Unit,
    ): String = answer(question(RULES, words(ask), 2_000), heard)

    override suspend fun build(revision: DraftPanel.Revision): String = answer(question(BUILD, built(revision), 6_000)) {}

    private suspend fun answer(
        question: JsonObject,
        heard: (String) -> Unit,
    ): String {
        val call =
            client.newCall(
                Request
                    .Builder()
                    .url(url)
                    .header("Authorization", "Bearer $key")
                    .post(question.toString().toRequestBody(JSON))
                    .build(),
            )
        val response = call.await()
        val home = checkNotNull(currentCoroutineContext()[ContinuationInterceptor])
        return coroutineScope {
            // The read below blocks its thread. Cancelling the call is what ends it.
            val watch = launch { try { awaitCancellation() } finally { call.cancel() } }
            val whole = withContext(Dispatchers.IO) { read(response, home, heard) }
            watch.cancel()
            whole
        }
    }

    private suspend fun read(
        response: Response,
        home: ContinuationInterceptor,
        heard: (String) -> Unit,
    ): String =
            response.use {
                if (!it.isSuccessful) throw IOException(refusal(it.code, it.body?.string().orEmpty()))
                val source = checkNotNull(it.body).source()
                val text = StringBuilder()
                var shown = 0L
                while (true) {
                    val data = (source.readUtf8Line() ?: break).substringAfter("data:", "").trim()
                    if (data.isEmpty()) continue
                    if (data == "[DONE]") break
                    val part = runCatching { Json.parseToJsonElement(data) }.getOrNull() as? JsonObject ?: continue
                    (part["error"] as? JsonObject)?.let { error -> throw IOException("the draft model failed: " + (error["message"] as? JsonPrimitive)?.content.orEmpty().take(120)) }
                    val piece = (((part["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject)?.get("content")
                    text.append((piece as? JsonPrimitive)?.takeIf { p -> p.isString }?.content.orEmpty())
                    // Often enough to look live, seldom enough for the page to keep up.
                    val now = System.nanoTime()
                    if (text.isNotEmpty() && now - shown >= SHOW_NANOS) {
                        shown = now
                        val soFar = text.toString()
                        withContext(home) { heard(soFar) }
                    }
                }
                text.toString()
            }

    internal companion object {
        /** OpenRouter, which passes it on to the two hosts that were fastest for this model. */
        const val URL = "https://openrouter.ai/api/v1/chat/completions"
        const val MODEL = "openai/gpt-oss-120b"
        private val HOSTS = listOf("Cerebras", "Groq")
        private const val SHOW_NANOS = 60_000_000L
        private val JSON = "application/json".toMediaType()
        private val CLIENT by lazy {
            OkHttpClient
                .Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .build()
        }

        const val RULES =
            "You turn a spoken request into one phone panel, written as an HTML fragment. Output HTML only: no prose, no code fence, " +
                "no <html>, <head>, <body>, <style> or <script>.\n" +
                "The fragment is placed inside <body> of a phone-width page that already has this stylesheet:\n" + DraftShell.STYLE + "\n" +
                "Rules: one root <div class=\"card\" id=\"panel\" data-title=\"a name for the panel, a few words\">. " +
                "Give every meaningful element a short unique id. Use the classes above; " +
                "<label class=\"item\"> is a full-width list row with .grow on its main text and the control last, <span class=\"tag\"> a short label " +
                "that does nothing, <input type=\"checkbox\" class=\"switch\"> an on/off setting. " +
                "inline style is allowed for small adjustments using the CSS variables. No images, no links, no external URLs, no event handler attributes.\n" +
                "A button that should do something carries data-reply=\"what to tell the assistant when pressed\". Checklists use " +
                "<label><input type=\"checkbox\"> text</label>. Write visible text in the user's language. Use only facts the user gave: " +
                "do not invent data, and do not work out numbers the user did not give." +
                "\nStart a new card with a separate visible <div class=\"title\" id=\"title\"> heading. Show every supplied group and item label separately. Include only requested controls, with a visible result span or div for each output. Use zero or \u2014 for unknown values, never sample dates or names. Fit 296px of content width. For small print use <small style=\"display:block\"> (.muted only changes color). Do not add buttons for automatic updates." +
                "\nUse only div span p b strong i em u s small br hr h1 h2 h3 h4 ul ol li label input button table thead tbody tr td th. Only attributes: id class style data-reply data-title type checked value placeholder min max step disabled colspan rowspan. Input types: checkbox radio text number range. Every button needs data-reply. On edits copy all unrelated markup verbatim."

        /** For a draft the user has approved. The same model is quick and good enough at it: see the README. */
        const val BUILD =
            "You are given the static HTML draft of a phone panel that the user has approved, and what they asked for. Make it work. " +
                "Output the same fragment followed by exactly one <script> element, and nothing else: no prose, no code fence.\n" +
                "Keep every element, id, class, text and the order exactly as in the draft. You may add ids or data attributes where the script needs them.\n" +
                "The script is plain JavaScript that runs once after the fragment is in the page. It gives the controls their real behaviour: " +
                "a timer counts down every second and can start, pause and reset; checkboxes update counts and progress; buttons do what their " +
                "data-reply says, as far as that can happen inside this panel; totals and shares are computed from the numbers shown or typed. " +
                "Keep the state in variables.\n" +
                "It has no network, no storage and no libraries, and it must not use alert, prompt or confirm. It must not throw when an element " +
                "is missing. Do not change anything the user did not ask to work." +
                "\nCopy the approved HTML verbatim first. Bind to its actual elements. Update only the requested output, on every input, checkbox change or click, without a second action. Treat captions as text, not restrictions on repeated use. Preserve fractional amounts to two decimals. For sequences, advance before displaying the next item. For timed durations allow only one running interval, pause without losing time and reset stopped. For clock deadlines show the local time remaining immediately and recalculate each second."

        fun built(revision: DraftPanel.Revision): String =
            (if (revision.requests.isEmpty()) "" else "What the user asked for, oldest first:\n" + revision.requests.joinToString("\n") { "- $it" } + "\n\n") +
                "The approved draft:\n" + revision.html

        fun question(
            rules: String,
            words: String,
            most: Int,
        ): JsonObject =
            buildJsonObject {
                put("model", MODEL)
                put("stream", true)
                put("temperature", 0.2)
                put("max_tokens", most)
                putJsonObject("reasoning") { put("effort", "low") }
                putJsonObject("provider") { putJsonArray("order") { HOSTS.forEach { add(it) } } }
                putJsonArray("messages") {
                    addJsonObject {
                        put("role", "system")
                        put("content", rules)
                    }
                    addJsonObject {
                        put("role", "user")
                        put("content", words)
                    }
                }
            }

        /** What the model is asked, for a new panel or for a change to [DraftPanel.Ask.current]. */
        fun words(ask: DraftPanel.Ask): String {
            val requests = ask.requests.joinToString("\n") { "- $it" }
            val current = ask.current ?: return if (ask.requests.size == 1) ask.requests.single() else "Make one panel from these requests, in order:\n$requests"
            return buildString {
                append("Current panel:\n").append(current).append("\n\n")
                ask.selected?.let { append("The user pointed at this element, so the change is about it unless they say otherwise:\n").append(it).append("\n\n") }
                append("Change requested:\n").append(requests).append("\n\n")
                append("Output the complete updated fragment. Leave everything that was not asked about exactly as it is.")
            }
        }

        fun refusal(
            code: Int,
            body: String,
        ): String {
            val said = ((runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject)?.get("error") as? JsonObject)?.get("message")
            val message = (said as? JsonPrimitive)?.content.orEmpty().take(120)
            return when (code) {
                401, 403 -> "the draft model's key was refused"
                402 -> "the draft model's account has no credit left"
                429 -> "the draft model is rate limited"
                else -> "the draft model answered HTTP $code $message".trim()
            }
        }

        private suspend fun Call.await(): Response =
            suspendCancellableCoroutine { waiting: CancellableContinuation<Response> ->
                waiting.invokeOnCancellation { cancel() }
                enqueue(
                    object : Callback {
                        override fun onFailure(
                            call: Call,
                            e: IOException,
                        ) {
                            if (waiting.isActive) waiting.resumeWith(Result.failure(IOException("the draft model could not be reached")))
                        }

                        override fun onResponse(
                            call: Call,
                            response: Response,
                        ) {
                            if (waiting.isActive) waiting.resume(response) else response.close()
                        }
                    },
                )
            }
    }
}
