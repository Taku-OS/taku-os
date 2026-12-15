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
 * the user started but has not finished, and the permissions the user chose for an app's tools.
 * It belongs to one Taku account: another account signing in starts from nothing. Beside it,
 * {@code threads.json} lists the conversations that ran a connected app's tool ({@link #recordUse}).
 *
 * Gateway contract (Taku Workers, Composio gateway v1):
 * <ul>
 * <li>{@code GET v1/projection?refresh=manual}: {@code projection.revision} and
 *     {@code projection.items[]} of {@code connectionRef, toolkitSlug, status, authorityStatus, accountLabel}.</li>
 * <li>{@code POST v1/connections/link {toolkit, returnTo}}: {@code data.redirectUrl}. After the
 *     sign-in the gateway's callback sends the browser to {@code returnTo?status=success|failed&toolkit=&connectionRef=}.</li>
 * <li>{@code POST v1/projection/mutations {mutationId, expectedRevision, mutation: {type: "disconnect", connectionRef}}}.</li>
 * <li>{@code GET v1/tools?toolkit=}: {@code data.tools[]} of {@code slug, name, description, toolkit,
 *     risk (read, write, high_risk), inputParameters}; every tool of the toolkit, already filtered.</li>
 * <li>{@code POST v1/tools/execute {toolkit, toolSlug, connectionRef, arguments, confirm}}: {@code data} is the tool's answer.</li>
 * </ul>
 * Answers other than the projection are enveloped: {@code {ok, kind, data}} or {@code {ok: false, kind, error: {message, hint}}}.
 */
final class Connectors {
    static final String GATEWAY_PATH = "/integrations/composio";
    /**
     * Where the gateway's callback sends the browser after a sign-in. The gateway only accepts
     * targets on its allowlist; the assistant app receives this one and opens the Connector page.
     */
    static final String CALLBACK_URL = "taku-account://composio/callback";
    /** A started authorization can be reopened for this long (the gateway keeps its state for ten minutes); after it the app offers Connect again. */
    static final long PENDING_MS = 10 * 60_000L;
    private static final long TOOL_CACHE_MS = 10 * 60_000L;
    /** How long a tool call trusts the last list that showed its app connected before reading the gateway again. */
    static final long CONNECTED_CHECK_MS = 60_000L;
    private static final int CONNECT_TIMEOUT_MS = 10_000, READ_TIMEOUT_MS = 30_000, EXECUTE_TIMEOUT_MS = 90_000;
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024, MAX_RESULT_CHARS = 200_000;

    static final class App {
        final String id, name, toolkit, category;
        /** Read-only apps never run a tool that changes anything (Google Ads can spend money). */
        final boolean readOnly;

        App(String id, String name, String toolkit, String category, boolean readOnly) {
            this.id = id; this.name = name; this.toolkit = toolkit; this.category = category; this.readOnly = readOnly;
        }
    }

    /**
     * The apps the gateway has a managed sign-in for, in the order the Connector page lists a
     * category. Ids are stable; toolkits are Composio's slugs.
     */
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
            app("google-photos", "Google Photos", "googlephotos", "creative"),
            app("github", "GitHub", "github", "work"),
            new App("google-ads", "Google Ads", "googleads", "work", true));

    private static App app(String id, String name, String toolkit, String category) {
        return new App(id, name, toolkit, category, false);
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

    /** A toolkit's tools as the gateway listed them. */
    private static final class Cached {
        final JSONArray tools;
        final long at;

        Cached(JSONArray tools, long at) {
            this.tools = tools; this.at = at;
        }
    }

    /** The apps the last list showed connected, each with its connection, for which account and when. */
    private static final class Checked {
        final String account;
        final long at;
        final Map<String, String> connections, labels;

        Checked(String account, long at, Map<String, String> connections, Map<String, String> labels) {
            this.account = account; this.at = at; this.connections = connections; this.labels = labels;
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
     * {@code execute id tool arguments [confirmed] [target]}. Failures are {@link Failure} with a code.
     */
    JSONObject control(JSONObject input) throws Exception {
        String action = input.optString("action", "list");
        switch (action) {
            case "list": return list().result;
            case "connect": return connect(find(input));
            case "disconnect": return disconnect(find(input));
            case "detail": return detail(find(input));
            case "permit": return permit(find(input), input.optString("risk"), input.optString("policy"));
            case "tools": return tools(find(input), input.optString("query"), input.optInt("limit", 20));
            case "execute": {
                JSONObject arguments = input.optJSONObject("arguments");
                return execute(find(input), text(input, "tool", 160), arguments == null ? new JSONObject() : arguments,
                        input.optBoolean("confirmed"), input.optString("target"));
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
        /** App id to its connection, for the connected apps. */
        final Map<String, String> connections;

        Listing(JSONObject result, Failure failure, boolean known, Map<String, String> connections) {
            this.result = result; this.failure = failure; this.known = known; this.connections = connections;
        }
    }

    /** Only an explicit items array can establish that the gateway has no connections. */
    private JSONObject readProjection(boolean refresh) throws Exception {
        String path = refresh ? "/v1/projection?refresh=manual" : "/v1/projection";
        GatewayResponse response = requestWithMetadata("GET", path, null, READ_TIMEOUT_MS, false);
        JSONObject projection = response.body().optJSONObject("projection");
        if (projection == null || projection.optJSONArray("items") == null) {
            Failure failure = new Failure("GATEWAY_INVALID_RESPONSE", "The connector service answered without a connection list");
            failure.status = response.status();
            failure.ray = response.ray();
            throw failure;
        }
        return projection;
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
            projection = readProjection(true);
        } catch (Failure failure) {
            if (failure.code.equals("SIGN_IN_REQUIRED") || failure.code.equals("ACCOUNT_SETUP_REQUIRED")) signInCode = failure.code;
            else {
                failed = failure;
                // The refresh asks Composio; the stored connections may still be readable without it.
                if (!failure.code.equals("OFFLINE")) try {
                    projection = readProjection(false);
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
        Map<String, String> connections = new java.util.HashMap<>(), labels = new java.util.HashMap<>();
        synchronized (stateLock) {
        // Signed out, nothing stored is shown: it may be another account's.
        JSONObject state = readState(projection == null ? null : account);
        JSONObject pending = state.getJSONObject("pending");
        boolean changed = false;
        long now = clock.now();
        for (App app : CATALOG) {
            JSONObject entry = new JSONObject().put("id", app.id).put("name", app.name).put("category", app.category).put("readOnly", app.readOnly);
            JSONObject started = pending.optJSONObject(app.id);
            if (started != null && (connected.containsKey(app.toolkit) || now - started.optLong("at") > PENDING_MS)) {
                pending.remove(app.id);
                started = null;
                changed = true;
            }
            if (connected.containsKey(app.toolkit)) {
                entry.put("state", "connected");
                connections.put(app.id, connected.get(app.toolkit).optString("connectionRef"));
                String label = connected.get(app.toolkit).optString("accountLabel");
                if (!label.isEmpty()) {
                    entry.put("accountLabel", label);
                    labels.put(app.id, label);
                }
            } else if (started != null) {
                entry.put("state", "authorizing");
            } else if (attention.containsKey(app.toolkit)) {
                // An expired or revoked connection: the user signs in again.
                entry.put("state", "authorizing").put("needsAttention", true);
            } else {
                entry.put("state", "available");
            }
            apps.put(entry);
        }
        if (changed) writeState(state);
        }
        checked = projection == null || account == null || failed != null ? null : new Checked(account, clock.now(), connections, labels);
        JSONObject result = new JSONObject().put("signedIn", signInCode == null).put("apps", apps);
        if (signInCode != null) result.put("code", signInCode);
        if (failed != null) {
            result.put("code", failed.code).put("gateway", failed.gateway());
            if (projection != null) result.put("stale", true);
            else result.put("statesKnown", false);
        }
        return new Listing(result, failed, projection != null || failed == null, connections);
    }

    /**
     * Starts (or resumes) connecting: the answer carries {@code authorizeUrl} to open in the
     * browser, and the app shows as {@code authorizing} until the gateway reports it connected.
     */
    private JSONObject connect(App app) throws Exception {
        String account = requireAccount();
        long now = clock.now();
        JSONObject started;
        synchronized (stateLock) {
            started = readState(account).getJSONObject("pending").optJSONObject(app.id);
        }
        if (started == null || now - started.optLong("at") > PENDING_MS) {
            JSONObject link = data(request("POST", "/v1/connections/link",
                    new JSONObject().put("toolkit", app.toolkit).put("returnTo", CALLBACK_URL), READ_TIMEOUT_MS));
            String url = link.optString("redirectUrl");
            if (!url.startsWith("https://")) throw new Failure("GATEWAY_INVALID_RESPONSE", "The connector service answered without an authorization page");
            started = new JSONObject().put("url", url).put("at", now);
            synchronized (stateLock) {
                JSONObject state = readState(account);
                state.getJSONObject("pending").put(app.id, started);
                writeState(state);
            }
        }
        return new JSONObject().put("id", app.id).put("state", "authorizing").put("authorizeUrl", started.getString("url"));
    }

    /** Removes the account's connections to the app and forgets a started sign-in. */
    private JSONObject disconnect(App app) throws Exception {
        String account = requireAccount();
        checked = null;
        synchronized (stateLock) {
            JSONObject state = readState(account);
            state.getJSONObject("pending").remove(app.id);
            writeState(state);
        }
        // A stale revision means another device changed the projection; read it again once.
        for (int attempt = 0; ; attempt++) {
            JSONObject projection = readProjection(true);
            JSONArray items = projection.getJSONArray("items");
            String ref = null;
            for (int index = 0; index < items.length(); index++) {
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
        checked = null;
        return new JSONObject().put("id", app.id).put("state", "available");
    }

    /** The kinds of tool the gateway tells apart, mildest first; permissions are chosen per kind. */
    static final List<String> RISKS = List.of("read", "write", "high_risk");

    /**
     * What the user may choose for an app's tools of one kind: {@code allow} (run without asking),
     * {@code ask} (the user confirms each run) or {@code block}. Tools that send, publish or delete
     * can never run unasked, and a read-only app's changes stay blocked.
     */
    static List<String> choices(App app, String risk) {
        if (app.readOnly && !risk.equals("read")) return List.of("block");
        return risk.equals("high_risk") ? List.of("ask", "block") : List.of("allow", "ask", "block");
    }

    /** Reads run; changes ask. */
    private static String standard(App app, String risk) {
        return app.readOnly && !risk.equals("read") ? "block" : risk.equals("read") ? "allow" : "ask";
    }

    /** The account's permission for the app's tools of this kind; anything unreadable is the standard one. */
    private String policy(App app, String risk, String account) throws Exception {
        JSONObject chosen;
        synchronized (stateLock) {
            chosen = readState(account).getJSONObject("permissions").optJSONObject(app.id);
        }
        String policy = chosen == null ? "" : chosen.optString(risk);
        return choices(app, risk).contains(policy) ? policy : standard(app, risk);
    }

    private JSONObject permissions(App app, String account) throws Exception {
        JSONObject permissions = new JSONObject();
        for (String risk : RISKS) permissions.put(risk, policy(app, risk, account));
        return permissions;
    }

    /**
     * One app as its sheet on the Connector page shows it: the permissions and what may be chosen
     * for each kind of tool, and, once connected, every tool the gateway offers with its kind.
     * A tool list that cannot be read leaves {@code toolsCode} instead of failing the answer.
     */
    private JSONObject detail(App app) throws Exception {
        String account = requireAccount();
        JSONObject options = new JSONObject();
        for (String risk : RISKS) options.put(risk, new JSONArray(choices(app, risk)));
        JSONObject detail = new JSONObject().put("id", app.id).put("readOnly", app.readOnly)
                .put("permissions", permissions(app, account)).put("options", options);
        try {
            requireConnected(app);
        } catch (Failure failure) {
            if (!failure.code.equals("NOT_CONNECTED")) detail.put("toolsCode", failure.code);
            return detail.put("connected", false);
        }
        detail.put("connected", true);
        try {
            JSONArray all = catalog(app), tools = new JSONArray();
            JSONObject counts = new JSONObject();
            for (String risk : RISKS) counts.put(risk, 0);
            for (int index = 0; index < all.length(); index++) {
                JSONObject tool = all.getJSONObject(index);
                String risk = risk(tool);
                counts.put(risk, counts.getInt(risk) + 1);
                tools.put(new JSONObject().put("tool", tool.optString("slug")).put("name", tool.optString("name")).put("risk", risk));
            }
            detail.put("tools", tools).put("counts", counts);
        } catch (Failure failure) {
            detail.put("toolsCode", failure.code);
        }
        return detail;
    }

    /** Sets the permission for the app's tools of one kind. */
    private JSONObject permit(App app, String risk, String policy) throws Exception {
        String account = requireAccount();
        if (!RISKS.contains(risk)) throw new Failure("INVALID_ARGUMENT", "risk is read, write or high_risk");
        if (!choices(app, risk).contains(policy))
            throw new Failure("INVALID_ARGUMENT", "This permission cannot be chosen for " + app.name + "'s " + risk + " tools; choose one of " + choices(app, risk));
        synchronized (stateLock) {
            JSONObject state = readState(account);
            JSONObject permissions = state.getJSONObject("permissions");
            JSONObject chosen = permissions.optJSONObject(app.id);
            if (chosen == null) permissions.put(app.id, chosen = new JSONObject());
            chosen.put(risk, policy);
            writeState(state);
        }
        return new JSONObject().put("id", app.id).put("permissions", permissions(app, account));
    }

    /**
     * The connected app's tools that match {@code query}: slug, name, description, risk and input
     * schema. The gateway lists a toolkit whole, so the words of the query are matched here, the
     * tools matching most of them first.
     */
    private JSONObject tools(App app, String query, int limit) throws Exception {
        requireConnected(app);
        JSONObject permissions = permissions(app, requireAccount());
        JSONArray all = catalog(app);
        String[] words = query.toLowerCase(Locale.ROOT).trim().split("[^\\p{L}\\p{N}]+");
        List<JSONObject> matches = new ArrayList<>();
        List<Integer> scores = new ArrayList<>();
        for (int index = 0; index < all.length(); index++) {
            JSONObject tool = all.getJSONObject(index);
            String risk = risk(tool);
            // A tool the user blocked is not offered.
            if (permissions.getString(risk).equals("block")) continue;
            String text = (tool.optString("slug").replace('_', ' ') + " " + tool.optString("name") + " " + tool.optString("description")).toLowerCase(Locale.ROOT);
            int score = 0;
            for (String word : words) if (!word.isEmpty() && text.contains(word)) score++;
            if (score == 0 && !query.isBlank()) continue;
            // Stable insertion keeps the gateway's order among tools that match equally.
            int at = matches.size();
            while (at > 0 && scores.get(at - 1) < score) at--;
            matches.add(at, tool);
            scores.add(at, score);
        }
        JSONArray result = new JSONArray();
        for (JSONObject tool : matches.subList(0, Math.min(matches.size(), Math.max(1, Math.min(limit, 50)))))
            result.put(new JSONObject().put("tool", tool.optString("slug")).put("name", tool.optString("name"))
                    .put("description", tool.optString("description")).put("risk", risk(tool))
                    .put("permission", permissions.getString(risk(tool)))
                    .put("input", tool.opt("inputParameters") == null ? new JSONObject() : tool.opt("inputParameters")));
        return new JSONObject().put("id", app.id).put("tools", result).put("total", matches.size());
    }

    /**
     * Runs one tool of a connected app. A tool that changes something ({@code write} or
     * {@code high_risk}) runs only when {@code confirmed}: the caller showed the user the action
     * and they agreed. Unconfirmed, the answer is {@code CONFIRMATION_REQUIRED}. The gateway asks
     * the same of {@code high_risk} tools; the device asks it of every change.
     *
     * {@code target} is the {@link Target#pin} the user's confirmation was given for; a run for
     * another Taku account or another connection of the app is refused ({@code CONNECTION_CHANGED}).
     */
    private JSONObject execute(App app, String slug, JSONObject arguments, boolean confirmed, String target) throws Exception {
        if (!slug.matches("[A-Za-z0-9_]{2,160}")) throw new Failure("INVALID_ARGUMENT", "Invalid tool");
        String connection = requireConnected(app);
        JSONObject tool = tool(app, slug);
        String risk = risk(tool);
        String account = requireAccount();
        if (!target.isEmpty() && !target.equals(pin(account, connection)))
            throw new Failure("CONNECTION_CHANGED", "The Taku account or the " + app.name + " connection changed after the user was asked. Nothing was run; ask again");
        String policy = policy(app, risk, account);
        if (policy.equals("block")) throw blocked(app, risk);
        if (policy.equals("ask") && !confirmed) throw new Failure("CONFIRMATION_REQUIRED", "The user must confirm this " + app.name + " action first");
        JSONObject body = new JSONObject().put("toolkit", app.toolkit).put("toolSlug", tool.getString("slug"))
                .put("connectionRef", connection).put("arguments", arguments);
        // The gateway asks for the user's word on high-risk tools; it is given only when the user gave it.
        if (confirmed && !risk.equals("read")) body.put("confirm", true);
        JSONObject response;
        try {
            response = request("POST", "/v1/tools/execute", body, EXECUTE_TIMEOUT_MS, !risk.equals("read"));
        } catch (Failure failure) {
            // The gateway knows better than the last list: read the connections again next time.
            if (failure.code.equals("NOT_CONNECTED") || failure.code.equals("SIGN_IN_REQUIRED")) checked = null;
            throw failure;
        }
        // data is the tool's own answer: {successful, data, error} from Composio.
        Object answer = response.opt("data");
        JSONObject payload = answer instanceof JSONObject ? (JSONObject) answer : new JSONObject();
        boolean failed = payload.has("error") && !payload.isNull("error") && !String.valueOf(payload.opt("error")).isEmpty();
        JSONObject result = new JSONObject().put("id", app.id).put("tool", tool.getString("slug")).put("risk", risk)
                .put("successful", payload.optBoolean("successful", !failed));
        Object data = payload.has("data") ? payload.opt("data") : answer;
        String rendered = data == null || JSONObject.NULL.equals(data) ? "" : data.toString();
        if (rendered.length() > MAX_RESULT_CHARS) result.put("data", rendered.substring(0, MAX_RESULT_CHARS)).put("truncated", true);
        else if (!rendered.isEmpty()) result.put("data", data);
        if (failed) result.put("error", String.valueOf(payload.opt("error")));
        return result;
    }

    /**
     * {@code read}, {@code write} or {@code high_risk} for a tool about to run, without running it.
     * Fails as {@link #execute} would for an app that is not connected, a foreign tool, or a change
     * to a read-only app, so no confirmation card is shown for something that cannot run.
     */
    String riskOf(String appId, String slug) throws Exception {
        App app = find(appId);
        if (app == null) throw new Failure("UNKNOWN_CONNECTOR", "This app is not in the connector list");
        if (!slug.matches("[A-Za-z0-9_]{2,160}")) throw new Failure("INVALID_ARGUMENT", "Invalid tool");
        requireConnected(app);
        String risk = risk(tool(app, slug));
        if (policy(app, risk, requireAccount()).equals("block")) throw blocked(app, risk);
        return risk;
    }

    /** What a confirmation card is shown for. */
    static final class Target {
        /** The outside account the app is signed in to, as the gateway names it; empty when it gave none. */
        final String label;
        /** Stands for the Taku account and the app's connection, without naming either. */
        final String pin;

        Target(String label, String pin) {
            this.label = label; this.pin = pin;
        }
    }

    /** The account and connection a tool of this app would run with now. */
    Target target(String appId) throws Exception {
        App app = find(appId);
        if (app == null) throw new Failure("UNKNOWN_CONNECTOR", "This app is not in the connector list");
        String account = requireAccount(), connection = requireConnected(app);
        Checked recent = checked;
        String label = recent == null || !recent.account.equals(account) ? "" : recent.labels.getOrDefault(app.id, "");
        return new Target(label, pin(account, connection));
    }

    private static String pin(String account, String connection) {
        return sha256(account + "\n" + connection);
    }

    // Reddit search must stay blocked for every conversation that used a connector.
    // Archive keeps the history resumable, so only a confirmed deletion retires the marker.
    /** Guarded by {@code stateLock}; null until first read from {@code threads.json}. */
    private java.util.LinkedHashSet<String> used;

    /**
     * Remembers that this conversation ran a connected app's tool, so it may hold the user's mail,
     * files or calendar from then on. Kept across restarts, as the conversation is.
     */
    void recordUse(String thread) {
        if (thread.isEmpty()) return;
        synchronized (stateLock) {
            java.util.LinkedHashSet<String> threads = usedLocked();
            if (!threads.add(thread)) return;
            try {
                write("threads.json", new JSONArray(threads).toString());
            } catch (IOException unwritable) {
                // Still remembered until the broker restarts.
            }
        }
    }

    void forgetDeletedThread(String thread) {
        synchronized (stateLock) {
            java.util.LinkedHashSet<String> threads = usedLocked();
            if (!threads.remove(thread)) return;
            try {
                write("threads.json", new JSONArray(threads).toString());
            } catch (IOException unwritable) {
                // Keep the restriction if the updated record could not be committed.
                threads.add(thread);
            }
        }
    }

    /** Whether {@link #recordUse} was called for this conversation. */
    boolean usedIn(String thread) {
        synchronized (stateLock) {
            return usedLocked().contains(thread);
        }
    }

    private java.util.LinkedHashSet<String> usedLocked() {
        if (used == null) {
            used = new java.util.LinkedHashSet<>();
            try {
                File file = new File(directory, "threads.json");
                if (file.isFile()) {
                    JSONArray saved = new JSONArray(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                    for (int index = 0; index < saved.length(); index++) if (!saved.optString(index).isEmpty()) used.add(saved.optString(index));
                }
            } catch (Exception unreadable) {
                // A damaged file starts the record again.
            }
        }
        return used;
    }

    /** Whether the user is asked before the app's tools of this kind run. */
    boolean asks(String appId, String risk) throws Exception {
        App app = find(appId);
        return app == null || !policy(app, risk, requireAccount()).equals("allow");
    }

    private static Failure blocked(App app, String risk) {
        return new Failure("ACTION_BLOCKED", app.readOnly && !risk.equals("read") ? app.name + " is read-only in Taku"
                : "The user has blocked this kind of " + app.name + " tool in its Connector permissions");
    }

    /** The app's tools as the gateway lists them for its toolkit; kept for ten minutes, as the gateway keeps them. */
    private JSONArray catalog(App app) throws Exception {
        Cached cached = toolCache.get(app.toolkit);
        if (cached != null && clock.now() - cached.at < TOOL_CACHE_MS) return cached.tools;
        JSONArray listed = data(request("GET", "/v1/tools?toolkit=" + encode(app.toolkit), null, READ_TIMEOUT_MS)).optJSONArray("tools");
        JSONArray tools = new JSONArray();
        for (int index = 0; listed != null && index < listed.length(); index++) {
            JSONObject tool = listed.optJSONObject(index);
            // The list is the toolkit's own; an entry that names another toolkit is dropped.
            if (tool == null || tool.optString("slug").isEmpty() || !app.toolkit.equals(tool.optString("toolkit", app.toolkit).toLowerCase(Locale.ROOT))) continue;
            tools.put(tool);
        }
        toolCache.put(app.toolkit, new Cached(tools, clock.now()));
        return tools;
    }

    /** A tool belongs to an app when the gateway lists it for the app's toolkit; nothing else can be run as that app's. */
    private JSONObject tool(App app, String slug) throws Exception {
        JSONArray tools = catalog(app);
        for (int index = 0; index < tools.length(); index++)
            if (tools.getJSONObject(index).optString("slug").equalsIgnoreCase(slug)) return tools.getJSONObject(index);
        throw new Failure("TOOL_NOT_FOUND", app.name + " has no tool named " + slug.toUpperCase(Locale.ROOT) + ". Find its tools with a search first");
    }

    /**
     * A tool call needs its app connected, and the gateway needs to be told which connection. The
     * last list answers for a minute, so a turn of several calls reads the gateway's connections
     * once rather than before every call; the gateway still refuses a call on a connection that
     * went away in between.
     */
    private String requireConnected(App app) throws Exception {
        Checked recent = checked;
        if (recent != null && clock.now() - recent.at < CONNECTED_CHECK_MS && recent.connections.containsKey(app.id)
                && recent.account.equals(account())) return recent.connections.get(app.id);
        Listing listing = list();
        // Not knowing is not the same as not connected.
        if (!listing.known) throw listing.failure;
        String connection = listing.connections.get(app.id);
        if (connection == null || connection.isEmpty())
            throw new Failure("NOT_CONNECTED", app.name + " is not connected. The user connects it on the Connector page");
        return connection;
    }

    /**
     * The gateway's own classification: {@code read}, {@code write} or {@code high_risk} (sends,
     * publishes or deletes). Anything else counts as a write, so it is confirmed rather than run silently.
     */
    static String risk(JSONObject tool) {
        String risk = tool.optString("risk");
        return risk.equals("read") || risk.equals("high_risk") ? risk : "write";
    }

    /** The {@code data} of an enveloped answer. */
    private static JSONObject data(JSONObject envelope) throws Failure {
        JSONObject data = envelope.optJSONObject("data");
        if (data == null) throw new Failure("GATEWAY_INVALID_RESPONSE", "The connector service answered in a form this device does not understand");
        return data;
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
        return "token:" + sha256(token);
    }

    private static String sha256(String text) {
        try {
            StringBuilder hex = new StringBuilder();
            for (byte value : java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)))
                hex.append(Character.forDigit((value >>> 4) & 15, 16)).append(Character.forDigit(value & 15, 16));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private record GatewayResponse(JSONObject body, int status, String ray) {}

    private JSONObject request(String method, String path, JSONObject body, int readTimeout) throws IOException {
        return request(method, path, body, readTimeout, false);
    }

    /**
     * {@code changes}: the request runs a tool that changes something. Once such a request has been
     * sent, a missing or failed answer does not mean nothing happened, and the failure says so
     * ({@code OUTCOME_UNKNOWN}) instead of inviting a second run.
     */
    private JSONObject request(String method, String path, JSONObject body, int readTimeout, boolean changes) throws IOException {
        return requestWithMetadata(method, path, body, readTimeout, changes).body();
    }

    private GatewayResponse requestWithMetadata(String method, String path, JSONObject body, int readTimeout, boolean changes) throws IOException {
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
            if (status >= 200 && status < 300) return new GatewayResponse(json, status, bounded(ray == null ? "" : ray));
            // A 401 of the gateway's own is the account's token; one with a kind is the outside app's sign-in.
            if (status == 401 && json.optString("kind").isEmpty() && attempt == 0) {
                token = tokens.getAccessToken(true);
                continue;
            }
            // The gateway's own failures (internal_error) happen before the tool is run; anything else may have run it.
            if (changes && status >= 500 && status != 501 && !json.optString("kind").equals("internal_error")) throw unknownOutcome();
            Failure failure = failure(status, json);
            failure.status = status;
            JSONObject detail = json.optJSONObject("error");
            String named = json.optString("code", json.opt("error") instanceof String ? json.optString("error") : "");
            if (named.isEmpty() && detail != null) named = detail.optString("hint").matches("[a-z0-9_]{1,80}") ? detail.optString("hint") : "";
            failure.gatewayCode = bounded(named.isEmpty() ? json.optString("kind") : named);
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
        String hint = error != null ? error.optString("hint") : "";
        String kind = json.optString("kind"), code = json.optString("code", json.opt("error") instanceof String ? json.optString("error") : "");
        // The outside app refused its own credentials: the connection has to be made again.
        if (kind.equals("auth_expired")) return new Failure("NOT_CONNECTED", "The app's sign-in has expired or was withdrawn. The user reconnects it on the Connector page");
        if (kind.equals("confirmation_required")) return new Failure("CONFIRMATION_REQUIRED", "This action needs the user's confirmation first");
        if (status == 401) return new Failure("SIGN_IN_REQUIRED", "Sign in to your Taku account to use connectors");
        if (status == 428) return new Failure("ACCOUNT_SETUP_REQUIRED", "Finish setting up your Taku account in the browser first");
        if (status == 429 || kind.equals("rate_limited")) return new Failure("RATE_LIMITED", "Too many connector requests. Try again later");
        if (status == 409 && code.equals("stale_revision")) return new Failure("STALE", "The connection list changed");
        if (hint.equals("unsupported_toolkit")) return new Failure("UNKNOWN_CONNECTOR", "The connector service does not offer this app");
        if (status == 404 || kind.equals("not_found")) return new Failure(code.equals("connection_not_found") || hint.startsWith("connected_account_not_found") ? "NOT_CONNECTED" : "TOOL_NOT_FOUND",
                message.isEmpty() ? "Not found" : message);
        if (status == 403 || kind.equals("blocked_action") && status != 410) return new Failure("ACTION_BLOCKED", message.isEmpty() ? "This action is not allowed" : message);
        if (status == 402) return new Failure("CREDITS_EXHAUSTED", "This app is unavailable right now");
        if (status == 501 || status == 410) return new Failure("GATEWAY_UNAVAILABLE", "Connectors are not available on this service");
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
        if (state.optJSONObject("permissions") == null) state.put("permissions", new JSONObject());
        return state;
    }

    private void writeState(JSONObject state) throws IOException {
        write("state.json", state.toString());
    }

    /** Replaces an owner-only file of the connectors directory in one step. */
    private void write(String name, String text) throws IOException {
        Path root = directory.toPath();
        Files.createDirectories(root);
        try {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX test file systems.
        }
        Path temp = Files.createTempFile(root, ".write-", ".tmp");
        try {
            try {
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX test file systems.
            }
            Files.write(temp, text.getBytes(StandardCharsets.UTF_8));
            Files.move(temp, root.resolve(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
