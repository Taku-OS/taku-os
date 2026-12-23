package org.taku.surf

import android.content.Context
import android.content.Intent
import android.webkit.WebView
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Passkeys (WebAuthn) in Surf. Where this WebView can pass WebAuthn to Android's Credential Manager
 * and a credential provider is installed (Google Password Manager, a password manager app), Surf
 * serves it as a browser does, for any site. Where it cannot (an emulator image without a provider,
 * an older WebView), the WebView would still show pages the API and then fail every request, so Surf
 * hides it ([SURF_NO_WEBAUTHN_SCRIPT]) and sites fall back to their other sign-in methods.
 */
internal object SurfWebAuthn {
    /** `android.service.credentials.CredentialProviderService.SERVICE_INTERFACE`. */
    private const val PROVIDER_SERVICE = "android.service.credentials.CredentialProviderService"

    fun apply(view: WebView, context: Context) {
        if (served(context)) {
            WebSettingsCompat.setWebAuthenticationSupport(view.settings, WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER)
        } else if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(view, SURF_NO_WEBAUTHN_SCRIPT, setOf("*"))
        }
    }

    fun served(context: Context): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION) && providerInstalled(context)

    private fun providerInstalled(context: Context): Boolean = runCatching {
        context.packageManager.queryIntentServices(Intent(PROVIDER_SERVICE), 0).isNotEmpty()
    }.getOrDefault(false)
}
