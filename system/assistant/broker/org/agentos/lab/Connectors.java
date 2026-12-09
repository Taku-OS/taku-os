package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Connectors: the signed-in Taku account's connections to outside apps (Gmail, Slack, ...), served by
 * the Composio gateway in Taku Workers ({@code /integrations/composio}). The Connector page, the
 * open-access interface and the model's {@code taku_connectors} tools all go through {@link #control},
 * so they share one catalog, one state and one set of checks.
 *
 * No Composio key or service token is kept on the device. Every request carries the account's
 * short-lived access token from the assistant's token socket; the gateway takes the user from it.
 * What is stored here ({@code state.json}, owner-only) is the authorization page of a connection
 * the user started but has not finished, and which no-sign-in apps the user switched on. It belongs
 * to one Taku account: another account signing in starts from nothing.
 *
 * Gateway contract used (Taku Workers TAKU-571):
 * <ul>
 * <li>{@code GET v1/projection?refresh=manual}: {@code projection.revision} and
 *     {@code projection.items[]} of {@code connectionRef, toolkitSlug, status, accountLabel}.</li>
 * <li>{@code POST v1/connections/link {toolkit, callbackUrl}}: {@code redirectUrl}.</li>
 * <li>{@code POST v1/projection/mutations {mutationId, expectedRevision, mutation: {type: "disconnect", connectionRef}}}.</li>
 * <li>{@code GET v3/tools?toolkit_slug=&search=&limit=} and {@code GET v3/tools/{slug}}: tool
 *     {@code slug, name, description, input_parameters, tags, toolkit.slug}.</li>
 * <li>{@code POST v3/tools/execute/{slug} {arguments, confirm}}.</li>
 * </ul>
 */
final class Connectors {
    static final String GATEWAY_PATH = "/integrations/composio";
    /** Where the gateway's hosted callback sends the browser back to: the Connector page. */
    static final String CALLBACK_URL = "taku-agent://connectors";
    /** A started authorization can be reopened for this long; after it the app offers Connect again. */
    static final long PENDING_MS = 15 * 60_000L;
    private static final long TOOL_CACHE_MS = 10 * 60_000L;
    /** How long a tool call trusts the last list that showed its app connected before reading the gateway again. */
    static final long CONNECTED_CHECK_MS = 60_000L;
    private static final int CONNECT_TIMEOUT_MS = 10_000, READ_TIMEOUT_MS = 30_000, EXECUTE_TIMEOUT_MS = 90_000;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024, MAX_RESULT_CHARS = 200_000;

    /** How an app is connected: an account sign-in in the browser, or nothing to sign in to. */
    enum Kind { OAUTH, INSTANT }

    static final class App {
        final String id, name, toolkit, category;
        final Kind kind;
        /** Read-only apps never run a tool that changes anything (Google Ads can spend money). */
        final boolean readOnly;

        App(String id, String name, String toolkit, String category, Kind kind, boolean readOnly) {
            this.id = id; this.name = name; this.toolkit = toolkit; this.category = category; this.kind = kind; this.readOnly = readOnly;
        }
    }

    /** The v1 apps, in the order the Connector page lists a category. Ids are stable; toolkits are Composio's slugs. */
    static final List<App> CATALOG = List.of(
            app("gmail", "Gmail", "gmail", "communication"),
            app("slack", "Slack", "slack", "communication"),
            app("discord", "Discord", "discord", "communication"),
            app("zoom", "Zoom", "zoom", "communication"),
            app("google-meet", "Google Meet", "googlemeet", "communication"),
            app("notion", "Notion", "notion", "productivity"),
            app("google-calendar", "Google Calendar", "googlecalendar", "productivity"),
            app("google-docs", "Google Docs", "googledocs", "productivity"),
            app("google-sheets", "Google Sheets", "googlesheets", "productivity"),
            app("google-slides", "Google Slides", "googleslides", "productivity"),
            app("google-drive", "Google Drive", "googledrive", "productivity"),
            app("google-tasks", "Google Tasks", "googletasks", "productivity"),
            app("instagram", "Instagram", "instagram", "social"),
            app("reddit", "Reddit", "reddit", "social"),
            app("youtube", "YouTube", "youtube", "social"),
            app("figma", "Figma", "figma", "creative"),
            app("higgsfield", "Higgsfield", "higgsfield_mcp", "creative"),
            app("google-photos", "Google Photos", "googlephotos", "creative"),
            app("github", "GitHub", "github", "work"),
            new App("google-ads", "Google Ads", "googleads", "work", Kind.OAUTH, true),
            app("google-maps", "Google Maps", "google_maps", "life"),
            new App("yelp", "Yelp", "yelp", "life", Kind.INSTANT, false));

    private static App app(String id, String name, String toolkit, String category) {
        return new App(id, name, toolkit, category, Kind.OAUTH, false);
    }

    /** A failure with a stable code for the page, the open-access caller and the model. */
    static final class Failure extends IOException {
        final String code;
        /** For a gateway answer: its HTTP status, its own error code and Cloudflare's request id, to find it in the gateway's logs. */
        int status;
        String gatewayCode = "", ray = "";

        Failure(String code, String message) {
            super(message);
            this.code = code;
        }

        /** {@code {status, code, ray}} of the gateway answer behind this failure; empty when there was none. */
        JSONObject gateway() throws org.json.JSONException {
            JSONObject gateway = new JSONObject();
            if (status != 0) gateway.put("status", status);
            if (!gatewayCode.isEmpty()) gateway.put("code", gatewayCode);
            if (!ray.isEmpty()) gateway.put("ray", ray);
            return gateway;
        }
    }

    private static final class Cached {
        final JSONObject value;
        /** The toolkit the tool was established to belong to when it was cached. */
        final String toolkit;
        final long at;

        Cached(JSONObject value, String toolkit, long at) {
            this.value = value; this.toolkit = toolkit; this.at = at;
        }
    }

    /** Which apps the last list showed connected, for which account and when. */
    private static final class Checked {
        final String account;
        final long at;
        final java.util.Set<String> connected;

        Checked(String account, long at, java.util.Set<String> connected) {
            this.account = account; this.at = at; this.connected = connected;
        }
    }

    interface Clock {
        long now();
    }

    private final String base;
    private final TakuProxyRelay.TokenSupplier tokens;
    private final File directory;
    private final Clock clock;
    private final Map<String, Cached> toolCache = java.util.Collections.synchronizedMap(new LinkedHashMap<>());
    /** Guards {@code state.json}; never held across a network request, so a slow tool does not block the page. */
    private final Object stateLock = new Object();
    private volatile Checked checked;

    Connectors(String workerBase, TakuProxyRelay.TokenSupplier tokens, File directory, Clock clock) {
        this.base = workerBase.replaceAll("/+$", "") + GATEWAY_PATH;
        this.tokens = tokens;
        this.directory = directory;
        this.clock = clock;
    }

    private static volatile Connectors shared;

    /** The device's connectors: Taku Workers, the assistant's token socket, {@code /data/local/agentos/connectors}. */
    static Connectors shared() {
        Connectors current = shared;
        if (current == null) {
            synchronized (Connectors.class) {
                current = shared;
                if (current == null) {
                    shared = current = new Connectors(TakuProxyRelay.DEFAULT_WORKER_BASE, TakuProxyRelay.socketTokens(),
                            new File("/data/local/agentos/connectors"), System::currentTimeMillis);
                }
            }
        }
        return current;
    }

    /**
     * {@code list [refresh]}, {@code connect id}, {@code disconnect id}, {@code tools id [query] [limit]},
     * {@code execute id tool arguments [confirmed]}. Failures are {@link Failure} with a code.
     */
    JSONObject control(JSONObject input) throws Exception {
        String action = input.optString("action", "list");
        switch (action) {
            case "list": return list().result;
            case "connect": return connect(find(input));
            case "disconnect": return disconnect(find(input));
            case "tools": return tools(find(input), input.optString("query"), input.optInt("limit", 20));
            case "execute": {
                JSONObject arguments = input.optJSONObject("arguments");
                return execute(find(input), text(input, "tool", 160), arguments == null ? new JSONObject() : arguments,
                        input.optBoolean("confirmed"));
            }
            default: throw new Failure("UNSUPPORTED_CONNECTOR_ACTION", "Unknown connectors action");
        }
    }

    static App find(String id) {
        for (App app : CATALOG) if (app.id.equals(id)) return app;
        return null;
    }

    private static App find(JSONObject input) throws Failure {
        App app = find(input.optString("id"));
        if (app == null) throw new Failure("UNKNOWN_CONNECTOR", "This app is not in the connector list");
        return app;
    }

    private static String text(JSONObject input, String key, int max) throws Failure {
        Object value = input.opt(key);
        if (!(value instanceof String) || ((String) value).isBlank() || ((String) value).length() > max)
            throw new Failure("INVALID_ARGUMENT", "Missing or invalid " + key);
        return ((String) value).trim();
    }

    /** A list answer, and the gateway failure behind it when the connections could not be read fresh. */
    private static final class Listing {
        final JSONObject result;
        /** Null when the gateway answered the refresh. */
        final Failure failure;
        /** False when no connections could be read at all: every app shows as available, which may be wrong. */
        final boolean known;

        Listing(JSONObject result, Failure failure, boolean known) {
            this.result = result; this.failure = failure; this.known = known;
        }
    }

    /**
     * Every catalog app with its state: {@code connected}, {@code authorizing} (the user started a
     * sign-in that has not finished, or the connection needs signing in again) or {@code available}.
     * Signed out, the list still answers with {@code signedIn: false} and nothing connected.
     *
     * A gateway that fails does not take the catalog away either. The answer then carries the
     * failure's {@code code} and {@code gateway: {status, code, ray}}; the states come from the
     * gateway's last stored connections ({@code stale: true}) or, when those cannot be read
     * either, are unknown ({@code statesKnown: false}, every app {@code available}).
     */
    private Listing list() throws Exception {
        JSONObject projection = null;
        String signInCode = null;
        Failure failed = null;
        String account = account();
        try {
            projection = request("GET", "/v1/projection?refresh=manual", null, READ_TIMEOUT_MS).optJSONObject("projection");
        } catch (Failure failure) {
            if (failure.code.equals("SIGN_IN_REQUIRED") || failure.code.equals("ACCOUNT_SETUP_REQUIRED")) signInCode = failure.code;
            else {
                failed = failure;
                // The refresh asks Composio; the stored connections may still be readable without it.
                if (!failure.code.equals("OFFLINE")) try {
                    projection = request("GET", "/v1/projection", null, READ_TIMEOUT_MS).optJSONObject("projection");
                } catch (Failure alsoFailed) {
                    // Nothing is known about the connections right now.
                }
            }
        }
        Map<String, JSONObject> connected = new LinkedHashMap<>(), attention = new LinkedHashMap<>();
        JSONArray items = projection == null ? null : projection.optJSONArray("items");
        for (int index = 0; items != null && index < items.length(); index++) {
            JSONObject item = items.optJSONObject(index);
            if (item == null) continue;
            String toolkit = item.optString("toolkitSlug").toLowerCase(Locale.ROOT);
            String status = item.optString("status");
            // A connection the gateway no longer holds (disconnected, removed) is not one to sign in to again.
            if (item.optString("authorityStatus").equals("INACTIVE")) continue;
            if (status.equals("connected")) connected.putIfAbsent(toolkit, item);
            else if (status.equals("needs_attention")) attention.putIfAbsent(toolkit, item);
        }
        JSONArray apps = new JSONArray();
        java.util.Set<String> connectedIds = new java.util.HashSet<>();
        synchronized (stateLock) {
        // Signed out, nothing stored is shown: it may be another account's.
        JSONObject state = readState(projection == null ? null : account);
        JSONObject pending = state.getJSONObject("pending");
        JSONArray enabled = state.getJSONArray("enabled");
        boolean changed = false;
        long now = clock.now();
        for (App app : CATALOG) {
            JSONObject entry = new JSONObject().put("id", app.id).put("name", app.name).put("category", app.category)
                    .put("kind", app.kind == Kind.INSTANT ? "instant" : "oauth").put("readOnly", app.readOnly);
            JSONObject started = pending.optJSONObject(app.id);
            if (started != null && (connected.containsKey(app.toolkit) || now - started.optLong("at") > PENDING_MS)) {
                pending.remove(app.id);
                started = null;
                changed = true;
            }
            if (app.kind == Kind.INSTANT) {
                entry.put("state", projection != null && contains(enabled, app.id) ? "connected" : "available");
            } else if (connected.containsKey(app.toolkit)) {
                entry.put("state", "connected");
                String label = connected.get(app.toolkit).optString("accountLabel");
                if (!label.isEmpty()) entry.put("accountLabel", label);
            } else if (started != null) {
                entry.put("state", "authorizing");
            } else if (attention.containsKey(app.toolkit)) {
                // An expired or revoked connection: the user signs in again.
                entry.put("state", "authorizing").put("needsAttention", true);
            } else {
                entry.put("state", "available");
            }
            if (entry.getString("state").equals("connected")) connectedIds.add(app.id);
            apps.put(entry);
        }
        if (changed) writeState(state);
        }
        checked = projection == null || account == null || failed != null ? null : new Checked(account, clock.now(), connectedIds);
        JSONObject result = new JSONObject().put("signedIn", signInCode == null).put("apps", apps);
        if (signInCode != null) result.put("code", signInCode);
        if (failed != null) {
            result.put("code", failed.code).put("gateway", failed.gateway());
            if (projection != null) result.put("stale", true);
            else result.put("statesKnown", false);
        }
        return new Listing(result, failed, projection != null || failed == null);
    }

    /**
     * Starts (or resumes) connecting: for a sign-in app the answer carries {@code authorizeUrl} to open
     * in the browser and the app shows as {@code authorizing} until the gateway reports it connected.
     * A no-sign-in app is switched on at once.
     */
    private JSONObject connect(App app) throws Exception {
        String account = requireAccount();
        if (app.kind == Kind.INSTANT) {
            // Reading the projection proves the account is signed in before the app is switched on.
            request("GET", "/v1/projection", null, READ_TIMEOUT_MS);
            synchronized (stateLock) {
                JSONObject state = readState(account);
                JSONArray enabled = state.getJSONArray("enabled");
                if (!contains(enabled, app.id)) enabled.put(app.id);
                writeState(state);
            }
            checked = null;
            return new JSONObject().put("id", app.id).put("state", "connected");
        }
        long now = clock.now();
        JSONObject started;
        synchronized (stateLock) {
            started = readState(account).getJSONObject("pending").optJSONObject(app.id);
        }
        if (started == null || now - started.optLong("at") > PENDING_MS) {
            JSONObject link = request("POST", "/v1/connections/link",
                    new JSONObject().put("toolkit", app.toolkit).put("callbackUrl", CALLBACK_URL), READ_TIMEOUT_MS);
            String url = link.optString("redirectUrl");
            if (!url.startsWith("https://")) throw new Failure("GATEWAY_ERROR", "The gateway returned no authorization page");
            started = new JSONObject().put("url", url).put("at", now);
            synchronized (stateLock) {
                JSONObject state = readState(account);
                state.getJSONObject("pending").put(app.id, started);
                writeState(state);
            }
        }
        return new JSONObject().put("id", app.id).put("state", "authorizing").put("authorizeUrl", started.getString("url"));
    }

    /** Removes the account's connections to the app (or switches a no-sign-in app off) and forgets a started sign-in. */
    private JSONObject disconnect(App app) throws Exception {
        String account = requireAccount();
        checked = null;
        synchronized (stateLock) {
            JSONObject state = readState(account);
            state.getJSONObject("pending").remove(app.id);
            JSONArray enabled = state.getJSONArray("enabled");
            for (int index = enabled.length() - 1; index >= 0; index--) if (app.id.equals(enabled.optString(index))) enabled.remove(index);
            writeState(state);
        }
        if (app.kind == Kind.OAUTH) {
            // A stale revision means another device changed the projection; read it again once.
            for (int attempt = 0; ; attempt++) {
                JSONObject projection = request("GET", "/v1/projection?refresh=manual", null, READ_TIMEOUT_MS).getJSONObject("projection");
                JSONArray items = projection.optJSONArray("items");
                String ref = null;
                for (int index = 0; items != null && index < items.length(); index++) {
                    JSONObject item = items.optJSONObject(index);
                    if (item != null && app.toolkit.equals(item.optString("toolkitSlug").toLowerCase(Locale.ROOT))
                            && !item.optString("status").equals("deleted") && !item.optString("status").equals("disabled")
                            && !item.optString("authorityStatus").equals("INACTIVE")) {
                        ref = item.optString("connectionRef");
                        break;
                    }
                }
                if (ref == null || ref.isEmpty()) break;
                try {
                    request("POST", "/v1/projection/mutations", new JSONObject()
                            .put("mutationId", "disconnect:" + UUID.randomUUID())
                            .put("expectedRevision", projection.optInt("revision"))
                            .put("mutation", new JSONObject().put("type", "disconnect").put("connectionRef", ref)), READ_TIMEOUT_MS);
                } catch (Failure failure) {
                    if (!failure.code.equals("STALE")) throw failure;
                }
                // One pass per connection of the app, plus a few stale-revision retries.
                if (attempt >= 8) throw new Failure("GATEWAY_ERROR", "The connection could not be removed");
            }
        }
        toolCache.clear();
        checked = null;
        return new JSONObject().put("id", app.id).put("state", "available");
    }

    /** The connected app's tools matching {@code query}: slug, name, description, risk and input schema. */
    private JSONObject tools(App app, String query, int limit) throws Exception {
        requireConnected(app);
        StringBuilder path = new StringBuilder("/v3/tools?toolkit_slug=").append(encode(app.toolkit))
                .append("&limit=").append(Math.max(1, Math.min(limit, 50)));
        if (!query.isBlank()) path.append("&search=").append(encode(query.trim().substring(0, Math.min(query.trim().length(), 200))));
        JSONObject response = request("GET", path.toString(), null, READ_TIMEOUT_MS);
        JSONArray items = response.optJSONArray("items");
        JSONArray result = new JSONArray();
        long now = clock.now();
        for (int index = 0; items != null && index < items.length(); index++) {
            JSONObject tool = items.optJSONObject(index);
            // An entry that names no toolkit belongs to the one this list was asked for; one that names another is dropped.
            if (tool == null || tool.optString("slug").isEmpty() || !app.toolkit.equals(toolkitOf(tool, app.toolkit))) continue;
            toolCache.put(tool.optString("slug").toUpperCase(Locale.ROOT), new Cached(tool, app.toolkit, now));
            String risk = risk(tool);
            if (app.readOnly && !risk.equals("read")) continue;
            result.put(new JSONObject().put("tool", tool.optString("slug")).put("name", tool.optString("name"))
                    .put("description", tool.optString("description")).put("risk", risk)
                    .put("input", tool.opt("input_parameters") == null ? new JSONObject() : tool.opt("input_parameters")));
        }
        return new JSONObject().put("id", app.id).put("tools", result);
    }

    /**
     * Runs one tool of a connected app. A tool that changes something ({@code write} or
     * {@code destructive}) runs only when {@code confirmed}: the caller showed the user the action
     * and they agreed. Unconfirmed, the answer is {@code CONFIRMATION_REQUIRED}.
     */
    private JSONObject execute(App app, String slug, JSONObject arguments, boolean confirmed) throws Exception {
        requireConnected(app);
        if (!slug.matches("[A-Za-z0-9_]{2,160}")) throw new Failure("INVALID_ARGUMENT", "Invalid tool");
        JSONObject tool = tool(app, slug.toUpperCase(Locale.ROOT));
        String risk = risk(tool);
        if (!risk.equals("read")) {
            if (app.readOnly) throw new Failure("ACTION_BLOCKED", app.name + " is read-only in Taku");
            if (!confirmed) throw new Failure("CONFIRMATION_REQUIRED", "This action changes something in " + app.name + "; the user must confirm it first");
        }
        JSONObject body = new JSONObject().put("arguments", arguments);
        if (!risk.equals("read")) body.put("confirm", true);
        JSONObject response;
        try {
            response = request("POST", "/v3/tools/execute/" + encode(tool.optString("slug", slug)), body, EXECUTE_TIMEOUT_MS, !risk.equals("read"));
        } catch (Failure failure) {
            // The gateway knows better than the last list: read the connections again next time.
            if (failure.code.equals("NOT_CONNECTED") || failure.code.equals("SIGN_IN_REQUIRED")) checked = null;
            throw failure;
        }
        JSONObject result = new JSONObject().put("id", app.id).put("tool", tool.optString("slug", slug)).put("risk", risk)
                .put("successful", response.optBoolean("successful", !response.has("error") || response.isNull("error")));
        Object data = response.opt("data");
        String rendered = data == null ? "" : data.toString();
        if (rendered.length() > MAX_RESULT_CHARS) result.put("data", rendered.substring(0, MAX_RESULT_CHARS)).put("truncated", true);
        else if (data != null) result.put("data", data);
        if (response.has("error") && !response.isNull("error")) result.put("error", String.valueOf(response.opt("error")));
        return result;
    }

    /**
     * {@code read}, {@code write} or {@code destructive} for a tool about to run, without running it.
     * Fails as {@link #execute} would for an app that is not connected, a foreign tool, or a change
     * to a read-only app, so no confirmation card is shown for something that cannot run.
     */
    String riskOf(String appId, String slug) throws Exception {
        App app = find(appId);
        if (app == null) throw new Failure("UNKNOWN_CONNECTOR", "This app is not in the connector list");
        if (!slug.matches("[A-Za-z0-9_]{2,160}")) throw new Failure("INVALID_ARGUMENT", "Invalid tool");
        requireConnected(app);
        String risk = risk(tool(app, slug.toUpperCase(Locale.ROOT)));
        if (app.readOnly && !risk.equals("read")) throw new Failure("ACTION_BLOCKED", app.name + " is read-only in Taku");
        return risk;
    }

    private JSONObject tool(App app, String slug) throws Exception {
        Cached cached = toolCache.get(slug);
        if (cached == null || clock.now() - cached.at >= TOOL_CACHE_MS) {
            // Fetched by name alone, a tool must say which toolkit it belongs to.
            JSONObject tool = request("GET", "/v3/tools/" + encode(slug), null, READ_TIMEOUT_MS);
            cached = new Cached(tool, toolkitOf(tool, null), clock.now());
            toolCache.put(slug, cached);
            synchronized (toolCache) {
                if (toolCache.size() > 512) toolCache.remove(toolCache.keySet().iterator().next());
            }
        }
        // The same ownership the search established when it listed the tool, so what it returns can run.
        if (!app.toolkit.equals(cached.toolkit)) throw new Failure("TOOL_NOT_FOUND", "This tool does not belong to " + app.name);
        return cached.value;
    }

    /**
     * A tool call needs its app connected. The last list answers for a minute, so a turn of several
     * calls reads the gateway's connections once rather than before every call; the gateway still
     * refuses a call on a connection that went away in between.
     */
    private void requireConnected(App app) throws Exception {
        Checked recent = checked;
        if (recent != null && clock.now() - recent.at < CONNECTED_CHECK_MS && recent.connected.contains(app.id)
                && recent.account.equals(account())) return;
        Listing listing = list();
        // Not knowing is not the same as not connected.
        if (!listing.known) throw listing.failure;
        JSONArray apps = listing.result.getJSONArray("apps");
        for (int index = 0; index < apps.length(); index++) {
            JSONObject entry = apps.getJSONObject(index);
            if (entry.getString("id").equals(app.id)) {
                if (entry.getString("state").equals("connected")) return;
                break;
            }
        }
        throw new Failure("NOT_CONNECTED", app.name + " is not connected. The user connects it on the Connector page");
    }

    private static String toolkitOf(JSONObject tool, String fallback) {
        JSONObject toolkit = tool.optJSONObject("toolkit");
        String slug = toolkit != null ? toolkit.optString("slug") : tool.optString("toolkit_slug", tool.optString("toolkit"));
        return slug.isEmpty() ? fallback : slug.toLowerCase(Locale.ROOT);
    }

    /**
     * Composio marks tools with hints (readOnlyHint, createHint, updateHint, destructiveHint). A
     * tool with no recognizable hint counts as a write, so it is confirmed rather than run silently.
     */
    static String risk(JSONObject tool) {
        List<String> hints = new ArrayList<>();
        JSONArray tags = tool.optJSONArray("tags");
        for (int index = 0; tags != null && index < tags.length(); index++) hints.add(String.valueOf(tags.opt(index)));
        for (String key : new String[] {"annotations", "hints"}) {
            JSONObject object = tool.optJSONObject(key);
            if (object == null) continue;
            for (java.util.Iterator<String> names = object.keys(); names.hasNext();) {
                String name = names.next();
                if (object.optBoolean(name)) hints.add(name);
            }
        }
        boolean read = false, write = false;
        for (String hint : hints) {
            String name = hint.replaceAll("[^A-Za-z]", "").toLowerCase(Locale.ROOT);
            if (name.equals("destructivehint") || name.equals("destructive")) return "destructive";
            if (name.equals("createhint") || name.equals("updatehint") || name.equals("create") || name.equals("update")) write = true;
            if (name.equals("readonlyhint") || name.equals("readonly")) read = true;
        }
        return read && !write ? "read" : "write";
    }

    private static boolean contains(JSONArray array, String value) {
        for (int index = 0; index < array.length(); index++) if (value.equals(array.optString(index))) return true;
        return false;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** The signed-in account that {@code state.json} is kept for, or null when signed out. */
    private String account() throws IOException {
        TakuProxyRelay.TokenResult token = tokens.getAccessToken(false);
        return token.accessToken == null ? null : subject(token.accessToken);
    }

    private String requireAccount() throws IOException {
        TakuProxyRelay.TokenResult token = tokens.getAccessToken(false);
        if (token.accessToken == null) throw signedOut(token);
        return subject(token.accessToken);
    }

    private static Failure signedOut(TakuProxyRelay.TokenResult token) {
        if (String.valueOf(token.errorCode).equals("ERR_TRANSIENT_OFFLINE")) return new Failure("OFFLINE", "Taku account is unreachable");
        return new Failure("SIGN_IN_REQUIRED", "Sign in to your Taku account to use connectors");
    }

    /**
     * The account an access token belongs to: the {@code sub} of the JWT. A token that is not a
     * readable JWT stands only for itself, so stored state is never carried to an unknown account.
     */
    static String subject(String token) {
        try {
            String[] parts = token.split("\\.");
            if (parts.length == 3) {
                String subject = new JSONObject(new String(java.util.Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8)).optString("sub");
                if (!subject.isEmpty()) return "sub:" + subject;
            }
        } catch (Exception notJwt) {
            // Falls through to the token itself.
        }
        try {
            StringBuilder hex = new StringBuilder("token:");
            for (byte value : java.security.MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)))
                hex.append(Character.forDigit((value >>> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private JSONObject request(String method, String path, JSONObject body, int readTimeout) throws IOException {
        return request(method, path, body, readTimeout, false);
    }

    /**
     * {@code changes}: the request runs a tool that changes something. Once such a request has been
     * sent, a missing or failed answer does not mean nothing happened, and the failure says so
     * ({@code OUTCOME_UNKNOWN}) instead of inviting a second run.
     */
    private JSONObject request(String method, String path, JSONObject body, int readTimeout, boolean changes) throws IOException {
        TakuProxyRelay.TokenResult token = tokens.getAccessToken(false);
        for (int attempt = 0; ; attempt++) {
            if (token.accessToken == null) throw signedOut(token);
            HttpURLConnection connection;
            int status = 0;
            boolean sent = false;
            String text, ray;
            try {
                connection = (HttpURLConnection) URI.create(base + path).toURL().openConnection();
                connection.setRequestMethod(method);
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(readTimeout);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("Authorization", "Bearer " + token.accessToken);
                connection.setRequestProperty("Accept", "application/json");
                if (body != null) {
                    byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json");
                    connection.setFixedLengthStreamingMode(bytes.length);
                    connection.getOutputStream().write(bytes);
                    connection.getOutputStream().flush();
                    sent = true;
                }
                status = connection.getResponseCode();
                ray = connection.getHeaderField("cf-ray");
                text = read(status >= 400 ? connection.getErrorStream() : connection.getInputStream());
            } catch (Failure failure) {
                // Too much data came back. For a change that the gateway accepted, the change is done.
                if (changes && status >= 200 && status < 300)
                    throw new Failure("RESULT_TOO_LARGE", "The action was carried out, but its result was too large to read. Do not run it again");
                throw failure;
            } catch (IOException offline) {
                if (changes && sent) throw unknownOutcome();
                throw new Failure("OFFLINE", "The connector service is unreachable");
            }
            connection.disconnect();
            JSONObject json;
            try {
                json = text.isBlank() ? new JSONObject() : new JSONObject(text);
            } catch (Exception invalid) {
                json = new JSONObject();
            }
            if (status >= 200 && status < 300) return json;
            if (status == 401 && attempt == 0) {
                token = tokens.getAccessToken(true);
                continue;
            }
            if (changes && status >= 500 && status != 501) throw unknownOutcome();
            Failure failure = failure(status, json);
            failure.status = status;
            failure.gatewayCode = bounded(json.optString("code", json.opt("error") instanceof String ? json.optString("error") : ""));
            failure.ray = bounded(ray == null ? "" : ray);
            throw failure;
        }
    }

    private static Failure unknownOutcome() {
        return new Failure("OUTCOME_UNKNOWN", "The action was sent but no clear answer came back, so it may or may not have happened."
                + " Do not run it again; check in the app first, for example with a read tool");
    }

    private static Failure failure(int status, JSONObject json) {
        JSONObject error = json.optJSONObject("error");
        String message = error != null ? error.optString("message") : json.optString("message");
        String kind = json.optString("kind"), code = json.optString("code", json.opt("error") instanceof String ? json.optString("error") : "");
        if (status == 401) return new Failure("SIGN_IN_REQUIRED", "Sign in to your Taku account to use connectors");
        if (status == 428) return new Failure("ACCOUNT_SETUP_REQUIRED", "Finish setting up your Taku account in the browser first");
        if (status == 429 || kind.equals("rate_limited")) return new Failure("RATE_LIMITED", "Too many connector requests. Try again later");
        if (status == 409 && code.equals("stale_revision")) return new Failure("STALE", "The connection list changed");
        if (status == 404) return new Failure(code.equals("connection_not_found") ? "NOT_CONNECTED" : "TOOL_NOT_FOUND", message.isEmpty() ? "Not found" : message);
        if (status == 403 || kind.equals("blocked_action")) return new Failure("ACTION_BLOCKED", message.isEmpty() ? "This action is not allowed" : message);
        if (status == 402) return new Failure("CREDITS_EXHAUSTED", "This app is unavailable right now");
        if (status == 501) return new Failure("GATEWAY_UNAVAILABLE", "Connectors are not available on this service");
        if (status >= 400 && status < 500) return new Failure("INVALID_ARGUMENT", message.isEmpty() ? "The request was rejected" : message);
        return new Failure("GATEWAY_ERROR", "The connector service failed (HTTP " + status + "). Try again later");
    }

    /** A gateway-supplied identifier, kept short and plain before it is passed on. */
    private static String bounded(String value) {
        String plain = value.replaceAll("[^A-Za-z0-9_.:-]", "");
        return plain.substring(0, Math.min(plain.length(), 80));
    }

    private static String read(InputStream stream) throws IOException {
        if (stream == null) return "";
        try (InputStream in = stream) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) {
                if (out.size() + count > MAX_RESPONSE_BYTES) throw new Failure("RESULT_TOO_LARGE", "The app returned too much data. Ask for less");
                out.write(buffer, 0, count);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    /** The stored state of {@code account}; empty for no account or when the file is another account's. */
    private JSONObject readState(String account) throws org.json.JSONException {
        JSONObject state = null;
        if (account != null) try {
            File file = new File(directory, "state.json");
            if (file.isFile()) state = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        } catch (Exception unreadable) {
            // A damaged file is the same as no started sign-ins: the gateway still knows what is connected.
        }
        if (state == null || !state.optString("account").equals(account)) state = new JSONObject();
        if (account != null) state.put("account", account);
        if (state.optJSONObject("pending") == null) state.put("pending", new JSONObject());
        if (state.optJSONArray("enabled") == null) state.put("enabled", new JSONArray());
        return state;
    }

    private void writeState(JSONObject state) throws IOException {
        Path root = directory.toPath();
        Files.createDirectories(root);
        try {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX test file systems.
        }
        Path temp = Files.createTempFile(root, ".state-", ".tmp");
        try {
            try {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX test file systems.
            }
            Files.write(temp, state.toString().getBytes(StandardCharsets.UTF_8));
            Files.move(temp, root.resolve("state.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
