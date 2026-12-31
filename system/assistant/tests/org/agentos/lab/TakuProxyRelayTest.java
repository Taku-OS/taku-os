package org.agentos.lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Host loopback test for TakuProxyRelay + TakuCreditsCatalog covering fail-closed local token checks,
 * header sanitization, upstream 503 pass-through vs 401 single retry, SSE streaming, BYOK coexistence,
 * legacy model allowlist boundaries, instant revocation on deactivate(), the phone proxy route to
 * the upstream, and complete 502 replies when the upstream cannot be reached.
 */
public final class TakuProxyRelayTest {
    private static final class MemoryStore implements SystemAiSettings.Store {
        final Map<String, String> values = new HashMap<>();

        @Override public String get(String key) { return values.get(key); }
        @Override public void put(String key, String value) { values.put(key, value); }
        @Override public void delete(String key) { values.remove(key); }
        @Override public Map<String, String> list() { return values; }
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("taku-proxy-relay-test").toFile();
        File providersFile = new File(dir, "providers.json");
        File secretsFile = new File(dir, "taku-credentials.json");

        // Pre-populate existing high-priority BYOK provider and scene binding.
        MemoryStore store = new MemoryStore();
        JSONObject initialConfig =
                new JSONObject()
                        .put("version", 1)
                        .put("updated_at", 1000L)
                        .put("updated_by", "user")
                        .put(
                                "providers",
                                new JSONArray()
                                        .put(
                                                new JSONObject()
                                                        .put("id", "byok-openrouter")
                                                        .put("name", "My OpenRouter BYOK")
                                                        .put("preset", "openrouter")
                                                        .put("fallback", new JSONArray()
                                                                .put("taku-credits/deepseek/deepseek-v4-pro")
                                                                .put("byok-openrouter/deepseek/deepseek-v4-pro"))
                                                        .put("credentialRef", "byok-openrouter")))
                        .put("models", new JSONObject().put("byok-openrouter", new JSONArray().put("anthropic/claude-opus")))
                        .put(
                                "groups",
                                new JSONArray()
                                        .put(
                                                new JSONObject()
                                                        .put("id", "route-assistant")
                                                        .put("members", new JSONArray().put("byok-openrouter/anthropic/claude-opus"))
                                                        .put("routing", "order"))
                                        .put(
                                                new JSONObject()
                                                        .put("id", "route-legacy-taku")
                                                        .put("members", new JSONArray()
                                                                .put("taku-credits/deepseek/deepseek-v4-pro:high")
                                                                .put("taku-credits/deepseek/deepseek-v4-flash")
                                                                .put("taku-credits/moonshotai/kimi-k2.7-code:low+high")
                                                                .put("taku-credits/minimax/minimax-m4")
                                                                .put("taku-credits/claude-opus-4-5")
                                                                .put("taku-credits/claude-sonnet-4-5:medium")
                                                                .put("taku-credits/gpt-5.5:low")
                                                                .put("byok-openrouter/deepseek/deepseek-v4-pro"))
                                                        .put("routing", "weight")
                                                        .put("pick", "taku-credits/deepseek/deepseek-v4-pro:high")
                                                        .put("classifier", "taku-credits/deepseek/deepseek-v4-flash")
                                                        .put("off", new JSONArray().put("taku-credits/claude-opus-4-5"))
                                                        .put("fast", new JSONArray().put("taku-credits/moonshotai/kimi-k2.7-code:low+high"))
                                                        .put("weights", new JSONObject()
                                                                .put("taku-credits/deepseek/deepseek-v4-pro:high", 3)
                                                                .put("byok-openrouter/deepseek/deepseek-v4-pro", 1))
                                                        .put("rules", new JSONArray().put(
                                                                new JSONObject()
                                                                        .put("use", "taku-credits/claude-sonnet-4-5:medium")
                                                                        .put("more", new JSONArray()
                                                                                .put("taku-credits/deepseek/deepseek-v4-pro:high")
                                                                                .put("taku-credits/claude-sonnet-4-5:medium"))
                                                                        .put("useEffort", "high")
                                                                        .put("images", true)))))
                        .put("scenes", new JSONObject().put("assistant", "group/route-assistant"));
        store.put(SystemAiSettings.CONFIG, initialConfig.toString());
        Files.writeString(
                secretsFile.toPath(),
                new JSONObject().put("byok-openrouter", new JSONObject().put("key", "byok-test-placeholder")).toString());

        AtomicReference<String> currentJwt = new AtomicReference<>("jwt-v1");
        AtomicInteger forceRefreshCalls = new AtomicInteger();
        AtomicInteger upstreamMode = new AtomicInteger(0); // 0=ok, 1=503, 2=401-once-then-200, 3=401-always
        AtomicInteger upstreamHits = new AtomicInteger();
        AtomicReference<String> lastUpstreamPath = new AtomicReference<>("");
        AtomicReference<String> lastUpstreamAuth = new AtomicReference<>("");
        AtomicReference<String> lastUpstreamXApiKey = new AtomicReference<>(null);
        AtomicReference<String> lastUpstreamXGoogApiKey = new AtomicReference<>(null);
        AtomicReference<String> lastUpstreamUserAgent = new AtomicReference<>(null);
        AtomicReference<String> lastUpstreamAccept = new AtomicReference<>(null);
        AtomicReference<String> lastUpstreamIdempotency = new AtomicReference<>(null);
        AtomicReference<String> lastUpstreamBody = new AtomicReference<>("");

        HttpServer upstream = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        upstream.createContext("/", exchange -> {
            upstreamHits.incrementAndGet();
            lastUpstreamPath.set(exchange.getRequestURI().toString());
            lastUpstreamAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastUpstreamXApiKey.set(exchange.getRequestHeaders().getFirst("x-api-key"));
            lastUpstreamXGoogApiKey.set(exchange.getRequestHeaders().getFirst("x-goog-api-key"));
            lastUpstreamUserAgent.set(exchange.getRequestHeaders().getFirst("User-Agent"));
            lastUpstreamAccept.set(exchange.getRequestHeaders().getFirst("Accept"));
            lastUpstreamIdempotency.set(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            lastUpstreamBody.set(readBody(exchange.getRequestBody()));

            int mode = upstreamMode.get();
            if (mode == 1) {
                send(exchange, 503, "application/json", "{\"error\":\"upstream_busy\"}");
                return;
            }
            if (mode == 2) {
                if (!"Bearer jwt-v2".equals(lastUpstreamAuth.get())) {
                    send(exchange, 401, "application/json", "{\"error\":\"stale_jwt\"}");
                    return;
                }
            } else if (mode == 3) {
                send(exchange, 401, "application/json", "{\"error\":\"always_unauthorized\"}");
                return;
            }

            if (lastUpstreamPath.get().startsWith("/openai/v1/responses")) {
                byte[] sse = ("event: response.output_text.delta\ndata: {\"delta\":\"hi\"}\n\ndata: [DONE]\n\n")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, sse.length);
                exchange.getResponseBody().write(sse);
                exchange.close();
                return;
            }
            send(exchange, 200, "application/json", "{\"ok\":true,\"path\":\"" + lastUpstreamPath.get() + "\"}");
        });
        upstream.start();
        String upstreamBase = "http://127.0.0.1:" + upstream.getAddress().getPort();

        TakuProxyRelay.TokenSupplier supplier = forceRefresh -> {
            if (forceRefresh) {
                forceRefreshCalls.incrementAndGet();
                currentJwt.set("jwt-v2");
            }
            return TakuProxyRelay.TokenResult.ok(currentJwt.get());
        };
        TakuProxyRelay.ProviderStoreBridge bridge = new TakuProxyRelay.ProviderStoreBridge() {
            @Override
            public void register(String relayToken) throws Exception {
                TakuCreditsCatalog.registerProvider(store, providersFile, secretsFile, relayToken);
            }

            @Override
            public void unregister() throws Exception {
                TakuCreditsCatalog.unregisterProvider(store, providersFile, secretsFile);
            }
        };

        TakuProxyRelay relay = new TakuProxyRelay(0, upstreamBase, upstreamBase, supplier, bridge, PhoneNetwork.SYSTEM);
        relay.startServer();
        String relayBase = "http://127.0.0.1:" + relay.port();

        try {
            // 1. Default gateway origin & synced model catalog verification
            check("https://worker.taku.ai".equals(TakuProxyRelay.DEFAULT_AI_PROXY_BASE),
                    "DEFAULT_AI_PROXY_BASE must point to https://worker.taku.ai");
            check(TakuCreditsCatalog.ALL_REGISTERED_MODELS.size() == 28,
                    "expected 28 registered models, got " + TakuCreditsCatalog.ALL_REGISTERED_MODELS.size());
            // Unified Model Catalog Responses (13)
            for (String m : new String[]{
                    "glm-5.3", "doubao-seed-turbo", "doubao-seed-pro", "gpt-5.6-luna", "gpt-5.6-sol",
                    "deepseek-v4-pro", "deepseek-v4-flash", "kimi-k2.7-code", "minimax-m4",
                    "muse-ember-1.1", "deepseek-v4-flash-fast", "inkling-2-small", "gpt-6-luna"}) {
                check(TakuCreditsCatalog.isRegisteredModel(m), m + " must be registered");
                check(TakuCreditsCatalog.supportsResponsesProtocol(m), m + " supports responses");
                check(!TakuCreditsCatalog.supportsMessagesProtocol(m), m + " must NOT support messages");
                check("/models/v1/responses".equals(TakuCreditsCatalog.resolveResponsesUpstreamPath(m)),
                        m + " must dispatch to /models/v1/responses");
                check(TakuCreditsCatalog.resolveMessagesUpstreamPath(m) == null,
                        m + " must reject messages locally");
            }
            // Legacy prefixed aliases remain routable without duplicating registered picker entries
            for (String alias : new String[]{
                    "deepseek/deepseek-v4-pro", "deepseek/deepseek-v4-flash",
                    "moonshotai/kimi-k2.7-code", "minimax/minimax-m4"}) {
                check(!TakuCreditsCatalog.isRegisteredModel(alias), alias + " must not duplicate picker list");
                check(TakuCreditsCatalog.isAllowedModel(alias), alias + " must remain routable");
                check("/models/v1/responses".equals(TakuCreditsCatalog.resolveResponsesUpstreamPath(alias)),
                        alias + " must dispatch to /models/v1/responses");
            }
            // Unified Model Catalog Messages (3)
            for (String m : new String[]{"claude-opus-5", "claude-sonnet-5", "claude-haiku-5.5"}) {
                check(TakuCreditsCatalog.isRegisteredModel(m), m + " must be registered");
                check(TakuCreditsCatalog.supportsMessagesProtocol(m), m + " supports messages");
                check(!TakuCreditsCatalog.supportsResponsesProtocol(m), m + " must NOT support responses");
                check("/models/v1/messages".equals(TakuCreditsCatalog.resolveMessagesUpstreamPath(m)),
                        m + " must dispatch to /models/v1/messages");
                check(TakuCreditsCatalog.resolveResponsesUpstreamPath(m) == null,
                        m + " must reject responses locally");
            }
            // Legacy Responses (2; gpt-5.5 retired due to missing retail price -> uniapi_fallback)
            for (String m : new String[]{"gpt-5.6-terra", "glm-5.2"}) {
                check(TakuCreditsCatalog.isRegisteredModel(m), m + " must be registered");
                check("/openai/v1/responses".equals(TakuCreditsCatalog.resolveResponsesUpstreamPath(m)),
                        m + " must dispatch to /openai/v1/responses");
            }
            check("/claude/v1/messages".equals(TakuCreditsCatalog.resolveMessagesUpstreamPath("glm-5.2")),
                    "glm-5.2 also supports /claude/v1/messages");
            check(TakuCreditsCatalog.resolveMessagesUpstreamPath("gpt-5.6-terra") == null,
                    "gpt-5.6-terra must reject messages locally");
            // Legacy Claude Messages (7, with corrected 4.5 dated IDs)
            for (String m : new String[]{
                    "claude-opus-4-8", "claude-opus-4-7", "claude-opus-4-6", "claude-sonnet-4-6",
                    "claude-opus-4-5-20251101", "claude-sonnet-4-5-20250929", "claude-haiku-4-5-20251001"}) {
                check(TakuCreditsCatalog.isRegisteredModel(m), m + " must be registered");
                check("/claude/v1/messages".equals(TakuCreditsCatalog.resolveMessagesUpstreamPath(m)),
                        m + " must dispatch to /claude/v1/messages");
                check(TakuCreditsCatalog.resolveResponsesUpstreamPath(m) == null,
                        m + " must reject responses locally");
            }
            // Legacy Gemini native (2)
            for (String m : new String[]{"gemini-3.1-pro-preview", "gemini-3.5-flash"}) {
                check(TakuCreditsCatalog.isRegisteredModel(m), m + " must be registered");
                check(TakuCreditsCatalog.supportsGeminiProtocol(m), m + " supports gemini");
                check(TakuCreditsCatalog.resolveResponsesUpstreamPath(m) == null,
                        m + " must reject responses locally");
                check(TakuCreditsCatalog.resolveMessagesUpstreamPath(m) == null,
                        m + " must reject messages locally");
            }
            // Decision model (1)
            check(TakuCreditsCatalog.isRegisteredModel("jev-latest"), "jev-latest must be registered");
            check(TakuCreditsCatalog.isDecisionModel("jev-latest"), "jev-latest must be marked decision");
            check(TakuCreditsCatalog.resolveResponsesUpstreamPath("jev-latest") == null,
                    "jev-latest must reject responses locally");
            check(TakuCreditsCatalog.resolveMessagesUpstreamPath("jev-latest") == null,
                    "jev-latest must reject messages locally");
            // Pending, retired, or unaccepted IDs must stay unregistered
            for (String excluded : new String[]{
                    "gpt-6.1-sol", "glm-latest", "gpt-5.5", "claude-opus-4-5", "claude-sonnet-4-5",
                    "doubao-seed-2.1-pro"}) {
                check(!TakuCreditsCatalog.isRegisteredModel(excluded), excluded + " must NOT be registered");
                check(!TakuCreditsCatalog.isAllowedModel(excluded), excluded + " must NOT be allowed");
            }

            // Before activation: requests must fail closed with 401
            HttpRes beforeActivate = callHttp("POST", relayBase + "/openai/v1/chat/completions", "taku-relay-fake", false, null, "{\"x\":1}");
            check(beforeActivate.status == 401, "inactive relay must reject 401");

            // 2. Activation writes 256-bit relay token only to taku-credentials.json & preserves BYOK/scenes
            String relayToken = relay.activate();
            check(relayToken.matches("taku-relay-[0-9a-f]{64}"), "relay token must be 256-bit hex");

            String settingsJson = store.get(SystemAiSettings.CONFIG);
            check(!settingsJson.contains(relayToken), "Settings.Global must NOT contain TAKU_PROXY_RELAY_TOKEN");
            check(!settingsJson.contains("jwt-v1"), "Settings.Global must NOT contain Supabase JWT");

            JSONObject configObj = new JSONObject(settingsJson);
            check("group/route-assistant".equals(configObj.getJSONObject("scenes").getString("assistant")),
                    "assistant scene binding must remain unchanged");
            JSONArray providers = configObj.getJSONArray("providers");
            check(providers.length() == 2, "must retain BYOK + add taku-credits, got " + providers.length());
            JSONObject takuProvider = null;
            for (int i = 0; i < providers.length(); i++) {
                JSONObject p = providers.getJSONObject(i);
                if ("taku-credits".equals(p.optString("id"))) takuProvider = p;
            }
            check(takuProvider != null, "taku-credits provider must exist");
            check(!takuProvider.has("chat"), "taku-credits must omit legacy chat base so Magpie uses responses");
            check("http://127.0.0.1:3426/models/v1".equals(takuProvider.optString("responses")),
                    "taku-credits responses base must point to /models/v1");
            check("http://127.0.0.1:3426/models".equals(takuProvider.optString("anthropic")),
                    "taku-credits anthropic base must point to /models");
            check("http://127.0.0.1:3426/gemini/v1beta".equals(takuProvider.optString("gemini")),
                    "taku-credits gemini base must point to /gemini/v1beta");
            check("http://127.0.0.1:3426/decide".equals(takuProvider.optString("decide")),
                    "taku-credits decide base must point to /decide");

            JSONArray registeredModels = configObj.getJSONObject("models").getJSONArray("taku-credits");
            check(registeredModels.length() == 28,
                    "taku-credits models array must contain 28 models, got " + registeredModels.length());
            java.util.Set<String> registeredSet = new java.util.HashSet<>();
            for (int i = 0; i < registeredModels.length(); i++) registeredSet.add(registeredModels.getString(i));
            check(registeredSet.contains("jev-latest")
                    && registeredSet.contains("claude-opus-5")
                    && registeredSet.contains("claude-sonnet-5")
                    && registeredSet.contains("claude-haiku-5.5")
                    && registeredSet.contains("doubao-seed-turbo")
                    && registeredSet.contains("doubao-seed-pro")
                    && registeredSet.contains("minimax-m4")
                    && registeredSet.contains("muse-ember-1.1")
                    && registeredSet.contains("deepseek-v4-flash-fast")
                    && registeredSet.contains("inkling-2-small")
                    && registeredSet.contains("gpt-6-luna")
                    && registeredSet.contains("gemini-3.1-pro-preview")
                    && registeredSet.contains("gemini-3.5-flash")
                    && registeredSet.contains("claude-opus-4-5-20251101")
                    && registeredSet.contains("claude-sonnet-4-5-20250929"),
                    "registered models missing synced entries: " + registeredSet);

            // Verify legacy taku-credits model references in groups and provider fallbacks were migrated cleanly
            JSONObject byokProvider = null;
            for (int i = 0; i < providers.length(); i++) {
                JSONObject p = providers.getJSONObject(i);
                if ("byok-openrouter".equals(p.optString("id"))) byokProvider = p;
            }
            check(byokProvider != null, "byok-openrouter must still exist");
            JSONArray byokFallback = byokProvider.getJSONArray("fallback");
            check("taku-credits/deepseek-v4-pro".equals(byokFallback.getString(0)),
                    "taku-credits fallback ref must migrate, got " + byokFallback);
            check("byok-openrouter/deepseek/deepseek-v4-pro".equals(byokFallback.getString(1)),
                    "non-taku-credits fallback ref must remain untouched, got " + byokFallback);

            JSONArray groupsAfter = configObj.getJSONArray("groups");
            check(groupsAfter.length() == 2, "both routing groups must survive");
            JSONObject legacyGroup = groupsAfter.getJSONObject(1);
            check("route-legacy-taku".equals(legacyGroup.getString("id"))
                    && "weight".equals(legacyGroup.getString("routing")),
                    "group id and routing strategy must be preserved");
            JSONArray migratedMembers = legacyGroup.getJSONArray("members");
            check(migratedMembers.length() == 8, "member count preserved, got " + migratedMembers);
            check("taku-credits/deepseek-v4-pro:high".equals(migratedMembers.getString(0))
                    && "taku-credits/deepseek-v4-flash".equals(migratedMembers.getString(1))
                    && "taku-credits/kimi-k2.7-code:low+high".equals(migratedMembers.getString(2))
                    && "taku-credits/minimax-m4".equals(migratedMembers.getString(3))
                    && "taku-credits/claude-opus-4-5-20251101".equals(migratedMembers.getString(4))
                    && "taku-credits/claude-sonnet-4-5-20250929:medium".equals(migratedMembers.getString(5))
                    && "taku-credits/gpt-5.6-luna:low".equals(migratedMembers.getString(6))
                    && "byok-openrouter/deepseek/deepseek-v4-pro".equals(migratedMembers.getString(7)),
                    "group members must preserve order, effort suffixes, and BYOK refs: " + migratedMembers);
            check("taku-credits/deepseek-v4-pro:high".equals(legacyGroup.getString("pick")),
                    "group pick migrated");
            check("taku-credits/deepseek-v4-flash".equals(legacyGroup.getString("classifier")),
                    "group classifier migrated");
            check("taku-credits/claude-opus-4-5-20251101".equals(legacyGroup.getJSONArray("off").getString(0)),
                    "group off migrated");
            check("taku-credits/kimi-k2.7-code:low+high".equals(legacyGroup.getJSONArray("fast").getString(0)),
                    "group fast migrated");
            JSONObject migratedWeights = legacyGroup.getJSONObject("weights");
            check(migratedWeights.getInt("taku-credits/deepseek-v4-pro:high") == 3
                    && !migratedWeights.has("taku-credits/deepseek/deepseek-v4-pro:high")
                    && migratedWeights.getInt("byok-openrouter/deepseek/deepseek-v4-pro") == 1,
                    "group weights migrated cleanly: " + migratedWeights);
            JSONObject migratedRule = legacyGroup.getJSONArray("rules").getJSONObject(0);
            check("taku-credits/claude-sonnet-4-5-20250929:medium".equals(migratedRule.getString("use"))
                    && "high".equals(migratedRule.getString("useEffort"))
                    && migratedRule.getBoolean("images"),
                    "rule use and metadata preserved: " + migratedRule);
            JSONArray migratedMore = migratedRule.getJSONArray("more");
            check(migratedMore.length() == 1
                    && "taku-credits/deepseek-v4-pro:high".equals(migratedMore.getString(0)),
                    "rule more migrated and deduplicated against use: " + migratedMore);
            JSONObject projectedRuntime = new JSONObject(Files.readString(providersFile.toPath()));
            check(projectedRuntime.toString().contains("taku-credits/deepseek-v4-pro:high")
                    && !projectedRuntime.toString().contains("taku-credits/deepseek/deepseek-v4-pro"),
                    "projected providers.json carries migrated group refs");

            JSONObject secrets = new JSONObject(Files.readString(secretsFile.toPath()));
            check(relayToken.equals(secrets.getJSONObject("taku-credits").getString("key")),
                    "taku-credentials.json holds relay token");
            check("byok-test-placeholder".equals(secrets.getJSONObject("byok-openrouter").getString("key")),
                    "BYOK secret must remain untouched");

            // 3. Fail-closed header checks
            HttpRes missingAuth = callHttp("POST", relayBase + "/openai/v1/chat/completions", null, false, null, "{}");
            check(missingAuth.status == 401, "missing Bearer returns 401");
            HttpRes wrongToken = callHttp("POST", relayBase + "/openai/v1/chat/completions", "taku-relay-wrong", false, null, "{}");
            check(wrongToken.status == 401 && !wrongToken.body.contains("taku-relay-wrong"), "wrong token 401 without echoing secret");
            HttpRes xApiKeyOnOpenAi = callHttp("POST", relayBase + "/openai/v1/chat/completions", relayToken, true, null, "{}");
            check(xApiKeyOnOpenAi.status == 401, "x-api-key alone on /openai/v1/* must return 401");

            HttpRes dualConflict = callDualAuth(relayBase + "/claude/v1/messages", relayToken, "taku-relay-other");
            check(dualConflict.status == 401, "mismatched Authorization and x-api-key must return 401");
            HttpRes xGoogOnOpenAi = callHttpWithHeader("POST", relayBase + "/openai/v1/chat/completions",
                    "x-goog-api-key", relayToken, null, "{}");
            check(xGoogOnOpenAi.status == 401, "x-goog-api-key on /openai/v1/* must return 401");
            HttpRes xGoogOnMessages = callHttpWithHeader("POST", relayBase + "/models/v1/messages",
                    "x-goog-api-key", relayToken, null, "{\"model\":\"claude-opus-5\"}");
            check(xGoogOnMessages.status == 401, "x-goog-api-key on /models/v1/messages must return 401");
            HttpRes xApiKeyOnGemini = callHttp("POST",
                    relayBase + "/gemini/v1beta/models/gemini-3.5-flash:generateContent",
                    relayToken, true, null, "{}");
            check(xApiKeyOnGemini.status == 401, "x-api-key on /gemini/v1beta/* must return 401");
            HttpRes geminiDualConflict = callDualHeaderAuth(
                    relayBase + "/gemini/v1beta/models/gemini-3.5-flash:generateContent",
                    relayToken, "x-goog-api-key", "taku-relay-other");
            check(geminiDualConflict.status == 401,
                    "mismatched Authorization and x-goog-api-key on /gemini/v1beta/* must return 401");
            HttpRes unauthWrongProtocol = callHttp("POST", relayBase + "/models/v1/responses",
                    null, false, null, "{\"model\":\"claude-opus-5\"}");
            check(unauthWrongProtocol.status == 401,
                    "unauthenticated wrong-protocol request must still return 401, not 400");

            HttpRes unknownRoute = callHttp("POST", relayBase + "/v1/unknown", relayToken, false, null, "{}");
            check(unknownRoute.status == 404, "unknown path must return 404");
            HttpRes traversalRoute = callHttp("POST", relayBase + "/gemini/v1beta/../openai/v1/responses",
                    relayToken, false, null, "{}");
            check(traversalRoute.status == 404, "dot-dot traversal path must return 404");

            // 4. /claude/v1/messages strips x-api-key, sets fixed User-Agent, and injects Bearer JWT
            HttpRes claudeRes = callHttp("POST", relayBase + "/claude/v1/messages", relayToken, true,
                    Map.of("anthropic-version", "2023-06-01", "User-Agent", "Python-urllib/3.12"),
                    "{\"model\":\"claude-sonnet-4-6\"}");
            check(claudeRes.status == 200, "/claude/v1/messages expected 200, got " + claudeRes.status);
            check("/claude/v1/messages".equals(lastUpstreamPath.get()), "claude path forwarded verbatim");
            check(lastUpstreamXApiKey.get() == null, "x-api-key must be stripped before upstream");
            check("taku-os-relay/1".equals(lastUpstreamUserAgent.get()),
                    "User-Agent must be normalized to taku-os-relay/1, got " + lastUpstreamUserAgent.get());
            check("Bearer jwt-v1".equals(lastUpstreamAuth.get()), "upstream must receive Supabase JWT");

            // 4b. /models/v1/responses dispatches catalog vs legacy models, aligns Accept with body.stream,
            // and rejects incompatible protocols locally.
            HttpRes modelsRes = callHttp("POST", relayBase + "/models/v1/responses", relayToken, false,
                    Map.of("Accept", "application/json, text/event-stream"),
                    "{\"model\":\"doubao-seed-turbo\",\"input\":\"hi\"}");
            check(modelsRes.status == 200, "/models/v1/responses expected 200, got " + modelsRes.status);
            check("/models/v1/responses".equals(lastUpstreamPath.get()),
                    "catalog responses model must stay on /models/v1/responses, got " + lastUpstreamPath.get());
            check("application/json".equals(lastUpstreamAccept.get()),
                    "non-streaming /models/v1/responses must normalize Accept to application/json, got "
                            + lastUpstreamAccept.get());

            HttpRes modelsStreamRes = callHttp("POST", relayBase + "/models/v1/responses", relayToken, false,
                    Map.of("Accept", "application/json, text/event-stream"),
                    "{\"model\":\"doubao-seed-turbo\",\"input\":\"hi\",\"stream\":true}");
            check(modelsStreamRes.status == 200 && "text/event-stream".equals(lastUpstreamAccept.get()),
                    "streaming /models/v1/responses must normalize Accept to text/event-stream, got "
                            + lastUpstreamAccept.get());

            // OpenRouter-backed unified catalog Responses models dispatch verbatim to /models/v1/responses
            for (String m : new String[]{"muse-ember-1.1", "deepseek-v4-flash-fast", "inkling-2-small", "gpt-6-luna"}) {
                HttpRes orResp = callHttp("POST", relayBase + "/models/v1/responses", relayToken, false,
                        Map.of("Accept", "application/json, text/event-stream"),
                        "{\"model\":\"" + m + "\",\"input\":\"hi\"}");
                check(orResp.status == 200 && "/models/v1/responses".equals(lastUpstreamPath.get()),
                        m + " must dispatch to /models/v1/responses, got " + lastUpstreamPath.get());
                check("application/json".equals(lastUpstreamAccept.get()),
                        m + " non-streaming Accept must normalize to application/json");
                JSONObject forwarded = new JSONObject(lastUpstreamBody.get());
                check(m.equals(forwarded.getString("model")),
                        m + " must preserve canonical catalog model ID, got " + forwarded);
            }

            // All 4 legacy prefixed catalog aliases must route to /models/v1/responses AND rewrite body.model
            // to the canonical catalog ID so Go Proxy execution-plan verification accepts the forwarded request.
            String[][] aliasPairs = new String[][]{
                    {"deepseek/deepseek-v4-pro", "deepseek-v4-pro"},
                    {"deepseek/deepseek-v4-flash", "deepseek-v4-flash"},
                    {"moonshotai/kimi-k2.7-code", "kimi-k2.7-code"},
                    {"minimax/minimax-m4", "minimax-m4"},
            };
            for (String[] pair : aliasPairs) {
                HttpRes aliasRes = callHttp("POST", relayBase + "/models/v1/responses", relayToken, false,
                        null, "{\"model\":\"" + pair[0] + "\",\"input\":\"hi\",\"store\":false}");
                check(aliasRes.status == 200 && "/models/v1/responses".equals(lastUpstreamPath.get()),
                        pair[0] + " must route to /models/v1/responses");
                JSONObject forwarded = new JSONObject(lastUpstreamBody.get());
                check(pair[1].equals(forwarded.getString("model")),
                        pair[0] + " must rewrite upstream body.model to " + pair[1] + ", got " + forwarded);
                check("hi".equals(forwarded.getString("input")) && !forwarded.getBoolean("store"),
                        pair[0] + " rewrite must preserve other body fields: " + forwarded);
            }

            HttpRes legacyRespRes = callHttp("POST", relayBase + "/models/v1/responses", relayToken, false,
                    null, "{\"model\":\"gpt-5.6-terra\",\"input\":\"hi\"}");
            check(legacyRespRes.status == 200
                    && "/openai/v1/responses".equals(lastUpstreamPath.get())
                    && legacyRespRes.body.contains("response.output_text.delta"),
                    "legacy-only responses model must dispatch to /openai/v1/responses");

            int hitsBeforeWrongProto = upstreamHits.get();
            HttpRes claudeOnResponses = callHttp("POST", relayBase + "/models/v1/responses", relayToken, false,
                    null, "{\"model\":\"claude-opus-5\",\"input\":\"hi\"}");
            check(claudeOnResponses.status == 400
                    && claudeOnResponses.body.contains("unsupported_api_for_model")
                    && claudeOnResponses.body.contains("does not support this protocol"),
                    "claude model on /models/v1/responses must return wrong-endpoint 400: " + claudeOnResponses.body);
            HttpRes geminiOnResponses = callHttp("POST", relayBase + "/models/v1/responses", relayToken, false,
                    null, "{\"model\":\"gemini-3.5-flash\",\"input\":\"hi\"}");
            check(geminiOnResponses.status == 400 && geminiOnResponses.body.contains("unsupported_api_for_model"),
                    "gemini model on /models/v1/responses must return wrong-endpoint 400");
            check(upstreamHits.get() == hitsBeforeWrongProto,
                    "local wrong-endpoint 400 must not hit upstream");

            // 4c. /models/v1/messages dispatches Claude 5 vs legacy Claude 4.x/GLM 5.2 and maps count_tokens
            HttpRes claude5Res = callHttp("POST", relayBase + "/models/v1/messages", relayToken, true,
                    Map.of("anthropic-version", "2023-06-01"),
                    "{\"model\":\"claude-opus-5\"}");
            check(claude5Res.status == 200 && "/models/v1/messages".equals(lastUpstreamPath.get()),
                    "claude-opus-5 must dispatch to /models/v1/messages, got " + lastUpstreamPath.get());
            check(lastUpstreamXApiKey.get() == null && "Bearer jwt-v1".equals(lastUpstreamAuth.get()),
                    "x-api-key stripped and JWT injected on /models/v1/messages");

            HttpRes haiku55Res = callHttp("POST", relayBase + "/models/v1/messages", relayToken, true,
                    Map.of("anthropic-version", "2023-06-01"),
                    "{\"model\":\"claude-haiku-5.5\"}");
            check(haiku55Res.status == 200 && "/models/v1/messages".equals(lastUpstreamPath.get()),
                    "claude-haiku-5.5 must dispatch to /models/v1/messages, got " + lastUpstreamPath.get());
            check(lastUpstreamXApiKey.get() == null && "Bearer jwt-v1".equals(lastUpstreamAuth.get()),
                    "x-api-key stripped and JWT injected on claude-haiku-5.5 /models/v1/messages");

            int hitsBeforeWrongHaiku = upstreamHits.get();
            HttpRes haikuOnResponses = callHttp("POST", relayBase + "/models/v1/responses", relayToken, false,
                    null, "{\"model\":\"claude-haiku-5.5\",\"input\":\"hi\"}");
            check(haikuOnResponses.status == 400
                    && haikuOnResponses.body.contains("unsupported_api_for_model"),
                    "claude-haiku-5.5 on /models/v1/responses must return wrong-endpoint 400");
            HttpRes inklingOnMessages = callHttp("POST", relayBase + "/models/v1/messages", relayToken, true,
                    null, "{\"model\":\"inkling-2-small\"}");
            check(inklingOnMessages.status == 400
                    && inklingOnMessages.body.contains("unsupported_api_for_model")
                    && inklingOnMessages.body.contains("use /v1/responses"),
                    "inkling-2-small on /models/v1/messages must hint /v1/responses");
            check(upstreamHits.get() == hitsBeforeWrongHaiku,
                    "wrong-endpoint rejections for new OpenRouter catalog models must not hit upstream");

            HttpRes claude45Res = callHttp("POST", relayBase + "/models/v1/messages", relayToken, true,
                    Map.of("anthropic-version", "2023-06-01"),
                    "{\"model\":\"claude-opus-4-5-20251101\"}");
            check(claude45Res.status == 200 && "/claude/v1/messages".equals(lastUpstreamPath.get()),
                    "legacy Claude 4.5 must dispatch to /claude/v1/messages, got " + lastUpstreamPath.get());

            HttpRes glm52MsgRes = callHttp("POST", relayBase + "/models/v1/messages", relayToken, true,
                    null, "{\"model\":\"glm-5.2\"}");
            check(glm52MsgRes.status == 200 && "/claude/v1/messages".equals(lastUpstreamPath.get()),
                    "glm-5.2 on /models/v1/messages must dispatch to /claude/v1/messages");

            HttpRes countTokensRes = callHttp("POST", relayBase + "/models/v1/messages/count_tokens", relayToken, true,
                    null, "{\"model\":\"claude-sonnet-4-6\"}");
            check(countTokensRes.status == 200 && "/claude/v1/messages/count_tokens".equals(lastUpstreamPath.get()),
                    "/models/v1/messages/count_tokens must map to /claude/v1/messages/count_tokens");

            int hitsBeforeWrongMsg = upstreamHits.get();
            HttpRes doubaoOnMessages = callHttp("POST", relayBase + "/models/v1/messages", relayToken, true,
                    null, "{\"model\":\"doubao-seed-turbo\"}");
            check(doubaoOnMessages.status == 400
                    && doubaoOnMessages.body.contains("unsupported_api_for_model")
                    && doubaoOnMessages.body.contains("use /v1/responses"),
                    "responses-only model on /models/v1/messages must hint /v1/responses: " + doubaoOnMessages.body);
            check(upstreamHits.get() == hitsBeforeWrongMsg,
                    "wrong-endpoint on /models/v1/messages must not hit upstream");

            // 4d. /gemini/v1beta/* accepts x-goog-api-key, strips it outbound, and rejects non-Gemini models locally
            HttpRes geminiRes = callHttpWithHeader(
                    "POST",
                    relayBase + "/gemini/v1beta/models/gemini-3.5-flash:streamGenerateContent?alt=sse",
                    "x-goog-api-key",
                    relayToken,
                    null,
                    "{\"contents\":[]}");
            check(geminiRes.status == 200, "/gemini/v1beta/* expected 200, got " + geminiRes.status);
            check("/gemini/v1beta/models/gemini-3.5-flash:streamGenerateContent?alt=sse".equals(lastUpstreamPath.get()),
                    "gemini path and query forwarded verbatim, got " + lastUpstreamPath.get());
            check(lastUpstreamXGoogApiKey.get() == null, "x-goog-api-key must be stripped before upstream");
            check("Bearer jwt-v1".equals(lastUpstreamAuth.get()), "gemini upstream must receive Bearer JWT");
            check("taku-os-relay/1".equals(lastUpstreamUserAgent.get()), "gemini upstream UA normalized");

            int hitsBeforeWrongGemini = upstreamHits.get();
            HttpRes gptOnGemini = callHttpWithHeader(
                    "POST",
                    relayBase + "/gemini/v1beta/models/gpt-5.6-sol:generateContent",
                    "x-goog-api-key",
                    relayToken,
                    null,
                    "{}");
            check(gptOnGemini.status == 400 && gptOnGemini.body.contains("unsupported_api_for_model"),
                    "non-gemini model on /gemini/v1beta/* must return wrong-endpoint 400");
            check(upstreamHits.get() == hitsBeforeWrongGemini,
                    "wrong-endpoint on /gemini/v1beta/* must not hit upstream");

            // 5. /decide/systemone maps to /typesafe/v1/systemone and preserves Idempotency-Key
            HttpRes decideRes = callHttp("POST", relayBase + "/decide/systemone", relayToken, false,
                    Map.of("Idempotency-Key", "idem-123", "X-Request-Id", "req-456"), "{\"q\":1}");
            check(decideRes.status == 200, "/decide/systemone expected 200");
            check("/typesafe/v1/systemone".equals(lastUpstreamPath.get()), "decide path mapped cleanly");
            check("idem-123".equals(lastUpstreamIdempotency.get()), "Idempotency-Key preserved");

            // 6. SSE stream pass-through on /openai/v1/responses (+ Accept alignment with body.stream)
            HttpRes sseRes = callHttp("POST", relayBase + "/openai/v1/responses", relayToken, false,
                    Map.of("Accept", "application/json, text/event-stream"), "{\"stream\":true}");
            check(sseRes.status == 200 && sseRes.body.contains("response.output_text.delta"), "SSE stream passed through");
            check("text/event-stream".equals(lastUpstreamAccept.get()),
                    "streaming /openai/v1/responses must send Accept: text/event-stream, got " + lastUpstreamAccept.get());
            HttpRes nonStreamLegacyRes = callHttp("POST", relayBase + "/openai/v1/responses", relayToken, false,
                    Map.of("Accept", "application/json, text/event-stream"), "{\"model\":\"gpt-5.6-terra\",\"input\":\"hi\"}");
            check(nonStreamLegacyRes.status == 200 && "application/json".equals(lastUpstreamAccept.get()),
                    "non-streaming /openai/v1/responses must send Accept: application/json, got " + lastUpstreamAccept.get());

            // 7. Upstream 503 passes through WITHOUT calling forceRefresh
            int refreshesBefore503 = forceRefreshCalls.get();
            upstreamMode.set(1);
            HttpRes res503 = callHttp("POST", relayBase + "/openai/v1/chat/completions", relayToken, false, null, "{}");
            check(res503.status == 503, "503 passed through");
            check(forceRefreshCalls.get() == refreshesBefore503, "503 must NOT trigger forceRefresh");

            // 8. Upstream 401 triggers forceRefresh once and replays canonicalized body & Accept cleanly
            upstreamMode.set(2);
            HttpRes resRecovered = callHttp("POST", relayBase + "/models/v1/responses", relayToken, false,
                    Map.of("Accept", "application/json, text/event-stream"),
                    "{\"model\":\"deepseek/deepseek-v4-pro\",\"input\":\"retry-ok\"}");
            check(resRecovered.status == 200, "401 should recover on single retry");
            check(forceRefreshCalls.get() == refreshesBefore503 + 1, "401 triggers forceRefresh exactly once");
            JSONObject retriedBody = new JSONObject(lastUpstreamBody.get());
            check("deepseek-v4-pro".equals(retriedBody.getString("model"))
                    && "retry-ok".equals(retriedBody.getString("input")),
                    "POST body canonicalization preserved cleanly on 401 retry: " + retriedBody);
            check("application/json".equals(lastUpstreamAccept.get()),
                    "normalized Accept header preserved cleanly on 401 retry: " + lastUpstreamAccept.get());

            // 9. Persistent upstream 401 must cap at 1 retry (no loop)
            upstreamMode.set(3);
            HttpRes resStill401 = callHttp("POST", relayBase + "/openai/v1/chat/completions", relayToken, false, null, "{}");
            check(resStill401.status == 401, "persistent 401 terminates cleanly");
            check(forceRefreshCalls.get() == refreshesBefore503 + 2, "must cap at 1 forceRefresh per request");

            // 10. Deactivate revokes relay token immediately and leaves BYOK untouched
            relay.deactivate();
            HttpRes afterRevoke = callHttp("POST", relayBase + "/openai/v1/chat/completions", relayToken, false, null, "{}");
            check(afterRevoke.status == 401, "revoked relay token immediately rejected");

            JSONObject afterConfig = new JSONObject(store.get(SystemAiSettings.CONFIG));
            check(afterConfig.getJSONArray("providers").length() == 1, "only taku-credits removed");
            check("byok-openrouter".equals(afterConfig.getJSONArray("providers").getJSONObject(0).getString("id")),
                    "BYOK provider kept");
            JSONObject afterSecrets = new JSONObject(Files.readString(secretsFile.toPath()));
            check(!afterSecrets.has("taku-credits") && afterSecrets.has("byok-openrouter"),
                    "only taku-credits secret removed from taku-credentials.json");

            // 11. On an install whose Settings were never migrated, registering runs MagpieSettings'
            // migration first: legacy providers and their keys survive next to taku-credits instead of
            // being hidden behind a configuration that holds only taku-credits.
            File legacyDir = Files.createTempDirectory("taku-credits-legacy").toFile();
            File legacyProviders = new File(legacyDir, "providers.json");
            File legacySecrets = new File(legacyDir, "taku-credentials.json");
            Files.writeString(legacyProviders.toPath(), new JSONObject()
                    .put("providers", new JSONArray().put(new JSONObject()
                            .put("id", "legacy").put("name", "Legacy").put("key", "legacy-key")
                            .put("models", new JSONArray().put("m1"))))
                    .put("groups", new JSONArray()).toString());
            MemoryStore fresh = new MemoryStore();
            TakuCreditsCatalog.registerProvider(fresh, legacyProviders, legacySecrets, "taku-relay-" + "a".repeat(64));
            JSONObject migrated = new JSONObject(fresh.get(SystemAiSettings.CONFIG));
            JSONArray migratedProviders = migrated.getJSONArray("providers");
            java.util.Set<String> ids = new java.util.HashSet<>();
            for (int i = 0; i < migratedProviders.length(); i++) ids.add(migratedProviders.getJSONObject(i).getString("id"));
            check(ids.contains("legacy") && ids.contains("taku-credits"), "legacy provider kept beside taku-credits: " + ids);
            check(!migrated.toString().contains("legacy-key"), "legacy key moved out of Settings");
            JSONObject legacyCredentials = new JSONObject(Files.readString(legacySecrets.toPath()));
            check(legacyCredentials.has("taku-credits") && legacyCredentials.toString().contains("legacy-key"),
                    "both credentials stored in taku-credentials.json");
            JSONObject projected = new JSONObject(Files.readString(legacyProviders.toPath()));
            check(projected.toString().contains("legacy-key") && projected.toString().contains("taku-relay-"),
                    "Magpie projection carries both providers");
            deleteTree(legacyDir);

            testUpstreamRoute(dir);
            testUnreachableUpstream(dir);
            System.out.println("TakuProxyRelayTest: PASS");
        } finally {
            relay.stopServer();
            upstream.stop(0);
            deleteTree(dir);
        }
    }

    /** {@code worker.example.com} is a loopback address in the test's hosts file, but not a loopback name. */
    private static void testUpstreamRoute(File dir) throws Exception {
        File setting = new File(dir, "network-proxy");
        File automatic = new File(dir, "network-proxy.auto");
        AtomicInteger direct = new AtomicInteger();
        AtomicReference<String> proxied = new AtomicReference<>();
        HttpServer upstream = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        upstream.createContext("/", exchange -> {
            direct.incrementAndGet();
            readBody(exchange.getRequestBody());
            send(exchange, 200, "application/json", "{\"via\":\"direct\"}");
        });
        HttpServer proxy = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        proxy.createContext("/", exchange -> {
            proxied.set(exchange.getRequestURI() + " " + exchange.getRequestHeaders().getFirst("Authorization")
                    + " " + readBody(exchange.getRequestBody()));
            send(exchange, 200, "application/json", "{\"via\":\"proxy\"}");
        });
        upstream.start();
        proxy.start();
        int proxyPort = proxy.getAddress().getPort();
        String remote = "http://worker.example.com:" + upstream.getAddress().getPort();
        String loopback = "http://127.0.0.1:" + upstream.getAddress().getPort();
        PhoneNetwork network = new PhoneNetwork(setting, proxyPort);
        try {
            check(post(remote, network).body.contains("direct"), "without a proxy setting the relay goes direct");

            Files.writeString(setting.toPath(), "http://127.0.0.1:" + proxyPort + "\n");
            Files.createFile(automatic.toPath());
            direct.set(0);
            check(post(remote, network).body.contains("proxy"), "a listening automatic proxy carries the request");
            check((remote + "/openai/v1/chat/completions Bearer jwt-route {\"q\":1}").equals(proxied.get()),
                    "the proxy receives the full upstream request, got " + proxied.get());
            check(direct.get() == 0, "a proxied request does not also go direct");
            proxied.set(null);
            check(post(loopback, network).body.contains("direct") && proxied.get() == null,
                    "a loopback upstream bypasses the proxy");

            proxy.stop(0);
            check(post(remote, network).body.contains("direct"),
                    "an automatic proxy nobody listens on falls back to the direct route");

            Files.delete(automatic.toPath());
            direct.set(0);
            HttpRes manual = post(remote, network);
            check(manual.status == 502 && manual.body.equals("{\"error\":\"Upstream Unavailable\"}"),
                    "a user-set proxy nobody listens on answers 502, got " + manual.status + " " + manual.body);
            check(direct.get() == 0, "a user-set proxy is never bypassed");
        } finally {
            proxy.stop(0);
            upstream.stop(0);
        }
    }

    private static void testUnreachableUpstream(File dir) throws Exception {
        PhoneNetwork network = new PhoneNetwork(new File(dir, "no-proxy-setting"), 7890);
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        URL.setURLStreamHandlerFactory(protocol -> protocol.equals("timeout") ? new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) { return new TimedOutConnection(url); }
        } : null);
        for (String base : new String[] {"http://worker.example.com:" + closedPort, "timeout://worker.example.com"}) {
            for (String request : new String[] {
                    "POST /models/v1/responses HTTP/1.1\r\nContent-Length: 27\r\n%s\r\n{\"model\":\"deepseek-v4-pro\"}",
                    "POST /openai/v1/chat/completions HTTP/1.1\r\nContent-Length: 0\r\n%s\r\n",
                    "GET /models/v1/models HTTP/1.1\r\n%s\r\n"}) {
                expectReply(base, network, request, "502 Bad Gateway", "{\"error\":\"Upstream Unavailable\"}");
            }
        }
        expectReply("http://worker.example.com:" + closedPort, network,
                "POST /openai/v1/chat/completions HTTP/1.1\r\nContent-Length: 4194305\r\n%s\r\n",
                "413 Payload Too Large", "{\"error\":\"Payload Too Large\"}");
    }

    /** Reads the raw socket to its end, so a reply that is missing or cut short cannot pass. */
    private static void expectReply(String upstreamBase, PhoneNetwork network, String request, String status, String body)
            throws Exception {
        TakuProxyRelay relay = routeRelay(upstreamBase, network);
        relay.startServer();
        try (Socket client = new Socket(InetAddress.getLoopbackAddress(), relay.port())) {
            client.setSoTimeout(5000);
            String auth = "Authorization: Bearer " + relay.activateNewRelayToken() + "\r\n";
            client.getOutputStream().write(String.format(request, auth).getBytes(StandardCharsets.UTF_8));
            client.getOutputStream().flush();
            String reply = readBody(client.getInputStream());
            String expected = "HTTP/1.1 " + status + "\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: "
                    + body.length() + "\r\nConnection: close\r\n\r\n" + body;
            check(reply.equals(expected), upstreamBase + " must answer a complete " + status + ", got: " + reply);
        } finally {
            relay.stopServer();
        }
    }

    private static HttpRes post(String upstreamBase, PhoneNetwork network) throws Exception {
        TakuProxyRelay relay = routeRelay(upstreamBase, network);
        relay.startServer();
        try {
            return callHttp("POST", "http://127.0.0.1:" + relay.port() + "/openai/v1/chat/completions",
                    relay.activateNewRelayToken(), false, null, "{\"q\":1}");
        } finally {
            relay.stopServer();
        }
    }

    private static TakuProxyRelay routeRelay(String upstreamBase, PhoneNetwork network) {
        return new TakuProxyRelay(
                0, upstreamBase, upstreamBase, force -> TakuProxyRelay.TokenResult.ok("jwt-route"), null, network);
    }

    /** An upstream whose connect attempt ran into its timeout. */
    private static final class TimedOutConnection extends HttpURLConnection {
        TimedOutConnection(URL url) { super(url); }

        @Override public void connect() throws IOException { throw new SocketTimeoutException("connect timed out"); }
        @Override public OutputStream getOutputStream() throws IOException { connect(); return null; }
        @Override public InputStream getInputStream() throws IOException { connect(); return null; }
        @Override public void disconnect() {}
        @Override public boolean usingProxy() { return false; }
    }

    private static HttpRes callHttp(
            String method,
            String urlStr,
            String token,
            boolean useXApiKey,
            Map<String, String> extraHeaders,
            String body) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection(Proxy.NO_PROXY);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        conn.setRequestMethod(method);
        if (token != null) {
            if (useXApiKey) conn.setRequestProperty("x-api-key", token);
            else conn.setRequestProperty("Authorization", "Bearer " + token);
        }
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        if (body != null) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
        }
        int status = conn.getResponseCode();
        InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String respBody = in == null ? "" : readBody(in);
        conn.disconnect();
        return new HttpRes(status, respBody);
    }

    private static HttpRes callHttpWithHeader(
            String method,
            String urlStr,
            String authHeaderName,
            String authHeaderValue,
            Map<String, String> extraHeaders,
            String body) throws IOException {
        Map<String, String> merged = new HashMap<>();
        if (extraHeaders != null) merged.putAll(extraHeaders);
        if (authHeaderName != null && authHeaderValue != null) {
            merged.put(authHeaderName, authHeaderValue);
        }
        return callHttp(method, urlStr, null, false, merged, body);
    }

    private static HttpRes callDualAuth(String urlStr, String bearer, String xApiKey) throws IOException {
        return callDualHeaderAuth(urlStr, bearer, "x-api-key", xApiKey);
    }

    private static HttpRes callDualHeaderAuth(
            String urlStr, String bearer, String altHeader, String altValue) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection(Proxy.NO_PROXY);
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", "Bearer " + bearer);
        conn.setRequestProperty(altHeader, altValue);
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(2);
        try (OutputStream out = conn.getOutputStream()) {
            out.write("{}".getBytes(StandardCharsets.UTF_8));
        }
        int status = conn.getResponseCode();
        InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String respBody = in == null ? "" : readBody(in);
        conn.disconnect();
        return new HttpRes(status, respBody);
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String readBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toString(StandardCharsets.UTF_8);
    }

    private static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static final class HttpRes {
        final int status;
        final String body;

        HttpRes(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }
}
