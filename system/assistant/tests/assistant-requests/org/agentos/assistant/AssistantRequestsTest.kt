package org.agentos.assistant

import java.io.IOException
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Cards and approvals are the user's answers. A caller that is not trusted (a third-party app that
 * holds `taku.root`) may list pending requests and read a plain tool-result request, but it cannot
 * read a phone card or approval, and it cannot answer, submit or cancel anything: nothing reaches
 * the broker.
 */
object AssistantRequestsTest {
    private const val THREAD = "11111111-1111-4111-8111-111111111111"
    private const val SPOTIFY_QUERY = "Evening instrumentals"
    private const val NOTE_URL = "https://example.org/approved"
    private val keys = mapOf(
        "phone/confirmAction" to "22222222-2222-4222-8222-222222222201",
        "phone/action/requestApproval" to "22222222-2222-4222-8222-222222222202",
        "phone/askUser" to "22222222-2222-4222-8222-222222222203",
        "item/commandExecution/requestApproval" to "22222222-2222-4222-8222-222222222204",
        "item/tool/requestUserInput" to "22222222-2222-4222-8222-222222222205",
        "item/tool/call" to "22222222-2222-4222-8222-222222222206",
    )

    private fun check(condition: Boolean, message: String) {
        if (!condition) throw AssertionError(message)
    }

    private fun refused(code: String, message: String, block: () -> Unit) {
        try {
            block()
        } catch (error: IOException) {
            check(error.message == code, "$message: expected $code, got ${error.message}")
            return
        }
        throw AssertionError("$message: expected $code")
    }

    private fun pending() {
        val requests = JSONArray()
        for ((method, key) in keys) {
            val params = JSONObject().put("threadId", THREAD).put("turnId", "turn")
            when (method) {
                "phone/confirmAction" -> params.put("arguments", JSONObject()
                    .put("title", "Confirm spotify local_play_search")
                    .put("summary", "Search opens Spotify on the main screen and may start playback.")
                    .put("confirmLabel", "Confirm")
                    .put("fields", JSONArray().put(JSONObject().put("style", "field")
                        .put("label", "query").put("value", SPOTIFY_QUERY))))
                "phone/action/requestApproval" -> params.put("tool", "taku_phone.notebook_save_note")
                    .put("reason", "Allow saving this text/link note to Notebook?")
                    .put("approvalDetails", JSONArray().put("Title: Lesson").put("Summary: Verified notes")
                        .put("Source host: example.org").put("Source URL: $NOTE_URL"))
                "item/commandExecution/requestApproval" -> params.put("command", "rm -rf /sdcard/DCIM")
                "item/tool/requestUserInput" -> params.put("questions", JSONArray()
                    .put(JSONObject().put("id", "q").put("question", "Which one?")))
                "item/tool/call" -> params.put("tool", "lookup")
            }
            requests.put(JSONObject().put("key", key).put("method", method).put("params", params))
        }
        NativeClient.pending = requests
        NativeClient.sent.clear()
    }

    private fun call(method: String, request: String, extra: JSONObject = JSONObject(), trusted: Boolean): JSONObject {
        val input = JSONObject().put("threadId", THREAD)
        if (method != "requests/list") input.put("key", keys.getValue(request))
        for (name in extra.keys()) input.put(name, extra.get(name))
        return AssistantRequests.execute(method, input, null, trusted)
    }

    private fun untrusted() {
        pending()
        check(AssistantRequests.execute("requests/list", JSONObject().put("threadId", THREAD), null, false)
            .getJSONArray("requests").length() == keys.size, "An untrusted caller still lists pending requests")
        check(call("requests/read", "item/tool/call", trusted = false).getString("kind") == "toolResult",
            "An untrusted caller still reads a tool-result request")
        for (method in keys.keys - "item/tool/call") {
            refused("SECURE_INPUT_REQUIRED", "Untrusted read of $method") { call("requests/read", method, trusted = false) }
        }
        val answers = mapOf(
            "phone/confirmAction" to JSONObject().put("decision", "confirm"),
            "phone/action/requestApproval" to JSONObject().put("decision", "accept"),
            "phone/askUser" to JSONObject().put("decision", "cancel"),
            "item/commandExecution/requestApproval" to JSONObject().put("decision", "accept"),
            "item/tool/requestUserInput" to JSONObject().put("answers", JSONObject()
                .put("q", JSONObject().put("answers", JSONArray().put("This one")))),
            "item/tool/call" to JSONObject().put("text", "forged result"),
        )
        for ((method, answer) in answers) {
            refused("SECURE_INPUT_REQUIRED", "Untrusted respond to $method") {
                call("requests/respond", method, JSONObject().put("response", answer), trusted = false)
            }
            refused("SECURE_INPUT_REQUIRED", "Untrusted submit to $method") {
                call("requests/submit", method, JSONObject().put("values", JSONObject()), trusted = false)
            }
            refused("SECURE_INPUT_REQUIRED", "Untrusted cancel of $method") {
                call("requests/cancel", method, trusted = false)
            }
        }
        // The refusal comes before the lookup, so an untrusted caller cannot probe which keys exist.
        refused("SECURE_INPUT_REQUIRED", "Untrusted respond to an unknown key") {
            AssistantRequests.execute("requests/respond", JSONObject().put("threadId", THREAD)
                .put("key", "33333333-3333-4333-8333-333333333333").put("response", JSONObject()), null, false)
        }
        check(NativeClient.sent.isEmpty(), "No untrusted answer, submission or cancel reaches the broker: ${NativeClient.sent}")
    }

    private fun trusted() {
        pending()
        check(call("requests/read", "phone/action/requestApproval", trusted = true).getString("kind") == "action",
            "A trusted caller reads the phone approval")
        val spotify = call("requests/read", "phone/confirmAction", trusted = true).getJSONArray("details")
        check(spotify.getString(2) == "query\n$SPOTIFY_QUERY", "The trusted Spotify card includes the search query")
        val note = call("requests/read", "phone/action/requestApproval", trusted = true)
        check(note.getString("kind") == "action" && note.getJSONArray("details").getString(4) == "Source URL: $NOTE_URL",
            "A trusted caller sees the full Notebook source URL")
        refused("INVALID_ARGUMENT", "Implicit phone approval") {
            call("requests/submit", "phone/action/requestApproval", JSONObject().put("values", JSONObject()), trusted = true)
        }
        call("requests/respond", "phone/action/requestApproval", JSONObject().put("response", JSONObject().put("decision", "accept")), trusted = true)
        call("requests/respond", "phone/confirmAction", JSONObject().put("response", JSONObject().put("decision", "confirm")), trusted = true)
        call("requests/cancel", "phone/askUser", trusted = true)
        val sent = NativeClient.sent
        check(sent.size == 3, "Each trusted answer reaches the broker once")
        check(sent[0].getString("op") == "respond" && sent[0].getString("key") == keys["phone/action/requestApproval"]
            && sent[0].getJSONObject("response").getString("decision") == "accept", "An explicit trusted response approves the phone step")
        check(sent[1].getString("op") == "respond" && sent[1].getJSONObject("response").getString("decision") == "confirm",
            "A trusted response confirms the Spotify card")
        check(sent[2].getString("op") == "reject" && sent[2].getString("key") == keys["phone/askUser"],
            "A trusted cancel rejects the question")
    }

    private fun brokerCardsUiOnly(marker: String, serviceKey: String) {
        NativeClient.pending = JSONArray().put(JSONObject()
            .put("key", serviceKey)
            .put("method", "phone/confirmAction")
            .put("params", JSONObject()
                .put("threadId", THREAD)
                .put("turnId", "turn")
                .put(marker, JSONObject().put("confirmedByBroker", true))
                .put("arguments", JSONObject().put("title", "Confirm the broker action"))))
        NativeClient.sent.clear()

        val readInput = JSONObject().put("threadId", THREAD).put("key", serviceKey)
        val respondInput = JSONObject().put("threadId", THREAD).put("key", serviceKey)
            .put("response", JSONObject().put("decision", "confirm"))
        val cancelInput = JSONObject().put("threadId", THREAD).put("key", serviceKey)
            .put("response", JSONObject().put("decision", "cancel"))

        refused("SECURE_INPUT_REQUIRED", "Untrusted read of $marker card") {
            AssistantRequests.execute("requests/read", readInput, null, false)
        }
        refused("SECURE_INPUT_REQUIRED", "Untrusted respond to $marker card") {
            AssistantRequests.execute("requests/respond", respondInput, null, false)
        }
        refused("UI_CONFIRMATION_REQUIRED", "Trusted OpenAccess read of $marker without uiContext") {
            AssistantRequests.execute("requests/read", readInput, null, true)
        }
        refused("UI_CONFIRMATION_REQUIRED", "Trusted OpenAccess respond to $marker without uiContext") {
            AssistantRequests.execute("requests/respond", respondInput, null, true)
        }
        refused("UI_CONFIRMATION_REQUIRED", "Trusted OpenAccess decline of $marker without uiContext") {
            AssistantRequests.execute("requests/respond", cancelInput, null, true)
        }
        refused("SECURE_INPUT_REQUIRED", "Untrusted requests/cancel of $marker card") {
            AssistantRequests.execute("requests/cancel", readInput, null, false)
        }
        refused("UI_CONFIRMATION_REQUIRED", "Trusted OpenAccess requests/cancel of $marker without uiContext") {
            AssistantRequests.execute("requests/cancel", readInput, null, true)
        }
        check(NativeClient.sent.isEmpty(), "OpenAccess $marker read/respond/cancel never reaches broker")
        val card = AssistantRequests.visible(THREAD).single { it.key == serviceKey }
        check(card.uiOnly && card.trustedOnly, "a $marker card is answered only in the trusted UI")
    }

    private fun budgetApprovals() {
        val method = "phone/action/requestApproval"
        val args = JSONObject().put("action", "set_budget").put("packageName", "com.instagram.android")
            .put("dailyLimitMinutes", 1).put("appLabel", "Not trusted")
        val params = JSONObject().put("threadId", THREAD).put("tool", "taku_phone.content_wellbeing")
            .put("reason", "Confirm set_budget. Strict mode offers pause_app.").put("arguments", args)
        fun reason(locale: Locale, label: String? = "Instagram") =
            AppBudgetApproval.reason(method, params, locale) { label }
        val before = params.toString()
        val en = reason(Locale.US)!!
        check(en.contains("Instagram") && en.contains("1 minute?") && en.contains("once each day") &&
            en.contains("total time") && en.contains("won't pause or restrict") && !en.contains("pause_app"),
            "old broker reason replaced with a singular daily reminder")
        check(before == params.toString(), "presentation must not change the pending command")
        params.put("namespace", "taku_phone").put("tool", "content_wellbeing")
        args.put("dailyLimitMinutes", 30).put("packageName", "com.google.android.youtube")
        val zh = reason(Locale.CHINA, "YouTube")!!
        check(zh.contains("YouTube") && zh.contains("每天") && zh.contains("累计满 30 分钟") &&
            zh.contains("只提醒") && zh.contains("不会暂停或限制"), "localized total and effect")
        check(reason(Locale.UK, null)!!.contains("com.google.android.youtube"), "missing label uses real package")
        check(reason(Locale.UK, "Fake\u202eapp")!!.contains("com.google.android.youtube"), "unsafe label rejected")
        for (n in listOf<Any>(0, 1441, 1.5, "1", JSONObject.NULL)) {
            args.put("dailyLimitMinutes", n)
            check(reason(Locale.US)!!.contains("could not be verified"), "do not invent a duration")
        }
        args.remove("dailyLimitMinutes")
        check(reason(Locale.CHINA)!!.contains("无法核实"), "missing duration")
        args.put("action", "clear_budget")
        check(reason(Locale.UK, "YouTube") == "Cancel the daily usage reminder for YouTube?", "cancel without minutes")
        check(reason(Locale.CHINA, "YouTube") == "取消 YouTube 的每日使用时长提醒？", "localized cancellation")
        check(AppBudgetApproval.reason("phone/confirmAction", params, Locale.US) { error("unexpected lookup") } == null,
            "other request types unchanged")
        for (tool in listOf("taku_phone__content_wellbeing", "taku_phone/content_wellbeing")) {
            params.put("tool", tool)
            check(reason(Locale.US) != null, "supported qualified tool")
        }
        params.put("tool", "other.content_wellbeing")
        check(reason(Locale.US) == null, "unrelated tool")
        params.put("tool", "content_wellbeing").put("namespace", "other")
        check(reason(Locale.US) == null, "unrelated namespace")
        params.put("namespace", "taku_phone")
        for (action in listOf("pause_app", "evaluate", "clear_budget ")) {
            args.put("action", action)
            check(reason(Locale.US) == null, "no changes to other actions")
        }
        args.put("action", "set_budget").remove("packageName")
        check(reason(Locale.US) == null, "do not guess package from text")
        params.remove("arguments")
        check(reason(Locale.US) == null, "do not guess missing request arguments")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        budgetApprovals()
        untrusted()
        trusted()
        brokerCardsUiOnly("takuService", "44444444-4444-4444-8444-444444444401")
        brokerCardsUiOnly("lanPrinter", "44444444-4444-4444-8444-444444444402")
        println("AssistantRequestsTest passed")
    }
}
