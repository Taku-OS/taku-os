package org.agentos.lab;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Codex BYOK is a constrained Magpie provider. Selection still goes through ModelConnection. */
final class CodexServices {
    private static final String OFFICIAL = "https://api.openai.com/v1";
    private static final String PREFIX = "taku-codex-";
    private CodexServices() {}

    static final class Failure extends IOException {
        private static final long serialVersionUID = 1L;
        Failure(String code) { super(code); }
    }
    interface Discovery { JSONObject fetch(JSONObject body) throws Exception; }

    static String endpoint(String raw) throws Failure {
        String value = raw.trim().replaceAll("/+$", "");
        try {
            URI uri = new URI(value);
            String path = uri.getRawPath();
            if (value.length() <= 512 && "https".equals(uri.getScheme()) &&
                    uri.getHost() != null && uri.getRawUserInfo() == null &&
                    uri.getRawQuery() == null && uri.getRawFragment() == null &&
                    uri.getPort() != 0 && uri.getPort() <= 65535 && !uri.getRawAuthority().endsWith(":") &&
                    path.matches("[A-Za-z0-9._~/-]*") && !path.contains("//") &&
                    !path.matches("(.*/)?\\.{1,2}(/.*)?") &&
                    !path.toLowerCase(Locale.ROOT).matches(".*/(chat/completions|messages|models|responses)") &&
                    !value.matches("(?i).*/(sk-|apikey_|AIza)[^/]+.*")) return value;
        } catch (Exception invalid) { /* Do not forward the input or the parser exception. */ }
        throw new Failure("INVALID_BASE_URL");
    }

    static JSONObject provider(JSONObject input) throws Exception {
        String kind = input.optString("kind");
        String protocol = input.optString("protocol", "responses");
        if ("openai".equals(kind)) {
            if (input.has("baseUrl") || !"responses".equals(protocol) || input.has("model"))
                throw new Failure("INVALID_ARGUMENT");
            return new JSONObject().put("name", "OpenAI API").put("preset", "openai")
                    .put("chat", OFFICIAL).put("responses", OFFICIAL).put("catalog", "openai");
        }
        if (!"custom".equals(kind) || !Set.of("chat", "responses").contains(protocol))
            throw new Failure("INVALID_ARGUMENT");
        String url = endpoint(input.optString("baseUrl"));
        return new JSONObject().put("name", new URI(url).getHost()).put("baseAPI", protocol).put(protocol, url);
    }

    private static boolean safeModel(String model, String key) {
        return model.matches("[A-Za-z0-9][A-Za-z0-9._/@:+-]{0,179}") &&
                !model.contains("..") && !model.contains("//") && !model.endsWith("/") &&
                !model.matches("(?i).*(sk-|apikey_|AIza)[a-z0-9_-]{10,}.*") && !model.contains(key);
    }

    static JSONArray discover(JSONObject provider, String key, String manual, Discovery discovery) throws Exception {
        if (!manual.isBlank()) {
            if (!safeModel(manual, key)) throw new Failure("INVALID_MODEL_ID");
            return new JSONArray().put(manual);
        }
        // Magpie fetches the model list using the proposed provider without persisting it.
        JSONObject request = new JSONObject(provider.toString()).put("key", key);
        JSONArray rows;
        try { rows = discovery.fetch(request).getJSONArray("models"); }
        catch (Exception unavailable) { throw new Failure("MODEL_DISCOVERY_FAILED"); }
        finally { request.remove("key"); }
        Set<String> models = new LinkedHashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null || !(row.opt("id") instanceof String)) continue;
            String model = row.getString("id");
            if (safeModel(model, key)) models.add(model);
        }
        if (models.isEmpty()) throw new Failure("NO_MODELS_FOUND");
        JSONArray result = new JSONArray(models);
        if (result.toString().length() > 42000) throw new Failure("MODEL_CATALOG_TOO_LARGE");
        return result;
    }

    static JSONObject save(JSONObject input, Discovery discovery) throws Exception {
        String key;
        try { key = ByokProviders.validate(input.getString("key")); }
        catch (Exception e) { throw new Failure("INVALID_CREDENTIAL"); }
        if (!key.matches("[!-~]{1,4096}")) throw new Failure("INVALID_CREDENTIAL");
        JSONObject p = provider(input);
        if (p.optString("chat").contains(key) || p.optString("responses").contains(key))
            throw new Failure("INVALID_BASE_URL");
        String manual = input.optString("model").trim();
        // Missing gateway auth or a dead service must fail before any credential is published.
        ModelConnection.catalog();
        JSONArray models = discover(p, key, manual, discovery);
        String id = persist(p, models, key);
        return new JSONObject().put("id", id).put("count", models.length()).put("discovered", manual.isEmpty());
    }

    /** Never overwrite a vendor or rotate an existing credential when adding a new connection. */
    private static String persist(JSONObject p, JSONArray models, String key) throws Exception {
        synchronized (MagpieSettings.class) {
            MagpieSettings.startup();
            String snapshot = SystemAi.SETTINGS.get(SystemAiSettings.CONFIG);
            JSONObject next = new JSONObject(snapshot);
            JSONArray providers = next.getJSONArray("providers");
            JSONObject picks = next.getJSONObject("models");
            JSONObject secrets = MagpieSettings.file(MagpieSettings.SECRETS);
            for (int i = 0; i < providers.length(); i++) {
                JSONObject existing = providers.getJSONObject(i);
                String prior = existing.optString("id");
                JSONObject saved = secrets.optJSONObject(existing.optString("credentialRef"));
                if (prior.startsWith(PREFIX) && saved != null && key.equals(saved.optString("key"))
                        && MagpieProviderSecrets.matchesBinding(existing, saved) && sameService(existing, p)
                        && models.toString().equals(picks.optString(prior))) return prior;
            }
            String id = PREFIX + UUID.randomUUID().toString().substring(0, 12);
            if (secrets.has(id) || picks.has(id)) throw new Failure("SETTINGS_CHANGED");
            p.put("name", p.getString("name") + " · " + id.substring(PREFIX.length(), PREFIX.length() + 6));
            p.put("id", id).put("credentialRef", id);
            MagpieSettings.requirePublicProvider(p);
            providers.put(p);
            picks.put(id, models);
            String updated = next.put("updated_at", System.currentTimeMillis()).put("updated_by", "taku").toString();
            if (updated.length() > 62000) throw new Failure("MODEL_CATALOG_TOO_LARGE");
            secrets.put(id, MagpieProviderSecrets.bind(p, key));
            MagpieSettings.save(MagpieSettings.SECRETS, secrets);
            try {
                if (!snapshot.equals(SystemAi.SETTINGS.get(SystemAiSettings.CONFIG))) throw new Failure("SETTINGS_CHANGED");
                SystemAi.SETTINGS.put(SystemAiSettings.CONFIG, updated);
                MagpieSettings.sync();
                if (!updated.equals(SystemAi.SETTINGS.get(SystemAiSettings.CONFIG))) throw new Failure("SETTINGS_CHANGED");
                return id;
            } catch (Exception failure) {
                // Do not restore over another writer. Only remove our unreferenced new key.
                try {
                    if (updated.equals(SystemAi.SETTINGS.get(SystemAiSettings.CONFIG))) {
                        SystemAi.SETTINGS.put(SystemAiSettings.CONFIG, snapshot);
                        MagpieSettings.sync();
                    }
                } finally {
                    JSONObject latest = new JSONObject(SystemAi.SETTINGS.get(SystemAiSettings.CONFIG));
                    JSONObject stored = MagpieSettings.file(MagpieSettings.SECRETS);
                    JSONObject entry = stored.optJSONObject(id);
                    if (entry != null && key.equals(entry.optString("key")) &&
                            !references(latest, id) && !references(MagpieSettings.file(MagpieSettings.FILE), id)) {
                        stored.remove(id);
                        MagpieSettings.save(MagpieSettings.SECRETS, stored);
                    }
                }
                throw failure;
            }
        }
    }

    private static boolean references(JSONObject config, String id) {
        JSONArray providers = config.optJSONArray("providers");
        for (int i=0; providers!=null && i<providers.length(); i++) {
            JSONObject row=providers.optJSONObject(i);
            if (row!=null && (id.equals(row.optString("id")) || id.equals(row.optString("credentialRef")))) return true;
        }
        return false;
    }

    static boolean sameService(JSONObject current, JSONObject other) {
        for (String f : new String[]{"preset", "chat", "responses", "baseAPI"})
            if (!current.optString(f).equals(other.optString(f))) return false;
        return true;
    }

    /** Lists only the providers created here. No keys, credential references or raw URLs. */
    static JSONObject list() throws Exception {
        synchronized (MagpieSettings.class) {
            JSONObject config = new JSONObject(SystemAi.SETTINGS.get(SystemAiSettings.CONFIG));
            JSONArray providers = config.getJSONArray("providers"), items = new JSONArray();
            JSONObject secrets = MagpieSettings.file(MagpieSettings.SECRETS);
            String route = ModelConnection.codexModel();
            String member = route;
            JSONArray groups = config.getJSONArray("groups");
            for (int i = 0; i < groups.length(); i++) {
                JSONObject group = groups.getJSONObject(i);
                JSONArray members = group.optJSONArray("members");
                if (route.equals("group/" + group.optString("id")) && members != null && members.length() == 1)
                    member = members.optString(0);
            }
            for (int i = 0; i < providers.length(); i++) {
                JSONObject p = providers.getJSONObject(i);
                String id = p.optString("id");
                if (!id.matches(PREFIX + "[a-f0-9]{8}-[a-f0-9]{3}")) continue;
                JSONObject privateEntry = secrets.optJSONObject(id);
                if (privateEntry == null || privateEntry.optString("key").isEmpty() ||
                        !id.equals(p.optString("credentialRef")) || !MagpieProviderSecrets.matchesBinding(p, privateEntry)) continue;
                boolean official = "openai".equals(p.optString("preset")) && OFFICIAL.equals(p.optString("responses"))
                        && OFFICIAL.equals(p.optString("chat"));
                String protocol = official ? "responses" : p.optString("baseAPI", "chat");
                if (!Set.of("responses","chat").contains(protocol)) continue;
                String host;
                try { host = new URI(endpoint(p.optString(protocol))).getHost(); }
                catch (Exception invalid) { continue; }
                items.put(new JSONObject().put("id", id).put("kind", official ? "openai" : "custom")
                        .put("protocol", protocol).put("host", host).put("activeModel",
                                member.startsWith(id + "/") ? member : ""));
            }
            return new JSONObject().put("services", items);
        }
    }
}
