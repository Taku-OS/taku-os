package org.agentos.lab

import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/**
 * Archiving, restoring, deleting, pinning and listing conversations through the production broker: its
 * [SessionRemovalRuntime] with the backend it has on the phone, and the queue's own [CodexAppServer.control].
 * Only what the host lacks is replaced: the directory, the device's shell (tests/session-removals/device),
 * the Codex process, which answers from memory here, and the other runtime, a loopback ACP server.
 */
object SessionRemovalRuntimeTest {
    private val root: File = Files.createTempDirectory("session-removal-runtime").toFile()
    private val registry by lazy { RuntimeRegistry() }

    @JvmStatic
    fun main(args: Array<String>) {
        broker(File(root, "runtime"))
        FakeCodex.start()
        try {
            // Codex cannot start on this host: each list needs a conversation of another runtime to show at all.
            conversation("claude", "Kept"); carryOut(conversation("claude", "Kept archived"), "archive")
            otherRuntimesArchiveRestoreAndDelete()
            archivingEndsThePinAndDeletingTheRecord()
            onlyAConversationInTheListCanBePinned()
            anArchivedConversationIsReadButNotRun()
            theArchivedListHoldsEveryRuntime()
            deletingStopsTheTurnOfAnotherRuntime()
            otherRuntimesNeedNoCodex()
            anUnreadableCodexFamilyIsRetried()
            aRestoredConversationIsInTheSavedListAtOnce()
            onlyAnIdleConversationIsArchivedWhenAsked()
            anIdleArchiveNeedsItsRuntimeToSaySo()
            codexsOwnQueueIsWork()
            aSubAgentsWorkIsWork()
            workAndAnIdleArchiveExcludeEachOther()
            aStartingTurnOfAnotherRuntimeIsWork()
        } finally { root.deleteRecursively() }
        println("Session removal runtime passed: every runtime's conversations archive, restore, delete, pin and list alike")
        System.exit(0)
    }

    /** Before any class of the broker reads it: the broker's directory is a constant. */
    private fun broker(runtime: File) {
        File(runtime, "tasks").mkdirs()
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        val constants = Class.forName("org.agentos.lab.TaskBroker")
        for ((name, value) in mapOf("ROOT" to runtime, "TASKS" to File(runtime, "tasks"))) {
            val field = constants.getDeclaredField(name)
            @Suppress("DEPRECATION")
            unsafe.putObject(unsafe.staticFieldBase(field), unsafe.staticFieldOffset(field), value)
        }
        check(TaskBroker.ROOT == runtime)
    }

    /** Codex as the broker's queue sees it: the conversations it holds, active or archived. */
    private object FakeCodex {
        /** Codex is away: whatever it is asked fails, and is counted. */
        @Volatile var away = false
        val asked = AtomicInteger()
        /** The next requests for a conversation's sub-agents fail. */
        @Volatile var familyUnreadable = false
        /** Submissions waiting in Codex's own queue, by conversation. */
        val queued: MutableMap<String, Int> = Collections.synchronizedMap(HashMap())
        /** Conversations with a turn that Codex has started and not announced yet. */
        val started: MutableSet<String> = Collections.synchronizedSet(HashSet())
        /** What Codex says of any queue instead, and what happens while it is asked. */
        @Volatile var queueAnswer: JSONObject? = null
        @Volatile var whileAsked: () -> Unit = {}
        /** While held, Codex answers nothing about an accepted removal, which stays unfinished. */
        val answers = Semaphore(1)
        val active: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
        val archived: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
        fun start() = thread(isDaemon = true, name = "fake-codex") {
            while (true) {
                val call = NativeBridge.inbox.take()
                asked.incrementAndGet()
                if (call.method !in listOf("thread/queue/list", "thread/read")) { answers.acquire(); answers.release() }
                try { call.result.complete(answer(call.method, call.params)) } catch (error: Exception) { call.result.completeExceptionally(error) }
            }
        }
        private fun row(id: String) = JSONObject().put("id", id).put("name", "Codex").put("preview", "").put("createdAt", 1).put("updatedAt", 1)
            .put("status", JSONObject().put("type", if (id in started) "active" else "idle"))
        fun answer(method: String, params: JSONObject): JSONObject {
            if (away) throw IOException("Codex is away")
            if (familyUnreadable && params.has("ancestorThreadId")) throw IOException("SESSION_FAMILY_INCOMPLETE")
            val id = params.optString("threadId")
            if (id.isNotEmpty() && id !in active && id !in archived) throw IOException("Codex has no conversation $id")
            when (method) {
                "thread/archive" -> { active -= id; archived += id }
                "thread/unarchive" -> { archived -= id; active += id }
                "thread/delete" -> { active -= id; archived -= id }
                "thread/read", "thread/loaded/list" -> {}
                "thread/queue/list" -> {
                    if (id in archived) throw IOException("session $id is archived")
                    whileAsked()
                    val rows = List(minOf(queued[id] ?: 0, params.getInt("limit"))) { JSONObject().put("id", "submission-$it") }
                    return queueAnswer ?: JSONObject().put("data", JSONArray(rows)).put("nextCursor", JSONObject.NULL)
                }
                "thread/list" -> {
                    val rows = if (params.has("ancestorThreadId")) emptySet() else if (params.optBoolean("archived")) archived else active
                    return JSONObject().put("data", JSONArray(rows.map(::row))).put("nextCursor", JSONObject.NULL)
                }
                else -> throw IOException("Unexpected Codex request $method")
            }
            return JSONObject().put("thread", row(id)).put("data", JSONArray()).put("nextCursor", JSONObject.NULL)
        }
    }

    private fun conversation(runtimeId: String, name: String): String {
        val id = UUID.randomUUID().toString()
        if (runtimeId != RuntimeRegistry.CODEX_ID) registry.saveThreadMeta(id, runtimeId, "") else FakeCodex.active += id
        AgentViews.save(JSONObject().put("id", id).put("name", name).put("preview", name).put("createdAt", 1).put("updatedAt", 1)
            .put("status", JSONObject().put("type", "idle")).put("runtimeId", runtimeId).put("turns", JSONArray()))
        return id
    }

    /** What the queue answers the App and the Agent. */
    private fun control(method: String, vararg params: Pair<String, Any>): JSONObject {
        val directory = Files.createTempDirectory(root.toPath(), "control").toFile()
        CodexAppServer.control(directory, JSONObject().put("method", method).put("params", JSONObject(params.toMap())))
        return JSONObject(File(directory, "response.json").readText())
    }
    private fun listed(archived: Boolean): List<String> {
        val answer = control("thread/list", "archived" to archived)
        check(answer.getBoolean("ok")) { "list archived=$archived: $answer" }
        val rows = answer.getJSONObject("result").getJSONArray("data")
        return (0 until rows.length()).map { rows.getJSONObject(it).getString("id") }
    }
    private fun pin(id: String, pinned: Boolean = true) = control("thread/pinToTop/set", "threadId" to id, "pinned" to pinned)
    private fun pinned(id: String) = ThreadActivity.fields(id, JSONObject().put("id", id)).optBoolean("pinnedToTop")
    /** Whether the activity record holds [id] in the end; it is written a moment after a change. */
    private fun recorded(id: String): Boolean {
        Thread.sleep(2 * ThreadActivity.WRITE_DELAY_MS)
        return JSONObject(File(AgentViews.ROOT, "thread-activity.json").readText()).getJSONObject("threads").has(id)
    }

    private fun carryOut(id: String, target: String) {
        val request = SessionRemovalRuntime.submit(id, target).getString("requestId")
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            val now = SessionRemovalRuntime.control(JSONObject().put("action", "get").put("threadId", id).put("requestId", request))
            if (now.getBoolean("completed")) { check(now.getBoolean("targetReached")) { "$target: $now" }; return }
            check(System.nanoTime() < until) { "$target of $id never ended: $now" }
            Thread.sleep(20)
        }
    }

    private fun otherRuntimesArchiveRestoreAndDelete() {
        val id = conversation("claude", "Trip")
        check(id in listed(false) && id !in listed(true))
        carryOut(id, "archive")
        check(id !in listed(false) && id in listed(true)) { "an archived conversation moves to the archived ones" }
        carryOut(id, "restore")
        check(id in listed(false) && id !in listed(true)) { "a restored one is back" }
        carryOut(id, "delete")
        check(id !in listed(false) && id !in listed(true)) { "a deleted one is in neither list" }
        check(registry.removalState(id) == SessionRemovals.State.ABSENT)
    }

    private fun archivingEndsThePinAndDeletingTheRecord() {
        for (runtime in listOf(RuntimeRegistry.CODEX_ID, "claude")) {
            val id = conversation(runtime, "Pinned in $runtime")
            ThreadActivity.pinToTop(id, true, 1)
            check(pinned(id))
            carryOut(id, "archive")
            check(!pinned(id)) { "$runtime: archiving ends the pin" }
            carryOut(id, "restore")
            check(!pinned(id)) { "$runtime: restoring does not bring it back" }
            ThreadActivity.pinToTop(id, true, 2)
            check(recorded(id))
            carryOut(id, "delete")
            check(!recorded(id)) { "$runtime: nothing is kept of a deleted conversation" }
        }
    }

    private fun onlyAConversationInTheListCanBePinned() {
        val live = conversation("claude", "Live"); val archived = conversation("claude", "Archived"); val deleted = conversation("claude", "Deleted")
        carryOut(archived, "archive"); carryOut(deleted, "delete")
        check(pin(live).getBoolean("ok") && pinned(live))
        for (id in listOf(archived, deleted)) {
            val refused = pin(id)
            check(!refused.getBoolean("ok") && refused.getString("message") == "THREAD_UNAVAILABLE") { "pinning what is not in the list: $refused" }
            check(!pinned(id))
            check(pin(id, pinned = false).getBoolean("ok")) { "unpinning always works" }
        }
    }

    private fun anArchivedConversationIsReadButNotRun() {
        val id = conversation("claude", "Notes")
        carryOut(id, "archive")
        check(control("thread/read", "threadId" to id).getBoolean("ok")) { "an archived conversation can be read" }
        val refused = runCatching { run(id, "claude") }.exceptionOrNull()
        check(refused is IOException && refused.message == "THREAD_UNAVAILABLE") { "an archived conversation takes no turn: $refused" }
        carryOut(id, "restore")
        val task = run(id, "claude")
        check(JSONObject(File(task, "state.json").readText()).getString("messageCode") == "RUNTIME_NOT_INSTALLED") { "a restored one gets as far as its runtime" }
    }

    private fun theArchivedListHoldsEveryRuntime() {
        val other = conversation("claude", "Other"); val codex = conversation(RuntimeRegistry.CODEX_ID, "Codex")
        carryOut(other, "archive"); carryOut(codex, "archive")
        check(other in listed(true)) { "Codex being away takes the other runtimes' conversations from neither list" }
        for (id in listed(true)) carryOut(id, "delete")
        val failed = control("thread/list", "archived" to true)
        check(!failed.getBoolean("ok")) { "with nothing else to show, Codex being away is an error, not an empty list: $failed" }
    }

    private fun run(id: String, runtimeId: String): File {
        val directory = File(TaskBroker.ROOT, "tasks/${System.nanoTime()}").apply { mkdirs() }
        RuntimeManager.runReserved(directory, JSONObject().put("id", directory.name).put("prompt", "Hello").put("conversationId", id), id, runtimeId)
        return directory
    }

    /** Another runtime over a socket: it takes a prompt and works on it until it is told to stop. */
    private class FakeRuntime(private val opening: CountDownLatch = CountDownLatch(0)) : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val endpoint = "127.0.0.1:${server.localPort}"
        val prompted = CompletableFuture<Unit>()
        val cancelled = CompletableFuture<String>()
        val opened = CompletableFuture<Unit>()
        /** Completed by a test to have the runtime finish its prompt. */
        val finish = CompletableFuture<Unit>()
        private val loop = thread(isDaemon = true, name = "fake-runtime") { runCatching { server.accept().use(::serve) } }

        private fun serve(socket: Socket) {
            val reader: BufferedReader = socket.getInputStream().bufferedReader()
            val writer = socket.getOutputStream().bufferedWriter()
            fun reply(request: JSONObject, result: JSONObject) {
                writer.write(JSONObject().put("jsonrpc", "2.0").put("id", request.getInt("id")).put("result", result).toString() + "\n")
                writer.flush()
            }
            var prompt: JSONObject? = null
            while (true) {
                val message = JSONObject(reader.readLine() ?: return)
                when (message.optString("method")) {
                    "session/new" -> { opened.complete(Unit); opening.await(); reply(message, JSONObject().put("sessionId", "remote")) }
                    "session/prompt" -> {
                        prompt = message; prompted.complete(Unit)
                        finish.thenRun { reply(message, JSONObject().put("stopReason", "end_turn")) }
                    }
                    "session/cancel" -> {
                        cancelled.complete(message.getJSONObject("params").getString("sessionId"))
                        reply(prompt!!, JSONObject().put("stopReason", "cancelled"))
                    }
                    else -> if (message.has("id")) reply(message, JSONObject())
                }
            }
        }
        override fun close() { server.close(); loop.interrupt() }
    }

    private fun deletingStopsTheTurnOfAnotherRuntime() {
        FakeRuntime().use { runtime ->
            val profile = RuntimeManager.control(JSONObject().put("action", "configure").put("id", "acp:fake").put("name", "Fake")
                .put("transport", RuntimeProfile.TRANSPORT_ACP_TCP).put("endpoint", runtime.endpoint)).getString("id")
            val id = conversation(profile, "Working")
            val turn = CompletableFuture.supplyAsync { run(id, profile) }
            CompletableFuture.anyOf(runtime.prompted, turn).get(20, TimeUnit.SECONDS)
            check(runtime.prompted.isDone && !turn.isDone) { "the turn is running: " + runCatching { File(turn.get(), "state.json").readText() } }
            carryOut(id, "delete")
            check(runtime.cancelled.get(5, TimeUnit.SECONDS) == "remote") { "the runtime is told to stop" }
            val state = JSONObject(File(turn.get(10, TimeUnit.SECONDS), "state.json").readText())
            check(state.getString("state") == "cancelled") { "its task ends as stopped: $state" }
            check(id !in listed(false)) { "and nothing of it comes back" }
        }
    }

    /** What [id]'s removal came to, waiting for its record to reach [phase]. */
    private fun awaitPhase(id: String, phase: String): JSONObject {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            val now = SessionRemovalRuntime.control(JSONObject().put("action", "get").put("threadId", id))
            if (now.optString("phase") == phase) return now
            check(System.nanoTime() < until) { "$id never reached $phase: $now" }
            Thread.sleep(10)
        }
    }

    /** Codex may be unable to start for good, and a conversation it never had must still go. */
    private fun otherRuntimesNeedNoCodex() {
        FakeCodex.away = true
        val before = FakeCodex.asked.get()
        try {
            for ((target, marker) in listOf("archive" to "archived", "delete" to "deleted")) {
                val id = conversation("claude", "Without Codex"); val child = conversation("claude", "Its recorded child")
                families()[child] = listOf(child, id)
                carryOut(id, target)
                val receipt = SessionRemovalRuntime.control(JSONObject().put("action", "get").put("threadId", id))
                check(receipt.getInt("sessionCount") == 2 && receipt.getInt("cancelledCount") == 2) { "the child on record goes with it: $receipt" }
                check(!AgentViews.threads.containsKey(child) && child !in families()) { "nothing of the child is kept" }
                val saved = JSONObject(File(TaskBroker.ROOT, "thread-availability/$id.json").readText())
                check(saved.getString("state") == marker) { "$target: $saved" }
                check(!SessionRemovalRuntime.pending(id) && !SessionRemovalRuntime.pending(child)) { "$target lifts its fence" }
            }
            check(FakeCodex.asked.get() == before) { "Codex is asked nothing: ${FakeCodex.asked.get() - before}" }
        } finally { FakeCodex.away = false }
    }
    @Suppress("UNCHECKED_CAST")
    private fun families(): MutableMap<String, List<String>> = DedicatedScreens::class.java.getDeclaredField("sessionFamilies")
        .apply { isAccessible = true }.get(DedicatedScreensOnDevice.shared()) as MutableMap<String, List<String>>

    private fun anUnreadableCodexFamilyIsRetried() {
        val id = conversation(RuntimeRegistry.CODEX_ID, "Family unknown")
        FakeCodex.familyUnreadable = true
        try {
            SessionRemovalRuntime.submit(id, "archive")
            val waiting = awaitPhase(id, "retry")
            check(!waiting.getBoolean("completed") && id in FakeCodex.active && SessionRemovalRuntime.pending(id)) { "nothing is archived without its family: $waiting" }
        } finally { FakeCodex.familyUnreadable = false }
        carryOut(id, "delete")
    }

    /** The saved list itself, which others read without asking for it to be made. */
    private fun savedRow(id: String): JSONObject? {
        val rows = JSONObject(File(AgentViews.ROOT, "threads.json").readText()).getJSONArray("data")
        return (0 until rows.length()).map { rows.getJSONObject(it) }.firstOrNull { it.getString("id") == id }
    }
    private fun aRestoredConversationIsInTheSavedListAtOnce() {
        val id = conversation("claude", "Back at once")
        ThreadActivity.pinToTop(id, true, 1)
        carryOut(id, "archive")
        check(savedRow(id) == null) { "archived: not in the saved list" }
        carryOut(id, "restore")
        val row = checkNotNull(savedRow(id)) { "restored: in the saved list before anyone opens or lists it" }
        check(row.getString("name") == "Back at once" && !row.optBoolean("pinnedToTop")) { "as it was, but not on top: $row" }
    }

    private fun archiveIdle(id: String): JSONObject = SessionRemovalRuntime.control(JSONObject().put("action", "submit")
        .put("threadId", id).put("target", "archive").put("requireIdle", true))
    /** As the broker tells its caller. */
    private fun refusal(work: () -> Unit): String =
        NativeBridge.publicError(runCatching(work).exceptionOrNull() ?: throw AssertionError("expected a refusal"))
    /** An archive that needs [id] idle is refused with [code] and leaves no trace. */
    private fun refused(id: String, code: String, why: String) {
        val found = refusal { archiveIdle(id) }
        check(found == code) { "$why: $found instead of $code" }
        check(!SessionRemovalRuntime.pending(id) && SessionRemovalRuntime.control(JSONObject().put("action", "get").put("threadId", id))
            .getString("status") == "unavailable") { "$why: a refusal records nothing" }
        check(!NativeBridge.admissions.archiving(id)) { "$why: a refusal keeps nothing out" }
    }
    private fun task(thread: String, state: String = "queued", kind: String? = null, ready: Boolean = true): File {
        val directory = File(TaskBroker.ROOT, "tasks/${System.nanoTime()}").apply { mkdirs() }
        File(directory, "request.json").writeText(JSONObject().put("id", directory.name).put("conversationId", thread).put("kind", kind).toString())
        File(directory, "state.json").writeText(JSONObject().put("id", directory.name).put("state", state).toString())
        if (ready) File(directory, "ready").writeText("1")
        return directory
    }
    private fun accepted(id: String, why: String) {
        check(archiveIdle(id).getBoolean("accepted")) { why }
        awaitPhase(id, "complete")
        check(!NativeBridge.admissions.archiving(id)) { "$why: the reservation ends with the record" }
    }

    private fun onlyAnIdleConversationIsArchivedWhenAsked() {
        val id = conversation("claude", "Asked to be idle"); val other = conversation("claude", "Someone else's work")
        for (input in listOf(
            JSONObject().put("action", "submit").put("threadId", id).put("target", "archive").put("requireIdle", "true"),
            JSONObject().put("action", "submit").put("threadId", id).put("target", "archive").put("requireIdle", JSONObject.NULL),
            JSONObject().put("action", "submit").put("threadId", id).put("target", "delete").put("requireIdle", true),
            JSONObject().put("action", "submit").put("threadId", id).put("target", "restore").put("requireIdle", false),
            JSONObject().put("action", "submitIdle").put("threadId", id),
            JSONObject().put("action", "submitIdle").put("threadId", id).put("target", "delete"),
            JSONObject().put("action", "get").put("threadId", id).put("requireIdle", true),
            JSONObject().put("action", "list").put("requireIdle", false)))
            check(refusal { SessionRemovalRuntime.control(input) } == "INVALID_ARGUMENT") { "$input" }

        val running = NativeBridge.admissions.queue("turn/start", id)
        refused(id, "THREAD_BUSY", "a turn admitted first")
        NativeBridge.admissions.requireCurrent(running) // The turn goes on as if nobody had asked.
        NativeBridge.admissions.failedBeforeSend(running)
        NativeBridge.state[id] = JSONObject().put("activeTurnId", "turn")
        refused(id, "THREAD_BUSY", "a running turn")
        check(refusal { SessionRemovalRuntime.control(JSONObject().put("action", "submitIdle").put("threadId", id).put("target", "archive")) } == "THREAD_BUSY") {
            "the condition the Assistant asks for by name"
        }
        check(NativeBridge.state[id]!!.getString("activeTurnId") == "turn") { "the running turn is left alone" }
        NativeBridge.state.remove(id)
        NativeBridge.requests["question"] = JSONObject().put("key", "question").put("method", "phone/askUser")
            .put("params", JSONObject().put("threadId", id).put("turnId", "turn"))
        refused(id, "THREAD_BUSY", "a question waiting for the user")
        check(NativeBridge.requests.containsKey("question")) { "the question still waits" }
        NativeBridge.requests.remove("question")
        NativeBridge.admissions.reserve(id, "delivery")
        refused(id, "THREAD_BUSY", "a reserved execution")
        NativeBridge.admissions.releaseReservation(id, "delivery")

        var job = task(id)
        refused(id, "THREAD_QUEUED", "a queued message")
        check(!File(job, "done").exists() && !File(job, "cancel").exists()) { "which stays queued" }
        File(job, "done").writeText("completed")
        job = task(id, state = "running")
        refused(id, "THREAD_BUSY", "a task being carried out")
        File(job, "done").writeText("completed")
        job = task(id).apply { File(this, "request.json").writeText("{") }
        refused(id, "SESSION_IDLE_UNCONFIRMED", "a task that cannot be read")
        File(job, "done").writeText("invalid-record")

        // None of this is work of the conversation.
        val unrelated = listOf(task(other), task(id, kind = "agent_control"))
        task(id, ready = false)
        NativeBridge.state[other] = JSONObject().put("activeTurnId", "turn")
        NativeBridge.admissions.begin(other)
        CodexAppServer.currentRequest = JSONObject().put("conversationId", other)
        // A stopped turn of this runtime ended with its prompt; the process check is Codex's.
        NativeBridge.state[id] = JSONObject().put("completedTurn", JSONObject().put("id", "stopped").put("status", "interrupted"))
        check(CodexAppServer.shared == null)
        accepted(id, "idle, while others work and Codex is away")
        CodexAppServer.currentRequest = null
        NativeBridge.admissions.end(other)
        NativeBridge.state.remove(other); NativeBridge.state.remove(id)
        for (done in unrelated) File(done, "done").writeText("completed")

        carryOut(id, "restore")
        NativeBridge.state[id] = JSONObject().put("activeTurnId", "turn")
        val plain = JSONObject().put("action", "submit").put("threadId", id).put("target", "archive")
        check(SessionRemovalRuntime.control(plain.put("requireIdle", false)).getBoolean("accepted")) { "false is as if it was not said" }
        // Whether its turn has stopped yet no longer matters once it is on its way out.
        if (SessionRemovalRuntime.pending(id)) check(archiveIdle(id).getBoolean("accepted")) { "asking again gives the receipt" }
        awaitPhase(id, "complete")
        NativeBridge.state.remove(id)
    }

    private inline fun withCodex(work: () -> Unit) {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        CodexAppServer.shared = unsafe.allocateInstance(CodexAppServer::class.java) as CodexAppServer
        try { work() } finally { CodexAppServer.shared = null }
    }
    private fun anIdleArchiveNeedsItsRuntimeToSaySo() {
        val id = conversation(RuntimeRegistry.CODEX_ID, "Codex")
        refused(id, "SESSION_IDLE_UNCONFIRMED", "Codex is not there to know")
        withCodex {
            NativeBridge.state[id] = JSONObject().put("completedTurn", JSONObject().put("id", "stopped").put("status", "interrupted"))
            refused(id, "SESSION_IDLE_UNCONFIRMED", "a stopped turn whose processes are not known to have ended")
            NativeBridge.state[id]!!.put("cancellationCleanup", JSONObject().put("turnId", "stopped").put("complete", true))
            accepted(id, "Codex is there and nothing runs")
        }
        NativeBridge.state.remove(id)
        carryOut(id, "delete")
    }

    /** A turn is over and what waits in Codex's queue has not started: Codex will start it without being asked. */
    private fun codexsOwnQueueIsWork() = withCodex {
        val id = conversation(RuntimeRegistry.CODEX_ID, "Queued in Codex")
        NativeBridge.state[id] = JSONObject().put("completedTurn", JSONObject().put("id", "first").put("status", "completed"))
        FakeCodex.queued[id] = 2
        refused(id, "THREAD_QUEUED", "a submission in Codex's queue")
        check(id in FakeCodex.active && FakeCodex.queued[id] == 2) { "it still waits, in a conversation that is still there" }
        FakeCodex.queued.remove(id)

        FakeCodex.away = true
        try { refused(id, "SESSION_IDLE_UNCONFIRMED", "Codex does not answer") } finally { FakeCodex.away = false }
        for (answer in listOf(JSONObject(), JSONObject().put("data", JSONArray()).put("nextCursor", "1"))) {
            FakeCodex.queueAnswer = answer
            refused(id, "SESSION_IDLE_UNCONFIRMED", "a queue that is not listed in full: $answer")
        }
        FakeCodex.queueAnswer = null

        FakeCodex.started += id
        refused(id, "THREAD_BUSY", "a turn from the queue that is not announced yet")
        FakeCodex.started -= id
        val outcomes = mutableListOf<String>()
        FakeCodex.whileAsked = {
            // On the thread that answers: a lock held while waiting for it would never be given back.
            NativeBridge.state(id)
            outcomes += refusal { NativeBridge.enqueue(NativeBridge.Call("thread/queue/add", JSONObject().put("threadId", id))) }
            NativeBridge.state[id]!!.put("activeTurnId", "second")
        }
        refused(id, "THREAD_BUSY", "a turn from the queue announced while Codex was asked")
        check(outcomes == listOf("WORKSPACE_EXECUTION_RESERVED")) { "meanwhile nothing joins the queue: $outcomes" }
        FakeCodex.whileAsked = {}
        NativeBridge.state[id]!!.remove("activeTurnId")

        accepted(id, "nothing runs and Codex's queue is empty")
        check(id in FakeCodex.archived)
        accepted(id, "archived already, when Codex lists no queue")
        NativeBridge.state.remove(id)
        carryOut(id, "delete")

        val other = conversation("claude", "Not in Codex")
        val before = FakeCodex.asked.get()
        accepted(other, "a conversation of another runtime")
        check(FakeCodex.asked.get() == before) { "Codex is not asked about it" }
    }

    private fun aSubAgentsWorkIsWork() {
        val id = conversation("claude", "Parent at rest"); val child = conversation("claude", "Its sub-agent")
        families()[child] = listOf(child, id)
        NativeBridge.state[child] = JSONObject().put("activeTurnId", "turn")
        refused(id, "THREAD_BUSY", "a running sub-agent")
        check(NativeBridge.state[child]!!.getString("activeTurnId") == "turn") { "which goes on" }
        NativeBridge.state.remove(child)
        NativeBridge.admissions.reserve(child, "delivery")
        refused(id, "THREAD_BUSY", "a sub-agent with a reserved execution")
        NativeBridge.admissions.releaseReservation(child, "delivery")
        val job = task(child)
        refused(id, "THREAD_QUEUED", "a message queued for a sub-agent")
        File(job, "done").writeText("completed")
        // Codex interrupts sub-agents itself, which leaves no proof; only the conversation's own turn needs one.
        NativeBridge.state[child] = JSONObject().put("completedTurn", JSONObject().put("id", "stopped").put("status", "interrupted"))
        accepted(id, "the whole family is idle")
        NativeBridge.state.remove(child)
    }

    private fun workAndAnIdleArchiveExcludeEachOther() = withCodex {
        val store = SessionRemovalRuntime::class.java.getDeclaredField("store").apply { isAccessible = true }.get(null)
        val recording = SessionRemovals::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(store) as ReentrantLock
        val id = conversation(RuntimeRegistry.CODEX_ID, "Archived first"); val other = conversation("claude", "Unaffected")
        val prepared = task(id, ready = false)
        recording.lock()
        val archive = try {
            val archive = CompletableFuture.supplyAsync { archiveIdle(id) }
            while (!NativeBridge.admissions.archiving(id)) { check(!archive.isDone) { "archived without a record" }; Thread.sleep(1) }
            // Found idle, not yet recorded: nothing may start any more.
            for (method in listOf("turn/start", "turn/steer", "thread/queue/add", "thread/queue/start", "thread/realtime/start"))
                check(refusal { NativeBridge.enqueue(NativeBridge.Call(method, JSONObject().put("threadId", id))) } == "WORKSPACE_EXECUTION_RESERVED") { method }
            check(refusal { SessionRemovalRuntime.publish(JSONObject().put("threadId", id).put("taskId", prepared.name)) } == "THREAD_UNAVAILABLE")
            check(!File(prepared, "ready").exists()) { "the message is refused, not queued" }
            check(refusal { run(id, "claude") } == "WORKSPACE_EXECUTION_RESERVED") { "nor may another runtime start on it" }
            NativeBridge.admissions.failedBeforeSend(NativeBridge.admissions.queue("turn/start", other))
            SessionRemovalRuntime.publish(task(other, ready = false).also { File(it, "done").writeText("completed") }, other)
            archive
        } finally { recording.unlock() }
        check(archive.get(20, TimeUnit.SECONDS).getBoolean("accepted"))
        awaitPhase(id, "complete"); check(id in FakeCodex.archived)
        carryOut(id, "delete")

        // A record that cannot be written gives the conversation back.
        val kept = conversation("claude", "Not recorded")
        val inTheWay = File(TaskBroker.ROOT.parentFile, "session-removals/$kept.json.tmp")
        check(inTheWay.mkdir())
        try { refusal { archiveIdle(kept) } } finally { inTheWay.delete() }
        check(!NativeBridge.admissions.archiving(kept) && !SessionRemovalRuntime.pending(kept)) { "the reservation ends with the failure" }
        NativeBridge.admissions.failedBeforeSend(NativeBridge.admissions.queue("turn/start", kept))

        // Asked at the same moment, exactly one of them gets the conversation.
        val wins = IntArray(2)
        repeat(60) { round ->
            val raced = conversation(RuntimeRegistry.CODEX_ID, "Raced $round")
            val message = task(raced, ready = false)
            val turn = round % 2 == 0
            FakeCodex.answers.acquire() // Until released the archive stays unfinished, its fence up.
            try {
                val start = CountDownLatch(1)
                val archived = CompletableFuture.supplyAsync { start.await(); runCatching { archiveIdle(raced) } }
                val worked = CompletableFuture.supplyAsync {
                    start.await()
                    // The archive has more to look at; later rounds let it get further before the work arrives.
                    val arrival = System.nanoTime() + round * 10_000L
                    while (System.nanoTime() < arrival) Thread.onSpinWait()
                    runCatching {
                        if (turn) NativeBridge.admissions.queue("turn/start", raced)
                        else { SessionRemovalRuntime.publish(message, raced); null }
                    }
                }
                start.countDown()
                val (out, work) = archived.get(20, TimeUnit.SECONDS) to worked.get(20, TimeUnit.SECONDS)
                check(out.isSuccess != work.isSuccess) { "round $round: archive $out, work $work" }
                if (work.isSuccess) check(out.exceptionOrNull()!!.message == if (turn) "THREAD_BUSY" else "THREAD_QUEUED") { "round $round: $out" }
                wins[if (out.isSuccess) 0 else 1]++
                work.getOrNull()?.let(NativeBridge.admissions::failedBeforeSend)
                File(message, "done").writeText("completed")
            } finally { FakeCodex.answers.release() }
            carryOut(raced, "delete")
        }
        println("Idle archives against new work: ${wins[0]} archived, ${wins[1]} worked")
    }

    private fun aStartingTurnOfAnotherRuntimeIsWork() {
        val opening = CountDownLatch(1)
        FakeRuntime(opening).use { runtime ->
            val profile = RuntimeManager.control(JSONObject().put("action", "configure").put("id", "acp:slow").put("name", "Slow")
                .put("transport", RuntimeProfile.TRANSPORT_ACP_TCP).put("endpoint", runtime.endpoint)).getString("id")
            val id = conversation(profile, "Starting"); val other = conversation("claude", "Idle meanwhile")
            val turn = CompletableFuture.supplyAsync { run(id, profile) }
            CompletableFuture.anyOf(runtime.opened, turn).get(20, TimeUnit.SECONDS)
            check(NativeBridge.state[id]?.optString("activeTurnId").isNullOrEmpty()) { "no turn is announced yet" }
            refused(id, "THREAD_BUSY", "a runtime still opening its session")
            opening.countDown()
            CompletableFuture.anyOf(runtime.prompted, turn).get(20, TimeUnit.SECONDS)
            refused(id, "THREAD_BUSY", "a runtime at work")
            accepted(other, "another conversation, while this runtime works")
            check(!runtime.cancelled.isDone && !turn.isDone) { "the turn was not interrupted" }
            runtime.finish.complete(Unit)
            val state = JSONObject(File(turn.get(20, TimeUnit.SECONDS), "state.json").readText())
            check(state.getString("state") == "completed") { "and ends on its own: $state" }
            accepted(id, "once the turn is over")
        }
    }
}
