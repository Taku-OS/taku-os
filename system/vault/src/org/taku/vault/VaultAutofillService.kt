package org.taku.vault

import android.app.assist.AssistStructure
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
import android.view.autofill.AutofillValue
import android.widget.RemoteViews
import java.util.Locale

/**
 * Standard Android AutofillService backed by the same encrypted TakuVault store,
 * unifying manual human autofill and blind agent execution.
 */
class VaultAutofillService : AutofillService() {
    private data class ParsedFields(
        var webDomain: String? = null,
        var usernameId: AutofillId? = null,
        var passwordId: AutofillId? = null,
        var cardNumberId: AutofillId? = null,
        var cardExpId: AutofillId? = null,
        var cardExpMonthId: AutofillId? = null,
        var cardExpYearId: AutofillId? = null,
        var cardCvvId: AutofillId? = null,
        var cardHolderId: AutofillId? = null,
    )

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
            traverse(structure.getWindowNodeAt(i).rootViewNode, parsed)
        }
        val wantCard = parsed.cardNumberId != null || parsed.cardCvvId != null
        val wantLogin = parsed.usernameId != null || parsed.passwordId != null
        if (!wantCard && !wantLogin) {
            callback.onSuccess(null)
            return
        }

        val store = VaultStore.get(this)
        val matches = store.findForAutofill(parsed.webDomain, pkg, wantCard)
        if (matches.isEmpty()) {
            callback.onSuccess(null)
            return
        }

        val responseBuilder = FillResponse.Builder()
        for ((meta, fields) in matches) {
            val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
                setTextViewText(android.R.id.text1, "${meta.label} · ${meta.maskedHint}")
            }
            val ds = Dataset.Builder()
            var boundAny = false
            if (wantCard) {
                parsed.cardNumberId?.let { id -> fields["number"]?.let { ds.setValue(id, AutofillValue.forText(it), presentation); boundAny = true } }
                parsed.cardCvvId?.let { id -> fields["cvv"]?.let { ds.setValue(id, AutofillValue.forText(it), presentation); boundAny = true } }
                parsed.cardHolderId?.let { id -> fields["holder"]?.let { ds.setValue(id, AutofillValue.forText(it), presentation); boundAny = true } }
                parsed.cardExpId?.let { id -> fields["exp_mmyy"]?.let { ds.setValue(id, AutofillValue.forText(it), presentation); boundAny = true } }
                parsed.cardExpMonthId?.let { id -> fields["exp_month"]?.let { ds.setValue(id, AutofillValue.forText(it), presentation); boundAny = true } }
                parsed.cardExpYearId?.let { id -> fields["exp_year"]?.let { ds.setValue(id, AutofillValue.forText(it), presentation); boundAny = true } }
            } else {
                parsed.usernameId?.let { id -> fields["username"]?.let { ds.setValue(id, AutofillValue.forText(it), presentation); boundAny = true } }
                parsed.passwordId?.let { id -> fields["password"]?.let { ds.setValue(id, AutofillValue.forText(it), presentation); boundAny = true } }
            }
            if (boundAny) responseBuilder.addDataset(ds.build())
        }
        callback.onSuccess(responseBuilder.build())
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        callback.onSuccess()
    }

    private fun traverse(node: AssistStructure.ViewNode?, out: ParsedFields) {
        if (node == null) return
        if (out.webDomain == null && !node.webDomain.isNullOrBlank()) {
            out.webDomain = node.webDomain
        }
        val id = node.autofillId
        if (id != null) {
            val hints = node.autofillHints?.map { it.lowercase(Locale.ROOT) }.orEmpty()
            val textHints = listOfNotNull(node.idEntry, node.hint, node.contentDescription?.toString())
                .joinToString(" ").lowercase(Locale.ROOT)
            when {
                hints.any { it.contains("creditcardnumber") || it == "cc-number" } || "card number" in textHints ->
                    if (out.cardNumberId == null) out.cardNumberId = id
                hints.any { it.contains("creditcardsecuritycode") || it == "cc-csc" } || "cvv" in textHints || "cvc" in textHints ->
                    if (out.cardCvvId == null) out.cardCvvId = id
                hints.any { it.contains("creditcardexpirationdate") || it == "cc-exp" } ->
                    if (out.cardExpId == null) out.cardExpId = id
                hints.any { it.contains("creditcardexpirationmonth") } ->
                    if (out.cardExpMonthId == null) out.cardExpMonthId = id
                hints.any { it.contains("creditcardexpirationyear") } ->
                    if (out.cardExpYearId == null) out.cardExpYearId = id
                hints.any { it.contains(View.AUTOFILL_HINT_PASSWORD) } || "password" in textHints ->
                    if (out.passwordId == null) out.passwordId = id
                hints.any { it.contains(View.AUTOFILL_HINT_USERNAME) || it.contains(View.AUTOFILL_HINT_EMAIL_ADDRESS) } ||
                    "username" in textHints || "email" in textHints ->
                    if (out.usernameId == null) out.usernameId = id
            }
        }
        for (i in 0 until node.childCount) {
            traverse(node.getChildAt(i), out)
        }
    }
}
