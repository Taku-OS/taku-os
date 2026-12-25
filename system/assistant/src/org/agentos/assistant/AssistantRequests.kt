package org.agentos.assistant

import android.content.Context
import android.net.Uri
import android.os.Bundle
import java.io.IOException
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal object AssistantRequests {
    data class Request(val owner: String, val key: String, val method: String, val params: JSONObject) {
        val secret: Boolean get() = when (method) {
            "attestation/generate", "account/chatgptAuthTokens/refresh", "mcpServer/elicitation/request" -> true
            "item/tool/requestUserInput" -> questions().any {
                it.optBoolean("isSecret") || it.optString("id").startsWith("mcp_tool_call_approval_")
            }
            else -> false
        }
        val isPhoneCard: Boolean get() = method in phoneCards
        val trustedOnly: Boolean get() = isPhoneCard || secret || method in AgentGatewayProtocol.QUESTIONS || method in approvals
        /**
         * Broker cards (a Taku service call that spends credits or writes files, or a local-network
         * printer upload, print or cancel) and personal memory choices may only be answered through
         * a trusted first-party UI channel, never over OpenAccess (even by system/shell).
         */
        val uiOnly: Boolean
            get() = (method == "phone/confirmAction" && brokerMarkers.any(params::has)) ||
                    (method == "phone/askUser" && params.optBoolean("memoryChoice")) ||
                    (method == "phone/action/requestApproval" && requiresPhoneVoucher())
        private fun requiresPhoneVoucher(): Boolean = try {
            UiConfirmationVouchers.phoneApprovalDecision(params) != null
        } catch (_: IllegalArgumentException) {
            true
        }
        fun questions(): List<JSONObject> {
            val rows = params.getJSONArray("questions")
            if (rows.length() !in 1..32) throw IOException("REQUEST_UNAVAILABLE")
            return List(rows.length(), rows::getJSONObject)
        }
    }

    private val auxiliary = setOf("account/chatgptAuthTokens/refresh", "attestation/generate",
        "item/tool/requestUserInput", "item/tool/call", "mcpServer/elicitation/request",
        "applyPatchApproval", "execCommandApproval", "item/commandExecution/requestApproval",
        "item/fileChange/requestApproval", "item/permissions/requestApproval")
    private val legacyApproval = setOf("applyPatchApproval", "execCommandApproval")
    private val approvals = legacyApproval + setOf("item/commandExecution/requestApproval",
        "item/fileChange/requestApproval", "item/permissions/requestApproval")
    private val phoneCards = setOf("phone/askUser", "phone/confirmAction", "phone/action/requestApproval")
    /** The markers the broker puts on the cards it queues for actions it runs itself (NativeBridge.BROKER_MARKERS). */
    private val brokerMarkers = listOf("takuService", "lanPrinter")

    /**
     * The gateway or open-access provider determines [trusted] from the original caller.
     * Reading or resolving a phone card or secret request requires that trust.
     */
    @JvmStatic
    @JvmOverloads
    fun execute(
        method: String,
        input: JSONObject,
        extras: Bundle?,
        trusted: Boolean,
        uiContext: Context? = null,
        displayContext: Context? = uiContext,
    ): JSONObject {
        val fields = when (method) {
            "requests/list" -> setOf("threadId")
            "requests/read", "requests/cancel" -> setOf("threadId", "key")
            "requests/respond" -> setOf("threadId", "key", "response")
            "requests/submit" -> setOf("threadId", "key", "values")
            else -> throw IOException("UNKNOWN_METHOD")
        }
        PanelProtocol.exact(input, fields)
        val thread = input.opt("threadId") as? String ?: throw IOException("INVALID_ARGUMENT")
        if (thread.isNotEmpty()) AgentGatewayProtocol.requireId(input, "threadId")
        val key = if (input.has("key")) input.getString("key").also { AgentGatewayProtocol.requireId(input, "key") } else ""
        if (method == "requests/list") {
            return JSONObject().put("requests", JSONArray(visible(thread).map(::description)))
        }
        if (method != "requests/read" && !trusted) throw IOException("SECURE_INPUT_REQUIRED")
        val request = find(thread, key)
        if (request.trustedOnly && !trusted) throw IOException("SECURE_INPUT_REQUIRED")
        // A broker card or memory choice is read, answered and cancelled only in the trusted UI:
        // cancelling it over OpenAccess would decline the user's card on their behalf.
        if (request.uiOnly && uiContext == null) throw IOException("UI_CONFIRMATION_REQUIRED")
        return when (method) {
            "requests/read" -> {
                displayContext?.let { AppBudgetApproval.localize(it, request.method, request.params) }
                form(request)
            }
            "requests/submit" -> {
                // A phone question or approval requires an explicit response.
                if (request.isPhoneCard) throw IOException("INVALID_ARGUMENT")
                val values = input.optJSONObject("values") ?: JSONObject()
                // Secret fields may arrive as a JSON object in a read-only descriptor instead.
                AssistantAccounts.credentialText(extras)?.let { text ->
                    val secrets = try { JSONObject(text) } catch (_: org.json.JSONException) { throw IOException("INVALID_ARGUMENT") }
                    for (id in secrets.keys()) {
                        if (values.has(id)) throw IOException("KEY_SOURCE_AMBIGUOUS")
                        values.put(id, secrets.get(id))
                    }
                }
                respond(request, answer(request, values), uiContext)
            }
            "requests/cancel" -> cancel(request)
            else -> respond(request, input.getJSONObject("response"), uiContext)
        }
    }

    private fun field(id: String, label: String, secret: Boolean = false, required: Boolean = true, type: String = "string",
        multiline: Boolean = false, options: List<String> = emptyList()): JSONObject = JSONObject().put("id", id)
        .put("label", label).put("secret", secret).put("required", required).put("type", type).put("multiline", multiline)
        .put("options", JSONArray(options))

    private fun kind(method: String): String = when (method) {
        "attestation/generate" -> "attestation"
        "account/chatgptAuthTokens/refresh" -> "accountAuthorization"
        "mcpServer/elicitation/request" -> "mcp"
        "phone/askUser", "item/tool/requestUserInput" -> "questions"
        "item/tool/call" -> "toolResult"
        "item/permissions/requestApproval" -> "permissionApproval"
        "item/commandExecution/requestApproval", "execCommandApproval" -> "commandApproval"
        "item/fileChange/requestApproval", "applyPatchApproval" -> "fileChangeApproval"
        else -> "action"
    }

    private fun elicitation(request: Request): Pair<JSONObject, Set<String>> {
        val schema = request.params.optJSONObject("requestedSchema")
        val properties = schema?.optJSONObject("properties") ?: JSONObject()
        if (properties.length() > 32) throw IOException("REQUEST_UNAVAILABLE")
        val required = schema?.optJSONArray("required") ?: JSONArray()
        return properties to (0 until required.length()).map(required::getString).toSet()
    }

    private fun phoneCard(request: Request) = try {
        if (request.method == "phone/askUser") {
            val params = request.params
            val args = params.getJSONObject("arguments")
            // An ask_user card is a public choice within the owning chat. Never project
            // private execution data, a mail approval or a secret as a choice.
            if (params.has("connector") || args.has("mailDetails") ||
                listOf("isSecret", "secret", "secure").any { params.optBoolean(it) || args.optBoolean(it) })
                throw IOException("REQUEST_UNAVAILABLE")
        }
        BackgroundQuestion.fromPending(request.method, request.params, Locale.ROOT).surface("ask-" + request.key, 1)
    } catch (_: Exception) {
        throw IOException("REQUEST_UNAVAILABLE")
    }

    /** The visible text, optional page and fields of a single pending request. */
    private fun form(request: Request): JSONObject {
        val params = request.params
        val details = ArrayList<String>()
        val fields = ArrayList<JSONObject>()
        var page = ""
        when (request.method) {
            "phone/askUser" -> {
                val card = phoneCard(request)
                details.add(card.title())
                fields.add(field("optionIndex", card.title(), type = "integer", options = card.actions().map { it.label() }))
            }
            "phone/confirmAction" -> {
                // Project exactly the validated on-screen card. Neither the tool call nor the
                // connector's private execution snapshot belongs in the approval form.
                val card = phoneCard(request)
                details.add(card.title())
                details.add(card.summary())
                for (block in card.blocks()) details.add(block.label() + "\n" + block.text())
                details.add(card.actions().first().label())
            }
            "attestation/generate" -> fields.add(field("token", "Attestation token", secret = true))
            "account/chatgptAuthTokens/refresh" -> {
                fields.add(field("accessToken", "Access token", secret = true))
                fields.add(field("chatgptAccountId", "ChatGPT account ID", secret = true))
            }
            "item/tool/requestUserInput" -> for (question in request.questions()) {
                val id = question.getString("id")
                val options = question.optJSONArray("options")
                fields.add(field(id, question.optString("question", id), secret = question.optBoolean("isSecret"),
                    options = if (options == null) emptyList() else List(options.length()) { options.getJSONObject(it).getString("label") }))
            }
            "item/tool/call" -> {
                details.add(params.optString("tool"))
                fields.add(field("text", "Tool result", multiline = true))
            }
            "mcpServer/elicitation/request" -> {
                details.add(params.optString("message"))
                if (params.optString("mode") == "url") {
                    val uri = Uri.parse(params.optString("url"))
                    if (uri.scheme == "https" && uri.host != null && uri.userInfo == null) page = uri.toString()
                }
                val (properties, mandatory) = elicitation(request)
                for (id in properties.keys()) {
                    val property = properties.getJSONObject(id)
                    val type = property.optString("type").takeIf { it in setOf("boolean", "integer", "number") } ?: "string"
                    fields.add(field(id, property.optString("title", id), secret = property.optString("format") == "password",
                        required = id in mandatory, type = type))
                }
            }
            else -> {
                details.add(params.optString("reason"))
                if (request.method == "phone/action/requestApproval" && params.has("approvalDetails")) {
                    val preview = params.getJSONArray("approvalDetails")
                    for (index in 0 until preview.length()) details.add(preview.getString(index))
                }
                details.add(params.optString("command"))
                params.optJSONObject("permissions")?.let { details.add(it.toString(2)) }
            }
        }
        return description(request).put("kind", kind(request.method)).put("url", page)
            .put("details", JSONArray(details.filter(String::isNotBlank))).put("fields", JSONArray(fields))
    }

    /** The response [respond] expects, built from the [form]'s field [values]. */
    private fun answer(request: Request, values: JSONObject): JSONObject {
        fun text(id: String): String {
            if (!values.has(id)) return ""
            val value = values.opt(id) as? String ?: throw IOException("INVALID_ARGUMENT")
            if (value.length > 16_000) throw IOException("INVALID_ARGUMENT")
            return value
        }
        val fields = form(request).getJSONArray("fields")
        val known = (0 until fields.length()).map { fields.getJSONObject(it).getString("id") }
        PanelProtocol.exact(values, known.toSet())
        return when (request.method) {
            "attestation/generate", "account/chatgptAuthTokens/refresh" ->
                JSONObject().also { answer -> known.forEach { answer.put(it, text(it)) } }
            "item/tool/requestUserInput" -> {
                val answers = JSONObject()
                known.forEach { answers.put(it, JSONObject().put("answers", JSONArray().put(text(it).trim()))) }
                JSONObject().put("answers", answers)
            }
            "item/tool/call" -> JSONObject().put("text", text("text"))
            "mcpServer/elicitation/request" -> {
                val (properties, mandatory) = elicitation(request)
                val content = JSONObject()
                for (id in known) {
                    val value = text(id)
                    if (value.isEmpty() && id !in mandatory) continue
                    if (value.isEmpty()) throw IOException("INVALID_ARGUMENT")
                    try {
                        content.put(id, when (properties.getJSONObject(id).optString("type")) {
                            "boolean" -> value.toBooleanStrict()
                            "integer" -> value.toLong()
                            "number" -> value.toDouble()
                            else -> value
                        })
                    } catch (_: IllegalArgumentException) { throw IOException("INVALID_ARGUMENT") }
                }
                JSONObject().put("content", content)
            }
            else -> JSONObject().put("decision", "accept")
        }
    }

    private fun description(request: Request): JSONObject = JSONObject().put("threadId", request.owner)
        .put("key", request.key).put("method", request.method).put("secure", request.secret)
        // `inline` requests are the question cards a conversation answers in place.
        .put("inline", request.owner.isNotEmpty() && !request.secret && request.method in AgentGatewayProtocol.QUESTIONS)

    fun visible(thread: String): List<Request> {
        val pending = NativeClient.state(thread).optJSONArray("requests") ?: return emptyList()
        return buildList {
            for (i in 0 until pending.length()) {
                val value = pending.optJSONObject(i) ?: continue
                val params = value.optJSONObject("params") ?: continue
                val owner = params.optString("threadId")
                if (owner.isNotEmpty() && owner != thread) continue
                val method = value.optString("method")
                if (method !in auxiliary && method !in AgentGatewayProtocol.QUESTIONS) continue
                if ((method == "phone/askUser" || method == "phone/confirmAction") &&
                    (owner.isEmpty() || value.optBoolean("secure"))) continue
                add(Request(owner, value.getString("key"), method, params))
            }
        }
    }

    fun find(thread: String, key: String): Request = visible(thread).firstOrNull { it.key == key }
        ?: throw IOException("REQUEST_EXPIRED")

    private fun respond(request: Request, response: JSONObject, uiContext: Context? = null): JSONObject {
        val normalized = when (request.method) {
            "phone/askUser" -> {
                PanelProtocol.exact(response, setOf("optionIndex"))
                val index = response.opt("optionIndex") as? Int ?: throw IOException("INVALID_ARGUMENT")
                if (index !in phoneCard(request).actions().indices) throw IOException("INVALID_ARGUMENT")
                JSONObject().put("optionIndex", index)
            }
            "item/tool/call" -> {
                PanelProtocol.exact(response, setOf("text"))
                val text = response.opt("text") as? String ?: throw IOException("INVALID_ARGUMENT")
                if (text.isBlank() || text.length > 16_000) throw IOException("INVALID_ARGUMENT")
                JSONObject().put("success", true).put("contentItems", JSONArray()
                    .put(JSONObject().put("type", "inputText").put("text", text)))
            }
            "item/tool/requestUserInput" -> questionAnswers(request, response)
            "item/permissions/requestApproval" -> {
                requireChoice(response, "accept")
                JSONObject().put("permissions", request.params.getJSONObject("permissions")).put("scope", "turn")
            }
            in legacyApproval -> { requireChoice(response, "accept"); JSONObject().put("decision", "approved") }
            "item/commandExecution/requestApproval", "item/fileChange/requestApproval" -> {
                requireChoice(response, "accept"); JSONObject().put("decision", "accept")
            }
            "attestation/generate", "account/chatgptAuthTokens/refresh" -> {
                val fields = if (request.method == "attestation/generate") setOf("token") else setOf("accessToken", "chatgptAccountId")
                PanelProtocol.exact(response, fields)
                for (field in fields) {
                    val value = response.opt(field) as? String ?: throw IOException("INVALID_ARGUMENT")
                    if (value.isBlank() || value.length > 16_000) throw IOException("INVALID_ARGUMENT")
                }
                response
            }
            "mcpServer/elicitation/request" -> {
                PanelProtocol.exact(response, setOf("content"))
                JSONObject().put("action", "accept").put("content", response.getJSONObject("content"))
            }
            else -> response // Phone question and approval schemas are validated atomically by the broker.
        }
        val decision = when {
            request.method == "phone/askUser" && request.uiOnly -> "memory:" + normalized.getInt("optionIndex")
            request.method == "phone/action/requestApproval" && normalized.optString("decision") == "accept" ->
                UiConfirmationVouchers.phoneApprovalDecision(request.params)
            normalized.optString("decision") == "confirm" -> "confirm"
            else -> null
        }
        val voucher = if (request.uiOnly && uiContext != null && decision != null) {
            TakuAccountTokenServer.ensureStarted(uiContext)
            UiConfirmationVouchers.issue(request.key, request.owner, request.params.optString("turnId"), decision)
        } else null
        return finish(request, "respond", normalized, voucher)
    }

    private fun questionAnswers(request: Request, response: JSONObject): JSONObject {
        PanelProtocol.exact(response, setOf("answers"))
        val answers = response.getJSONObject("answers")
        val fields = request.questions().map { it.getString("id") }.toSet()
        PanelProtocol.exact(answers, fields)
        for (id in fields) {
            val item = answers.getJSONObject(id)
            PanelProtocol.exact(item, setOf("answers"))
            val values = item.getJSONArray("answers")
            if (values.length() !in 1..32) throw IOException("INVALID_ARGUMENT")
            for (i in 0 until values.length()) {
                val value = values.opt(i) as? String ?: throw IOException("INVALID_ARGUMENT")
                if (value.isBlank() || value.length > 4096) throw IOException("INVALID_ARGUMENT")
            }
        }
        return response
    }

    private fun requireChoice(response: JSONObject, choice: String) {
        PanelProtocol.exact(response, setOf("decision"))
        if (response.opt("decision") != choice) throw IOException("INVALID_ARGUMENT")
    }

    private fun cancel(request: Request): JSONObject {
        val response = when (request.method) {
            "account/chatgptAuthTokens/refresh", "attestation/generate", "phone/askUser" ->
                return finish(request, "reject", null)
            "item/tool/requestUserInput" -> JSONObject().put("answers", JSONObject())
            "mcpServer/elicitation/request" -> JSONObject().put("action", "cancel").put("content", JSONObject.NULL)
            "item/permissions/requestApproval" -> JSONObject().put("permissions", JSONObject()).put("scope", "turn")
            "item/tool/call" -> JSONObject().put("success", false).put("contentItems", JSONArray())
            else -> JSONObject().put("decision", if (request.method in legacyApproval) "abort" else "cancel")
        }
        return finish(request, "respond", response)
    }

    private fun finish(request: Request, operation: String, response: JSONObject?, uiVoucher: String? = null): JSONObject {
        find(request.owner, request.key)
        val input = JSONObject().put("op", operation).put("key", request.key)
        if (response != null) input.put("response", response)
        if (!uiVoucher.isNullOrEmpty()) input.put("uiVoucher", uiVoucher)
        try { NativeClient.exchange(input) }
        catch (failure: NativeClient.Failure) {
            if (failure.code == "UI_CONFIRMATION_REQUIRED") throw IOException("UI_CONFIRMATION_REQUIRED")
            if (visible(request.owner).none { it.key == request.key }) throw IOException("REQUEST_EXPIRED")
            throw IOException("REQUEST_RESPONSE_FAILED")
        }
        catch (_: Exception) {
            if (visible(request.owner).none { it.key == request.key }) throw IOException("REQUEST_EXPIRED")
            throw IOException("REQUEST_RESPONSE_FAILED")
        }
        return JSONObject().put("key", request.key).put("resolved", true)
    }
}
