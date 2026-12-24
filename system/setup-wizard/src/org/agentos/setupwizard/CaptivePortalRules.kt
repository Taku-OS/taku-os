// SPDX-License-Identifier: Apache-2.0
package org.agentos.setupwizard

import java.net.URI

// Decisions for the in-wizard captive portal sheet, modelled on AOSP CaptivePortalLogin at the
// pinned revision: the page loads on the portal network only, SSL errors are never bypassed,
// downloads and non-web links stay closed, and validation, not the page, decides when it's done.

/** NetworkMonitor's default probe. A redirect from it is the portal's sign-in page. */
internal const val DEFAULT_PORTAL_PROBE = "http://connectivitycheck.gstatic.com/generate_204"
internal const val PORTAL_REEVALUATE_MS = 5_000L

/** The connected Wi-Fi network needs sign-in until it validates. */
internal fun needsSignIn(captive: Boolean, validated: Boolean) = captive && !validated

/** The probe URL configured for NetworkMonitor, if it is a usable web URL; otherwise the default. */
internal fun portalUrl(configured: String?): String =
    configured?.takeIf { portalPage(it) && URI(it).host?.isNotEmpty() == true } ?: DEFAULT_PORTAL_PROBE

/** Only web pages load. Other schemes (intent:, tel:, file:, content:, javascript:) would leave setup. */
internal fun portalPage(url: String?): Boolean {
    val scheme = runCatching { URI(url ?: return false).scheme }.getOrNull()?.lowercase() ?: return false
    return scheme == "http" || scheme == "https"
}

internal enum class PortalBlock { LOCKED, NO_WEBVIEW, NO_NETWORK }

/** Before the user unlocks there is no WebView data directory; without a provider WebView throws. */
internal fun portalBlock(userUnlocked: Boolean, webViewInstalled: Boolean, networkPresent: Boolean): PortalBlock? = when {
    !userUnlocked -> PortalBlock.LOCKED
    !webViewInstalled -> PortalBlock.NO_WEBVIEW
    !networkPresent -> PortalBlock.NO_NETWORK
    else -> null
}

/** Ask the platform to probe again at most every [PORTAL_REEVALUATE_MS]; it rate-limits too. */
internal fun shouldReevaluate(now: Long, last: Long?): Boolean = last == null || now - last >= PORTAL_REEVALUATE_MS
