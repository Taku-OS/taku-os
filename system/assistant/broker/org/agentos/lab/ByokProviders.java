package org.agentos.lab;

import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;

final class ByokProviders {
    static final String GEMINI_FILE = "gemini-live.json";
    static final String MOSS_FILE = "moss.json";
    static final String QWEN_FILE = "qwen.json";
    static final String LOCAL_FILE = "local-live.json";
    private final File directory, magpie;
    private final String management;
    private final boolean notifyAudio;
    ByokProviders() { this(new File("/data/local/agentos/ai/credentials"),
            new File("/data/local/agentos/magpie"), "http://127.0.0.1:3430", true); }
    ByokProviders(File directory, File magpie, String management) {
        this(directory,magpie,management,false);
    }
    private ByokProviders(File directory, File magpie, String management, boolean notifyAudio) {
        this.directory = directory; this.magpie = magpie; this.management = management;this.notifyAudio=notifyAudio;
    }

    synchronized JSONObject control(JSONObject request) throws Exception {
        String action = request.optString("action", "read");
        if (action.equals("read")) return status();
        if (action.equals("falSettings")) return falControl(new JSONObject().put("action", "read"));
        if (action.equals("selectFalModel")) return falControl(new JSONObject().put("action", action).put("model", request.opt("model")));
        String provider = request.optString("provider");
        if (!provider.equals("fal") && !provider.equals("openrouter"))
            throw new IOException("Select fal or OpenRouter");
        if (!action.equals("save") && !action.equals("remove"))
            throw new IOException("Unknown BYOK operation");
        if (provider.equals("fal")) {
            JSONObject command = new JSONObject().put("action", action.equals("remove") ? "removeFalKey" : "saveFalKey");
            if (action.equals("save")) command.put("key", request.opt("key"));
            falControl(command);
        } else {
            String id = request.optString("id"), ref = request.optString("ref");
            if (action.equals("remove")) {
                findKey(id, ref);
                JSONArray keys = status().getJSONArray("keys"); int count = 0;
                for (int i = 0; i < keys.length(); i++) if ("openrouter".equals(keys.getJSONObject(i).optString("provider")) && id.equals(keys.getJSONObject(i).optString("id"))) count++;
                if (count == 1) admin("/api/provider/delete", new JSONObject().put("id", id));
                else {
                    JSONArray all = providers();
                    for (int i = 0; i < all.length(); i++) {
                        JSONObject p = all.getJSONObject(i);
                        if (!id.equals(p.optString("id")) || !ref.equals(fingerprint(p.optString("key")))) continue;
                        JSONArray others = p.optJSONArray("keys"); boolean active = false;
                        if (others != null) for (int n = 0; n < others.length(); n++) active |= !others.getJSONObject(n).optBoolean("off") && !others.getJSONObject(n).optString("key").isEmpty();
                        if (!active) throw new IOException("Enable another key in model management before removing the current key");
                    }
                    admin("/api/keys/remove", new JSONObject().put("id", id).put("ref", ref));
                }
                if (containsRef(id, ref)) throw new IOException("Key removal has not been confirmed. Refresh and retry");
            } else {
                String key = validate(request.optString("key"));
                if (id.isEmpty()) {
                    if (!containsKey(key)) admin("/api/provider/save", new JSONObject()
                            .put("new", true).put("id", "taku-byok-openrouter")
                            .put("name", "Taku OpenRouter").put("preset", "openrouter").put("key", key));
                } else {
                    findKey(id, ref);
                    admin("/api/keys/replace", new JSONObject().put("id", id).put("ref", ref).put("key", key));
                }
                if (!containsKey(key)) throw new IOException("Key storage has not been confirmed. Refresh and retry");
            }
        }
        SystemAi.catalogUntil = 0;
        return status();
    }

    synchronized JSONObject falControl(JSONObject request) throws Exception {
        String action = request.optString("action");
        switch (action) {
            case "read": return falSettings();
            case "saveFalKey": {
                Object value = request.opt("key");
                if (!(value instanceof String)) throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter one complete fal API Key");
                String key;
                try { key = validate((String)value); }
                catch (IOException invalid) { throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter one complete fal API Key"); }
                store("fal.json", new JSONObject().put("key", key));
                break;
            }
            case "removeFalKey":
                Files.deleteIfExists(new File(directory, "fal.json").toPath());
                break;
            case "selectFalModel": {
                Object value = request.opt("model");
                if (!(value instanceof String) || !isFalModel((String)value))
                    throw new AudioConfigFailure("INVALID_ARGUMENT", "Select an available fal voice model");
                if (!falSettings().getBoolean("configured"))
                    throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "Add or save your fal Key again in Taku Audio");
                store("fal-model.json", new JSONObject().put("model", value));
                break;
            }
            default: throw new AudioConfigFailure("UNSUPPORTED_OPERATION", "Unknown fal settings operation");
        }
        if (notifyAudio) AudioConfigBridge.credentialsChanged();
        return falSettings();
    }

    synchronized void liveControl(JSONObject request) throws Exception {
        switch (request.getString("action")) {
            case "saveLiveKey": {
                String key;
                try { key = validate(request.getString("key")); }
                catch (IOException invalid) { throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter one complete Gemini API key"); }
                store(GEMINI_FILE, new JSONObject().put("key", key));
                break;
            }
            case "removeLiveKey":
                if (!Files.deleteIfExists(new File(directory, GEMINI_FILE).toPath())) return;
                break;
            default: throw new AudioConfigFailure("UNSUPPORTED_OPERATION", "Unknown Gemini Live settings operation");
        }
        if (notifyAudio) AudioConfigBridge.credentialsChanged();
    }

    /** MOSS-Live (moss-live-1.0) key; same 0600 storage and redaction as the other voice keys. */
    synchronized void mossControl(JSONObject request) throws Exception {
        switch (request.getString("action")) {
            case "saveMossKey": {
                String key;
                try { key = validate(request.getString("key")); }
                catch (IOException invalid) { throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter one complete MOSS API key"); }
                store(MOSS_FILE, new JSONObject().put("key", key));
                break;
            }
            case "removeMossKey":
                if (!Files.deleteIfExists(new File(directory, MOSS_FILE).toPath())) return;
                break;
            default: throw new AudioConfigFailure("UNSUPPORTED_OPERATION", "Unknown MOSS-Live settings operation");
        }
        if (notifyAudio) AudioConfigBridge.credentialsChanged();
    }

    /** Qwen Omni key (Alibaba Cloud Model Studio), with the workspace whose host serves it when the user named one. */
    synchronized void qwenControl(JSONObject request) throws Exception {
        switch (request.getString("action")) {
            case "saveQwenKey": {
                JSONObject saved = new JSONObject();
                try { saved.put("key", validate(request.getString("key"))); }
                catch (IOException invalid) { throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter one complete Qwen API key"); }
                String workspace = request.optString("workspace").trim();
                if (!workspace.isEmpty()) {
                    if (!isWorkspace(workspace)) throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter the Model Studio workspace ID only");
                    saved.put("workspace", workspace);
                }
                store(QWEN_FILE, saved);
                break;
            }
            case "removeQwenKey":
                if (!Files.deleteIfExists(new File(directory, QWEN_FILE).toPath())) return;
                break;
            default: throw new AudioConfigFailure("UNSUPPORTED_OPERATION", "Unknown Qwen settings operation");
        }
        if (notifyAudio) AudioConfigBridge.credentialsChanged();
    }

    /**
     * Key of the user's own model server, for one that asks for it. It is saved with the address it is for
     * ([endpoint], null while there is none) and is never sent to another.
     */
    synchronized void localControl(JSONObject request, String endpoint) throws Exception {
        switch (request.getString("action")) {
            case "saveLocalKey": {
                if (endpoint == null) throw new AudioConfigFailure("INVALID_ARGUMENT", "Save the address of your model server first");
                String key;
                try { key = validate(request.getString("key")); }
                catch (IOException invalid) { throw new AudioConfigFailure("INVALID_ARGUMENT", "Enter one complete API key"); }
                // The server's own operator chose it, so unlike a provider's key it can be any text; a header cannot.
                if (key.chars().anyMatch(c -> c > 0x7e)) throw new AudioConfigFailure("INVALID_ARGUMENT", "The API key has characters that cannot be sent");
                store(LOCAL_FILE, new JSONObject().put("key", key).put("endpoint", endpoint));
                break;
            }
            case "removeLocalKey":
                if (!Files.deleteIfExists(new File(directory, LOCAL_FILE).toPath())) return;
                break;
            default: throw new AudioConfigFailure("UNSUPPORTED_OPERATION", "Unknown model server settings operation");
        }
        if (notifyAudio) AudioConfigBridge.credentialsChanged();
    }

    /** Deletes the model server's key once [endpoint] is not the address it was saved for. */
    synchronized void localMoved(String endpoint) throws Exception {
        JSONObject saved = readable(LOCAL_FILE);
        if (saved != null && !saved.optString("endpoint").equals(endpoint)) Files.deleteIfExists(new File(directory, LOCAL_FILE).toPath());
    }

    /** What was saved for [endpoint]: null when that is nothing, and no key at all when nobody can tell whose it is. */
    private static JSONObject forEndpoint(JSONObject saved, String endpoint) {
        if (saved == null || endpoint == null) return null;
        if (!(saved.opt("endpoint") instanceof String owner)) return new JSONObject();
        return owner.equals(endpoint) ? saved : null;
    }

    /** One host label. A key pasted here would travel in the clear as part of a host name. */
    private static boolean isWorkspace(String value) {
        return value.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]") && !value.startsWith("sk-");
    }

    private static Object workspace(JSONObject saved) {
        String value = saved == null ? "" : saved.optString("workspace");
        return isWorkspace(value) ? value : JSONObject.NULL;
    }

    /** One read of one file, which is only ever replaced whole; null when there is none. */
    private JSONObject saved(String name) throws Exception {
        try { return new JSONObject(new String(Files.readAllBytes(new File(directory, name).toPath()), StandardCharsets.UTF_8)); }
        catch (NoSuchFileException none) { return null; }
    }

    private static String key(JSONObject saved) throws Exception {
        if (saved == null) return null;
        if (!(saved.get("key") instanceof String value)) throw new IOException("Invalid API key format");
        return validate(value);
    }

    private String savedKey(String name) throws Exception { return key(saved(name)); }

    private String savedGeminiKey() throws Exception { return savedKey(GEMINI_FILE); }

    private JSONObject keySettings(String name) throws JSONException {
        return keySettings(readable(name));
    }

    /** A file that cannot be read shows like one without a key: something is there, but not usable. */
    private JSONObject readable(String name) {
        try { return saved(name); }
        catch (Exception unreadable) { return new JSONObject(); }
    }

    private static JSONObject keySettings(JSONObject saved) throws JSONException {
        String key = null;
        boolean unreadable = false;
        try { key = key(saved); }
        catch (Exception error) { unreadable = true; }
        return new JSONObject().put("configured", key != null)
                .put("masked", key == null ? JSONObject.NULL : masked(key))
                .put("error", unreadable ? "KEY_UNREADABLE" : JSONObject.NULL);
    }

    JSONObject geminiSettings() throws JSONException { return keySettings(GEMINI_FILE); }

    JSONObject mossSettings() throws JSONException { return keySettings(MOSS_FILE); }

    JSONObject qwenSettings() throws JSONException {
        JSONObject saved = readable(QWEN_FILE);
        return keySettings(saved).put("workspace", workspace(saved));
    }

    JSONObject localKeySettings(String endpoint) throws JSONException { return keySettings(forEndpoint(readable(LOCAL_FILE), endpoint)); }

    /** Only for the verified Settings view. Never include the result in a settings snapshot. */
    synchronized String displayKey(JSONObject request) throws Exception {
        String provider = request.getString("provider");
        String key = switch (provider) {
            case "fal" -> savedKey("fal.json");
            case "gemini" -> savedGeminiKey();
            case "moss" -> savedKey(MOSS_FILE);
            case "qwen" -> savedKey(QWEN_FILE);
            case "local" -> savedKey(LOCAL_FILE);
            case "openrouter" -> validate(findKey(request.getString("id"), request.getString("ref")));
            default -> null;
        };
        if (key == null || !masked(key).equals(request.getString("masked")))
            throw new IOException("Saved key unavailable or changed");
        return key;
    }

    /** Whether a voice key file exists at all, readable or not; decides the legacy Live default. */
    boolean hasKeyFile(String name) { return new File(directory, name).exists(); }

    private static boolean isFalModel(String model) {
        return model.equals("kotoba") || model.equals("grok") || model.equals("whisper");
    }

    private static String masked(String key) {
        return key.length() > 8 ? "•••• " + key.substring(key.length() - 4) : "••••";
    }

    JSONObject status() throws Exception {
        JSONArray items = new JSONArray();
        File fal = new File(directory, "fal.json");
        if (fal.isFile()) {
            String key;
            try { key = new JSONObject(new String(Files.readAllBytes(fal.toPath()), StandardCharsets.UTF_8)).getString("key"); }
            catch (Exception e) { throw new IOException("The fal key cannot be read. Save it again in Taku Audio"); }
            items.put(summary("fal", "fal", "fal", "fal", key));
        }
        JSONArray providers = providers();
        for (int i = 0; i < providers.length(); i++) {
            JSONObject p = providers.getJSONObject(i);
            if (!"openrouter".equals(p.optString("preset"))) continue;
            String key = p.optString("key");
            if (!key.isEmpty()) items.put(summary("openrouter", p.getString("id"), fingerprint(key),
                    p.optString("name", "OpenRouter"), key));
            JSONArray keys = p.optJSONArray("keys");
            if (keys != null) for (int n = 0; n < keys.length(); n++) {
                JSONObject k = keys.getJSONObject(n); key = k.optString("key");
                if (!key.isEmpty()) items.put(summary("openrouter", p.getString("id"), fingerprint(key),
                        p.optString("name", "OpenRouter") + " · " + k.optString("name", "API Key"), key));
            }
        }
        return new JSONObject().put("keys", items).put("falRealtimeAvailable", false);
    }
    JSONObject falSettings() throws Exception {
        File keyFile = new File(directory, "fal.json"), modelFile = new File(directory, "fal-model.json");
        // Read by the settings page and by every Audio Engine config snapshot: an unreadable
        // file must degrade to "not configured" (with a reason), never fail those reads.
        boolean configured = false;
        String masked = null, error = null;
        if (keyFile.isFile()) {
            try {
                JSONObject stored = new JSONObject(new String(Files.readAllBytes(keyFile.toPath()), StandardCharsets.UTF_8));
                Object value = stored.get("key");
                if (!(value instanceof String)) throw new IOException("Invalid fal Key format");
                String key = validate((String)value);
                configured = true;
                masked = masked(key);
            } catch (Exception unreadable) { error = "KEY_UNREADABLE"; }
        }
        String model = "kotoba";
        if (modelFile.isFile()) {
            try {
                String stored = new JSONObject(new String(Files.readAllBytes(modelFile.toPath()), StandardCharsets.UTF_8)).optString("model", "kotoba");
                if (isFalModel(stored)) model = stored;
                else if (error == null) error = "MODEL_UNREADABLE";
            } catch (Exception unreadable) { if (error == null) error = "MODEL_UNREADABLE"; }
        }
        JSONArray models = new JSONArray()
                .put(new JSONObject().put("id", "kotoba").put("name", "Kotoba STS"))
                .put(new JSONObject().put("id", "grok").put("name", "Grok Voice"))
                .put(new JSONObject().put("id", "whisper").put("name", "Whisper · Segmented captions"));
        return new JSONObject().put("configured", configured).put("masked", masked == null ? JSONObject.NULL : masked).put("model", model)
                .put("models", models).put("realtimeAvailable", false).put("error", error == null ? JSONObject.NULL : error);
    }
    /** Only the UID-verified engine configuration socket may return this object. */
    JSONObject falCredential() throws Exception {
        requireVoiceEnabled();
        File file = new File(directory, "fal.json");
        if (!file.isFile()) throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "Add a fal Key in Taku Audio");
        String key;
        try { key = validate(new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).getString("key")); }
        catch (Exception unreadable) { throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "The fal Key cannot be read. Save it again in Taku Audio"); }
        return new JSONObject().put("key", key);
    }

    /** Used by the signed Audio Engine for Gemini Live sessions. */
    JSONObject liveCredential() throws Exception {
        requireVoiceEnabled();
        String key;
        try { key = savedGeminiKey(); }
        catch (Exception unreadable) { key = null; }
        if (key == null) throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "Add or save your Gemini API key again in Taku Audio");
        return new JSONObject().put("key", key);
    }

    /** Used by the signed Audio Engine for MOSS-Live sessions. */
    JSONObject mossCredential() throws Exception {
        requireVoiceEnabled();
        String key;
        try { key = savedKey(MOSS_FILE); }
        catch (Exception unreadable) { key = null; }
        if (key == null) throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "Add or save your MOSS API key again in Taku Audio");
        return new JSONObject().put("key", key);
    }

    /** Used by the signed Audio Engine for Qwen Omni sessions. */
    JSONObject qwenCredential() throws Exception {
        requireVoiceEnabled();
        // The key is only good for the workspace it was saved with, and for no other host.
        JSONObject saved = null;
        String key;
        try { saved = saved(QWEN_FILE); key = key(saved); }
        catch (Exception unreadable) { key = null; }
        if (key == null) throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "Add or save your Qwen API key again in Taku Audio");
        return new JSONObject().put("key", key).put("workspace", workspace(saved));
    }

    /** Used by the signed Audio Engine for the user's own model server; `key` is null when that address needs none. */
    JSONObject localCredential(JSONObject request) throws Exception {
        requireVoiceEnabled();
        String key;
        try { key = key(forEndpoint(saved(LOCAL_FILE), request.getString("endpoint"))); }
        catch (Exception unreadable) { throw new AudioConfigFailure("PROVIDER_NOT_CONFIGURED", "Save the key of your model server again in Taku Audio"); }
        return new JSONObject().put("key", key == null ? JSONObject.NULL : key);
    }

    private static void requireVoiceEnabled() throws Exception {
        JSONObject config = SystemAi.config();
        if (!config.optBoolean("enabled") || !config.optBoolean("audioEnabled", true))
            throw new AudioConfigFailure("POLICY_REVOKED", "Voice features are paused");
    }
    private JSONObject summary(String provider, String id, String ref, String name, String key) throws Exception {
        return new JSONObject().put("provider", provider).put("id", id).put("ref", ref)
                .put("name", name).put("masked", masked(key));
    }
    static String validate(String value) throws IOException {
        String key = value.trim();
        if (key.isEmpty() || key.length() > 4096 || key.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c) || c == ','))
            throw new IOException("Enter one complete API Key without spaces or line breaks");
        return key;
    }
    private void store(String name, JSONObject value) throws Exception {
        Files.createDirectories(directory.toPath()); android.system.Os.chmod(directory.getPath(), 0700);
        File temp = new File(directory, name + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                android.system.Os.chmod(temp.getPath(), 0600);
                out.write(value.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(temp.toPath(), new File(directory, name).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp.toPath()); }
    }
    private JSONArray providers() throws Exception {
        File file = new File(magpie, "config/magpie/providers.json");
        if (!file.isFile()) return new JSONArray();
        try { return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).getJSONArray("providers"); }
        catch (Exception e) { throw new IOException("Magpie service configuration cannot be read. Check the model service first"); }
    }
    private String findKey(String id, String ref) throws Exception {
        JSONArray all = providers();
        for (int i = 0; i < all.length(); i++) {
            JSONObject p = all.getJSONObject(i);
            if (!id.equals(p.optString("id")) || !"openrouter".equals(p.optString("preset"))) continue;
            String key = p.optString("key");
            if (!key.isEmpty() && ref.equals(fingerprint(key))) return key;
            JSONArray keys = p.optJSONArray("keys");
            if (keys != null) for (int n = 0; n < keys.length(); n++) {
                key = keys.getJSONObject(n).optString("key");
                if (!key.isEmpty() && ref.equals(fingerprint(key))) return key;
            }
        }
        throw new IOException("This key has changed. Refresh and retry");
    }
    private boolean containsRef(String id, String ref) throws Exception {
        JSONArray items = status().getJSONArray("keys");
        for (int i = 0; i < items.length(); i++) {
            JSONObject k = items.getJSONObject(i);
            if (id.equals(k.getString("id")) && ref.equals(k.getString("ref"))) return true;
        }
        return false;
    }
    private boolean containsKey(String key) throws Exception {
        JSONArray items = status().getJSONArray("keys"); String ref = fingerprint(key);
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            if (item.getString("provider").equals("openrouter") && ref.equals(item.getString("ref"))) return true;
        }
        return false;
    }
    private static String fingerprint(String key) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        StringBuilder ref = new StringBuilder(); for (int i = 0; i < 5; i++) ref.append(String.format(java.util.Locale.ROOT, "%02x", digest[i]));
        return ref.toString();
    }
    private void admin(String path, JSONObject body) throws Exception {
        HttpURLConnection c = null; int status = 0;
        try {
            String token = new String(Files.readAllBytes(new File(magpie, "web.key").toPath()), StandardCharsets.UTF_8).trim();
            c = (HttpURLConnection) new URL(management + path).openConnection(Proxy.NO_PROXY);
            c.setConnectTimeout(1800); c.setReadTimeout(20000); c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Cookie", "magpie_web_" + new URL(management).getPort() + "=" + token);
            c.setRequestProperty("Origin", management); c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("User-Agent", "taku-android-byok/1");
            c.setRequestMethod("POST"); c.setDoOutput(true);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8); c.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = c.getOutputStream()) { out.write(bytes); }
            status = c.getResponseCode();
            if (status < 200 || status >= 300) throw new IOException("Magpie did not save the changes");
            // The management response can contain account details; never forward or log it.
            c.getInputStream().close();
        } catch (SocketTimeoutException e) {
            throw new IOException("Magpie response timed out. Refresh to confirm whether changes were saved");
        } catch (IOException e) {
            throw new IOException("Could not update the Magpie key (" + (status == 0 ? e.getClass().getSimpleName() : "HTTP " + status) + "). Check the model service, refresh, and retry");
        } finally { if (c != null) c.disconnect(); }
    }
}
