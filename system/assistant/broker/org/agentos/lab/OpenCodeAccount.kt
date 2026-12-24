package org.agentos.lab

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.agentos.lab.RuntimeRegistry.Companion.isLocalOpenCode
import org.json.JSONArray
import org.json.JSONObject

/** The CLI owns OAuth, refresh and workspace selection. Only a temporary user challenge
 * crosses the UI bridge. Login must not replace the current route until Go models exist. */
internal class OpenCodeAccount(
    private val registry: RuntimeRegistry,
    private val launch: (RuntimeProfile, String, String) -> Process = ::startCli,
) {
    private class Attempt(var process: Process) {
        @Volatile var code = ""
        @Volatile var url = ""
        @Volatile var phase = "starting"
    }
    private val attempts = mutableMapOf<String, Attempt>()
    // A background CLI sign-out. A new sign-in waits until it is done so the CLI never
    // revokes a credential created after Reset.
    private val signingOut = mutableSetOf<String>()

    @Synchronized
    fun busy(id: String) = id in signingOut || attempts[id]?.phase?.let { it != "failed" } == true

    @Synchronized
    fun status(id: String): JSONObject {
        val account = registry.accountStatus(id)
        val attempt = attempts[id] ?: return account
        val phase = attempt.phase
        account.getJSONObject("subscription").put("phase", phase)
            .put("url", if (phase == "pending") attempt.url else "")
            .put("code", if (phase == "pending") attempt.code else "")
        return account
    }

    @Synchronized
    fun login(profile: RuntimeProfile): JSONObject {
        val id = profile.id
        if (busy(id)) return status(id)
        if (status(id).getJSONObject("subscription").optBoolean("connected")) return refreshModels(profile)
        val attempt = Attempt(launch(profile, "login", ""))
        attempts[id] = attempt
        thread(isDaemon = true, name = "opencode-device-login") {
            val result = runCatching {
                val challenge = Challenge()
                output(attempt.process, 900) { line ->
                    if (attempt.phase == "starting" && challenge.accept(line)) {
                        attempt.code = challenge.code
                        attempt.url = challenge.url
                        attempt.phase = "pending"
                    }
                }
                if (attempt.phase != "pending") throw IOException("ACCOUNT_LOGIN_FAILED")
                synchronized(this) {
                    if (attempts[id] !== attempt) return@thread
                    attempt.phase = "verifying"
                    attempt.process = launch(profile, "models", "")
                }
                goModels(attempt.process)
            }
            synchronized(this) {
                if (attempts[id] === attempt) {
                    if (runCatching { registry.connectGo(id, result.getOrThrow()) }.isSuccess) attempts.remove(id)
                    else attempt.phase = "failed"
                }
            }
        }
        return status(id)
    }

    /** Already signed in: refresh the Go catalog in place, never switching the selected route. */
    private fun refreshModels(profile: RuntimeProfile): JSONObject {
        val id = profile.id
        val attempt = Attempt(launch(profile, "models", "")).apply { phase = "verifying" }
        attempts[id] = attempt
        thread(isDaemon = true, name = "opencode-go-models") {
            val models = runCatching { goModels(attempt.process) }
            synchronized(this) {
                if (attempts[id] !== attempt) return@thread
                if (runCatching { registry.refreshGoModels(id, models.getOrThrow()) }.isSuccess) attempts.remove(id)
                else attempt.phase = "failed"
            }
        }
        return status(id)
    }

    @Synchronized
    fun cancel(id: String) {
        attempts.remove(id)?.let { runCatching { it.process.destroy() } }
    }

    /**
     * Reset: decide here, revoke the CLI's OAuth sessions in the background. The caller clears the
     * stored account right away, so a missing runtime or unexpected CLI output can't keep a key,
     * and no broker lock waits on the CLI.
     */
    fun logout(profile: RuntimeProfile) {
        val id = profile.id
        synchronized(this) {
            cancel(id)
            val account = registry.accountStatus(id)
            // A cancelled sign-in can leave a CLI session before the catalog is available.
            if (!account.getJSONObject("subscription").optBoolean("connected") && !registry.isInstalled(profile)) return
            if (!signingOut.add(id)) return
        }
        thread(isDaemon = true, name = "opencode-logout") {
            try {
                revoke(profile)
            } catch (failure: Exception) {
                System.err.println("OpenCode CLI sign-out incomplete: " + failure.javaClass.simpleName)
            } finally {
                synchronized(this) { signingOut.remove(id) }
            }
        }
    }

    private fun revoke(profile: RuntimeProfile) {
        val text = StringBuilder()
        output(launch(profile, "status", ""), 20) { text.append(it) }
        val providers = JSONArray(text.toString())
        for (i in 0 until providers.length()) {
            val provider = providers.optJSONObject(i) ?: continue
            if (provider.optString("id") != "opencode") continue
            val connections = provider.optJSONArray("connections") ?: continue
            for (j in 0 until connections.length()) {
                val item = connections.optJSONObject(j) ?: continue
                if (item.optString("method") != "oauth") continue
                val credential = item.optString("id")
                if (!Regex("cred_[A-Za-z0-9_-]{1,128}").matches(credential)) continue
                output(launch(profile, "logout", credential), 20) {}
            }
        }
    }

    internal class Challenge {
        var code = ""
        var url = ""
        fun accept(raw: String): Boolean {
            val line = raw.replace(Regex("\u001b\\[[0-9;?]*[a-zA-Z]"), "").trim()
            Regex("Enter code: ([a-zA-Z0-9-]{4,32})$").find(line)?.let { code = it.groupValues[1] }
            Regex("https://opencode\\.ai/[^\\s]+$").find(line)?.let {
                val uri = runCatching { java.net.URI(it.value) }.getOrNull()
                if (uri?.host == "opencode.ai" && uri.userInfo == null && it.value.length <= 2048) url = it.value
            }
            return code.isNotEmpty() && url.isNotEmpty()
        }
    }

    companion object {
        private fun goModels(process: Process): List<String> {
            val models = linkedSetOf<String>()
            output(process, 45) { line ->
                val model = line.trim().removePrefix("opencode-go/")
                if (line.trim().startsWith("opencode-go/") && RuntimeRegistry.validDirectModel(model) && models.size < 200)
                    models.add(model)
            }
            return models.toList()
        }

        private fun startCli(profile: RuntimeProfile, method: String, credential: String): Process {
            if (!profile.isLocalOpenCode) throw IOException("INVALID_RUNTIME_CONFIG")
            val env = if (credential.isEmpty()) emptyMap() else mapOf("TAKU_OC_CREDENTIAL" to credential)
            if (RuntimeHostClient.manages(profile)) return RuntimeHostClient.start(profile.id, method, env)
            val builder = ProcessBuilder(profile.command, method).redirectErrorStream(method == "login")
            if (method != "login") builder.redirectError(ProcessBuilder.Redirect.to(java.io.File("/dev/null")))
            builder.environment().apply {
                keys.retainAll(setOf("ANDROID_ROOT", "ANDROID_DATA", "ANDROID_TZDATA_ROOT", "LANG", "TZ"))
                putAll(env)
            }
            return builder.start()
        }

        private fun output(child: Process, seconds: Long, consume: (String) -> Unit) {
            val timer = thread(isDaemon = true, name = "oc-auth-timeout") {
                try { Thread.sleep(TimeUnit.SECONDS.toMillis(seconds)); child.destroy() }
                catch (_: InterruptedException) {}
            }
            try {
                child.outputStream.close()
                var size = 0
                child.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        size += line.length
                        if (size > 512 * 1024) throw IOException("ACCOUNT_LOGIN_FAILED")
                        consume(line)
                    }
                }
                if (child.waitFor() != 0) throw IOException("ACCOUNT_LOGIN_FAILED")
            } finally {
                timer.interrupt()
                runCatching { child.destroy() }
            }
        }
    }
}
