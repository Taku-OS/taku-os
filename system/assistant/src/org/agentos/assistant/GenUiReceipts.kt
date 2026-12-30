package org.agentos.assistant

import android.util.Log
import org.agentos.genui.RenderTarget
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch

/**
 * The operations sent to cards. An operation can have an effect that must not happen twice, so its receipt
 * is stored before it is sent: a request that is repeated finds it and is never sent again, also when nobody
 * can say any more what became of it. [records] is what `receipts.json` holds.
 *
 * Everything here is called under [GenUiCoordinator]'s lock, except waiting for an [Entry].
 */
internal class GenUiReceipts(private val records: JSONObject, private val save: () -> Unit, private val clock: () -> Long) {
    /**
     * One request. [sendTo] is for the one caller who has to send it now; for the others it is null, and
     * [finished] too once the receipt says how it ended.
     */
    class Entry(val receiptId: String, val sendTo: RenderTarget?, val finished: CountDownLatch?)

    private val sending = HashMap<String, CountDownLatch>()

    init {
        val left = records.keys().asSequence().mapNotNull(records::optJSONObject).filter(::underWay).toList()
        left.forEach { it.put("status", UNKNOWN).put("code", OUTCOME_UNKNOWN) }
        if (left.isNotEmpty()) save()
    }

    /** What the same request began before; null for a new one. */
    fun find(ownerKey: String, requestId: String, requestHash: String): Entry? {
        val record = records.keys().asSequence().mapNotNull(records::optJSONObject)
            .firstOrNull { it.optString("ownerKey") == ownerKey && it.optString("requestId") == requestId } ?: return null
        // A receipt from before requests were hashed does not say what it was for.
        if (record.optString(REQUEST_HASH) != requestHash) throw IOException("IDEMPOTENCY_CONFLICT")
        val receiptId = record.getString("receiptId")
        return Entry(receiptId, null, sending[receiptId])
    }

    /** Stores that the request is about to be sent. When that cannot be stored it must not be sent. */
    fun begin(ownerKey: String, requestId: String, requestHash: String, target: RenderTarget, operationId: String): Entry {
        val receiptId = "rcpt-" + UUID.randomUUID().toString().take(12)
        records.put(
            receiptId,
            target.toJson().put("receiptId", receiptId).put("ownerKey", ownerKey).put("requestId", requestId).put(REQUEST_HASH, requestHash)
                .put("operationId", operationId).put("status", DISPATCHING).put("createdAt", clock()),
        )
        try {
            save()
        } catch (failure: IOException) {
            records.remove(receiptId)
            Log.w(TAG, "operation $operationId is not sent without a receipt", failure)
            throw IOException("STORAGE_UNAVAILABLE")
        }
        return Entry(receiptId, target, CountDownLatch(1).also { sending[receiptId] = it })
    }

    fun complete(receiptId: String, result: JSONObject) =
        end(receiptId, if (result.optBoolean("pendingConfirmation", false)) "pending_confirmation" else "completed") { put("result", result) }

    /** The card did not carry it out, and [code] says why. */
    fun fail(receiptId: String, code: String) = end(receiptId, "failed") { put("code", code) }

    fun loseTrack(receiptId: String) = end(receiptId, UNKNOWN) { put("code", OUTCOME_UNKNOWN) }

    private fun end(receiptId: String, status: String, say: JSONObject.() -> Unit) {
        records.getJSONObject(receiptId).put("status", status).say()
        try {
            save()
        } catch (failure: IOException) {
            // Stored as under way, so after a restart its outcome is unknown and it is still not sent again.
            Log.w(TAG, "how $receiptId ended was not stored", failure)
        }
        sending.remove(receiptId)?.countDown()
    }

    fun get(ownerKey: String, receiptId: String): JSONObject {
        val record = records.optJSONObject(receiptId) ?: throw IOException("RECEIPT_NOT_FOUND")
        if (record.optString("ownerKey") != ownerKey) throw IOException("PERMISSION_DENIED")
        return JSONObject(record.toString()).apply { remove(REQUEST_HASH) }
    }

    /** The answer to a request that has ended: its receipt, or the code it was refused with. */
    fun answer(ownerKey: String, receiptId: String): JSONObject {
        val receipt = get(ownerKey, receiptId)
        if (receipt.has("code")) throw IOException(receipt.getString("code"))
        return receipt
    }

    companion object {
        private const val TAG = "GenUiReceipts"
        private const val REQUEST_HASH = "requestHash"
        private const val DISPATCHING = "dispatching"
        private const val UNKNOWN = "unknown"
        private const val OUTCOME_UNKNOWN = "DISPATCH_OUTCOME_UNKNOWN"

        fun underWay(record: JSONObject) = record.optString("status") == DISPATCHING
    }
}
