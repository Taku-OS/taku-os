package org.agentos.assistant

import android.content.Context
import java.io.IOException
import java.util.UUID
import org.json.JSONObject

/**
 * External root/shell OpenAccess bridge into the broker's `TakuServices` gateway client.
 *
 * `taku_agent_worker` (running as `SYSTEM_UID`) is rejected here so on-device Agent turns must
 * invoke the conversation's `taku_service` dynamic tools where `readOnly`, `ask`, connector-use
 * isolation, and turn-lifecycle fences apply. Allowed root/shell CLI callers receive a one-time
 * voucher minted in `org.agentos.assistant` (`taku_system_app`) and verified by `taku_broker` over
 * the SELinux-protected `taku-account-token` socket.
 */
internal object TakuServiceBridge {
    private const val CALL_DEADLINE_MS = 150_000
    private const val CALL_IPC_TIMEOUT_MS = 165_000
    private const val META_IPC_TIMEOUT_MS = 40_000

    internal class ServiceFailure(
        val code: String,
        val detail: String,
        val saved: org.json.JSONArray? = null,
        val incomplete: org.json.JSONArray? = null,
    ) : IOException(code)

    @JvmStatic
    @Throws(IOException::class)
    fun execute(context: Context, operation: String, input: JSONObject, callerUid: Int): JSONObject {
        if (!TakuServiceRequest.isAllowedOpenAccessCaller(callerUid)) {
            throw IOException("PERMISSION_DENIED")
        }
        val request = TakuServiceRequest.request(operation, input)
        TakuAccountTokenServer.ensureStarted(context)
        val voucherKey = "oa:" + UUID.randomUUID().toString()
        val voucher = UiConfirmationVouchers.issue(voucherKey, "open-access", "", "takuService:$operation")
        request.put("openAccessKey", voucherKey)
        request.put("openAccessVoucher", voucher)
        if (operation == "call") {
            request.put("deadlineMs", CALL_DEADLINE_MS)
        }
        val timeoutMs = if (operation == "call") CALL_IPC_TIMEOUT_MS else META_IPC_TIMEOUT_MS
        try {
            return NativeClient.exchange(request, timeoutMs)
        } catch (failure: NativeClient.Failure) {
            val detail = failure.message?.takeIf { it.isNotBlank() } ?: failure.code
            throw ServiceFailure(failure.code, detail, failure.saved, failure.incomplete)
        }
    }
}
