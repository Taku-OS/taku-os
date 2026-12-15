package org.agentos.lab;

/** Host-only account boundary. No Android sockets or real credentials in fixture tests. */
final class TakuProxyRelay {
    static final String DEFAULT_WORKER_BASE = "https://worker.taku.ai";
    interface TokenSupplier { TokenResult getAccessToken(boolean forceRefresh) throws java.io.IOException; }
    static TokenSupplier socketTokens() { return refresh -> TokenResult.ok("fixture-session"); }
    static final class TokenResult {
        final String accessToken, errorCode;
        private TokenResult(String token, String error) { accessToken = token; errorCode = error; }
        static TokenResult ok(String token) { return new TokenResult(token, null); }
        static TokenResult error(String code) { return new TokenResult(null, code); }
    }
}
