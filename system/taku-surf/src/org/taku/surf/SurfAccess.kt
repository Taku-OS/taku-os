package org.taku.surf

// Who may call which Surf method, and which sessions a call reaches. Kept free of Android so the
// host tests can check the rules themselves.

private const val ROOT_UID = 0
private const val SYSTEM_UID = 1000
private const val FIRST_APPLICATION_UID = 10_000

/** Read-only methods that expose no browsing content. */
private val CONTROL_METHODS = setOf("capabilities", "settings/read", "webapps/list")

/** Who a provider call acts for. [appUid] is set for an ordinary app: it reaches only the sessions it created. */
internal data class SurfCaller(val appUid: Int?)

/** History, bookmarks and site data are the phone owner's, not any caller's. */
internal fun surfOwnerDataMethod(method: String): Boolean =
    method.startsWith("history/") || method.startsWith("bookmarks/") || method == "data/clear"

/**
 * The provider's rule. [trusted] tells whether [uid] is root, system, shell, Surf itself or a
 * designated platform-signed Taku app; it is asked only when the method needs it. [allows] asks
 * the App Permission Center whether the app holds a scope.
 */
internal fun authorizeSurfCall(method: String, uid: Int, trusted: () -> Boolean, allows: (String) -> Boolean): SurfCaller {
    if (method == "agent/execute" || method == "agent/revoke") {
        // The Broker runs as root in development installs and as the system user on the ROM
        // (taku_broker, UID 1000; TAKU-587: refusing it made every Agent browser call fail).
        if (uid != ROOT_UID && uid != SYSTEM_UID) surfFail("PERMISSION_DENIED", "Broker identity required")
        return SurfCaller(null)
    }
    if (trusted()) return SurfCaller(null)
    // No grant extends to the owner's browsing data.
    if (surfOwnerDataMethod(method)) surfFail("PERMISSION_DENIED", "Caller is not authorized for Surf")
    // Any other app is governed by the App Permission Center (default deny), like every Taku
    // surface: reading what Surf offers needs taku.control; sessions, pages, scripts, settings
    // changes and web app changes act on the user's browsing and need taku.root.
    val scope = if (method in CONTROL_METHODS) "taku.control" else "taku.root"
    if (uid >= FIRST_APPLICATION_UID && allows(scope)) return SurfCaller(uid)
    surfFail("PERMISSION_DENIED", "Caller is not authorized for Surf")
}

/**
 * Whether a call made without a BScreen lease reaches [session]. An ordinary app ([appUid])
 * reaches only the sessions it created. A Surf window on a display other than the phone's own
 * ([windowDisplay], such as an Agent's BScreen) reaches only the sessions opened on that display
 * and those of the allocations admitted to it ([windowAllocations]): whatever it shows can reach a
 * model through screen capture, so the owner's tabs stay off it. Everyone else reaches every session.
 */
internal fun reachesSession(session: SurfSession, appUid: Int?, windowDisplay: Int?, windowAllocations: Set<String>): Boolean =
    when {
        appUid != null -> session.creatorUid == appUid
        windowDisplay != null -> session.ephemeralDisplayId == windowDisplay ||
            session.agentAllocation?.let { it in windowAllocations } == true
        else -> true
    }

/**
 * Whether [url] is one of Taku's own return links: where a sign-in that began in Taku (the Taku
 * account's, or an outside app's on the Connector page) sends the browser when it ends. They are
 * the only links that leave the web from a page; they are exactly `taku://auth/callback` (Google
 * sign-in for the Taku account: the one address auth.taku.ai returns to) and
 * `taku-account://composio/callback` (the Connector page), with the result in the query.
 */
internal fun takuReturnLink(url: String): Boolean {
    val uri = try { java.net.URI(url) } catch (_: Exception) { return false }
    val target = uri.scheme to uri.host
    return (target == ("taku" to "auth") || target == ("taku-account" to "composio")) && uri.rawPath == "/callback" &&
        uri.rawUserInfo == null && uri.port == -1
}

/**
 * Whether [url] is a page of Taku's own services (`https`, `taku.ai` or a subdomain of it). A
 * return link is accepted only as the next step after one: the account service and the connector
 * gateway end their sign-ins there, and no other site can send the browser into Taku.
 */
internal fun takuServicePage(url: String?): Boolean {
    val uri = try { java.net.URI(url ?: return false) } catch (_: Exception) { return false }
    val host = uri.host?.lowercase(java.util.Locale.ROOT) ?: return false
    return uri.scheme == "https" && uri.rawUserInfo == null && (host == "taku.ai" || host.endsWith(".taku.ai"))
}
