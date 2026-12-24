package org.taku.surf

import android.content.Context
import android.content.Intent
import android.view.Display
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Passkeys (WebAuthn) in Surf: the one place that configures them on a WebView. On the phone's own
 * display, where this WebView can pass WebAuthn to Android's Credential Manager and a credential
 * provider is installed (Google Password Manager, a password manager app), Surf serves it as a
 * browser does, for any site (`WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER` with
 * `CREDENTIAL_MANAGER_SET_ORIGIN`). Everywhere else (an Agent's BScreen, an image without a
 * provider, an older WebView, or a WebView that refused the setting) the WebView would still show
 * pages the API and fail every request, leaving a sign-in stuck on its passkey step, so Surf hides
 * it ([SURF_NO_WEBAUTHN_SCRIPT]) and sites fall back to their other sign-in methods.
 */
internal object SurfWebAuthn {
    /** `android.service.credentials.CredentialProviderService.SERVICE_INTERFACE`. */
    private const val PROVIDER_SERVICE = "android.service.credentials.CredentialProviderService"

    enum class Setup { SERVED, HIDDEN, SETUP_FAILED }

    fun engineSupported(): Boolean =
        runCatching { WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION) }.getOrDefault(false)

    fun providerInstalled(context: Context): Boolean = runCatching {
        context.packageManager.queryIntentServices(Intent(PROVIDER_SERVICE), 0).isNotEmpty()
    }.getOrDefault(false)

    /** What a new WebView on [displayId] gets, before Surf learns whether the setting takes. */
    fun status(context: Context, displayId: Int, setupFailed: Boolean): SurfWebAuthnStatus =
        SurfWebAuthnStatus(engineSupported(), providerInstalled(context), displayId == Display.DEFAULT_DISPLAY, setupFailed)

    /** Configures [view] for [displayId]: serves passkeys when the status allows and the setting takes, else hides them. */
    fun apply(view: WebView, context: Context, displayId: Int): Setup {
        if (status(context, displayId, setupFailed = false).serves) {
            val served = runCatching {
                WebSettingsCompat.setWebAuthenticationSupport(view.settings, WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER)
                WebSettingsCompat.getWebAuthenticationSupport(view.settings) == WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER
            }.getOrDefault(false)
            if (served) return Setup.SERVED
            hide(view)
            return Setup.SETUP_FAILED
        }
        hide(view)
        return Setup.HIDDEN
    }

    private fun hide(view: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        runCatching { WebViewCompat.addDocumentStartJavaScript(view, SURF_NO_WEBAUTHN_SCRIPT, setOf("*")) }
    }
}
