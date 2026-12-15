package org.taku.vault

import java.util.Locale

/**
 * Who is asking Android Autofill for a credential. An app sets `webDomain` and `webScheme` on its
 * own views and Android does not check them, so they count only when [trustedBrowser] says the
 * request came from a browser the system vouches for (Taku Surf, checked by package and platform
 * signature). [signers] are the requesting package's signing-certificate digests from the
 * package manager, never from the request.
 */
internal data class VaultAutofillCaller(
    val packageName: String?,
    val signers: List<String>?,
    val trustedBrowser: Boolean,
    val webDomain: String?,
    val webScheme: String?,
) {
    /** The HTTPS origin a trusted browser is showing, or null when there is none to trust. */
    fun webOrigin(): String? {
        if (!trustedBrowser) return null
        if (webScheme?.lowercase(Locale.ROOT) != "https") return null
        val host = webDomain?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        val origin = normalizeOrigin("https://$host") ?: return null
        return origin.takeIf { extractHost(it) == host }
    }

    /** What the user sees as the destination of a fill. */
    fun destination(): String = webOrigin() ?: packageName.orEmpty()
}

/** One suggestion in the Autofill dropdown. It names the item and carries no values. */
internal data class VaultAutofillOffer(
    val nonce: String,
    val vaultId: String,
    val presentation: String,
    val fields: List<String>,
    val requireVerification: Boolean,
)

internal object VaultAutofillMatcher {
    val LOGIN_FIELDS = listOf("username", "password")
    val CARD_FIELDS = listOf("number", "cvv", "holder", "exp_mmyy", "exp_month", "exp_year")

    /**
     * Whether [meta] may be offered to [caller]. Logins match a trusted browser's HTTPS origin the
     * way agent fills do (exact origin, subdomains only with `allowSubdomains`), or an app's
     * package when the app is still signed by the certificate the Vault recorded when the binding
     * was made. Cards go to any card form, but only behind the user's verification.
     */
    fun matches(meta: VaultMeta, caller: VaultAutofillCaller, wantCard: Boolean): Boolean {
        if (wantCard) return meta.kind == VaultKind.CARD
        if (meta.kind != VaultKind.LOGIN) return false
        val origin = caller.webOrigin()
        if (origin != null) {
            return meta.bindings.origins.any { it.startsWith("https://") && originMatches(origin, it, meta.policy.allowSubdomains) }
        }
        // A browser's own package says nothing about the page it shows.
        if (caller.trustedBrowser) return false
        val pkg = caller.packageName?.takeIf { it.isNotEmpty() } ?: return false
        if (pkg !in meta.bindings.packages) return false
        val recorded = meta.bindings.packageSigners[pkg] ?: return false
        return caller.signers?.contains(recorded) == true
    }

    /** Cards and items that ask for it are released only after BiometricPrompt or the screen lock. */
    fun requiresVerification(meta: VaultMeta): Boolean =
        meta.kind == VaultKind.CARD || meta.policy.requireBiometric
}
