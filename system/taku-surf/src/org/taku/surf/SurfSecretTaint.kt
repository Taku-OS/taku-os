package org.taku.surf

/**
 * The origins a Vault fill put secrets into, for one page (one session's WebView).
 *
 * The taint belongs to the origin, not to the document: going back or forward, or reloading,
 * makes a new document, and Chromium restores the filled form values into it. So once an origin
 * is filled, agent JavaScript (`Runtime.evaluate`) and new document-start scripts stay refused on
 * that origin for as long as this page and its history exist. A navigation elsewhere does not
 * clear it, because the filled entry stays in the history the agent can return to. Only closing
 * the session (or Surf rebuilding the page without its history) ends it.
 */
internal class SurfSecretTaint {
    private val origins = LinkedHashSet<String>()

    /** Called before any secret goes into a document of [origin]. */
    fun taint(origin: String) {
        origins.add(origin)
    }

    fun isTainted(origin: String): Boolean = origin in origins

    /** Refuses agent JavaScript on a filled origin. */
    fun requireEvaluationAllowed(origin: String) {
        if (isTainted(origin)) {
            throw SurfError(
                "DOCUMENT_SECRET_TAINTED",
                "JavaScript evaluation is blocked on this site in this session after a Vault fill",
            )
        }
    }

    /** Refuses a new document-start script for a filled origin. */
    fun requireScriptAllowed(origin: String) {
        if (isTainted(origin)) {
            throw SurfError(
                "DOCUMENT_SECRET_TAINTED",
                "Script injection is blocked on this site in this session after a Vault fill",
            )
        }
    }

    fun clear() {
        origins.clear()
    }
}
