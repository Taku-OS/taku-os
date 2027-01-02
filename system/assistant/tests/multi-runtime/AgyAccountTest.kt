package org.agentos.lab

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** Real process pipes, no network. The CLI fixture never handles a real Google account. */
internal object AgyAccountTest {
    private const val ID = "agy"
    private const val CHALLENGE = "https://accounts.google.com/o/oauth2/auth?client_id=fixture" +
        "&state=fixture-state&code_challenge=fixture-challenge&redirect_uri=https%3A%2F%2Fantigravity.google%2Fcallback"
    private const val CODE = "fixture-submitted-code"
    private const val SESSION = "fixture-remote-session"

    fun run() {
        testProtocol()
        val root = Files.createTempDirectory("agy-account").toFile()
        try { testAccount(root) } finally { root.deleteRecursively() }
        println("agy account passed: OAuth challenge isolation, quota consent, cancel, retry, timeout, catalog, model selection, task ownership")
    }

    private fun expect(code: String, block: () -> Unit) {
        val error = runCatching(block).exceptionOrNull()
        check(error is IOException && error.message == code) { "Expected $code" }
    }

    private fun assertRedacted(value: String) {
        for (marker in listOf("accounts.google.com", "fixture-state", "fixture-challenge", CODE, SESSION))
            check(!value.contains(marker)) { "Private agy data leaked" }
    }

    private fun testProtocol() {
        val methods = AgyProtocol.authMethods()
        check(methods.length() == 1 && methods.getJSONObject(0).getString("id") == "oauth-personal")
        check(AgyProtocol.googleChallenge("Sign in: $CHALLENGE\n") == CHALLENGE)
        for (wrong in listOf(CHALLENGE.replace("https:", "http:"), CHALLENGE.replace(".com/", ".com.invalid/"),
            CHALLENGE.replace("antigravity.google", "other.invalid"), CHALLENGE + "&state=other",
            CHALLENGE.replace("antigravity.google", "other.invalid%40antigravity.google"),
            CHALLENGE.replace("/auth?", "/other?"), CHALLENGE.replace("code_challenge", "wrong"), "$CHALLENGE#fragment")) {
            check(AgyProtocol.googleChallenge(wrong) == null)
        }
        for ((message, code) in mapOf("quota exceeded" to "AGY_QUOTA_EXCEEDED",
            "permission_denied" to "AGY_MODEL_FORBIDDEN", "model not found" to "AGY_MODEL_UNAVAILABLE",
            "invalid_grant" to "AGY_SIGN_IN_REQUIRED", "connection reset" to "AGY_UNAVAILABLE")) {
            check(AgyProtocol.failure(JSONObject().put("message", "$message $CODE")) == code)
        }
        check(AgyProtocol.failure(JSONObject().put("code", -32000)) == "AGY_SIGN_IN_REQUIRED")
        val first = AgyProtocol.catalog(JSONObject("""{"models":{"currentModelId":"b","availableModels":[
            {"modelId":"a"},{"modelId":"a"},{"modelId":"b"},{"modelId":"bad id"},
            {"modelId":"retired","disabled":true},{"modelId":"denied","available":false}]}}"""))
        check(first.ids == listOf("b", "a") && first.current == "b" && first.option == null)
        first.select(SESSION, "b") { _, _ -> error("reselected current model") }
        expect("AGY_MODEL_UNAVAILABLE") { first.select(SESSION, "retired") { _, _ -> error("selected retired model") } }
        var calls = 0
        first.select(SESSION, "a") { method, params ->
            check(method == "session/set_model" && params.getString("modelId") == "a" && params.getString("sessionId") == SESSION)
            calls++
            JSONObject()
        }
        fun grouped(selected: String) = JSONObject("""{"configOptions":[
            {"id":"choice","type":"select","category":"model","currentValue":"$selected",
            "options":[{"group":"available","options":[{"value":"a"},{"value":"b"}]}]}]}""")
        val second = AgyProtocol.catalog(grouped("a"))
        check(second.ids == listOf("a", "b") && second.option == "choice")
        second.select(SESSION, "b") { method, params ->
            check(method == "session/set_config_option" && params.getString("configId") == "choice")
            check(params.getString("value") == "b" && params.getString("sessionId") == SESSION)
            calls++
            grouped("b")
        }
        check(calls == 2)
        expect("AGY_MODEL_UNAVAILABLE") { second.select(SESSION, "b") { _, _ -> grouped("a") } }
        val tooMany = JSONArray().apply { repeat(257) { put(JSONObject().put("id", "a$it")) } }
        expect("AGY_MODEL_LIST_UNAVAILABLE") { AgyProtocol.catalog(JSONObject().put("models", tooMany)) }
    }

    private fun testAccount(root: File) {
        var installed = false
        fun registry(host: Boolean = true) = RuntimeRegistry(root, File(root, "private"), hosted = false,
            managed = { it.id == ID }, hostInstalled = { it == ID && installed }, agyHosted = host,
            hasOpenCodeLauncher = true, openCodeHosted = true)
        val registry = registry()
        val profile = registry.profile(ID)!!
        check(profile.builtIn && !profile.useMagpie && profile.command == RuntimeRegistry.AGY_COMMAND)
        check(profile.args.isEmpty() && profile.transport == RuntimeProfile.TRANSPORT_ACP_STDIO)
        check(registry.profile("opencode")!!.useMagpie && registry.activeRuntimeId() == "codex")
        check(registry(host = false).profile(ID) == null)
        check(RuntimeRegistry.providerForRuntime(ID) == "google" && RuntimeRegistry.subscriptionLabelForRuntime(ID) == "Google")
        check(RuntimeRegistry.supportsSubscription(ID))
        expect("AGY_MODEL_LIST_UNAVAILABLE") { registry.connectAgy(emptyList()) }
        expect("AGY_MODEL_LIST_UNAVAILABLE") { registry.connectAgy(listOf("contains spaces")) }
        val codex = registry.accountStatus("codex").toString()
        val original = UUID.randomUUID().toString()
        registry.saveThreadMeta(original, "codex", "legacy")
        for (name in listOf(ID, "acp:other", "claude")) {
            expect("INVALID_RUNTIME_CONFIG") {
                registry.configure(JSONObject().put("id", name).put("command", "/system_ext/bin/./agy-acp")
                    .put("transport", RuntimeProfile.TRANSPORT_ACP_STDIO), null)
            }
        }
        val codeOnly = """printf '%s\n' '$CHALLENGE' >&2
            IFS= read -r answer && [ "${'$'}answer" = '$CODE' ] || exit 1"""
        // A real CLI prompt has no trailing newline. It waits on the same input
        // pipe as the code, and must not succeed unless the user selects "1".
        fun withPlan(label: String) = """$codeOnly
            printf '%s\n' 'Select a plan for AI:' '1. $label' >&2
            printf '%s' 'Enter plan number (1-1 or q to quit): ' >&2
            IFS= read -r plan && [ "${'$'}plan" = '1' ] || exit 1"""
        var login = codeOnly
        var status = "exit 0"
        var models = listOf("a", "b")
        var starts = 0
        fun account(timeout: Long = 5000) = AgyAccount(registry, launch = { method ->
            starts++
            val script = when (method) {
                "login" -> login
                "status" -> status
                "logout" -> "exit 0"
                else -> error("Unexpected account operation")
            }
            ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true).start()
        }, discover = { check(it.id == ID); models }, timeoutMs = timeout)
        fun waitFor(test: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (!test()) {
                check(System.nanoTime() < deadline) { "agy account did not settle" }
                Thread.sleep(10)
            }
        }
        val account = account()
        fun subscription() = account.status().getJSONObject("subscription")
        fun finish() {
            waitFor { !account.busy(ID) }
            assertRedacted(account.status(true).toString())
            assertRedacted(registry.allAccountStatuses().toString())
            root.walkTopDown().filter { it.isFile && it.parentFile?.name != "threads" }.forEach { assertRedacted(it.readText()) }
        }
        fun begin() {
            account.begin(profile, "login")
            waitFor { subscription().getString("phase") == "pending" }
            check(account.busy(ID) && !account.busy("codex"))
            check(account.status(true).getJSONObject("subscription").getString("url") == CHALLENGE)
            assertRedacted(account.status().toString())
            assertRedacted(registry.allAccountStatuses().toString())
        }
        expect("RUNTIME_NOT_INSTALLED") { account.begin(profile, "login") }
        expect("RUNTIME_NOT_INSTALLED") { registry.setActive(ID) }
        installed = true
        expect("AGY_SIGN_IN_REQUIRED") { registry.setActive(ID) }
        expect("INVALID_ARGUMENT") { account.begin(profile, "unsupported") }
        expect("INVALID_ARGUMENT") { account.begin(profile, "plan:1") }
        begin()
        expect("INVALID_ARGUMENT") { account.begin(profile, "plan:1") }
        account.begin(profile, "login")
        check(starts == 1)
        expect("TASKS_RUNNING") { account.begin(profile, "status") }
        for (value in listOf("", "line\nbreak", "two words", "x".repeat(4097))) {
            expect("INVALID_ARGUMENT") { account.submit(value) }
        }
        account.cancel()
        finish()
        expect("AGY_LOGIN_FAILED") { account.submit(CODE) }
        check(!account.status().getBoolean("configured"))
        val short = account(150)
        short.begin(profile, "login")
        waitFor { !short.busy(ID) }
        check(short.status(true).getJSONObject("subscription").getString("error") == "AGY_LOGIN_TIMEOUT")
        assertRedacted(short.status(true).toString())
        begin()
        account.submit("incorrect")
        finish()
        check(subscription().getString("error") == "AGY_LOGIN_FAILED")

        login = withPlan("Antigravity quota (paid billing)")
        begin()
        account.submit(CODE)
        finish()
        check(subscription().getString("error") == "AGY_PLAN_UNSUPPORTED" && !account.status().getBoolean("configured"))
        expect("INVALID_ARGUMENT") { account.begin(profile, "plan:1") }

        login = withPlan("Antigravity quota")
        fun awaitChoice() {
            begin()
            assertRedacted(account.submit(CODE).toString())
            waitFor { subscription().getString("phase") == "plan_required" || !account.busy(ID) }
            check(account.busy(ID) && !account.status().getBoolean("configured"))
            val plans = subscription().getJSONArray("plans")
            check(plans.length() == 1 && plans.get(0) == 1)
            assertRedacted(account.status(true).toString())
            check(registry.activeRuntimeId() == "codex")
        }
        awaitChoice()
        account.cancel()
        finish()
        expect("INVALID_ARGUMENT") { account.begin(profile, "plan:1") }
        check(!subscription().has("plans") && !account.status().getBoolean("configured"))
        awaitChoice()
        val attempts = starts
        for (invalid in listOf("plan:", "plan:0", "plan:2", "plan:01", "plan:q", "plan:1\n2")) {
            expect("INVALID_ARGUMENT") { account.begin(profile, invalid) }
        }
        check(subscription().getString("phase") == "plan_required")
        assertRedacted(account.begin(profile, "plan:1").toString())
        finish()
        check(starts == attempts && !subscription().has("plans"))
        expect("INVALID_ARGUMENT") { account.begin(profile, "plan:1") }
        // The remaining sign-ins exercise the ordinary single-code path.
        login = codeOnly
        check(subscription().getBoolean("connected") && account.status().getString("directModel") == "a")
        check(registry.activeRuntimeId() == "codex")
        check(registry.setActive(ID).id == ID)
        val thread = UUID.randomUUID().toString()
        registry.saveThreadMeta(thread, ID, SESSION)
        val task = File(root, "1001").apply { mkdir() }
        val turn = RuntimeManager.ActiveAcpTurn(task, ID, thread, SESSION, "turn")
        val request = JSONObject().put("id", task.name).put("conversationId", thread)
        turn.bind(request, "1.6.5", "a")
        check(runCatching { turn.bind(request, "1.6.5", "a") }.isFailure)
        val info = JSONObject(File(task, "runtime-info.json").readText())
        check(info.getString("runtimeId") == ID && info.getString("model") == "a" &&
            info.getString("taskId") == task.name && info.getString("threadId") == thread &&
            info.getString("runtime") == "agy-1.6.5")
        assertRedacted(info.toString())

        fun choice(model: String) = JSONObject().put("connectionMode", "direct")
            .put("authKind", "subscription").put("directModel", model)
        for (field in listOf("apiKey", "baseUrl", "magpieModel", "goModel", "authMode")) {
            expect("UNSUPPORTED_RUNTIME_CAPABILITY") { registry.saveAccount(ID, choice("a").put(field, "unused")) }
        }
        expect("AGY_MODEL_UNAVAILABLE") { registry.saveAccount(ID, choice("missing")) }
        val before = registry.decisionRevision()
        registry.saveAccount(ID, choice("b"))
        check(registry.decisionRevision() > before && registry().accountStatus(ID).getString("directModel") == "b")
        status = "echo 'connection failed' >&2; exit 1"
        account.begin(profile, "status")
        finish()
        check(subscription().getString("error") == "AGY_UNAVAILABLE" && account.status().getString("directModel") == "b")
        status = "exit 0"
        models = listOf("a")
        account.begin(profile, "status")
        finish()
        check(subscription().getString("error") == "AGY_MODEL_UNAVAILABLE" && account.status().getString("directModel").isEmpty())
        expect("AGY_MODEL_UNAVAILABLE") { registry.setActive(ID) }
        registry.saveAccount(ID, choice("a"))
        check(registry.setActive(ID).id == ID)
        status = "echo 'Error: not signed in' >&2; exit 1"
        account.begin(profile, "status")
        finish()
        check(subscription().getString("phase") == "reauth_required" && !account.status().getBoolean("configured"))
        begin()
        account.submit(CODE)
        finish()
        account.expired()
        check(!account.status().getBoolean("configured") && subscription().getString("phase") == "reauth_required")
        begin()
        account.submit(CODE)
        finish()
        check(account.status().getBoolean("configured"))
        account.begin(profile, "logout")
        finish()
        check(!account.status().getBoolean("configured") && registry.readApiKey(ID).isEmpty())
        expect("AGY_SIGN_IN_REQUIRED") { registry.saveAccount(ID, choice("a")) }
        installed = false
        val restored = registry(host = false)
        check(restored.activeRuntimeId() == ID && !restored.isInstalled(restored.profile(ID)!!))
        check(restored.threadRuntimeId(thread) == ID && restored.threadRemoteSessionId(thread) == SESSION)
        check(restored.threadRuntimeId(original) == "codex" && restored.threadRemoteSessionId(original) == "legacy")
        check(restored.accountStatus("codex").toString() == codex)
    }
}
