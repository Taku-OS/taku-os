package org.taku.vault

import android.app.PendingIntent
import android.app.assist.AssistStructure
import android.content.Intent
import android.content.pm.PackageManager
import android.os.CancellationSignal
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import android.view.View
import android.view.autofill.AutofillId
import android.widget.RemoteViews
import java.util.Locale

/**
 * Standard Android AutofillService backed by the same encrypted TakuVault store, for the user
 * filling other apps and Surf pages by hand.
 *
 * Suggestions carry no values. Each one names an item and opens [VaultAutofillAuthActivity]
 * when picked, which releases the values (after BiometricPrompt for cards and items that require
 * it). A web domain counts only from Taku Surf; any other app is matched by its package and the
 * signing certificate recorded when the item was bound to it.
 */
class VaultAutofillService : AutofillService() {
    private class ParsedFields {
        val webOrigins = LinkedHashSet<Pair<String?, String?>>()
        var usernameId: AutofillId? = null
        var passwordId: AutofillId? = null
        var cardNumberId: AutofillId? = null
        var cardExpId: AutofillId? = null
        var cardExpMonthId: AutofillId? = null
        var cardExpYearId: AutofillId? = null
        var cardCvvId: AutofillId? = null
        var cardHolderId: AutofillId? = null
    }

    override fun onFillRequest(
        request: FillRequest,
        cancellationSignal: CancellationSignal,
        callback: FillCallback,
    ) {
        val context = request.fillContexts.lastOrNull() ?: run { callback.onSuccess(null); return }
        val structure = context.structure
        val parsed = ParsedFields()
        val pkg = structure.activityComponent?.packageName
        for (i in 0 until structure.windowNodeCount) {
            traverse(structure.getWindowNodeAt(i).rootViewNode, null, null, parsed)
        }
        val wantCard = parsed.cardNumberId != null || parsed.cardCvvId != null
        val wantLogin = parsed.usernameId != null || parsed.passwordId != null
        if (!wantCard && !wantLogin) {
            callback.onSuccess(null)
            return
        }

        // Fields from two different pages (say a page and a frame inside it) have no single origin.
        val web = parsed.webOrigins.singleOrNull()
        val caller = VaultAutofillCaller(
            packageName = pkg,
            signers = pkg?.let { AndroidVaultHost(this).packageSigners(it) },
            trustedBrowser = pkg != null && isSystemBrowser(pkg),
            webDomain = web?.first,
            webScheme = web?.second,
        )
        val targets = LinkedHashMap<String, Any>()
        if (wantCard) {
            parsed.cardNumberId?.let { targets["number"] = it }
            parsed.cardCvvId?.let { targets["cvv"] = it }
            parsed.cardHolderId?.let { targets["holder"] = it }
            parsed.cardExpId?.let { targets["exp_mmyy"] = it }
            parsed.cardExpMonthId?.let { targets["exp_month"] = it }
            parsed.cardExpYearId?.let { targets["exp_year"] = it }
        } else {
            parsed.usernameId?.let { targets["username"] = it }
            parsed.passwordId?.let { targets["password"] = it }
        }

        val offers = VaultStore.get(this).offerAutofill(caller, wantCard, targets)
        if (offers.isEmpty()) {
            callback.onSuccess(null)
            return
        }
        val responseBuilder = FillResponse.Builder()
        for (offer in offers) {
            val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
                setTextViewText(android.R.id.text1, offer.presentation)
            }
            // Mutable because Android adds the request's structure to the Intent; explicit, and
            // the activity trusts only the nonce, which it looks up in the Vault.
            val intent = Intent(this, VaultAutofillAuthActivity::class.java)
                .putExtra(VaultAutofillAuthActivity.EXTRA_NONCE, offer.nonce)
                .setIdentifier(offer.nonce)
            val sender = PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_ONE_SHOT,
            ).intentSender
            // Placeholders only: the values come from VaultAutofillAuthActivity after the pick.
            val dataset = Dataset.Builder(presentation)
            for (field in offer.fields) dataset.setValue(targets.getValue(field) as AutofillId, null)
            dataset.setAuthentication(sender)
            responseBuilder.addDataset(dataset.build())
        }
        callback.onSuccess(responseBuilder.build())
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        callback.onSuccess()
    }

    /** Taku Surf, the system browser, signed with the platform key like the Vault. */
    private fun isSystemBrowser(pkg: String): Boolean =
        pkg == SURF_PACKAGE && packageManager.checkSignatures(pkg, "android") == PackageManager.SIGNATURE_MATCH

    private fun traverse(node: AssistStructure.ViewNode?, domain: String?, scheme: String?, out: ParsedFields) {
        if (node == null) return
        // A page's domain applies to the fields below it, not to the whole window.
        val ownDomain = !node.webDomain.isNullOrBlank()
        val nodeDomain = if (ownDomain) node.webDomain else domain
        val nodeScheme = if (ownDomain) node.webScheme else scheme
        val id = node.autofillId
        if (id != null) {
            val hints = node.autofillHints?.map { it.lowercase(Locale.ROOT) }.orEmpty()
            val textHints = listOfNotNull(node.idEntry, node.hint, node.contentDescription?.toString())
                .joinToString(" ").lowercase(Locale.ROOT)
            var captured = false
            when {
                hints.any { it.contains("creditcardnumber") || it == "cc-number" } || "card number" in textHints ->
                    if (out.cardNumberId == null) { out.cardNumberId = id; captured = true }
                hints.any { it.contains("creditcardsecuritycode") || it == "cc-csc" } || "cvv" in textHints || "cvc" in textHints ->
                    if (out.cardCvvId == null) { out.cardCvvId = id; captured = true }
                hints.any { it.contains("creditcardexpirationdate") || it == "cc-exp" } ->
                    if (out.cardExpId == null) { out.cardExpId = id; captured = true }
                hints.any { it.contains("creditcardexpirationmonth") } ->
                    if (out.cardExpMonthId == null) { out.cardExpMonthId = id; captured = true }
                hints.any { it.contains("creditcardexpirationyear") } ->
                    if (out.cardExpYearId == null) { out.cardExpYearId = id; captured = true }
                hints.any { it.contains(View.AUTOFILL_HINT_PASSWORD) } || "password" in textHints ->
                    if (out.passwordId == null) { out.passwordId = id; captured = true }
                hints.any { it.contains(View.AUTOFILL_HINT_USERNAME) || it.contains(View.AUTOFILL_HINT_EMAIL_ADDRESS) } ||
                    "username" in textHints || "email" in textHints ->
                    if (out.usernameId == null) { out.usernameId = id; captured = true }
            }
            if (captured) out.webOrigins.add(nodeDomain to nodeScheme)
        }
        for (i in 0 until node.childCount) {
            traverse(node.getChildAt(i), nodeDomain, nodeScheme, out)
        }
    }

    private companion object {
        const val SURF_PACKAGE = "org.taku.surf"
    }
}
