package org.agentos.assistant

import android.util.Log
import org.agentos.genui.GenUiToolchain
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

/**
 * Has the Agent design the body of a Home Feed card that a system service published without one
 * (`ui.brief`). The model is told what the card is for and what its data is called, never what the card
 * says: the project reads that from `host.params` on the phone. It can therefore not change the card's
 * text, and the design stays good for new data. The card's buttons are Home's own, below the body.
 *
 * A request answers how a design stands and never waits for one: a step that [ledger] allows is reserved
 * and handed to [jobs] in one go, and whoever asks again meanwhile finds it taken. It binds nothing: Home
 * does that once it knows which publication the design still belongs to.
 *
 * [ask] is the Broker's UI model, which adds the authoring rules (`GenUiGuide`) for this catalog;
 * [compile] compiles a source and is over by its deadline; [account] names who is signed in. None of them
 * runs under [lock].
 */
internal class GenUiCardComposer(
    private val lock: Any,
    private val ledger: GenUiDesignLedger,
    private val jobs: NativeProviderJobs,
    private val ask: (JSONObject, Deadline) -> JSONObject,
    private val compile: (ownerKey: String, ref: String, projectId: String, designKey: String, source: JSONObject, deadline: Deadline) -> JSONObject,
    private val account: () -> String,
    private val clock: () -> Long,
    private val nanoClock: NativeAnswer.Clock,
) {
    /** The request certainly never reached the model, so it costs nothing. */
    class Unsent(val code: String, cause: Exception? = null) : IOException(code, cause)

    private class Refused(message: String) : Exception(message)

    /** What stays the same of a design while it is made. */
    private class Design(val key: String, val ownerKey: String, val cardId: String, val projectId: String, val prompt: String)

    /** Answers `compiled` with the project, `waiting` with when to ask again, or `exhausted`. */
    fun compose(caller: GenUiCoordinator.Caller, input: JSONObject, digest: (String) -> String): JSONObject {
        val cardId = input.optString("cardId")
        val publication = input.optString("publication")
        val name = input.optString("design")
        val brief = input.optString("brief").trim()
        val data = input.optJSONObject("data")
        if (!CARD_ID.matches(cardId) || publication.isEmpty() || name.isEmpty() || brief.isEmpty() || data == null) throw IOException("INVALID_ARGUMENT")
        val prompt = JSONObject().put("purpose", brief).put("params", data).toString(1)
        if (prompt.length > MAX_PROMPT) throw IOException("INVALID_ARGUMENT")
        val key = "dsn-" + digest("${caller.ownerKey}\n$cardId\n$prompt").take(32)
        val design = Design(key, caller.ownerKey, cardId, "card-" + digest(key).take(24), prompt)
        val request = GenUiDesignLedger.Request(key, name, caller.ownerKey, cardId, publication, account())

        // Reserved and handed over under one lock, so that nobody sees a step that no worker has.
        return synchronized(lock) {
            when (val step = ledger.begin(request, clock())) {
                is GenUiDesignLedger.Step.Ready -> compiled("feed:$cardId", step.entry)
                is GenUiDesignLedger.Step.Wait -> waiting(step.afterMs, step.code)
                is GenUiDesignLedger.Step.Exhausted -> JSONObject().put("outcome", "exhausted").put("code", step.code)
                is GenUiDesignLedger.Step.Ask -> handOver(caller.uid, key, step.attemptId) { deadline ->
                    val next = taking(key, step.attemptId) { design(design, step, deadline) }
                    if (next != null) taking(key, next.attemptId) { build(design, next, deadline) }
                }
                is GenUiDesignLedger.Step.Compile -> handOver(caller.uid, key, step.attemptId) { deadline ->
                    taking(key, step.attemptId) { build(design, step, deadline) }
                }
            }
        }
    }

    private fun waiting(afterMs: Long, code: String) = JSONObject().put("outcome", "waiting").put("retryAfterMs", afterMs).put("code", code)

    /** Under [lock]. All of [work] has [DESIGN_MS] from now on; when no worker is free, it costs nothing. */
    private fun handOver(uid: Int, designKey: String, attemptId: String, work: (Deadline) -> Unit): JSONObject {
        val deadline = Deadline(DESIGN_MS, nanoClock)
        try {
            jobs.call(uid, "genui/cards/compose", JSONObject(), designKey, false) {
                try {
                    work(deadline)
                } catch (failure: Exception) {
                    Log.w(TAG, "a design is given up for now", failure)
                }
                JSONObject()
            }
        } catch (_: IllegalStateException) {
            ledger.withdraw(designKey, attemptId)
        }
        return waiting(GenUiDesignLedger.RUNNING_MS, "BUSY")
    }

    /** Takes a reserved step. However [work] ends, the attempt is over: one left behind would keep the design busy for good. */
    private fun <T> taking(designKey: String, attemptId: String, work: () -> T): T {
        try {
            return work()
        } finally {
            synchronized(lock) { ledger.abandoned(designKey, attemptId, clock()) }
        }
    }

    /** Asks the model. Answers the step that compiles its source, if that can go on right away. */
    private fun design(design: Design, step: GenUiDesignLedger.Step.Ask, deadline: Deadline): GenUiDesignLedger.Step.Compile? {
        val complaint = if (step.complaint.isEmpty()) "" else "\nYour last project was refused: ${step.complaint}\nReturn the whole corrected project."
        val reply = try {
            ask(JSONObject().put("op", "ui").put("instructions", INSTRUCTIONS + complaint).put("prompt", design.prompt).put("catalogVersion", CATALOG), deadline.atMost(MODEL_MS))
        } catch (failure: Exception) {
            val code = (failure as? Unsent)?.code ?: "MODEL_UNAVAILABLE"
            synchronized(lock) { ledger.askFailed(design.key, step.attemptId, code, failure !is Unsent, clock()) }
            return null
        }
        val signedIn = account()
        return try {
            val source = source(reply.optString("text"))
            synchronized(lock) { ledger.answered(design.key, step.attemptId, signedIn, source, clock(), mayCompile = deadline.remainingMs() > 0) }
        } catch (refused: Refused) {
            synchronized(lock) { ledger.designRefused(design.key, step.attemptId, "INVALID_MODEL_OUTPUT", refused.message.orEmpty()) }
            null
        }
    }

    private fun build(design: Design, step: GenUiDesignLedger.Step.Compile, deadline: Deadline) {
        val build = try {
            compile(design.ownerKey, "feed:${design.cardId}", design.projectId, design.key, step.source, deadline.atMost(COMPILE_MS))
        } catch (failure: Exception) {
            synchronized(lock) { ledger.compileDelayed(design.key, step.attemptId, "INTERNAL_ERROR", clock()) }
            throw failure
        }
        val signedIn = account()
        val diagnostics = build.optJSONObject("diagnostics")
        val code = diagnostics?.optString("code").orEmpty().ifEmpty { "CANCELLED" }
        synchronized(lock) {
            when {
                build.optString("state") == "compiled" -> ledger.compiled(design.key, step.attemptId, signedIn, build)
                GenUiToolchain.mayPass(code) -> ledger.compileDelayed(design.key, step.attemptId, code, clock())
                else -> ledger.designRefused(design.key, step.attemptId, code, "$code: ${diagnostics?.optString("message")}".take(MAX_COMPLAINT))
            }
        }
    }

    private fun compiled(ref: String, entry: JSONObject) = JSONObject().put("outcome", "compiled").put("accountGeneration", entry.getLong("accountGeneration"))
        .put("publication", entry.getString("publication"))
        .put(
            "project",
            JSONObject().put("presentationRef", ref).put("projectId", entry.getString("projectId")).put("projectRevision", entry.getLong("projectRevision"))
                .put("artifactKey", entry.getString("artifactKey")).put("buildId", entry.getString("buildId")).put("design", entry.getString("design")),
        )

    private fun source(text: String): JSONObject {
        val project = try {
            JSONObject(text.trim()).getJSONObject("project")
        } catch (_: JSONException) {
            throw Refused("the answer is not one JSON object with a project")
        }
        val files = project.optJSONObject("files") ?: throw Refused("project.files is missing")
        val entry = project.optString("entry").ifBlank { "App.tsx" }
        if (files.optString(entry).isBlank()) throw Refused("project.files has no $entry")
        return JSONObject().put("entry", entry).put("files", files).put("purpose", project.optString("purpose").trim().take(120))
    }

    companion object {
        private const val TAG = "GenUiCardComposer"
        private const val CATALOG = "taku-nsh-1"
        /** From when a step is handed over until its worker is free again, whatever the model and the compiler do. */
        private const val DESIGN_MS = 75_000
        private const val MODEL_MS = 45_000
        private const val COMPILE_MS = 30_000
        private const val MAX_PROMPT = 8_000
        private const val MAX_COMPLAINT = 2_000
        private val CARD_ID = Regex("^[A-Za-z0-9._:-]{1,96}$")

        private val INSTRUCTIONS = """
            Design the body of one Home Feed card as an on-device NSH TSX project, using taku-ui and NSH primitives.
            The prompt gives the card's purpose and the names and types of its data in host.params. You are not given the values.
            - Read every value from host.params while the card runs. Write no sample value and invent no fact, name or number.
            - Any value can be missing or empty, a text can be long and in any language, a list can have any length: leave out what is absent and let text wrap.
            - Do not write words of your own that the data already carries. The card's frame has no title, so put the most useful value first.
            - The card's buttons stand below the body and are not yours: draw no button and nothing that looks like one, and never call host.call("taku.action").
            - Keep the data in a signal and replace it when host.on("taku.data", (message) => ...) brings message.data.
            - Once, call host.call("taku.ready", { state: {...what is shown...}, operations: [] }).
            - The card is about 340 wide and grows with its content: no fixed height and no scrolling page.
            Return exactly one JSON object and nothing around it: {"project":{"entry":"App.tsx","purpose":"short title","files":{"App.tsx":"..."}}}
        """.trimIndent()

        /** Asks the Broker. Only a failure to connect, or its own word, proves that nothing was sent to the model. */
        fun askBroker(request: JSONObject, deadline: Deadline): JSONObject {
            var writing = false
            try {
                return NativeClient.exchangeWhole(request, deadline, NativeClient.BeforeWrite { writing = true })
            } catch (failure: Exception) {
                if (!writing) throw Unsent("RUNTIME_UNAVAILABLE", failure)
                if (failure is NativeClient.Failure && failure.dispatched == false) throw Unsent(failure.code, failure)
                throw failure
            }
        }
    }
}
