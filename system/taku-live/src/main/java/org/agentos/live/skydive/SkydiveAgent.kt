package org.agentos.live.skydive

import org.agentos.live.auth.obj
import org.agentos.live.auth.str
import org.agentos.live.log.SessionLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID

enum class SessionPhase {
    CONNECTING,
    LISTENING,
    ACTING,
    THINKING,
}

enum class SessionOutcome {
    COMPLETED,
    CANCELLED,
    FAILED,
    UNKNOWN,
}

data class PhoneActionStep(
    val number: Int,
    val kind: String,
    val detail: String,
    val status: String,
    val durationMs: Long = 0L,
    val backend: String = "",
)

data class SessionProgress(
    val phase: SessionPhase,
    val statusLine: String,
    val latestReply: String? = null,
    val steps: List<PhoneActionStep> = emptyList(),
    val effects: Int = 0,
)

data class SessionResult(
    val outcome: SessionOutcome,
    val summary: String,
    val effects: Int,
    val steps: List<PhoneActionStep>,
    val latestReply: String? = null,
)

/**
 * Runs one live Skydive session: stays open for spoken and typed follow-ups until the user,
 * the model (`hangup`), or the service ends it. Screen capture runs concurrently with command delivery.
 */
class SkydiveAgent(
    private val session: SkydiveSession,
    private val nanoTime: () -> Long = System::nanoTime,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
    private val log: SessionLog? = null,
) {
    private val control = Any()

    /** What the user wants instead, or null when they simply took over by hand. */
    private val corrections = Channel<String?>(Channel.UNLIMITED)
    private var execution: Job? = null

    @Volatile var isStopped = false
        private set

    @Volatile var revision = 0L
        private set

    private val steps = mutableListOf<PhoneActionStep>()
    var effects = 0
        private set

    private val inputSummary get() = "共执行 ${effects} 次手机操作"
    private val idle get() = session.microphoneProblem?.let { "正在查看屏幕。$it" } ?: "正在聆听并查看屏幕"
    private var uncertain = false
    private val acknowledged = mutableMapOf<String, JsonObject>()
    private val pending = mutableSetOf<String>()
    private var sentRevision = 0L
    private var checking = false
    private var unsupported = 0
    private var serviceLabels = 0
    private var answers = 0
    private var drawings = 0
    private var skippedDrawings = 0
    private var latestReply: String? = null
    private var startNanos = 0L
    private var lastInputNtpMillis = 0L
    private var lastVisibleSince: Long? = null

    /** When the user last touched the screen, and when the model last did something or was last asked in writing. */
    private var touchedAt: Long? = null
    private var busyAt: Long? = null

    private fun since(time: Long?) = time?.let { currentTimeMillis() - it } ?: Long.MAX_VALUE

    @Volatile private var connected = false
    private lateinit var commands: SkydiveCommands
    private lateinit var report: (SessionProgress) -> Unit

    fun sendFollowUp(text: String) {
        require(text.isNotBlank())
        synchronized(control) {
            if (isStopped) return
            revision++
            corrections.trySend(text)
        }
    }

    /**
     * The user's own finger is on the screen. Nothing that was decided before may still follow it, not even the rest of a
     * batch that is being carried out. The task ends here, and goes on when the user asks for it. [acting]: the model is
     * known to be doing something.
     */
    private suspend fun handOver(acting: Boolean) {
        val stopped = session.takenOver()
        if (!(stopped ?: acting)) return
        synchronized(control) {
            // It is being stopped already.
            if (isStopped || sentRevision != revision) return
            revision++
            corrections.trySend(if (stopped == null) TAKEN_OVER else null)
        }
        log?.takenOver()
        session.showTakenOver()
    }

    private suspend fun touched() {
        touchedAt = currentTimeMillis()
        handOver(acting = since(busyAt) < BUSY_MS)
    }

    /** The finger may still be there. */
    private val byHand get() = since(touchedAt) < BY_HAND_MS

    fun cancel() {
        synchronized(control) {
            isStopped = true
            execution?.cancel()
        }
    }

    suspend fun run(
        goal: String,
        onProgress: (SessionProgress) -> Unit,
    ): SessionResult =
        supervisorScope {
            val work =
                async(start = CoroutineStart.LAZY) {
                    report = onProgress
                    startNanos = nanoTime()
                    progress(SessionPhase.CONNECTING, "正在连接手机屏幕…")
                    commands = SkydiveCommands(session.connect(goal), localActions = session.abilities.localActions)
                    connected = true
                    progress(SessionPhase.LISTENING, idle)
                    coroutineScope {
                        val video =
                            launch {
                                session.stream()
                                throw SkydiveFailure("屏幕画面已中断。")
                            }
                        val hands =
                            launch {
                                for (touch in session.touches) touched()
                            }
                        try {
                            var result: SessionResult? = null
                            while (result == null) {
                                result =
                                    select {
                                        // First: what follows was decided on pictures of the new size.
                                        session.turns.onReceive {
                                            turned(it)
                                            null
                                        }
                                        corrections.onReceive { correction ->
                                            steer(correction)
                                            null
                                        }
                                        session.notices.onReceive { text ->
                                            // Not a correction from the user: commands under way stay valid.
                                            append(text)
                                            null
                                        }
                                        session.events.onReceive { receive(Json.parseToJsonElement(it).jsonObject) }
                                    }
                            }
                            result
                        } finally {
                            hands.cancel()
                            video.cancel()
                        }
                    }
                }
            synchronized(control) {
                check(execution == null)
                execution = work
                if (isStopped) work.cancel()
            }
            try {
                work.await()
            } catch (_: CancellationException) {
                currentCoroutineContext().ensureActive()
                when {
                    !isStopped -> failure("Taku Live 连接超时。")
                    connected -> result(SessionOutcome.COMPLETED, "会话结束，$inputSummary。")
                    else -> result(SessionOutcome.CANCELLED, "Taku Live 已停止。")
                }
            } catch (_: SkydiveDisconnected) {
                disconnected()
            } catch (_: ClosedReceiveChannelException) {
                disconnected()
            } catch (error: SkydiveFailure) {
                failure(checkNotNull(error.message))
            } catch (_: Exception) {
                failure("屏幕连接失败，请检查网络和屏幕权限。")
            } finally {
                corrections.close()
                withContext(NonCancellable) {
                    work.cancelAndJoin()
                    session.close()
                }
            }
        }

    private fun result(
        outcome: SessionOutcome,
        summary: String,
    ) = if (uncertain) {
        SessionResult(
            SessionOutcome.UNKNOWN,
            "操作结果未确认，请先检查手机画面再重试。",
            effects,
            steps.toList(),
            latestReply,
        )
    } else if (outcome == SessionOutcome.COMPLETED && effects == 0 && answers == 0 && serviceLabels == 0 && drawings == 0) {
        val detail =
            session.streamProblem?.let { "$it." } ?: if (skippedDrawings > 0) "无法显示标注。" else "未收到回复。"
        SessionResult(outcome, "$summary $detail", effects, steps.toList(), latestReply)
    } else {
        SessionResult(outcome, summary, effects, steps.toList(), latestReply)
    }

    private fun failure(reason: String) =
        result(
            SessionOutcome.FAILED,
            if (effects > 0) "$reason 先前的 $effects 次操作可能已改变屏幕状态。" else reason,
        )

    private fun disconnected(event: JsonObject? = null): SessionResult {
        val reason = event?.code("reason")
        return when {
            event == null -> failure("Taku Live 已断开。")
            reason?.endsWith("_error") == true -> failure("服务端已断开会话（$reason）。")
            else -> result(SessionOutcome.COMPLETED, "服务端已结束会话${reason?.let { "（$it）" }.orEmpty()}，$inputSummary。")
        }
    }

    private fun JsonObject.code(vararg keys: String): String? {
        val source = obj("error") ?: this
        return keys.firstNotNullOfOrNull { key -> source.str(key)?.takeIf { it != "error" && CODE.matches(it) } }
    }

    private fun progress(
        phase: SessionPhase,
        message: String,
    ) = report(SessionProgress(phase, message, latestReply, steps.toList(), effects))

    private fun send(
        type: String,
        fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): String {
        val eventId = "evt_" + UUID.randomUUID().toString().replace("-", "")
        val event =
            buildJsonObject {
                put("event_id", eventId)
                put("type", type)
                fields()
            }.toString()
        if (event.toByteArray().size > 65536) throw SkydiveFailure("要发送的内容太长。")
        if (!session.send(event)) throw SkydiveDisconnected()
        return eventId
    }

    private fun append(text: String): String =
        send("input.text.append") {
            put("text", text)
            put("source", "typed")
            put("submission_id", UUID.randomUUID().toString())
        }

    private fun steer(text: String?) {
        commands.discardDrag()
        sentRevision++
        if (text == null) return progress(SessionPhase.LISTENING, idle)
        pending += append(text)
        busyAt = currentTimeMillis().takeIf { text != TAKEN_OVER }
        progress(SessionPhase.THINKING, "正在发送…")
    }

    /** Nothing that was aimed at the old picture may touch the new screen. */
    private fun turned(turn: ScreenTurn) {
        commands = SkydiveCommands(turn.display, localActions = session.abilities.localActions)
        lastInputNtpMillis = maxOf(lastInputNtpMillis, turn.at + NTP_EPOCH_MILLIS)
        // Not a correction from the user: the task goes on.
        turn.words?.let(::append)
    }

    private suspend fun receive(event: JsonObject): SessionResult? {
        when (event.str("type")) {
            "input.accepted" -> {
                if (pending.remove(event.str("client_event_id")) && pending.isEmpty()) {
                    progress(SessionPhase.THINKING, "已收到指令")
                }
            }

            "computer.safety.started" -> {
                checking = true
                progress(SessionPhase.THINKING, "正在检查操作…")
            }

            "computer.safety.finished" -> {
                if (event.str("outcome") == "blocked") {
                    val reason = "OpenAI 已阻止该操作，会话已停止。"
                    session.showStopReason(reason)
                    return failure(reason)
                }
                checking = false
            }

            "computer.commands" -> {
                return batch(event["updates"] as? JsonArray ?: return failure("收到无法识别的指令，会话已停止。"))
            }

            "annotations.clear" -> {
                session.draw(commands.clearInk().ink)
            }

            "computer.label.updated" -> {
                val text = event.displayText() ?: event.obj("label")?.displayText()
                if (text != null) serviceLabels++
                if (session.overlayProblem == null) session.showLabel(text)
                if (answers == 0 && text != null) {
                    latestReply = text
                    session.showReply(text)
                }
                spoken(text)
            }

            "error" -> {
                val code = event.code("code", "type", "reason")
                return failure("服务端报告会话出错${code?.let { "（$it）" }.orEmpty()}。")
            }

            "session.closed" -> {
                return disconnected(event)
            }
        }
        return null
    }

    private suspend fun batch(updates: JsonArray): SessionResult? {
        val results = mutableListOf<JsonObject>()
        var terminal: SessionResult? = null
        val precedingBatch = lastInputNtpMillis
        val previousEffects = effects
        val fresh = session.frameAfterInput
        var broken = false
        busyAt = currentTimeMillis()
        for (update in updates) {
            currentCoroutineContext().ensureActive()
            // It may have come down while the command before this one was being carried out.
            if (session.touches.tryReceive().isSuccess) touched()
            val item = update.jsonObject
            if (item.str("op") != "ready") continue
            val id = item.str("command_id")?.takeIf(String::isNotBlank) ?: return failure("收到无法识别的指令，会话已停止。")
            val previous = acknowledged[id]
            if (previous != null) {
                results += previous
                val worked = previous.str("status") == "succeeded"
                log?.executed(id, "repeated", worked, "already answered")
                if (!worked) broken = true
                continue
            }
            val command = item.obj("command") ?: return failure("收到无法识别的指令，会话已停止。")
            val sent = (item["input_video_capture_ntp_ms"] as? JsonPrimitive)?.longOrNull ?: 0
            val capture = if (sent > 0) session.phoneTime(sent - NTP_EPOCH_MILLIS) + NTP_EPOCH_MILLIS else 0
            val visibleSince = session.visibleSinceMillis
            if (lastVisibleSince != visibleSince) {
                commands.discardDrag()
                lastVisibleSince = visibleSince
            }
            val type = command.str("type").orEmpty()
            // For the log.
            var kind = type.removePrefix("computer.")
            var why: String? = null
            log?.started(id)
            val aimed = commands.needsFrame(command)
            // A tap can open another window. What follows it in the same batch goes to the focused field, not to coordinates.
            val stale =
                if (aimed) {
                    visibleSince == null || (capture > 0 && capture < maxOf(precedingBatch, visibleSince + NTP_EPOCH_MILLIS))
                } else {
                    // Ending the session needs no screen. What was planned together may arrive in pieces.
                    (!session.sharing && type != "computer.hangup") ||
                        (!commands.isOpen(command) && capture > 0 && capture < precedingBatch - PLAN_MS)
                }
            var succeeded = false
            val ready = !aimed || (fresh && previousEffects == effects)
            val drawing = type.isSkydiveDrawing()
            val current =
                if (drawing) {
                    visibleSince != null || command.displayText() != null || session.overlayProblem == null
                } else if (commands.isSpeech(command)) {
                    true
                } else {
                    !broken && ready && !stale
                }
            if (current && !checking && pending.isEmpty() && sentRevision == revision) {
                try {
                    val action = commands.parse(command)
                    succeeded = true
                    when (action) {
                        is ScreenCommand.Draw -> {
                            deliver(action.ink)
                        }

                        is ScreenCommand.Input -> {
                            session.moveCursor(commands.x, commands.y)
                            action.kind?.let { kind = it }
                            why = outdated(capture, sent).takeUnless { timely(capture, aimed) } ?: BY_HAND.takeIf { byHand } ?: late(capture, action.visual)
                            succeeded = why == null &&
                                act(kind, action.detail, visibleSince.takeIf { aimed }, action.visual) {
                                    session.perform(action.command)
                                }
                        }

                        is ScreenCommand.Open -> {
                            kind = "open"
                            why = BY_HAND.takeIf { byHand }
                            succeeded = why == null && act("open", "Open ${action.app}") { session.openApp(action.app) }
                        }

                        ScreenCommand.Devices -> {
                            kind = "devices"
                            session.note(session.abilities.devices)
                        }

                        is ScreenCommand.Handoff -> {
                            kind = "handoff"
                            why = BY_HAND.takeIf { byHand }
                            succeeded = why == null && act("handoff", "Transfer to ${action.target}") {
                                session.handoff(action.target, action.app, action.context)
                            }
                        }

                        is ScreenCommand.Say -> {
                            kind = SessionLog.SAY
                            why = say(action.text)
                        }

                        is ScreenCommand.Task -> {
                            kind = "task"
                            session.startTask(action.prompt)
                            steps += PhoneActionStep(steps.size + 1, "task", action.prompt, "ok", backend = session.backend)
                            session.note("The background agent has this task. Its answer will arrive as a message.")
                        }

                        is ScreenCommand.Recall -> {
                            kind = "recall"
                            session.recall(action.minutes)
                            steps += PhoneActionStep(steps.size + 1, "recall", "${action.minutes} min", "ok", backend = session.backend)
                            session.note("What was said is on its way as a message.")
                        }

                        is ScreenCommand.Home -> {
                            kind = "home"
                            session.note(session.home(action.ask))
                            steps += PhoneActionStep(steps.size + 1, "home", action.ask.toString(), "ok", backend = session.backend)
                        }

                        is ScreenCommand.Panel -> {
                            kind = "panel"
                            session.note(session.panel(action.ask))
                            steps += PhoneActionStep(steps.size + 1, "panel", (action.ask as? PanelAsk.Write)?.request ?: action.ask.toString(), "ok", backend = session.backend)
                        }

                        is ScreenCommand.Look -> {
                            kind = "look"
                            session.look(action.at)
                        }

                        is ScreenCommand.Wait -> {
                            val correction = withTimeoutOrNull(action.millis) { corrections.receiveCatching() }
                            if (correction != null) {
                                steer(correction.getOrNull())
                                succeeded = false
                                why = if (byHand) BY_HAND else CORRECTED
                            }
                        }

                        ScreenCommand.Move -> {
                            session.moveCursor(commands.x, commands.y)
                        }

                        ScreenCommand.Finished -> {
                            commands.releaseModifiers()
                            commands.discardDrag()
                        }

                        ScreenCommand.Hangup -> {
                            terminal = result(SessionOutcome.COMPLETED, "Taku Live 已结束会话，$inputSummary。")
                        }
                    }
                    if (!succeeded && why == null) why = "the window changed or the user said something else"
                } catch (error: SkydiveFailure) {
                    succeeded = false
                    why = error.message
                    terminal = failure(checkNotNull(error.message))
                } catch (error: IllegalArgumentException) {
                    succeeded = false
                    if (error is SkydiveLate) log?.late()
                    why = (error as? SkydiveRejected)?.reason ?: "not understood"
                    commands.discardDrag()
                    val shown = type.removePrefix("computer.").takeIf(CODE::matches) ?: "unrecognized"
                    val skipped = "Skipped $shown" + (error as? SkydiveRejected)?.let { ": ${it.reason}" }.orEmpty()
                    if (drawing) skippedDrawings++ else (error as? SkydiveRejected)?.let { session.note("Not done: ${it.reason}.") }
                    steps += PhoneActionStep(steps.size + 1, shown, skipped, "unsupported")
                    if (++unsupported >= UNSUPPORTED_LIMIT) {
                        terminal = failure("连续 $UNSUPPORTED_LIMIT 个操作无法在这台手机上执行，会话已停止。")
                    } else if (!drawing || command.displayText() == null) {
                        progress(SessionPhase.LISTENING, skipped)
                    }
                }
                if (succeeded) unsupported = 0
            } else {
                commands.discardDrag()
                if (drawing) skippedDrawings++
                why =
                    when {
                        checking -> "the service was still checking"
                        byHand -> BY_HAND
                        pending.isNotEmpty() || sentRevision != revision -> CORRECTED
                        broken -> "an earlier command did not work"
                        !ready -> "no new picture since the last action"
                        stale && session.sharing && visibleSince != null -> outdated(capture, sent)
                        else -> "the screen is not shared right now"
                    }
            }
            // It began just after the finger came down.
            if (why == BY_HAND) handOver(acting = true)
            log?.executed(id, kind, succeeded, why)
            if (!succeeded) broken = true
            val receipt =
                buildJsonObject {
                    put("command_id", id)
                    put("status", if (succeeded) "succeeded" else "failed")
                    put("timestamp", (nanoTime() - startNanos) / 1000)
                    // The service ends the session with invalid_event when a receipt has any other field. What else
                    // there is to say goes into the pictures, see [SkydiveSession.note].
                    if (!succeeded) put("code", "execution_failed")
                }
            acknowledged[id] = receipt
            results += receipt
            if (terminal != null) break
        }
        if (results.isNotEmpty()) {
            send("computer.command.results") {
                put("results", JsonArray(results))
                put("held_modifiers", JsonArray(commands.heldModifiers.map(::JsonPrimitive)))
            }
        }
        return terminal
    }

    /** Drawing makes no sound: only `@taku say` does. */
    private suspend fun deliver(ink: SkydiveInk) {
        val mark = ink as? SkydiveInk.Mark
        mark?.label?.let {
            answers++
            latestReply = it
            session.showReply(it)
            spoken(it)
        }
        if (mark != null) {
            session.overlayProblem?.let {
                if (mark.label != null) return
                throw SkydiveRejected(it)
            }
        }
        session.draw(ink)?.let { throw SkydiveRejected(it) }
        if (mark != null) drawings++
    }

    /** Returns why it was shown instead, or null. */
    private suspend fun say(text: String): String? {
        val problem = session.speak(text)
        if (problem != null) {
            // The user still gets the answer, in the usual place for an unplaced label.
            deliver(commands.label(text))
            return problem
        }
        answers++
        latestReply = text
        spoken(text)
        return null
    }

    /** The model decided on what it saw at [capture]. Later steps of a batch wait for focus and may take a little longer. */
    private fun timely(
        capture: Long,
        aimed: Boolean,
    ): Boolean {
        if (!session.requiresFrameTime) return true
        val now = currentTimeMillis() + NTP_EPOCH_MILLIS
        return capture > 0 && capture in (now - session.aimedWithinMs * if (aimed) 1 else 3)..now + CaptureClock.SLACK_MS
    }

    /** With what it takes to tell from the log alone whether the connection or a clock was to blame. [sent] by the service. */
    private fun outdated(
        capture: Long,
        sent: Long,
    ): String {
        if (sent == 0L) return "$OUTDATED (it came without a time)"
        val now = currentTimeMillis()
        return "$OUTDATED (capture=${capture - NTP_EPOCH_MILLIS} now=$now delta_ms=${now + NTP_EPOCH_MILLIS - capture} service_behind_ms=${capture - sent})"
    }

    /** The model gets the reason with a new picture, and decides again. */
    private suspend fun late(
        capture: Long,
        visual: InputVisual?,
    ): String? {
        val reason = visual?.let { session.late(capture - NTP_EPOCH_MILLIS, it.from) } ?: return null
        log?.late()
        session.note("Not done: $reason. Look at the new picture.")
        return reason
    }

    /** [expectedWindow] ties a touch to the window it was aimed at. */
    private suspend fun act(
        kind: String,
        detail: String,
        expectedWindow: Long? = null,
        visual: InputVisual? = null,
        run: suspend () -> Unit,
    ): Boolean {
        fun valid() = if (expectedWindow == null) session.sharing else session.visibleSinceMillis == expectedWindow
        currentCoroutineContext().ensureActive()
        val rev = sentRevision
        progress(SessionPhase.ACTING, detail)
        val before = nanoTime()
        var status = "outcome_unknown"
        try {
            withContext(NonCancellable) {
                if (isStopped || rev != revision || !valid()) {
                    status = "not_dispatched"
                    return@withContext
                }
                visual?.let { session.showInput(it) }
                // Visual feedback may suspend. Re-check the originating window before dispatch.
                if (isStopped || rev != revision || !valid()) {
                    status = "not_dispatched"
                    return@withContext
                }
                uncertain = true
                run()
                uncertain = false
                lastInputNtpMillis = currentTimeMillis() + NTP_EPOCH_MILLIS
                effects++
                status = "ok"
            }
            return status == "ok"
        } catch (error: SkydiveFailure) {
            uncertain = false
            status = "not_dispatched"
            throw error
        } catch (error: SkydiveRejected) {
            // The caller records why.
            uncertain = false
            status = "rejected"
            throw error
        } finally {
            if (status != "rejected") {
                steps +=
                    PhoneActionStep(
                        number = steps.size + 1,
                        kind = kind,
                        detail = detail,
                        status = status,
                        durationMs = (nanoTime() - before) / 1_000_000,
                        backend = session.backend,
                    )
            }
            progress(SessionPhase.LISTENING, idle)
        }
    }

    private fun spoken(text: String?) {
        val line = text?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() } ?: return
        progress(SessionPhase.LISTENING, if (line.length > SPOKEN_LIMIT) line.take(SPOKEN_LIMIT - 1) + "…" else line)
    }

    private companion object {
        const val NTP_EPOCH_MILLIS = 2_208_988_800_000L
        const val UNSUPPORTED_LIMIT = 20
        const val SPOKEN_LIMIT = 160

        // For the log.
        const val OUTDATED = "the picture was too old"
        const val CORRECTED = "the user said something else"
        const val BY_HAND = "the user is touching the screen"

        /** How long after one action the next may still come from the same picture, if it goes to the focused field. */
        const val PLAN_MS = 2_000L

        /** Between two touches of somebody who is using the phone. */
        const val BY_HAND_MS = 1_500L

        /** Between two actions of a service that does not say when it has finished. */
        const val BUSY_MS = 8_000L

        /** For a model that decides by itself when to act. */
        const val TAKEN_OVER =
            "[Taku] The user has just touched the screen and is using the phone by hand. Drop what you were doing, even if it " +
                "is not finished. Do not tap, swipe, type or open anything until the user asks you again."
        val CODE = Regex("[A-Za-z0-9_.:-]{1,64}")
    }
}
