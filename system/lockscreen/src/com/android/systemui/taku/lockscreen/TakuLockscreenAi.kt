package com.android.systemui.taku.lockscreen

import android.content.Context
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.android.systemui.dagger.SysUISingleton
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * The lock screen's AI shortcuts: the AI actions apps put on their notification buttons
 * ([TakuAgentAction], docs/notification-agent-actions.md), and their runs.
 *
 * - The menu (the Taku button) lists them under the app's exact titles, in list order (newest first),
 *   one per card, at most [MAX_MENU]. Nothing is generated or ranked, and Taku adds no shortcut of its
 *   own. An app's actions appear only while it holds `taku.agent.invoke` in the App Permission Center
 *   (default deny), checked here and again by the assistant.
 * - Running one asks the assistant (`content://org.agentos.assistant.agent-actions`) to run the app's
 *   prompt and data with the notification as data; the card shows the run ([TakuAiRun]). A "reply"
 *   becomes a draft the user can rewrite (Shorter, Warmer, Cooler), edit and send through the app's own
 *   reply action, only on "Send reply"; "show" and "task" become a result the user reads.
 * - Runs live in memory while the lock screen shows; the screen turning off drops them ([clear]).
 *
 * Main thread, except the provider calls, which run on [worker].
 */
@SysUISingleton
class TakuLockscreenAi
@Inject
constructor(
    private val context: Context,
    private val notifications: TakuLockscreenNotifications,
) {
    data class MenuItem(val key: String, val index: Int, val label: CharSequence, val appIcon: Drawable?,
                        val packageName: String)

    private val main = Handler(Looper.getMainLooper())
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "TakuLockscreenAi").apply { isDaemon = true }
    }
    private val granted = ConcurrentHashMap<Int, Pair<Boolean, Long>>()
    private val _runs = MutableStateFlow<Map<String, TakuAiRun>>(emptyMap())

    /** The run of each card that has one, by notification key. */
    val runs: StateFlow<Map<String, TakuAiRun>> = _runs.asStateFlow()

    // region Menu

    /** The menu's shortcuts for the cards on screen now. Calls the App Permission Center: not on main. */
    fun menuItems(): List<MenuItem> = notifications.cards.value.asSequence()
        .mapNotNull { card ->
            val action = card.actions.firstOrNull { it.agent != null } ?: return@mapNotNull null
            if (!mayInvoke(card.sbn.uid)) return@mapNotNull null
            MenuItem(card.key, action.index, action.title, card.appIcon, card.packageName)
        }
        .take(MAX_MENU)
        .toList()

    /** Loads [menuItems] off the main thread and hands them back on it. */
    fun loadMenu(onLoaded: (List<MenuItem>) -> Unit) {
        worker.execute {
            val items = try { menuItems() } catch (error: RuntimeException) { emptyList() }
            main.post { onLoaded(items) }
        }
    }

    /** Default deny: an unavailable or malformed answer is a refusal. Cached briefly per app. */
    private fun mayInvoke(uid: Int): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        granted[uid]?.let { (allowed, at) -> if (now - at < GRANT_TTL_MS) return allowed }
        val allowed = try {
            val request = JSONObject().put("uid", uid).put("scope", SCOPE)
            val reply = context.contentResolver.call(PERMISSIONS, "check", request.toString(), null)
            val verdict = JSONObject(reply?.getString("result") ?: "{}")
            verdict.optBoolean("ok") && verdict.optBoolean("allowed")
        } catch (unavailable: Exception) {
            false
        }
        granted[uid] = allowed to now
        return allowed
    }

    // endregion

    // region Runs

    /**
     * Starts the AI action [index] of card [key] (a menu chip, the card's AI button, or the Agent's
     * `ai run`). The card shows it working, then the draft or result.
     */
    fun run(key: String, index: Int): TakuLockscreenNotifications.Result {
        val card = notifications.cards.value.firstOrNull { it.key == key }
            ?: return TakuLockscreenNotifications.Result.error("NOT_FOUND")
        val action = card.actions.firstOrNull { it.index == index }
        val agent = action?.agent ?: return TakuLockscreenNotifications.Result.error("NOT_AI_ACTION")
        val previous = _runs.value[key]
        previous?.id?.let { cancelRemote(it) }
        val run = TakuAiRun(key, index, action.title.toString(), agent.result, TakuAiRun.State.WORKING,
            generation = (previous?.generation ?: 0) + 1)
        put(run)
        val request = JSONObject()
            .put("uid", card.sbn.uid)
            .put("package", card.packageName)
            .put("notificationKey", key)
            .put("label", action.title.toString())
            .put("prompt", agent.prompt)
            .put("data", agent.data ?: JSONObject.NULL)
            .put("result", agent.result)
            .put("notification", JSONObject()
                .put("app", card.appLabel.toString())
                .put("title", card.title.toString())
                .put("text", card.text?.toString() ?: JSONObject.NULL)
                .put("conversation", card.context?.toString() ?: JSONObject.NULL)
                .put("messages", JSONArray().apply {
                    card.details?.messages?.forEach { message ->
                        put(JSONObject().put("sender", message.sender?.toString() ?: JSONObject.NULL)
                            .put("text", message.text?.toString() ?: JSONObject.NULL))
                    }
                }))
        start(run, "run", request)
        return TakuLockscreenNotifications.Result.OK
    }

    /** Rewrites a ready reply draft in [tone] ("shorter", "warmer", "cooler"); [draft] is the text as edited. */
    fun rewrite(key: String, tone: String, draft: String): TakuLockscreenNotifications.Result {
        val run = _runs.value[key] ?: return TakuLockscreenNotifications.Result.error("NOT_FOUND")
        if (run.mode != TakuAgentAction.RESULT_REPLY || run.state != TakuAiRun.State.READY) {
            return TakuLockscreenNotifications.Result.error("NOT_READY")
        }
        if (tone !in TONES) return TakuLockscreenNotifications.Result.error("INVALID_TONE")
        val next = run.copy(state = TakuAiRun.State.WORKING, text = draft, error = null, generation = run.generation + 1)
        put(next)
        start(next, "rewrite", JSONObject().put("id", run.id).put("tone", tone).put("draft", draft))
        return TakuLockscreenNotifications.Result.OK
    }

    /** "Send reply": the draft (as edited) through the app's own reply action; the run ends. */
    fun send(key: String, text: String?): TakuLockscreenNotifications.Result {
        val run = _runs.value[key] ?: return TakuLockscreenNotifications.Result.error("NOT_FOUND")
        if (run.mode != TakuAgentAction.RESULT_REPLY || run.state != TakuAiRun.State.READY) {
            return TakuLockscreenNotifications.Result.error("NOT_READY")
        }
        val result = notifications.reply(key, run.actionIndex, text ?: run.text.orEmpty())
        if (result.ok) remove(key)
        return result
    }

    /** Cancel, Close, or the card leaving: stops the run and drops its text. */
    fun cancel(key: String): TakuLockscreenNotifications.Result {
        val run = _runs.value[key] ?: return TakuLockscreenNotifications.Result.error("NOT_FOUND")
        run.id?.let(::cancelRemote)
        remove(key)
        return TakuLockscreenNotifications.Result.OK
    }

    /** The lock screen went away or the screen turned off: every run and its text is dropped. */
    fun clear() {
        _runs.value.values.mapNotNull { it.id }.forEach(::cancelRemote)
        _runs.value = emptyMap()
    }

    /** Runs whose card is gone end with it. */
    fun retain(keys: Set<String>) {
        _runs.value.keys.filter { it !in keys }.forEach { cancel(it) }
    }

    private fun start(run: TakuAiRun, method: String, request: JSONObject) {
        worker.execute {
            val reply = call(method, request)
            main.post {
                val current = _runs.value[run.key] ?: return@post
                if (current.generation != run.generation) return@post
                if (reply.optBoolean("ok")) {
                    val id = reply.optString("id")
                    put(current.copy(id = id))
                    poll(run.key, run.generation, id, 0)
                } else {
                    put(current.copy(state = TakuAiRun.State.FAILED, error = reply.optString("error", "AGENT_UNAVAILABLE")))
                }
            }
        }
    }

    private fun poll(key: String, generation: Int, id: String, attempt: Int) {
        worker.schedule({
            val status = call("status", JSONObject().put("id", id))
            main.post {
                val current = _runs.value[key] ?: return@post
                if (current.generation != generation) return@post
                when (status.optString("state")) {
                    "done" -> put(current.copy(state = TakuAiRun.State.READY,
                        text = status.optString("result").trim().take(TakuLockscreenNotifications.MAX_REPLY), error = null))
                    "running" -> if (attempt < MAX_POLLS) poll(key, generation, id, attempt + 1)
                    else put(current.copy(state = TakuAiRun.State.FAILED, error = "TIMEOUT"))
                    else -> put(current.copy(state = TakuAiRun.State.FAILED,
                        error = status.optString("error").ifEmpty { "FAILED" }))
                }
            }
        }, POLL_MS, TimeUnit.MILLISECONDS)
    }

    private fun cancelRemote(id: String) {
        worker.execute { call("cancel", JSONObject().put("id", id)) }
    }

    private fun call(method: String, request: JSONObject): JSONObject = try {
        val reply = context.contentResolver.call(AGENT_ACTIONS, method, request.toString(), null)
        JSONObject(reply?.getString("result") ?: "{\"ok\":false,\"error\":\"AGENT_UNAVAILABLE\"}")
    } catch (error: Exception) {
        Log.w(TAG, "Agent actions unavailable for $method", error)
        JSONObject().put("ok", false).put("error", "AGENT_UNAVAILABLE")
    }

    private fun put(run: TakuAiRun) {
        _runs.value = _runs.value + (run.key to run)
    }

    private fun remove(key: String) {
        _runs.value = _runs.value - key
    }

    // endregion

    /** For `cmd statusbar lockscreen ai`. */
    fun runsJson(): JSONArray = JSONArray().apply {
        _runs.value.values.forEach { run ->
            put(JSONObject().put("key", run.key).put("index", run.actionIndex).put("label", run.label)
                .put("result", run.mode).put("state", run.state.name.lowercase())
                .put("text", run.text ?: JSONObject.NULL).put("error", run.error ?: JSONObject.NULL))
        }
    }

    companion object {
        private const val TAG = "TakuLockscreenAi"
        const val SCOPE = "taku.agent.invoke"
        const val MAX_MENU = 4
        val TONES = setOf("shorter", "warmer", "cooler")
        private const val GRANT_TTL_MS = 30_000L
        private const val POLL_MS = 700L
        /** About two minutes. */
        private const val MAX_POLLS = 170
        val PERMISSIONS: Uri = Uri.parse("content://org.agentos.assistant.permissions")
        val AGENT_ACTIONS: Uri = Uri.parse("content://org.agentos.assistant.agent-actions")
    }
}

/**
 * One AI action running or finished on one card. [generation] tells a newer run (or rewrite) from an
 * older answer arriving late. [text] is the draft or result; [error] a code from the assistant.
 */
data class TakuAiRun(
    val key: String,
    val actionIndex: Int,
    val label: String,
    /** The app's result mode: "reply", "show" or "task". */
    val mode: String,
    val state: State,
    val text: String? = null,
    val error: String? = null,
    val id: String? = null,
    val generation: Int = 0,
) {
    enum class State { WORKING, READY, FAILED }
}
