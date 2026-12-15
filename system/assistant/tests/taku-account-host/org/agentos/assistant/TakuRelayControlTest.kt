package org.agentos.assistant

import java.io.IOException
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
        println("TakuRelayControlTest: PASS")
    }

    private fun reply(status: Int, body: String = "{}") =
        TakuAccountClient.HttpClient.HttpResult(status, JSONObject(body), null)

    private inline fun rejects(code: String, call: () -> Unit) {
        try { call(); error("Expected $code") } catch (e: IOException) { check(e.message == code) }
    }
}
