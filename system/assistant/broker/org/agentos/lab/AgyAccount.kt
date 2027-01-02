package org.agentos.lab

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONArray
import org.json.JSONObject

/** agy owns Google OAuth. Only the pending login call may retrieve the browser challenge.
 * No credentials, challenge or submitted code enter the registry, task history or logs. */
internal class AgyAccount(
    private val registry: RuntimeRegistry,
    private val launch: (String) -> Process = { RuntimeHostClient.start(AgyProtocol.ID, it) },
    private val discover: (RuntimeProfile) -> List<String> = ::discoverModels,
    private val timeoutMs: Long = TimeUnit.MINUTES.toMillis(10),
) {
    private class Attempt(val process: Process, val kind: String) {
        var phase = if (kind == "login") "starting" else "verifying"
        var url: String? = null
        var plans = emptyList<Int>()
    }
    private var active: Attempt? = null
    private var failure: String? = null

    @Synchronized fun busy(id: String) = id == AgyProtocol.ID && active != null

    @Synchronized fun status(challenge: Boolean = false): JSONObject {
        val account = registry.accountStatus(AgyProtocol.ID)
        val sub = account.getJSONObject("subscription")
        active?.let {
            sub.put("phase", it.phase).put("operation", it.kind)
            if (it.phase == "plan_required") sub.put("plans", JSONArray(it.plans))
            if (challenge && it.phase == "pending") sub.put("url", it.url)
        }
        failure?.let {
            sub.put("phase", if (it == "AGY_SIGN_IN_REQUIRED") "reauth_required" else "failed").put("error", it)
        }
        return account
    }

    @Synchronized fun begin(profile: RuntimeProfile, kind: String): JSONObject {
        if (kind.startsWith("plan:")) {
            val attempt = active?.takeIf { it.phase == "plan_required" } ?: throw IOException("INVALID_ARGUMENT")
            val plan = attempt.plans.singleOrNull { kind == "plan:$it" } ?: throw IOException("INVALID_ARGUMENT")
            return send(attempt, plan.toString())
        }
        if (kind !in setOf("login", "status", "logout")) throw IOException("INVALID_ARGUMENT")
        if (!registry.isInstalled(profile)) throw IOException("RUNTIME_NOT_INSTALLED")
        active?.let {
            if (it.kind == kind) return status(kind == "login")
            throw IOException("TASKS_RUNNING")
        }
        val attempt = Attempt(launch(kind), kind)
        active = attempt
        failure = null
        val worker = thread(isDaemon = true, name = "agy-oauth") { run(attempt, profile) }
        thread(isDaemon = true, name = "agy-oauth-timeout") {
            worker.join(timeoutMs)
            synchronized(this) {
                if (active === attempt) {
                    active = null
                    failure = "AGY_LOGIN_TIMEOUT"
                    runCatching { attempt.process.destroy() }
                }
            }
        }
        return status(kind == "login")
    }

    @Synchronized fun submit(code: String): JSONObject {
        val attempt = active?.takeIf { it.phase == "pending" } ?: throw IOException("AGY_LOGIN_FAILED")
        if (code.isBlank() || code.length > 4096 || code.any { it.isISOControl() || it.isWhitespace() })
            throw IOException("INVALID_ARGUMENT")
        return send(attempt, code)
    }

    private fun send(attempt: Attempt, answer: String): JSONObject {
        attempt.phase = "verifying"
        attempt.url = null
        attempt.plans = emptyList()
        try {
            // Keep stdin open. The CLI may still need an explicit quota selection.
            attempt.process.outputStream.apply { write((answer + "\n").toByteArray()); flush() }
        } catch (_: Exception) {
            cancel()
            throw IOException("AGY_LOGIN_FAILED")
        }
        return status()
    }

    @Synchronized fun expired() {
        if (active != null) return
        failure = "AGY_SIGN_IN_REQUIRED"
        registry.clearAccount(AgyProtocol.ID)
    }

    @Synchronized fun cancel(): JSONObject {
        if (active?.kind == "logout") throw IOException("TASKS_RUNNING")
        val old = active
        active = null
        failure = null
        runCatching { old?.process?.destroy() }
        return status()
    }

    private fun run(attempt: Attempt, profile: RuntimeProfile) {
        val process = attempt.process
        var signedOut = false
        val result = runCatching {
            val plans = linkedSetOf<Int>()
            readLoginOutput(process) { line ->
                if ("not signed in" in line.lowercase()) signedOut = true
                if (attempt.kind == "login") synchronized(this) {
                    if (active !== attempt) return@synchronized
                    if (attempt.phase == "starting") AgyProtocol.googleChallenge(line)?.let { url ->
                        attempt.url = url
                        attempt.phase = "pending"
                    }
                    if (attempt.phase == "verifying") {
                        if (line.contains("Select a plan", ignoreCase = true)) plans.clear()
                        AgyProtocol.quotaPlan(line)?.let(plans::add)
                        if (line.contains("Enter plan number", ignoreCase = true)) {
                            if (plans.isEmpty()) throw IOException("AGY_PLAN_UNSUPPORTED")
                            attempt.plans = plans.toList()
                            attempt.phase = "plan_required"
                            plans.clear()
                        }
                    }
                }
            }
            val code = process.waitFor()
            if (code != 0) throw IOException(when {
                attempt.kind == "status" && code == 1 && signedOut -> "AGY_SIGN_IN_REQUIRED"
                attempt.kind == "login" -> "AGY_LOGIN_FAILED"
                else -> "AGY_UNAVAILABLE"
            })
            synchronized(this) {
                if (active !== attempt) return
                attempt.url = null
                attempt.phase = "verifying"
            }
            if (attempt.kind == "logout") emptyList() else discover(profile)
        }
        runCatching { process.destroy() }
        synchronized(this) {
            if (active !== attempt) return
            active = null
            runCatching {
                val ids = result.getOrThrow()
                if (attempt.kind == "logout") registry.clearAccount(AgyProtocol.ID)
                else registry.connectAgy(ids)
            }.onFailure { error ->
                failure = error.message?.takeIf { it in ERRORS } ?: "AGY_UNAVAILABLE"
                if (failure == "AGY_SIGN_IN_REQUIRED") runCatching { registry.clearAccount(AgyProtocol.ID) }
            }
        }
    }

    // The plan prompt has no trailing newline. A readLine loop would block until timeout.
    private fun readLoginOutput(process: Process, onLine: (String) -> Unit) {
        process.inputStream.bufferedReader().use { input ->
            val line = StringBuilder()
            var size = 0
            while (true) {
                val next = input.read()
                if (++size > 65536) throw IOException("AGY_LOGIN_FAILED")
                if (next < 0 || next == 10 || next == 13) {
                    if (line.isNotEmpty()) onLine(line.toString())
                    if (next < 0) return
                    line.clear()
                } else {
                    line.append(next.toChar())
                    if (next == 58 && line.contains("Enter plan number", ignoreCase = true)) {
                        onLine(line.toString())
                        line.clear()
                    }
                }
            }
        }
    }

    companion object {
        private val ERRORS = setOf("AGY_PLAN_UNSUPPORTED", "AGY_LOGIN_FAILED", "AGY_SIGN_IN_REQUIRED", "AGY_MODEL_LIST_UNAVAILABLE",
            "AGY_MODEL_UNAVAILABLE", "AGY_MODEL_FORBIDDEN", "AGY_QUOTA_EXCEEDED", "AGY_SESSION_UNSUPPORTED", "AGY_MCP_UNSUPPORTED")
        private fun discoverModels(profile: RuntimeProfile): List<String> {
            val probe = AcpAgentRuntime(profile, "", RuntimeEvents { }, diagnostic = true)
            try {
                probe.initialize()
                probe.createSession("", AgyProtocol.WORK, null)
                return probe.agyCatalog.ids
            } finally {
                probe.close()
            }
        }
    }
}
