package org.taku.surf

object SurfRulesTest {
    private var checks = 0

    @JvmStatic
    fun main(args: Array<String>) {
        omniboxInput()
        providerAccess()
        sessionReach()
        tabGroupsAndValidation()
        returnLinks()
        println("SurfRulesTest: $checks checks passed")
    }

    private fun returnLinks() {
        // Google sign-in returns to the one address auth.taku.ai accepts; connectors to their own.
        for (url in listOf("taku://auth/callback?code=abc", "taku://auth/callback?error=access_denied",
            "taku-account://composio/callback?status=success")) {
            check(takuReturnLink(url), "return link: $url")
        }
        for (url in listOf("taku-account://auth/callback?code=abc", "taku://composio/callback", "taku://auth/other",
            "taku://user@auth/callback", "taku://auth:1/callback", "intent://auth/callback", "https://taku.ai/?code=abc")) {
            check(!takuReturnLink(url), "not a return link: $url")
        }
        check(takuServicePage("https://auth.taku.ai/auth/v1/callback"), "auth service page")
        check(!takuServicePage("https://taku.ai.example.com/"), "look-alike host")
        check(!takuServicePage("http://auth.taku.ai/"), "plain http")
    }

    private fun omniboxInput() {
        // A port or a path makes a one-word local name an address; searching would send it to the engine.
        for (input in listOf("nas:8080", "intranet/wiki", "[::1]", "[::1]:8080", "localhost", "localhost:3000/app",
            "192.168.1.10", "example.com", "example.com/path?q=1", "https://example.org", "http://nas")) {
            check(looksLikeUrlInput(input), "address: $input")
        }
        for (input in listOf("3.14", "kotlin", "hello world", "", "  ", ".com", "example.", "what is 1.5")) {
            check(!looksLikeUrlInput(input), "query: $input")
        }
        val google = SurfSearchEngine.GOOGLE.id
        expect("https://nas:8080/", resolveOmniboxInput("nas:8080", google))
        expect("https://intranet/wiki", resolveOmniboxInput("intranet/wiki", google))
        expect("https://[::1]/", resolveOmniboxInput("[::1]", google))
        expect("https://localhost/", resolveOmniboxInput(" localhost ", google))
        expect("https://example.com/", resolveOmniboxInput("Example.com", google))
        expect("https://www.google.com/search?q=3.14", resolveOmniboxInput("3.14", google))
        expect("https://duckduckgo.com/?q=hello+world", resolveOmniboxInput("hello world", "duckduckgo"))
        // An unknown engine falls back to Google, as settings/read reports it.
        expect("https://www.google.com/search?q=kotlin", resolveOmniboxInput("kotlin", "nope"))
        expectFailure("INVALID_ARGUMENT") { resolveOmniboxInput("   ", google) }
        // An explicit scheme is never searched for, even when it is not a web address.
        expectFailure("INVALID_ARGUMENT") { resolveOmniboxInput("ftp://example.org", google) }
    }

    private fun providerAccess() {
        val never: () -> Boolean = { throw AssertionError("trust must not be asked") }
        val all: (String) -> Boolean = { true }
        val none: (String) -> Boolean = { false }

        // The Broker methods need the Broker's identity (root, or the system user it runs as on
        // the ROM) and nothing else.
        for (uid in listOf(0, 1000)) {
            expect(SurfCaller(null), authorizeSurfCall("agent/execute", uid, never, none))
            expect(SurfCaller(null), authorizeSurfCall("agent/revoke", uid, never, none))
        }
        for (uid in listOf(2000, 10_123)) {
            expectFailure("PERMISSION_DENIED") { authorizeSurfCall("agent/execute", uid, { true }, all) }
        }

        // Trusted callers reach everything without a grant and without being scoped to an app.
        for (method in listOf("history/list", "history/clear", "bookmarks/add", "data/clear", "sessions/list", "cdp/send")) {
            expect(SurfCaller(null), authorizeSurfCall(method, 2000, { true }) { throw AssertionError("no grant for trusted") })
        }

        // The owner's browsing data is refused to apps whatever they were granted.
        for (method in listOf("history/list", "history/clear", "history/future", "bookmarks/list", "bookmarks/add",
            "bookmarks/remove", "data/clear")) {
            expectFailure("PERMISSION_DENIED") { authorizeSurfCall(method, 10_123, { false }, all) }
        }

        // Reads that show no browsing need taku.control; everything else needs taku.root, and the
        // call is scoped to the app.
        val control: (String) -> Boolean = { it == "taku.control" }
        for (method in listOf("capabilities", "settings/read", "webapps/list")) {
            expect(SurfCaller(10_123), authorizeSurfCall(method, 10_123, { false }, control))
        }
        for (method in listOf("sessions/list", "sessions/create", "sessions/update", "sessions/groups",
            "sessions/deduplicate", "sessions/closeGroup", "sessions/closeInactive", "sessions/stop",
            "sessions/closeAll", "cdp/send", "scripts/list", "settings/set", "webapps/inspect",
            "webapps/install", "webapps/open", "webapps/remove")) {
            expectFailure("PERMISSION_DENIED") { authorizeSurfCall(method, 10_123, { false }, control) }
            expect(SurfCaller(10_123), authorizeSurfCall(method, 10_123, { false }) { it == "taku.root" })
        }
        expectFailure("PERMISSION_DENIED") { authorizeSurfCall("sessions/list", 10_123, { false }, none) }
        // An untrusted UID below the application range is never governed by a grant.
        expectFailure("PERMISSION_DENIED") { authorizeSurfCall("sessions/list", 5000, { false }, all) }
    }

    private fun sessionReach() {
        fun session(creator: Int? = null, allocation: String? = null, display: Int? = null) =
            SurfSession(newSurfId(), null, "https://example.org/", null, 0, null, true, allocation, display, creator)
        val owner = session()
        val app = session(creator = 10_123)
        val agent = session(allocation = "a1")
        val ephemeral = session(display = 7)

        // Trusted callers and the phone's own windows reach every session.
        for (s in listOf(owner, app, agent, ephemeral)) check(reachesSession(s, null, null, emptySet()), "trusted reach")

        // An app reaches only what it created: not the owner's tabs, not another app's, not an Agent's.
        check(reachesSession(app, 10_123, null, emptySet()), "app reaches its own session")
        check(!reachesSession(app, 10_124, null, emptySet()), "app must not reach another app's session")
        for (s in listOf(owner, agent, ephemeral)) {
            check(!reachesSession(s, 10_123, null, emptySet()), "app must not reach a session it did not create")
        }

        // A window on another display reaches the sessions opened there and those of its allocations.
        check(reachesSession(ephemeral, null, 7, emptySet()), "window reaches its display's session")
        check(!reachesSession(ephemeral, null, 8, emptySet()), "window must not reach another display's session")
        check(reachesSession(agent, null, 7, setOf("a1")), "window reaches its allocation's session")
        check(!reachesSession(agent, null, 7, setOf("a2")), "window must not reach another allocation's session")
        check(!reachesSession(owner, null, 7, setOf("a1")), "window must not reach the owner's session")
        check(!reachesSession(app, null, 7, setOf("a1")), "window must not reach an app's session")
    }

    private fun tabGroupsAndValidation() {
        expect(null, validateGroupName(null))
        expect(null, validateGroupName(""))
        expect(null, validateGroupName("   "))
        expect("Research", validateGroupName(" Research "))
        expect("工作 / Reading", validateGroupName("工作 / Reading"))
        expectFailure("INVALID_ARGUMENT") { validateGroupName("a".repeat(41)) }
        expectFailure("INVALID_ARGUMENT") { validateGroupName("bad\nname") }
        expectFailure("INVALID_ARGUMENT") { validateGroupName(123) }
    }

    private fun check(condition: Boolean, message: String) {
        checks++
        if (!condition) throw AssertionError(message)
    }

    private fun expect(expected: Any?, actual: Any?) = check(expected == actual, "expected $expected, got $actual")

    private fun expectFailure(code: String, block: () -> Unit) {
        try {
            block()
        } catch (error: SurfError) {
            check(error.code == code, "expected $code, got ${error.code}: ${error.message}")
            return
        }
        throw AssertionError("expected $code")
    }
}
