package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Manages incremental registration and removal of the built-in "taku-credits" Magpie fallback
 * provider without overwriting existing BYOK providers, ChatGPT subscriptions, or scene bindings.
 */
final class TakuCreditsCatalog {
    static final String PROVIDER_ID = "taku-credits";
    /**
     * Magpie starts its error texts with this name and takes "credit" anywhere in them for an empty
     * balance, so any upstream failure would rest the provider. Keep billing words out of it.
     */
    static final String PROVIDER_NAME = "Taku Relay";
    static final String RELAY_RESPONSES_URL = "http://127.0.0.1:3426/models/v1";
    static final String RELAY_ANTHROPIC_URL = "http://127.0.0.1:3426/models";
    static final String RELAY_GEMINI_URL = "http://127.0.0.1:3426/gemini/v1beta";
    static final String RELAY_DECIDE_URL = "http://127.0.0.1:3426/decide";

    /** Unified worker.taku.ai Model Catalog models served at POST /models/v1/responses. */
    static final Set<String> CATALOG_RESPONSES_MODELS = unmodifiableSet(
            "glm-5.3",
            "doubao-seed-turbo",
            "doubao-seed-pro",
            "gpt-5.6-luna",
            "gpt-5.6-sol",
            "deepseek-v4-pro",
            "deepseek-v4-flash",
            "kimi-k2.7-code",
            "minimax-m4",
            "muse-ember-1.1",
            "deepseek-v4-flash-fast",
            "inkling-2-small",
            "gpt-6-luna");

    /** Legacy vendor-prefixed aliases -> canonical catalog IDs accepted by worker.taku.ai. */
    static final Map<String, String> CATALOG_RESPONSES_ALIAS_TARGETS = buildCatalogAliasTargets();

    /** Legacy vendor-prefixed aliases still accepted by TakuProxyRelay /models/v1/responses. */
    static final Set<String> CATALOG_RESPONSES_ALIASES =
            Collections.unmodifiableSet(CATALOG_RESPONSES_ALIAS_TARGETS.keySet());

    /**
     * Previously registered taku-credits model IDs migrated to canonical IDs in saved routing
     * groups and provider fallbacks when registerProvider() runs after an upgrade.
     */
    static final Map<String, String> LEGACY_MODEL_MIGRATIONS = buildLegacyModelMigrations();

    /** Unified worker.taku.ai Model Catalog models served at POST /models/v1/messages. */
    static final Set<String> CATALOG_MESSAGES_MODELS = unmodifiableSet(
            "claude-opus-5",
            "claude-sonnet-5",
            "claude-haiku-5.5");

    /** Legacy models not in the unified Model Catalog, served at POST /openai/v1/responses. */
    static final Set<String> LEGACY_RESPONSES_MODELS = unmodifiableSet(
            "gpt-5.6-terra",
            "glm-5.2");

    /** Legacy Claude models served at POST /claude/v1/messages. */
    static final Set<String> LEGACY_MESSAGES_MODELS = unmodifiableSet(
            "claude-opus-4-8",
            "claude-opus-4-7",
            "claude-opus-4-6",
            "claude-sonnet-4-6",
            "claude-opus-4-5-20251101",
            "claude-sonnet-4-5-20250929",
            "claude-haiku-4-5-20251001");

    /** Legacy Gemini models served natively at POST /gemini/v1beta/models/{model}:{action}. */
    static final Set<String> LEGACY_GEMINI_MODELS = unmodifiableSet(
            "gemini-3.1-pro-preview",
            "gemini-3.5-flash");

    /** TypeSafe System One decision models served via /decide -> /typesafe/v1/{models,systemone}. */
    static final Set<String> DECISION_MODELS = unmodifiableSet(
            "jev-latest");

    static final Set<String> ALL_REGISTERED_MODELS = buildAllRegistered();

    private TakuCreditsCatalog() {}

    static boolean isRegisteredModel(String modelId) {
        return modelId != null && ALL_REGISTERED_MODELS.contains(modelId);
    }

    static boolean isAllowedModel(String modelId) {
        return modelId != null
                && (ALL_REGISTERED_MODELS.contains(modelId) || CATALOG_RESPONSES_ALIASES.contains(modelId));
    }

    static boolean supportsResponsesProtocol(String modelId) {
        return modelId != null
                && (CATALOG_RESPONSES_MODELS.contains(modelId)
                        || CATALOG_RESPONSES_ALIASES.contains(modelId)
                        || LEGACY_RESPONSES_MODELS.contains(modelId));
    }

    static boolean supportsMessagesProtocol(String modelId) {
        return modelId != null
                && (CATALOG_MESSAGES_MODELS.contains(modelId)
                        || LEGACY_MESSAGES_MODELS.contains(modelId)
                        || "glm-5.2".equals(modelId));
    }

    static boolean supportsGeminiProtocol(String modelId) {
        return modelId != null && LEGACY_GEMINI_MODELS.contains(modelId);
    }

    static boolean isDecisionModel(String modelId) {
        return modelId != null && DECISION_MODELS.contains(modelId);
    }

    /**
     * Maps a legacy prefixed catalog alias (e.g. {@code deepseek/deepseek-v4-pro}) to its canonical
     * catalog ID ({@code deepseek-v4-pro}) so Go proxy execution-plan validation matches the body.
     */
    static String canonicalizeResponsesModel(String modelId) {
        if (modelId == null) return null;
        String canonical = CATALOG_RESPONSES_ALIAS_TARGETS.get(modelId);
        return canonical != null ? canonical : modelId;
    }

    /**
     * Migrates a Magpie member reference (preserving any {@code :effort} or {@code :low+high}
     * suffix) if it points at a renamed {@code taku-credits/<legacy-model>} ID.
     */
    static String migrateMemberRef(String ref) {
        if (ref == null) return null;
        String prefix = PROVIDER_ID + "/";
        if (!ref.startsWith(prefix)) return ref;
        String rest = ref.substring(prefix.length());
        int colon = rest.indexOf(':');
        String model = colon >= 0 ? rest.substring(0, colon) : rest;
        String suffix = colon >= 0 ? rest.substring(colon) : "";
        String migrated = LEGACY_MODEL_MIGRATIONS.get(model);
        return migrated != null ? prefix + migrated + suffix : ref;
    }

    /**
     * Resolves the upstream path on worker.taku.ai for a POST /models/v1/responses request.
     * Returns {@code null} when {@code modelId} is a known taku-credits model that does not speak
     * Responses (so the relay can return a local wrong-endpoint 400 and let Magpie switch APIs).
     */
    static String resolveResponsesUpstreamPath(String modelId) {
        if (modelId == null || modelId.isEmpty()) return "/models/v1/responses";
        if (CATALOG_RESPONSES_MODELS.contains(modelId) || CATALOG_RESPONSES_ALIASES.contains(modelId)) {
            return "/models/v1/responses";
        }
        if (LEGACY_RESPONSES_MODELS.contains(modelId)) {
            return "/openai/v1/responses";
        }
        if (isAllowedModel(modelId)) {
            return null;
        }
        return "/models/v1/responses";
    }

    /**
     * Resolves the upstream path on worker.taku.ai for a POST /models/v1/messages request.
     * Returns {@code null} when {@code modelId} is a known taku-credits model that does not speak
     * Anthropic Messages (so the relay can return a local wrong-endpoint 400 and let Magpie switch APIs).
     */
    static String resolveMessagesUpstreamPath(String modelId) {
        if (modelId == null || modelId.isEmpty()) return "/models/v1/messages";
        if (CATALOG_MESSAGES_MODELS.contains(modelId)) {
            return "/models/v1/messages";
        }
        if (LEGACY_MESSAGES_MODELS.contains(modelId) || "glm-5.2".equals(modelId)) {
            return "/claude/v1/messages";
        }
        if (isAllowedModel(modelId)) {
            return null;
        }
        return "/models/v1/messages";
    }

    /**
     * Adds or replaces taku-credits in the unified configuration and its relay token in the
     * credential file. Runs under the MagpieSettings lock with MagpieSettings' own migration, file
     * and projection code, so it never races a BYOK or Jev write and never invents a bare
     * configuration in front of an unmigrated install. Settings is authoritative: once the
     * configuration is written, a failed projection is retried by MagpieSettings, not undone.
     */
    static void registerProvider(
            SystemAiSettings.Store store,
            File source,
            File secretFile,
            String relayToken) throws Exception {
        if (relayToken == null || relayToken.trim().isEmpty()) {
            throw new IllegalArgumentException("Relay token must not be blank");
        }
        synchronized (MagpieSettings.class) {
            MagpieSettings.migrate(store, source, secretFile);
            String snapshot = store.get(SystemAiSettings.CONFIG);
            if (snapshot == null) throw new IOException("missing unified configuration");
            JSONObject config = new JSONObject(snapshot);
            JSONArray providers = optArray(config, "providers");
            JSONObject models = optObject(config, "models");

            // Preserve unrelated BYOK providers and write relay token only to taku-credentials.json.
            JSONArray updatedProviders = new JSONArray();
            for (int i = 0; i < providers.length(); i++) {
                JSONObject existing = providers.getJSONObject(i);
                if (!PROVIDER_ID.equals(existing.optString("id"))) {
                    migrateProviderFallback(existing);
                    updatedProviders.put(existing);
                }
            }
            updatedProviders.put(buildPublicProviderMetadata());

            JSONArray groups = optArray(config, "groups");
            migrateGroups(groups);

            JSONArray modelArray = new JSONArray();
            for (String modelId : ALL_REGISTERED_MODELS) {
                modelArray.put(modelId);
            }
            models.put(PROVIDER_ID, modelArray);

            // Credentials before the reference that names them, as MagpieSettings.migrate does.
            JSONObject secrets = MagpieSettings.file(secretFile);
            secrets.put(PROVIDER_ID, new JSONObject().put("key", relayToken.trim()));
            MagpieSettings.save(secretFile, secrets);

            config.put("providers", updatedProviders)
                    .put("models", models)
                    .put("groups", groups)
                    .put("updated_at", System.currentTimeMillis())
                    .put("updated_by", "taku");
            if (!snapshot.equals(store.get(SystemAiSettings.CONFIG))) {
                throw new IOException("configuration changed during Taku Credits update");
            }
            store.put(SystemAiSettings.CONFIG, config.toString());
            project(store, source, secretFile);
        }
    }

    static void unregisterProvider(
            SystemAiSettings.Store store,
            File source,
            File secretFile) throws Exception {
        synchronized (MagpieSettings.class) {
            String snapshot = store.get(SystemAiSettings.CONFIG);
            if (snapshot == null || snapshot.trim().isEmpty()) {
                removeSecretEntry(secretFile);
                return;
            }
            JSONObject config = new JSONObject(snapshot);
            JSONArray providers = optArray(config, "providers");
            JSONArray updatedProviders = new JSONArray();
            boolean changed = false;
            for (int i = 0; i < providers.length(); i++) {
                JSONObject existing = providers.getJSONObject(i);
                if (PROVIDER_ID.equals(existing.optString("id"))) {
                    changed = true;
                } else {
                    updatedProviders.put(existing);
                }
            }
            JSONObject models = optObject(config, "models");
            if (models.has(PROVIDER_ID)) {
                models.remove(PROVIDER_ID);
                changed = true;
            }
            if (changed) {
                // The reference goes before its credential, so a projection never misses it.
                config.put("providers", updatedProviders)
                        .put("models", models)
                        .put("updated_at", System.currentTimeMillis())
                        .put("updated_by", "taku");
                store.put(SystemAiSettings.CONFIG, config.toString());
            }
            boolean secretRemoved = removeSecretEntry(secretFile);
            if (changed || secretRemoved) project(store, source, secretFile);
        }
    }

    /** True when a taku-credits relay credential survived a broker restart. */
    static boolean isPersisted(File secretFile) throws Exception {
        synchronized (MagpieSettings.class) {
            return MagpieSettings.file(secretFile).has(PROVIDER_ID);
        }
    }

    private static void project(SystemAiSettings.Store store, File source, File secretFile) {
        try {
            MagpieSettings.sync(store, source, secretFile);
        } catch (Exception retry) {
            System.err.println("Taku Credits projection: " + retry.getMessage());
            if (MagpieSettings.handler != null) MagpieSettings.schedule();
        }
    }

    private static JSONObject buildPublicProviderMetadata() throws Exception {
        return new JSONObject()
                .put("id", PROVIDER_ID)
                .put("name", PROVIDER_NAME)
                .put("responses", RELAY_RESPONSES_URL)
                .put("anthropic", RELAY_ANTHROPIC_URL)
                .put("gemini", RELAY_GEMINI_URL)
                .put("decide", RELAY_DECIDE_URL)
                .put("credentialRef", PROVIDER_ID);
    }

    private static boolean removeSecretEntry(File secretFile) throws Exception {
        if (!secretFile.exists()) return false;
        JSONObject secrets = MagpieSettings.file(secretFile);
        if (!secrets.has(PROVIDER_ID)) return false;
        secrets.remove(PROVIDER_ID);
        MagpieSettings.save(secretFile, secrets);
        return true;
    }

    private static JSONArray optArray(JSONObject obj, String key) {
        JSONArray value = obj.optJSONArray(key);
        return value != null ? value : new JSONArray();
    }

    private static JSONObject optObject(JSONObject obj, String key) {
        JSONObject value = obj.optJSONObject(key);
        return value != null ? value : new JSONObject();
    }

    private static void migrateProviderFallback(JSONObject provider) throws JSONException {
        JSONArray fallback = provider.optJSONArray("fallback");
        if (fallback != null) {
            provider.put("fallback", migrateMemberArray(fallback));
        }
    }

    private static void migrateGroups(JSONArray groups) throws JSONException {
        for (int i = 0; i < groups.length(); i++) {
            JSONObject group = groups.optJSONObject(i);
            if (group == null) continue;
            if (group.optJSONArray("members") != null) {
                group.put("members", migrateMemberArray(group.getJSONArray("members")));
            }
            if (group.optJSONArray("off") != null) {
                group.put("off", migrateMemberArray(group.getJSONArray("off")));
            }
            if (group.optJSONArray("fast") != null) {
                group.put("fast", migrateMemberArray(group.getJSONArray("fast")));
            }
            if (group.opt("pick") instanceof String) {
                group.put("pick", migrateMemberRef(group.getString("pick")));
            }
            if (group.opt("classifier") instanceof String) {
                group.put("classifier", migrateMemberRef(group.getString("classifier")));
            }
            JSONObject weights = group.optJSONObject("weights");
            if (weights != null) {
                group.put("weights", migrateWeightsObject(weights));
            }
            JSONArray rules = group.optJSONArray("rules");
            if (rules != null) {
                for (int r = 0; r < rules.length(); r++) {
                    JSONObject rule = rules.optJSONObject(r);
                    if (rule == null) continue;
                    if (rule.opt("use") instanceof String) {
                        rule.put("use", migrateMemberRef(rule.getString("use")));
                    }
                    if (rule.optJSONArray("more") != null) {
                        String useRef = rule.opt("use") instanceof String ? rule.getString("use") : null;
                        JSONArray migratedMore = migrateMemberArray(rule.getJSONArray("more"));
                        if (useRef != null) {
                            JSONArray filtered = new JSONArray();
                            for (int m = 0; m < migratedMore.length(); m++) {
                                Object entry = migratedMore.opt(m);
                                if (!useRef.equals(entry)) {
                                    filtered.put(entry);
                                }
                            }
                            migratedMore = filtered;
                        }
                        rule.put("more", migratedMore);
                    }
                }
            }
        }
    }

    private static JSONArray migrateMemberArray(JSONArray input) throws JSONException {
        JSONArray out = new JSONArray();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < input.length(); i++) {
            Object raw = input.opt(i);
            if (raw instanceof String) {
                String migrated = migrateMemberRef((String) raw);
                if (seen.add(migrated)) {
                    out.put(migrated);
                }
            } else {
                out.put(raw);
            }
        }
        return out;
    }

    private static JSONObject migrateWeightsObject(JSONObject weights) throws JSONException {
        JSONObject out = new JSONObject();
        // Keep explicit canonical keys first so a legacy alias never overwrites them.
        for (String key : AiPolicy.keys(weights)) {
            if (key.equals(migrateMemberRef(key))) {
                out.put(key, weights.get(key));
            }
        }
        for (String key : AiPolicy.keys(weights)) {
            String migrated = migrateMemberRef(key);
            if (!migrated.equals(key) && !out.has(migrated)) {
                out.put(migrated, weights.get(key));
            }
        }
        return out;
    }

    private static Map<String, String> buildCatalogAliasTargets() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("deepseek/deepseek-v4-pro", "deepseek-v4-pro");
        map.put("deepseek/deepseek-v4-flash", "deepseek-v4-flash");
        map.put("moonshotai/kimi-k2.7-code", "kimi-k2.7-code");
        map.put("minimax/minimax-m4", "minimax-m4");
        return Collections.unmodifiableMap(map);
    }

    private static Map<String, String> buildLegacyModelMigrations() {
        Map<String, String> map = new LinkedHashMap<>(CATALOG_RESPONSES_ALIAS_TARGETS);
        map.put("claude-opus-4-5", "claude-opus-4-5-20251101");
        map.put("claude-sonnet-4-5", "claude-sonnet-4-5-20250929");
        map.put("gpt-5.5", "gpt-5.6-luna");
        return Collections.unmodifiableMap(map);
    }

    private static Set<String> unmodifiableSet(String... values) {
        Set<String> set = new LinkedHashSet<>();
        Collections.addAll(set, values);
        return Collections.unmodifiableSet(set);
    }

    private static Set<String> buildAllRegistered() {
        Set<String> all = new LinkedHashSet<>();
        all.addAll(CATALOG_RESPONSES_MODELS);
        all.addAll(CATALOG_MESSAGES_MODELS);
        all.addAll(LEGACY_RESPONSES_MODELS);
        all.addAll(LEGACY_MESSAGES_MODELS);
        all.addAll(LEGACY_GEMINI_MODELS);
        all.addAll(DECISION_MODELS);
        return Collections.unmodifiableSet(all);
    }
}
