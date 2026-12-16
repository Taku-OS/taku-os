package org.agentos.assistant

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Validation for broker-owned Taku Proxy service calls (`taku_service/…`).
 *
 * No Android access here so host tests can exercise exact validation rules directly.
 * Callers cannot pass `confirmed`, `pin`, or `stageId`: billable calls must be confirmed
 * by the user on a trusted UI surface via the `taku_service` native tool.
 */
internal object TakuServiceRequest {
    @JvmField val OPERATIONS: Set<String> = setOf("catalog", "docs", "receipts", "call")
    private const val SHELL_UID = 2000
    private const val MAX_JSON_BODY_BYTES = 32 * 1024
    private val SERVICE_ID = Regex("[a-z0-9][a-z0-9_-]{0,63}")
    private val REQUEST_ID = Regex("[A-Za-z0-9._:~-]{1,240}")
    private val CALL_KEYS = setOf("service", "method", "path", "query", "body", "fields", "files", "saveDir", "requestId")

    /** Only external root/shell CLI callers may reach OpenAccess `taku_service/…` directly. */
    @JvmStatic
    fun isAllowedOpenAccessCaller(callerUid: Int): Boolean =
        callerUid == 0 || callerUid == SHELL_UID

    @JvmStatic
    @Throws(IOException::class)
    fun request(operation: String, input: JSONObject): JSONObject {
        if (operation !in OPERATIONS) throw IOException("UNSUPPORTED_SERVICE_ACTION")
        val allowed = when (operation) {
            "catalog" -> setOf("query", "limit")
            "docs" -> setOf("service")
            "receipts" -> setOf("requestId")
            else -> CALL_KEYS
        }
        for (key in input.keys()) if (key !in allowed) throw IOException("UNSUPPORTED_PARAMETER")

        val out = JSONObject().put("op", "takuService").put("action", operation)
        if (operation == "catalog") {
            if (input.has("query")) {
                val q = input.opt("query") as? String ?: throw IOException("INVALID_ARGUMENT")
                if (q.length > 120) throw IOException("INVALID_ARGUMENT")
                out.put("query", q)
            }
            if (input.has("limit")) {
                val limit = input.opt("limit") as? Int ?: throw IOException("INVALID_ARGUMENT")
                if (limit !in 1..100) throw IOException("INVALID_ARGUMENT")
                out.put("limit", limit)
            }
            return out
        }

        if (operation == "docs") {
            if (input.has("service")) {
                val svc = input.opt("service") as? String ?: throw IOException("INVALID_ARGUMENT")
                if (svc.isNotEmpty() && !SERVICE_ID.matches(svc)) throw IOException("INVALID_ARGUMENT")
                out.put("service", svc)
            }
            return out
        }

        if (operation == "receipts") {
            if (input.has("requestId")) {
                val reqId = input.opt("requestId") as? String ?: throw IOException("INVALID_ARGUMENT")
                if (reqId.isNotEmpty() && !REQUEST_ID.matches(reqId)) throw IOException("INVALID_ARGUMENT")
                out.put("requestId", reqId)
            }
            return out
        }

        val service = input.opt("service") as? String ?: throw IOException("INVALID_ARGUMENT")
        if (!SERVICE_ID.matches(service)) throw IOException("INVALID_ARGUMENT")
        out.put("service", service)

        val method = if (input.has("method")) {
            (input.opt("method") as? String ?: throw IOException("INVALID_ARGUMENT")).trim().uppercase()
        } else {
            "POST"
        }
        if (method != "GET" && method != "POST") throw IOException("INVALID_ARGUMENT")
        out.put("method", method)

        var path = (input.opt("path") as? String ?: throw IOException("INVALID_ARGUMENT")).trim()
        val expectedPrefix = "/service/$service/"
        if (path.startsWith(expectedPrefix)) {
            path = path.substring("/service/$service".length)
        } else if (path.startsWith("/service/")) {
            throw IOException("INVALID_ARGUMENT")
        }
        if (path.length < 2 || path.length > 200 || !path.startsWith("/") || path.endsWith("/") ||
            path.contains("//") || path.contains("..") || path.contains("\\") ||
            path.contains("?") || path.contains("#") || path.contains("%") || path.contains(";") ||
            path.any { it.code <= 0x20 || it.code >= 0x7f } ||
            path.substring(1).split("/").any { it.isEmpty() || it == "." || it == ".." }
        ) {
            throw IOException("INVALID_ARGUMENT")
        }
        out.put("path", path)

        if (input.has("query")) {
            val query = input.opt("query") as? JSONObject ?: throw IOException("INVALID_ARGUMENT")
            if (query.toString().length > 2048) throw IOException("INVALID_ARGUMENT")
            out.put("query", query)
        }
        if (input.has("body") && !input.isNull("body")) {
            val body = input.get("body")
            if (body !is JSONObject && body !is JSONArray && body !is String) throw IOException("INVALID_ARGUMENT")
            if (body.toString().toByteArray(Charsets.UTF_8).size > MAX_JSON_BODY_BYTES) throw IOException("PAYLOAD_TOO_LARGE")
            out.put("body", body)
        }
        if (input.has("fields")) {
            val fields = input.opt("fields") as? JSONObject ?: throw IOException("INVALID_ARGUMENT")
            if (fields.toString().length > 16_384) throw IOException("PAYLOAD_TOO_LARGE")
            out.put("fields", fields)
        }
        if (input.has("files")) {
            val files = input.opt("files") as? JSONArray ?: throw IOException("INVALID_ARGUMENT")
            if (files.length() > 8) throw IOException("INVALID_ARGUMENT")
            out.put("files", files)
        }
        if (input.has("saveDir")) {
            val saveDir = input.opt("saveDir") as? String ?: throw IOException("INVALID_ARGUMENT")
            if (saveDir.isBlank() || saveDir.length > 512) throw IOException("INVALID_ARGUMENT")
            out.put("saveDir", saveDir)
        }
        if (input.has("requestId")) {
            val requestId = input.opt("requestId") as? String ?: throw IOException("INVALID_ARGUMENT")
            if (!REQUEST_ID.matches(requestId)) throw IOException("INVALID_ARGUMENT")
            out.put("requestId", requestId)
        }
        return out
    }
}
