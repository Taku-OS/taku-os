package org.agentos.assistant

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import org.agentos.lab.TestPhoneNetwork
import org.json.JSONObject

object TakuRelayControlTest {
    @JvmStatic fun main(args: Array<String>) {
        val operations = TakuRelayControl
        check(operations.route("pairing/inspect", JSONObject().put("code", "ABCD-1234"))
            .let { it.method == "GET" && it.path == "/relay/v1/pairing/inspect?code=ABCD-1234" })
        rejects("ERR_INVALID_REQUEST") {
            operations.route("machines/revoke", JSONObject().put("machineId", "../client-keys"))
        }
        rejects("UNSUPPORTED_PARAMETER") {
            operations.route("machines", JSONObject().put("origin", "https://example.com"))
        }
        val projected = operations.response("machines", reply(200, """
            {"accessToken":"private", "machines":[{"id":"fixture","accessToken":"private",
              "targets":[{"origin":"https://steward--desk.sg.relay.taku.ai","name":"steward","token":"private"}]}]}
        """))
        check(!projected.toString().contains("private"))
        check(projected.getJSONArray("machines").getJSONObject(0).getJSONArray("targets").length() == 1)

        var generation: String? = "current"
        val refresh = mutableListOf<Boolean>()
        val used = mutableListOf<String>()
        fun access(force: Boolean): String {
            refresh.add(force)
            return if (force) "refreshed" else "initial"
        }
        val exhausted = operations.authorized("current", { generation }, ::access) {
            used.add(it); reply(401)
        }
        check(exhausted.status == 401 && refresh == listOf(false, true) && used == listOf("initial", "refreshed"))
        refresh.clear(); used.clear()
        rejects("ERR_SESSION_REPLACED") {
            operations.authorized("current", { generation }, ::access) {
                generation = "other"
                used.add(it)
                reply(401)
            }
        }
        check(refresh == listOf(false) && used == listOf("initial"))
        generation = "current"
        rejects("ERR_SESSION_REPLACED") {
            operations.authorized("current", { generation }, { generation = "other"; "wrong-account" }) {
                error("A token fetched after a switch must never be sent")
            }
        }
        check(AgentOpenAccessPolicy.requiredScope("taku_relay/machines") == "taku.control")
        check(AgentOpenAccessPolicy.requiredScope("taku_relay/pairing/approve") == "taku.root")
        for (method in listOf("operation/status", "operation/cancel")) {
            // The submission needed one of the two scopes, and apps hold each on its own.
            for (scope in listOf("taku.control", "taku.root")) check(AgentOpenAccessPolicy.denial(method) { it == scope } == null)
            check(AgentOpenAccessPolicy.denial(method) { false } == "PERMISSION_DENIED")
        }
        delayedProxy()
        println("TakuRelayControlTest: PASS")
    }

    /** Every request goes out through an automatic phone proxy that answers only when the test lets it. */
    private fun delayedProxy() {
        // The Worker's address is fixed to https. The proxy sees the same request without TLS, and
        // a request that bypasses the proxy fails instead of reaching the internet.
        URL.setURLStreamHandlerFactory { protocol ->
            if (protocol != "https") null else object : URLStreamHandler() {
                override fun openConnection(url: URL): URLConnection = throw IOException("PROXY_BYPASSED")
                override fun openConnection(url: URL, proxy: Proxy): URLConnection =
                    URL("http", url.host, url.file).openConnection(proxy)
            }
        }
        val arrived = Semaphore(0)
        val answers = Semaphore(0)
        val proxyThreads = Executors.newCachedThreadPool()
        val proxy = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        proxy.executor = proxyThreads
        proxy.createContext("/") { exchange ->
            arrived.release()
            answers.acquire()
            val body = (if (exchange.requestURI.path.endsWith("/regions")) """{"regions":[{"id":"sg"}]}"""
                else """{"machines":[{"id":"fixture"}]}""").toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        proxy.start()
        val directory = Files.createTempDirectory("taku-relay-control").toFile()
        try {
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val store = TakuAccountStore(File(directory, "account"), object : TakuAccountStore.KeyProvider {
                override fun getOrCreate() = key
                override fun delete() {}
            })
            store.save(TakuAccountStore.Session("access", "refresh", System.currentTimeMillis() + 3_600_000,
                "user", "user@example.com", 0))
            val client = TakuAccountClient.HttpClient("https://auth.invalid", "", "https://worker.invalid",
                TestPhoneNetwork.automaticProxy(directory, proxy.address.port))
            val auth = TakuAuthManager(store, client, System::currentTimeMillis, { true }, { _, _ -> },
                object : TakuAuthManager.BrokerSync {
                    override fun activate() {}
                    override fun deactivate() {}
                })
            val control = TakuRelayControl(auth, client, false, MemoryPreferences())
            // Nothing answers yet: a call that waited for the network would never return from here.
            fun call(uid: Int, method: String, args: JSONObject = JSONObject()): JSONObject {
                val started = System.nanoTime()
                try { return control.openAccess(uid, method, args) }
                finally { check(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1)) { "$method held its Binder thread" } }
            }
            fun ticket(uid: Int, method: String) = call(uid, method).also {
                check(it.getBoolean("pending") && arrived.tryAcquire(5, TimeUnit.SECONDS)) { "$method reaches the proxy from a worker" }
            }
            fun result(uid: Int, ticket: JSONObject): JSONObject {
                repeat(500) {
                    val answer = call(uid, "operation/status", ticket)
                    if (!answer.optBoolean("pending")) return answer
                    Thread.sleep(10)
                }
                error("No result for $ticket")
            }

            val regions = ticket(1000, "taku_relay/regions")
            val machines = ticket(1000, "taku_relay/machines")
            rejects("OPERATION_BUSY") { call(1000, "taku_relay/regions") }
            val shell = ticket(2000, "taku_relay/regions")
            check(call(1000, "taku_relay/status").getBoolean("signedIn"))
            check(call(1000, "operation/status", regions).getBoolean("pending"))
            rejects("OPERATION_NOT_FOUND") { call(2000, "operation/status", regions) }
            rejects("OPERATION_NOT_CANCELLABLE") { call(1000, "operation/cancel", regions) }
            rejects("ERR_INVALID_REQUEST") { call(2000, "taku_relay/pairing/inspect", JSONObject().put("code", "short")) }
            answers.release(3)
            for ((uid, ticket) in listOf(1000 to regions, 2000 to shell)) {
                check(result(uid, ticket).getJSONArray("regions").getJSONObject(0).getString("id") == "sg")
            }
            check(result(1000, machines).getJSONArray("machines").length() == 1)

            val late = ticket(1000, "taku_relay/machines")
            auth.logout()
            rejects("ERR_SESSION_REPLACED") { call(1000, "operation/status", machines) }
            answers.release()
            rejects("ERR_SESSION_REPLACED") { result(1000, late) }
            check(result(1000, regions).has("regions"))
            rejects("ERR_NOT_SIGNED_IN") { call(1000, "taku_relay/machines") }
        } finally {
            answers.release(100)
            proxy.stop(0)
            proxyThreads.shutdownNow()
            directory.deleteRecursively()
        }
    }

    private fun reply(status: Int, body: String = "{}") =
        TakuAccountClient.HttpClient.HttpResult(status, JSONObject(body), null)

    private inline fun rejects(code: String, call: () -> Unit) {
        try { call(); error("Expected $code") } catch (e: Exception) { check(e.message == code) { "Expected $code, got $e" } }
    }
}
