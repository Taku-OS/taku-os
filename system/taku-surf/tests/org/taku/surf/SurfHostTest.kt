package org.taku.surf

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Surf host checks: the Vault fill taint survives history navigation, and the fill script both
 * keeps filled secrets out of restored form state and empties them when the page is left.
 * The script itself runs in Node (tests/fill-script-harness.mjs) against a small fake DOM.
 */
object SurfHostTest {
    private var passed = 0

    @JvmStatic
    fun main(args: Array<String>) {
        taintOutlivesHistoryNavigation()
        writeFillScript(File(args[0]))
        // The passkey-hiding script runs in Node too (tests/no-webauthn-harness.mjs).
        if (args.size > 2) File(args[2]).writeText(surfDocumentBootstrap("testBridge", "marker"))
        if (args.size > 1) File(args[1]).writeText(SURF_NO_WEBAUTHN_SCRIPT)
        println("ALL $passed SURF HOST TESTS PASSED")
    }

    private fun check(condition: Boolean, message: String) {
        if (!condition) throw AssertionError("FAIL: $message")
    }

    private fun expectTainted(block: () -> Unit) {
        try {
            block()
            throw AssertionError("FAIL: expected DOCUMENT_SECRET_TAINTED")
        } catch (error: SurfError) {
            check(error.code == "DOCUMENT_SECRET_TAINTED", "Expected DOCUMENT_SECRET_TAINTED, got ${error.code}")
        }
    }

    private fun taintOutlivesHistoryNavigation() {
        val shop = "https://shop.example"
        val other = "https://news.example"
        val taint = SurfSecretTaint()
        taint.requireEvaluationAllowed(shop)

        // vault_fill(submit:false) on the checkout page, then Page.navigate elsewhere.
        taint.taint(shop)
        taint.requireEvaluationAllowed(other)
        taint.requireScriptAllowed(other)

        // sessions/back commits a new document of the checkout origin with the card restored.
        expectTainted { taint.requireEvaluationAllowed(shop) }
        expectTainted { taint.requireScriptAllowed(shop) }
        check(taint.isTainted(shop) && !taint.isTainted(other), "Only the filled origin is tainted")

        // Closing the session drops the page and its history.
        taint.clear()
        taint.requireEvaluationAllowed(shop)
        passed++
    }

    private fun writeFillScript(out: File) {
        val payload = JSONObject()
            .put("entries", JSONArray()
                .put(JSONObject().put("field", "number").put("value", "4242424242424242").put("isSecret", true))
                .put(JSONObject().put("field", "cvv").put("value", "737").put("isSecret", true))
                .put(JSONObject().put("field", "holder").put("value", "Ada Lovelace").put("isSecret", false)))
            .put("submit", false)
            .put("maskVisual", true)
        out.writeText(surfVaultFillScript("data-taku-test", null, "https://shop.example", payload.toString()))
        passed++
    }
}
