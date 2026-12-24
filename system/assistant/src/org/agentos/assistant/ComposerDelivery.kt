package org.agentos.assistant

import android.content.Context
import java.io.File
import java.io.IOException
import org.agentos.lab.ComposerInput
import org.json.JSONObject

internal object ComposerDelivery {
    @JvmStatic
    fun createThread(): JSONObject = TaskRequests.control("thread/start", JSONObject())

    @JvmStatic
    fun move(context: Context, input: JSONObject): JSONObject {
        val target = input.getString("targetThreadId")
        val loaded = TaskRequests.control("thread/read", JSONObject().put("threadId", target))
        if (loaded.optBoolean("threadUnavailable") || !loaded.optBoolean("loaded") || target != loaded.optString("threadId"))
            throw IOException("THREAD_UNAVAILABLE")
        val native = NativeClient.state(target)
        if (!native.optBoolean("ready")) throw IOException("THREAD_UNAVAILABLE")
        val prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
        if (!loaded.optBoolean("freshEmpty") || native.optString("activeTurnId").isNotEmpty() || TaskPointers.shown(prefs, target).isNotEmpty())
            throw IOException("DRAFT_TARGET_OCCUPIED")
        return ComposerState.move(prefs, input.getString("revision"), target, input.getString("threadId"))
    }

    /**
     * Closes a failed task's card for good (TAKU-587); the task's own record stays readable with
     * readTaskDetail. Only the failure the conversation currently shows can be closed, and only
     * that task's card ([TaskPointers]): a task published meanwhile stays shown.
     */
    @JvmStatic
    fun dismissTask(context: Context, input: JSONObject): JSONObject {
        val thread = input.getString("threadId")
        val taskId = input.getString("taskId")
        val prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
        TaskPointers.dismiss(prefs, thread, taskId) {
            val status = try { SourceAdapters.readObject(File(TaskRuntime.TASKS, "$taskId/state.json")).optString("state") }
                catch (_: Exception) { "" }
            status == "failed" || status == "needs_user"
        }
        return JSONObject().put("threadId", thread).put("taskId", taskId).put("dismissed", true)
    }

    @JvmStatic
    fun restoreTask(context: Context, input: JSONObject): JSONObject {
        val thread = input.getString("threadId")
        val directory = File(TaskRuntime.TASKS, input.getString("taskId"))
        val request = try { SourceAdapters.readObject(File(directory, "request.json")) }
            catch (_: Exception) { throw IOException("TASK_FAILURE_CHANGED") }
        if (request.optString("conversationId") != thread || thread.isEmpty()) throw IOException("TASK_FAILURE_CHANGED")
        if (request.has("diningRideKey")) throw IOException("WORKFLOW_MANAGED_TASK")
        val state = try { SourceAdapters.readObject(File(directory, "state.json")) }
            catch (_: Exception) { throw IOException("TASK_FAILURE_CHANGED") }
        val status = state.optString("state")
        if (status != "failed" && status != "needs_user") throw IOException("TASK_FAILURE_CHANGED")
        val draftThread = if (input.optBoolean("afresh")) "" else thread
        return ComposerState.restoreTask(context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE), draftThread, input.getString("expectedRevision"), request)
    }

    /**
     * Adds a plugin to the draft after God Mode, the Plugin Market's own source, confirms it is
     * installed and enabled. `show` reads the same records `list` does, with their registered tools.
     */
    @JvmStatic
    fun addPlugin(context: Context, input: JSONObject): JSONObject {
        val id = input.getString("pluginId")
        val record = PluginManagerBridge.execute(JSONObject().put("operation", "show").put("argument", id))
        return ComposerState.addPlugin(context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE),
            input.getString("threadId"), input.getString("expectedRevision"), ComposerPlugins.resolve(record, id))
    }

    @JvmStatic
    fun setQuote(context: Context, input: JSONObject): JSONObject =
        ComposerState.setQuote(context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE),
            input.getString("threadId"), input.getString("expectedRevision"), ComposerQuote.resolve(input.opt("quote")))

    /**
     * @param userWords the request came from the signed Agent UI (AgentGatewayProvider), so its text is the user's own
     * words. The mark is a system-built submission option (callers cannot set it), carried to the steer and the chat
     * task, where Taku Memory's recorder honours it. Open-access callers (agents, ADB, apps with taku.root) pass false.
     */
    @JvmStatic
    @JvmOverloads
    fun call(context: Context, method: String, input: JSONObject, userWords: Boolean = false): JSONObject {
        val prefs = context.getSharedPreferences("agent-settings", Context.MODE_PRIVATE)
        val runtime = MatterRuntime.get(context)
        val id = input.getString("requestId")
        val thread = input.getString("threadId")
        if (method == AgentGatewayProtocol.COMPOSER_SUBMIT) {
            val existing = ComposerState.submission(prefs, id)
            val pollSendIntent = input.optString("pollSendIntentId")
            if (existing == null && pollSendIntent.isNotEmpty()) DiningPollSend.checkSubmission(context, pollSendIntent, thread)
            val (request, created) = try {
                // The screenshot is chosen and written before the reservation, outside the composer
                // lock; the reservation only moves it into place. The draft text read here belongs to
                // the request's revision whenever the reservation accepts that revision.
                val screenshot = if (existing != null || pollSendIntent.isNotEmpty()) StagedScreenshot.NONE
                    else AssistantInvocationCapture.stage(context, id, prefs.getBoolean("includeScreenshot", false),
                        input.optString("invocationId").ifEmpty { null }, ComposerPreferences.draftText(prefs, thread))
                screenshot.use {
                    val reserve = { options: ComposerOptions.SubmissionOptions? ->
                        ComposerState.reserveSubmission(prefs, input) { target, output ->
                            checkNotNull(options).apply(prefs, target, output)
                            if (userWords) output.put("userWords", true)
                            screenshot.commit(output)
                        }
                    }
                    // A replay needs no options; a new request is reserved with options prepared
                    // again if the model connection changes meanwhile (apply runs before any effect).
                    if (existing != null) reserve(null) else ComposerOptions.withSubmission(context, reserve)
                }
            } catch (failure: Exception) {
                synchronized(ComposerPreferences::class.java) {
                    if (ComposerState.submission(prefs, id) == null) AssistantInvocationCapture.discard(context, id)
                }
                throw failure
            }
            if (!created) return receipt(runtime, request)
            if (userWords) SongAttachment.remember(context, thread, id, request.getJSONObject("options").optJSONArray("attachments"))
            val services = runtime.services
            val receipt = when (request.getString("action")) {
                "continue" -> runtime.panels.continueComposer(request)
                "steer" -> steer(context, services, request)
                else -> services.submit(request)
            }
            finish(context, prefs, request, receipt)
            return receipt
        }
        val request = ComposerState.submission(prefs, id)
        if (request == null) {
            if (method == AgentGatewayProtocol.COMPOSER_RECEIPT && input.has("action")) return runtime.panels.composerReceipt(input)
            if (method == AgentGatewayProtocol.COMPOSER_RECEIPT) return JSONObject().put("threadId", thread).put("requestId", id).put("state", "missing")
            throw IOException("REQUEST_UNAVAILABLE")
        }
        if (request.getString("threadId") != thread) throw IOException("REQUEST_ID_REUSED")
        val receipt = receipt(runtime, request)
        if (method == AgentGatewayProtocol.COMPOSER_SETTLE) finish(context, prefs, request, receipt)
        if (method == AgentGatewayProtocol.COMPOSER_RELEASE) {
            if (receipt.optString("state") in setOf("queued", "accepted", "notSent")) finish(context, prefs, request, receipt)
            else ComposerState.releaseSubmission(prefs, thread, id)
            return ComposerState.read(prefs, thread)
        }
        return receipt
    }

    /**
     * The request's durable receipt, with `taskFailure` once its task failed before any turn started. The
     * conversation stops showing that failure when its card is closed ([dismissTask]), but the request may
     * settle later, even in another process of the app; the task's own record still tells how it ended.
     */
    private fun receipt(runtime: MatterRuntime, request: JSONObject): JSONObject {
        val receipt = runtime.panels.composerReceipt(request)
        val taskId = receipt.optString("taskId")
        if (taskId.isNotEmpty() && receipt.optString("state") in setOf("queued", "accepted"))
            failureBeforeTurn(File(TaskRuntime.TASKS, taskId))?.let { receipt.put("taskFailure", it) }
        return receipt
    }

    /** Only a coded failure is Taku's own message; any other text stays in the task's record. */
    private fun failureBeforeTurn(task: File): JSONObject? = try {
        val state = SourceAdapters.readObject(File(task, "state.json"))
        val turn = File(task, "runtime-info.json")
        val started = turn.isFile && SourceAdapters.readObject(turn).optBoolean("turnStarted")
        if (state.optString("state") != "failed" || started || !state.has("messageCode")) null
        else JSONObject().put("messageCode", state.getString("messageCode")).put("message", state.getString("message"))
    } catch (_: Exception) { null }

    private fun finish(context: Context, prefs: android.content.SharedPreferences, request: JSONObject, receipt: JSONObject) {
        val state = receipt.optString("state")
        if (state == "queued" || state == "accepted") ComposerState.finishSubmission(prefs, request, true)
        else if (state == "notSent") ComposerState.finishSubmission(prefs, request, false)
        AssistantInvocationCapture.settle(context, request, receipt)
        try { ComposerAttachments.sweep(context) } catch (_: Exception) { }
    }

    private fun steer(context: Context, services: PanelNativeServices, request: JSONObject): JSONObject {
        val thread = request.getString("threadId")
        val turn = request.getString("expectedTurnId")
        val text = request.getString("text")
        fun turnParams(): JSONObject {
            val options = request.getJSONObject("options")
            val input = ComposerInput.text(text)
            ComposerInput.appendQuote(input, options.optJSONObject("quote"))
            ComposerInput.appendPlugins(input, options.optJSONArray("plugins"))
            val attachmentsRoot = SongAttachment.root(context)
            return ComposerInput.turnParams(attachmentsRoot, thread, text, input, options.getJSONArray("attachments"))
                .put("expectedTurnId", turn)
        }
        lateinit var params: JSONObject
        return services.submissions.steer(request.getString("requestId"), thread, turn, text, {
            if (turn != NativeClient.state(thread).optString("activeTurnId")) throw IOException("TURN_CHANGED")
            params = turnParams()
            services.appendScreenshot(request, params.getJSONArray("input"))
        }, {
            // Only the Agent UI's own submissions carry the mark (see call); an open-access steer is not the user's words.
            val options = request.getJSONObject("options")
            if (options.optBoolean("userWords")) {
                val attachments = options.getJSONArray("attachments")
                val songFiles = org.json.JSONArray()
                for (i in 0 until attachments.length()) {
                    songFiles.put(ComposerState.attachmentId(attachments.getJSONObject(i)))
                }
                NativeClient.rpcSyncUserWords("turn/steer", params, attachments, request.getString("requestId"), songFiles)
            } else NativeClient.rpcSync("turn/steer", params)
        }, object : AgentGatewaySubmissions.Fallback {
            override fun check() {
                turnParams()
                services.checkScreenshot(request)
                repeat(20) { attempt ->
                    try { services.checkSubmit(thread); return }
                    catch (busy: IOException) {
                        if (attempt == 19 || busy.message !in setOf("THREAD_BUSY", "THREAD_QUEUED")) throw busy
                        Thread.sleep(250)
                    }
                }
            }
            override fun publish(before: TaskRequests.BeforePublish): String = services.publish(request, before)
            override fun published(taskId: String): Boolean = taskId.matches(Regex("[0-9]{1,20}")) && File(File(TaskRuntime.TASKS, taskId), "ready").isFile
        })
    }
}
