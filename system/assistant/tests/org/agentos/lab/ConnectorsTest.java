package org.agentos.lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Connectors against a fake Taku Workers gateway: states, sign-in, connect, disconnect, tools and the write gate. */
public final class ConnectorsTest {
    private static int checks;

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    /** The fake gateway: one account's projection, the requests it received, and canned tools. */
    private static final class Gateway {
        final HttpServer server;
        final List<String> requests = new ArrayList<>();
        final List<JSONObject> bodies = new ArrayList<>();
        final JSONArray items = new JSONArray();
        volatile JSONObject refreshOverride, storedOverride;
        int revision = 1, status = 200, staleOnce;
        String expectedToken = "token-1";
        boolean dropExecute, hugeExecute, failRefresh, flatLink, expiredUpstream;

        synchronized int count(String part) {
            int count = 0;
            for (String request : requests) if (request.contains(part)) count++;
            return count;
        }

        Gateway() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(HttpExchange exchange) throws java.io.IOException {
            String path = exchange.getRequestURI().toString();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                synchronized (this) {
                    requests.add(exchange.getRequestMethod() + " " + path);
                    bodies.add(body.isEmpty() ? new JSONObject() : new JSONObject(body));
                }
                JSONObject answer;
                int code = 200;
                if (!("Bearer " + expectedToken).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    code = 401; answer = new JSONObject().put("error", "Unauthorized");
                } else if (dropExecute && path.endsWith("/tools/execute")) {
                    // The request arrived and the connection dies without an answer.
                    exchange.close();
                    return;
                } else if (failRefresh && path.contains("refresh=manual")) {
                    code = 500; answer = new JSONObject().put("error", "failed");
                } else if (status != 200) {
                    code = status; answer = new JSONObject().put("error", status == 428 ? "REGISTRATION_REQUIRED" : "failed");
                } else if (path.startsWith("/integrations/composio/v1/projection/mutations")) {
                    JSONObject request = new JSONObject(body);
                    if (staleOnce > 0) {
                        staleOnce--; revision++; code = 409;
                        answer = new JSONObject().put("code", "stale_revision").put("currentRevision", revision);
                    } else if (request.getInt("expectedRevision") != revision) {
                        code = 409; answer = new JSONObject().put("code", "stale_revision");
                    } else {
                        String ref = request.getJSONObject("mutation").getString("connectionRef");
                        for (int index = 0; index < items.length(); index++) {
                            JSONObject item = items.getJSONObject(index);
                            if (item.getString("connectionRef").equals(ref)) item.put("status", "needs_attention").put("authorityStatus", "INACTIVE");
                        }
                        revision++;
                        answer = new JSONObject().put("outcome", "applied");
                    }
                } else if (path.startsWith("/integrations/composio/v1/projection")) {
                    JSONObject override = path.contains("refresh=manual") ? refreshOverride : storedOverride;
                    answer = override != null ? override : new JSONObject().put("projection",
                            new JSONObject().put("revision", revision).put("items", items));
                } else if (path.equals("/integrations/composio/v1/connections/link")) {
                    String toolkit = new JSONObject(body).getString("toolkit");
                    if (!new JSONObject(body).optString("returnTo", "taku-account://composio/callback").equals("taku-account://composio/callback")) {
                        code = 400; answer = error("arg_error", "Unsupported callback deep link target", "invalid_return_to");
                    } else if (toolkit.equals("yelp")) {
                        code = 400; answer = error("arg_error", "Toolkit yelp is not enabled", "unsupported_toolkit");
                    } else answer = flatLink ? new JSONObject().put("redirectUrl", "https://connect.example/flat")
                            : ok(new JSONObject().put("toolkit", toolkit).put("redirectUrl", "https://connect.example/" + toolkit + "/" + requests.size()).put("connectionRef", "cr_new"));
                } else if (path.equals("/integrations/composio/v1/tools/execute")) {
                    JSONObject request = new JSONObject(body);
                    JSONObject tool = tool(request.getString("toolSlug"));
                    JSONObject connection = null;
                    for (int index = 0; index < items.length(); index++)
                        if (items.getJSONObject(index).getString("connectionRef").equals(request.optString("connectionRef"))
                                && items.getJSONObject(index).getString("status").equals("connected")) connection = items.getJSONObject(index);
                    if (tool == null) { code = 404; answer = error("not_found", "Composio tool not found", null); }
                    else if (!tool.getString("toolkit").equals(request.optString("toolkit"))) { code = 400; answer = error("arg_error", "wrong toolkit", "tool_toolkit_mismatch"); }
                    else if (tool.getString("risk").equals("high_risk") && !request.optBoolean("confirm")) { code = 428; answer = error("confirmation_required", "needs confirmation", null); }
                    else if (connection == null) { code = 404; answer = error("not_found", "Connected account not found or inactive for current user", "connected_account_not_found_or_inactive"); }
                    else if (expiredUpstream) { code = 403; answer = error("auth_expired", "Composio upstream returned 403", null); }
                    else {
                        answer = ok(new JSONObject().put("successful", true).put("data", new JSONObject().put("echo", request.optJSONObject("arguments"))).put("error", JSONObject.NULL));
                        if (hugeExecute) answer.put("padding", "p".repeat(5 * 1024 * 1024));
                    }
                } else if (path.startsWith("/integrations/composio/v1/tools?toolkit=")) {
                    String toolkit = path.substring(path.indexOf('=') + 1);
                    JSONArray tools = new JSONArray();
                    for (String slug : SLUGS) if (tool(slug).getString("toolkit").equals(toolkit)) tools.put(tool(slug));
                    // A list the gateway got wrong: a tool of another toolkit among Gmail's.
                    if (toolkit.equals("gmail")) tools.put(tool("SLACK_SEND_MESSAGE"));
                    answer = ok(new JSONObject().put("toolkit", toolkit).put("tools", tools));
                } else if (path.startsWith("/integrations/composio/v3/")) {
                    code = 410; answer = error("blocked_action", "Composio v3 proxy is retired", null);
                } else {
                    code = 404; answer = new JSONObject();
                }
                byte[] bytes = answer.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("cf-ray", "ray-test");
                exchange.sendResponseHeaders(code, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (Exception failure) {
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        }

        static final String[] SLUGS = {"GMAIL_FETCH_EMAILS", "GMAIL_CREATE_LABEL", "GMAIL_SEND_EMAIL", "GMAIL_MYSTERY", "SLACK_SEND_MESSAGE",
                "GOOGLEADS_CREATE_CAMPAIGN", "GOOGLEADS_LIST_CAMPAIGNS", "NOTION_SEARCH"};

        private static JSONObject tool(String slug) throws Exception {
            switch (slug) {
                case "GMAIL_FETCH_EMAILS": return make(slug, "gmail", "read");
                case "GMAIL_CREATE_LABEL": return make(slug, "gmail", "write");
                case "GMAIL_SEND_EMAIL": return make(slug, "gmail", "high_risk");
                case "GMAIL_MYSTERY": return make(slug, "gmail", "unheard_of");
                case "SLACK_SEND_MESSAGE": return make(slug, "slack", "high_risk");
                case "GOOGLEADS_CREATE_CAMPAIGN": return make(slug, "googleads", "write");
                case "GOOGLEADS_LIST_CAMPAIGNS": return make(slug, "googleads", "read");
                case "NOTION_SEARCH": return make(slug, "notion", "read");
                default: return null;
            }
        }

        private static JSONObject make(String slug, String toolkit, String risk) throws Exception {
            return new JSONObject().put("slug", slug).put("name", slug.replace('_', ' ')).put("description", "does " + slug)
                    .put("toolkit", toolkit).put("risk", risk).put("requiresConfirmation", risk.equals("high_risk"))
                    .put("tags", new JSONArray()).put("inputParameters", new JSONObject().put("type", "object"));
        }

        private static JSONObject ok(JSONObject data) throws Exception {
            return new JSONObject().put("ok", true).put("kind", "ok").put("data", data);
        }

        private static JSONObject error(String kind, String message, String hint) throws Exception {
            JSONObject error = new JSONObject().put("message", message);
            if (hint != null) error.put("hint", hint);
            return new JSONObject().put("ok", false).put("kind", kind).put("error", error);
        }

        void connected(String toolkit, String ref, String label) throws Exception {
            items.put(new JSONObject().put("connectionRef", ref).put("toolkitSlug", toolkit).put("status", "connected")
                    .put("authorityStatus", "ACTIVE").put("accountLabel", label));
            revision++;
        }
    }

    /** A token shaped like the account's: a JWT whose payload names the user. */
    private static String jwt(String subject, int issue) throws Exception {
        java.util.Base64.Encoder encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + encoder.encodeToString(new JSONObject().put("sub", subject).put("iat", issue).toString().getBytes(StandardCharsets.UTF_8)) + ".sig" + issue;
    }

    private static JSONObject app(JSONObject list, String id) throws Exception {
        JSONArray apps = list.getJSONArray("apps");
        for (int index = 0; index < apps.length(); index++) if (apps.getJSONObject(index).getString("id").equals(id)) return apps.getJSONObject(index);
        throw new AssertionError("missing app " + id);
    }

    private static String code(ThrowingCall call) throws Exception {
        try {
            call.run();
        } catch (Connectors.Failure failure) {
            return failure.code;
        }
        return "";
    }

    private interface ThrowingCall {
        void run() throws Exception;
    }

    private static JSONObject call(Connectors connectors, String action, String id) throws Exception {
        JSONObject input = new JSONObject().put("action", action);
        if (id != null) input.put("id", id);
        return connectors.control(input);
    }

    public static void main(String[] args) throws Exception {
        Gateway gateway = new Gateway();
        File directory = Files.createTempDirectory("connectors-test").toFile();
        long[] now = {1_000_000L};
        String[] token = {"token-1"};
        int[] refreshes = {0};
        TakuProxyRelay.TokenSupplier tokens = force -> {
            if (force) refreshes[0]++;
            return token[0] == null ? TakuProxyRelay.TokenResult.error("ERR_AUTH_STATE_INVALID") : TakuProxyRelay.TokenResult.ok(token[0]);
        };
        Connectors connectors = new Connectors(gateway.base(), tokens, directory, () -> now[0]);
        try {
            // The catalog: the 19 apps the gateway has a managed sign-in for, unique ids and toolkits.
            check(Connectors.CATALOG.size() == 19, "v1 lists 19 apps");
            java.util.Set<String> ids = new java.util.HashSet<>(), toolkits = new java.util.HashSet<>();
            for (Connectors.App entry : Connectors.CATALOG) { ids.add(entry.id); toolkits.add(entry.toolkit); }
            check(ids.size() == 19 && toolkits.size() == 19, "ids and toolkits are unique");
            check(Connectors.find("google-calendar").toolkit.equals("googlecalendar") && Connectors.find("google-ads").readOnly, "toolkit slugs; Google Ads is read-only");
            check(Connectors.find("yelp") == null && Connectors.find("google-maps") == null && Connectors.find("higgsfield") == null, "apps the gateway does not offer are not listed");

            // Signed out: the list still answers, nothing is connected, nothing reaches the gateway.
            token[0] = null;
            JSONObject list = call(connectors, "list", null);
            check(!list.getBoolean("signedIn") && list.getString("code").equals("SIGN_IN_REQUIRED"), "signed-out list");
            check(app(list, "gmail").getString("state").equals("available") && gateway.requests.isEmpty(), "signed out: available, no request");
            check(code(() -> call(connectors, "connect", "gmail")).equals("SIGN_IN_REQUIRED"), "connect needs sign-in");
            token[0] = "token-1";

            // Connect starts an authorization; the same page is reopened until it expires.
            JSONObject started = call(connectors, "connect", "gmail");
            check(started.getString("state").equals("authorizing") && started.getString("authorizeUrl").startsWith("https://connect.example/gmail/"), "connect returns the page from the envelope");
            JSONObject linkBody = gateway.bodies.get(gateway.bodies.size() - 1);
            check(linkBody.getString("toolkit").equals("gmail") && linkBody.getString("returnTo").equals("taku-account://composio/callback")
                    && linkBody.length() == 2, "link names the toolkit and where to return, never a user");
            check(app(call(connectors, "list", null), "gmail").getString("state").equals("authorizing"), "authorizing while unfinished");
            check(call(connectors, "connect", "gmail").getString("authorizeUrl").equals(started.getString("authorizeUrl")), "Authorize reopens the same page");
            check(new File(directory, "state.json").isFile(), "the started sign-in is stored");
            now[0] += Connectors.PENDING_MS + 1;
            check(app(call(connectors, "list", null), "gmail").getString("state").equals("available"), "an abandoned sign-in expires");
            String second = call(connectors, "connect", "gmail").getString("authorizeUrl");
            check(!second.equals(started.getString("authorizeUrl")), "a new page after expiry");
            // An answer that is not the gateway's envelope is named as such, not passed off as a server failure.
            gateway.flatLink = true;
            check(code(() -> call(connectors, "connect", "slack")).equals("GATEWAY_INVALID_RESPONSE"), "an unreadable link answer has its own code");
            gateway.flatLink = false;

            // The gateway reports the connection: connected, with the account label, and the pending entry is dropped.
            gateway.connected("gmail", "cr_gmail", "ada@example.com");
            list = call(connectors, "list", null);
            check(app(list, "gmail").getString("state").equals("connected") && app(list, "gmail").getString("accountLabel").equals("ada@example.com"), "connected with label");
            check(!app(list, "gmail").has("kind"), "every app signs in the same way");
            check(!new String(Files.readAllBytes(new File(directory, "state.json").toPath()), StandardCharsets.UTF_8).contains("connect.example"), "pending page forgotten once connected");

            // An expired connection asks the user to authorize again.
            gateway.items.put(new JSONObject().put("connectionRef", "cr_slack").put("toolkitSlug", "slack").put("status", "needs_attention").put("authorityStatus", "ACTIVE"));
            JSONObject slack = app(call(connectors, "list", null), "slack");
            check(slack.getString("state").equals("authorizing") && slack.getBoolean("needsAttention"), "expired connection needs authorizing");

            // Tools: the toolkit's own list, matched against the query here, each with the gateway's risk.
            JSONObject tools = connectors.control(new JSONObject().put("action", "tools").put("id", "gmail").put("query", "send email"));
            check(tools.getJSONArray("tools").length() == 2 && tools.getJSONArray("tools").getJSONObject(0).getString("tool").equals("GMAIL_SEND_EMAIL"), "the best match first; another toolkit's tool is dropped");
            check(tools.getJSONArray("tools").getJSONObject(0).getString("risk").equals("high_risk")
                    && tools.getJSONArray("tools").getJSONObject(1).getString("risk").equals("read")
                    && tools.getJSONArray("tools").getJSONObject(0).getJSONObject("input").getString("type").equals("object"), "risk and input schema from the gateway");
            check(connectors.control(new JSONObject().put("action", "tools").put("id", "gmail")).getJSONArray("tools").length() == 4, "no query lists them all");
            check(connectors.control(new JSONObject().put("action", "tools").put("id", "gmail").put("query", "zebra")).getJSONArray("tools").length() == 0, "no match, no tools");
            check(connectors.control(new JSONObject().put("action", "tools").put("id", "gmail").put("limit", 1)).getInt("total") == 4, "a limited answer says how many there are");
            check(gateway.count("/v1/tools?toolkit=gmail") == 1, "the toolkit's list is fetched once");
            check(code(() -> connectors.control(new JSONObject().put("action", "tools").put("id", "discord"))).equals("NOT_CONNECTED"), "tools need a connection");

            // Reads run; every change waits for the user's confirmation; an unknown risk counts as a change.
            JSONObject read = connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_FETCH_EMAILS")
                    .put("arguments", new JSONObject().put("max", 3)));
            check(read.getBoolean("successful") && read.getString("risk").equals("read") && read.getJSONObject("data").getJSONObject("echo").getInt("max") == 3, "read executes and returns the tool's data");
            JSONObject readBody = gateway.bodies.get(gateway.bodies.size() - 1);
            check(readBody.getString("toolSlug").equals("GMAIL_FETCH_EMAILS") && readBody.getString("toolkit").equals("gmail")
                    && readBody.getString("connectionRef").equals("cr_gmail") && !readBody.has("confirm"), "execute names the tool, the toolkit and the connection; a read sends no confirm");
            for (String slug : new String[] {"GMAIL_SEND_EMAIL", "GMAIL_CREATE_LABEL", "GMAIL_MYSTERY"}) {
                int before = gateway.requests.size();
                check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", slug))).equals("CONFIRMATION_REQUIRED"), slug + " needs confirmation");
                for (String request : gateway.requests.subList(before, gateway.requests.size())) check(!request.contains("/execute"), "unconfirmed change never reaches execute");
            }
            JSONObject sent = connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "gmail_send_email")
                    .put("arguments", new JSONObject().put("to", "a@b.c")).put("confirmed", true));
            check(sent.getBoolean("successful") && sent.getString("risk").equals("high_risk") && sent.getString("tool").equals("GMAIL_SEND_EMAIL"), "confirmed change executes");
            check(gateway.bodies.get(gateway.bodies.size() - 1).getBoolean("confirm"), "a confirmed change tells the gateway");
            check(connectors.riskOf("gmail", "gmail_create_label").equals("write") && connectors.riskOf("gmail", "GMAIL_MYSTERY").equals("write"), "write risk; unknown counts as write");
            check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "SLACK_SEND_MESSAGE").put("confirmed", true))).equals("TOOL_NOT_FOUND"), "a tool of another app is refused");
            check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "../x"))).equals("INVALID_ARGUMENT"), "tool slug is validated");
            // The outside app refusing its own credentials is a connection to make again, not a Taku sign-in.
            gateway.expiredUpstream = true;
            int refreshed = refreshes[0];
            check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_FETCH_EMAILS"))).equals("NOT_CONNECTED") && refreshes[0] == refreshed, "an expired app sign-in asks to reconnect and refreshes no Taku token");
            gateway.expiredUpstream = false;
            call(connectors, "list", null);

            // Google Ads stays read-only even when confirmed.
            gateway.connected("googleads", "cr_ads", "");
            check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "google-ads").put("tool", "GOOGLEADS_CREATE_CAMPAIGN").put("confirmed", true))).equals("ACTION_BLOCKED"), "Google Ads writes are blocked");
            check(connectors.control(new JSONObject().put("action", "execute").put("id", "google-ads").put("tool", "GOOGLEADS_LIST_CAMPAIGNS")).getBoolean("successful"), "Google Ads reads run");
            check(connectors.control(new JSONObject().put("action", "tools").put("id", "google-ads")).getJSONArray("tools").length() == 1, "and only its reads are listed");

            // Permissions: per app and kind of tool. Reads run and changes ask until the user chooses otherwise.
            JSONObject detail = call(connectors, "detail", "gmail");
            check(detail.getBoolean("connected") && detail.getJSONObject("permissions").toString().equals(new JSONObject().put("read", "allow").put("write", "ask").put("high_risk", "ask").toString()), "standard permissions");
            check(detail.getJSONObject("options").getJSONArray("high_risk").toString().equals("[\"ask\",\"block\"]") && detail.getJSONObject("options").getJSONArray("write").length() == 3, "sending and deleting can never be set to run unasked");
            check(detail.getJSONArray("tools").length() == 4 && detail.getJSONObject("counts").getInt("read") == 1 && detail.getJSONObject("counts").getInt("write") == 2
                    && detail.getJSONObject("counts").getInt("high_risk") == 1 && !detail.getJSONArray("tools").getJSONObject(0).has("input"), "every tool with its kind");
            JSONObject permit = new JSONObject().put("action", "permit").put("id", "gmail");
            check(connectors.control(new JSONObject(permit.toString()).put("risk", "write").put("policy", "allow")).getJSONObject("permissions").getString("write").equals("allow"), "write set to allow");
            check(!connectors.asks("gmail", "write") && connectors.asks("gmail", "high_risk") && !connectors.asks("gmail", "read"), "who is asked");
            check(connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_CREATE_LABEL")).getBoolean("successful")
                    && !gateway.bodies.get(gateway.bodies.size() - 1).has("confirm"), "an allowed write runs unasked and claims no confirmation");
            check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_SEND_EMAIL"))).equals("CONFIRMATION_REQUIRED"), "high-risk still asks");
            check(code(() -> connectors.control(new JSONObject(permit.toString()).put("risk", "high_risk").put("policy", "allow"))).equals("INVALID_ARGUMENT"), "high-risk cannot be allowed");
            check(code(() -> connectors.control(new JSONObject(permit.toString()).put("risk", "admin").put("policy", "ask"))).equals("INVALID_ARGUMENT"), "unknown kind");
            connectors.control(new JSONObject(permit.toString()).put("risk", "read").put("policy", "ask"));
            check(connectors.asks("gmail", "read") && code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_FETCH_EMAILS"))).equals("CONFIRMATION_REQUIRED"), "a read set to ask waits for the user");
            check(connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_FETCH_EMAILS").put("confirmed", true)).getBoolean("successful")
                    && !gateway.bodies.get(gateway.bodies.size() - 1).has("confirm"), "and runs once confirmed");
            connectors.control(new JSONObject(permit.toString()).put("risk", "read").put("policy", "allow"));
            connectors.control(new JSONObject(permit.toString()).put("risk", "write").put("policy", "block"));
            check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_CREATE_LABEL").put("confirmed", true))).equals("ACTION_BLOCKED")
                    && code(() -> connectors.riskOf("gmail", "GMAIL_CREATE_LABEL")).equals("ACTION_BLOCKED"), "a blocked kind never runs and gets no card");
            JSONArray offered = connectors.control(new JSONObject().put("action", "tools").put("id", "gmail")).getJSONArray("tools");
            check(offered.length() == 2 && offered.getJSONObject(0).has("permission"), "blocked tools are not offered; the rest say their permission");
            connectors.control(new JSONObject(permit.toString()).put("risk", "write").put("policy", "ask"));
            check(code(() -> connectors.control(new JSONObject().put("action", "permit").put("id", "google-ads").put("risk", "write").put("policy", "ask"))).equals("INVALID_ARGUMENT")
                    && call(connectors, "detail", "google-ads").getJSONObject("permissions").getString("write").equals("block"), "a read-only app's changes stay blocked");
            JSONObject unconnected = call(connectors, "detail", "discord");
            check(!unconnected.getBoolean("connected") && !unconnected.has("tools") && unconnected.getJSONObject("permissions").getString("read").equals("allow"), "an app that is not connected has permissions and no tools");

            // The model's tools: three under one namespace, all inputs required, and a call routed by name.
            JSONObject definition = ConnectorTools.definition();
            check(definition.getString("type").equals("namespace") && definition.getString("name").equals("taku_connectors"), "namespace");
            JSONArray defined = definition.getJSONArray("tools");
            check(defined.length() == 3 && defined.getJSONObject(2).getString("name").equals("execute"), "list_apps, search_tools, execute");
            JSONObject schema = defined.getJSONObject(2).getJSONObject("inputSchema");
            check(schema.getJSONArray("required").length() == 3 && !schema.getBoolean("additionalProperties"), "execute requires app, tool and arguments");
            check(ConnectorTools.handles(new JSONObject().put("namespace", "taku_connectors").put("tool", "execute"))
                    && ConnectorTools.handles(new JSONObject().put("tool", "taku_connectors__search_tools"))
                    && !ConnectorTools.handles(new JSONObject().put("namespace", "taku_phone").put("tool", "apps")), "which calls are connector calls");
            check(ConnectorTools.name(new JSONObject().put("tool", "taku_connectors.list_apps")).equals("list_apps")
                    && ConnectorTools.name(new JSONObject().put("tool", "taku_connectors__execute")).equals("execute")
                    && ConnectorTools.name(new JSONObject().put("tool", "taku_connectors.rm")).isEmpty(), "tool names");
            JSONObject listed = ConnectorTools.run(connectors, "list_apps", new JSONObject(), false);
            check(listed.getJSONArray("connected").length() == 2 && listed.getJSONArray("connected").getJSONObject(0).getString("app").equals("gmail")
                    && listed.getJSONArray("connected").getJSONObject(0).getString("account").equals("ada@example.com"), "list_apps shows what is connected");
            check(listed.getJSONArray("notConnected").length() == 17, "and what is not");
            check(ConnectorTools.run(connectors, "search_tools", new JSONObject().put("app", "gmail").put("query", "send"), false).getJSONArray("tools").length() == 1, "search_tools");
            check(ConnectorTools.run(connectors, "execute", new JSONObject().put("app", "gmail").put("tool", "GMAIL_FETCH_EMAILS").put("arguments", "{\"max\":2}"), false)
                    .getBoolean("successful"), "execute takes its arguments as a JSON string");
            check(gateway.bodies.get(gateway.bodies.size() - 1).getJSONObject("arguments").getInt("max") == 2, "and passes them on as an object");
            check(code(() -> ConnectorTools.run(connectors, "execute", new JSONObject().put("app", "gmail").put("tool", "GMAIL_SEND_EMAIL").put("arguments", "{}"), false)).equals("CONFIRMATION_REQUIRED"), "the model cannot run a change by itself");
            check(code(() -> ConnectorTools.toolArguments(new JSONObject().put("arguments", "[1]"))).equals("INVALID_ARGUMENT"), "arguments must be an object");
            check(ConnectorTools.toolArguments(new JSONObject().put("arguments", "")).length() == 0, "no arguments");
            check(ConnectorTools.failure(new Connectors.Failure("NOT_CONNECTED", "Gmail is not connected")).equals("NOT_CONNECTED: Gmail is not connected"), "failures keep their code");

            // The confirmation card shows the app, the action and the arguments the tool will run with.
            Connectors.App gmail = Connectors.find("gmail");
            check(ConnectorTools.action(gmail, "GMAIL_SEND_EMAIL").equals("Send email") && ConnectorTools.action(Connectors.find("google-calendar"), "GOOGLECALENDAR_CREATE_EVENT").equals("Create event"), "action in plain words");
            JSONObject card = PhoneConfirmation.validate(PhoneConfirmation.Origin.STANDARD, ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write",
                    new JSONObject().put("recipient_email", "bob@example.com").put("subject", "Lunch").put("body", "Noon?\nSee you").put("empty", ""), ""));
            check(card.getString("title").equals("Gmail: Send email") && card.getString("confirmLabel").equals("Confirm"), "card title");
            check(card.getJSONArray("fields").length() == 3, "one fact per argument with a value");
            boolean recipient = false;
            for (int index = 0; index < card.getJSONArray("fields").length(); index++) {
                JSONObject field = card.getJSONArray("fields").getJSONObject(index);
                if (field.getString("label").equals("Recipient email")) recipient = field.getString("value").equals("bob@example.com");
                check(!field.getString("value").contains("\n"), "control characters are removed");
            }
            check(recipient, "labels read as words");
            // Everything the tool will run with is on the card: arguments beyond its fields share fields as JSON.
            JSONObject many = new JSONObject();
            for (int index = 0; index < 12; index++) many.put("field" + index, "value " + index);
            JSONObject crowded = PhoneConfirmation.validate(PhoneConfirmation.Origin.STANDARD, ConnectorTools.card(gmail, "GMAIL_DELETE_MESSAGE", "high_risk", many, ""));
            JSONArray crowdedFields = crowded.getJSONArray("fields");
            check(crowdedFields.length() <= 8 && crowded.getString("confirmLabel").equals("Confirm"), "a crowded high-risk card still fits");
            StringBuilder crowdedText = new StringBuilder();
            for (int index = 0; index < crowdedFields.length(); index++) crowdedText.append(crowdedFields.getJSONObject(index).getString("value")).append('\n');
            for (int index = 0; index < 12; index++)
                check(crowdedText.toString().contains("value " + index + "\n") || crowdedText.toString().contains("\"value " + index + "\""), "argument " + index + " is on the card");
            check(crowdedFields.getJSONObject(crowdedFields.length() - 1).getString("style").equals("notice"), "and it warns");
            // A long value continues in the next field, never splitting a character, and loses nothing.
            String longBody = "x".repeat(498) + "\uD83D\uDE00" + "y".repeat(700) + " the hidden end";
            JSONObject longCard = PhoneConfirmation.validate(PhoneConfirmation.Origin.STANDARD, ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", new JSONObject().put("body", longBody), ""));
            StringBuilder joined = new StringBuilder();
            for (int index = 0; index < longCard.getJSONArray("fields").length(); index++) joined.append(longCard.getJSONArray("fields").getJSONObject(index).getString("value"));
            check(longCard.getJSONArray("fields").length() == 3 && joined.toString().equals(longBody), "a long value is shown whole across fields");
            check(longCard.getJSONArray("fields").getJSONObject(1).getString("label").equals("Body (2)"), "continued fields are numbered");
            // What cannot be shown in full is not offered for confirmation at all.
            check(code(() -> ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", new JSONObject().put("to", "bob@example.com").put("body", "z".repeat(5000)), "")).equals("TOO_LARGE_TO_CONFIRM"), "an action too long to show is refused");
            JSONObject wide = new JSONObject();
            for (int index = 0; index < 30; index++) wide.put("key" + index, "w".repeat(130));
            check(code(() -> ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", wide, "")).equals("TOO_LARGE_TO_CONFIRM"), "so are too many arguments");
            check(PhoneConfirmation.validate(PhoneConfirmation.Origin.STANDARD, ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", new JSONObject().put("body", "a\u202Eb"), "")).getJSONArray("fields").getJSONObject(0).getString("value").equals("a b"), "direction overrides are removed");
            // A read-only conversation reads from connected apps and changes nothing in them.
            check(ConnectorTools.refusal("readOnly", "write", gmail) != null && ConnectorTools.refusal("readOnly", "high_risk", gmail) != null, "read-only blocks changes");
            check(ConnectorTools.refusal("readOnly", "read", gmail) == null && ConnectorTools.refusal("full", "write", gmail) == null && ConnectorTools.refusal("ask", "write", gmail) == null, "and nothing else");
            check(PhoneConfirmation.validate(PhoneConfirmation.Origin.STANDARD, ConnectorTools.card(gmail, "GMAIL_CREATE_LABEL", "write", new JSONObject(), "")).getJSONArray("fields").length() == 1, "a card without arguments names the action");
            check(connectors.riskOf("gmail", "GMAIL_SEND_EMAIL").equals("high_risk"), "risk before a card");
            check(code(() -> connectors.riskOf("discord", "DISCORD_SEND")).equals("NOT_CONNECTED"), "no card for an app that is not connected");
            check(code(() -> connectors.riskOf("google-ads", "GOOGLEADS_CREATE_CAMPAIGN")).equals("ACTION_BLOCKED"), "no card for a change to a read-only app");

            // A turn of several tool calls reads the gateway's connections once, not before every call.
            call(connectors, "list", null);
            int projections = gateway.count("/v1/projection");
            for (int index = 0; index < 3; index++)
                connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_FETCH_EMAILS"));
            connectors.riskOf("gmail", "GMAIL_SEND_EMAIL");
            connectors.control(new JSONObject().put("action", "tools").put("id", "gmail"));
            check(gateway.count("/v1/projection") == projections, "tool calls reuse the last list");
            now[0] += Connectors.CONNECTED_CHECK_MS + 1;
            connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_FETCH_EMAILS"));
            connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_FETCH_EMAILS"));
            check(gateway.count("/v1/projection") == projections + 1, "and read the connections again after a minute");

            // A change that was sent but not answered may have happened: the failure says so and is not "offline".
            JSONObject write = new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_SEND_EMAIL").put("confirmed", true);
            JSONObject fetch = new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_FETCH_EMAILS");
            gateway.dropExecute = true;
            check(code(() -> connectors.control(write)).equals("OUTCOME_UNKNOWN"), "a dropped answer to a change is an unknown outcome");
            check(code(() -> connectors.control(fetch)).equals("OFFLINE"), "a dropped answer to a read is just unreachable");
            gateway.dropExecute = false;
            gateway.status = 500;
            check(code(() -> connectors.control(write)).equals("OUTCOME_UNKNOWN"), "a server failure on a change is an unknown outcome");
            check(code(() -> connectors.control(fetch)).equals("GATEWAY_ERROR"), "on a read it is a plain failure");
            gateway.status = 403;
            check(code(() -> connectors.control(write)).equals("ACTION_BLOCKED"), "a refused change keeps its reason");
            gateway.status = 200;
            gateway.hugeExecute = true;
            try {
                connectors.control(write);
                check(false, "an oversized result fails");
            } catch (Connectors.Failure failure) {
                check(failure.code.equals("RESULT_TOO_LARGE") && failure.getMessage().contains("Do not run it again"), "an oversized result of a change says the change is done");
            }
            gateway.hugeExecute = false;

            // Stored state belongs to one Taku account: the next account never sees or resumes it.
            File accountDirectory = Files.createTempDirectory("connectors-accounts").toFile();
            try {
                String ada = jwt("user-ada", 1), adaRefreshed = jwt("user-ada", 2), bob = jwt("user-bob", 1);
                check(Connectors.subject(ada).equals(Connectors.subject(adaRefreshed)) && !Connectors.subject(ada).equals(Connectors.subject(bob)), "an account is its token's subject");
                check(!Connectors.subject("opaque-1").equals(Connectors.subject("opaque-2")), "an unreadable token stands only for itself");
                String[] signedIn = {ada};
                Connectors accounts = new Connectors(gateway.base(), force -> signedIn[0] == null ? TakuProxyRelay.TokenResult.error("ERR_AUTH_STATE_INVALID") : TakuProxyRelay.TokenResult.ok(signedIn[0]), accountDirectory, () -> now[0]);
                gateway.expectedToken = ada;
                String adaPage = call(accounts, "connect", "discord").getString("authorizeUrl");
                signedIn[0] = adaRefreshed; gateway.expectedToken = adaRefreshed;
                check(app(call(accounts, "list", null), "discord").getString("state").equals("authorizing"), "a refreshed token keeps the account's state");
                signedIn[0] = null;
                check(app(call(accounts, "list", null), "discord").getString("state").equals("available"), "signed out shows no started sign-in");
                check(code(() -> call(accounts, "disconnect", "discord")).equals("SIGN_IN_REQUIRED"), "and changes nothing");
                signedIn[0] = bob; gateway.expectedToken = bob;
                check(app(call(accounts, "list", null), "discord").getString("state").equals("available"), "another account starts from nothing");
                check(!call(accounts, "connect", "discord").getString("authorizeUrl").equals(adaPage), "and gets its own authorization page");
            } finally {
                gateway.expectedToken = "token-1";
                for (File file : accountDirectory.listFiles()) file.delete();
                accountDirectory.delete();
            }

            // A value of characters outside the basic plane is measured as the card's validator measures it.
            for (int count : new int[] {250, 251, 500, 501}) {
                JSONObject emoji = PhoneConfirmation.validate(PhoneConfirmation.Origin.STANDARD, ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", new JSONObject().put("body", "\uD83D\uDE00".repeat(count)), ""));
                StringBuilder whole = new StringBuilder();
                for (int index = 0; index < emoji.getJSONArray("fields").length(); index++) whole.append(emoji.getJSONArray("fields").getJSONObject(index).getString("value"));
                check(whole.toString().equals("\uD83D\uDE00".repeat(count)), count + " emoji fit a card whole");
            }
            check(PhoneConfirmation.validate(PhoneConfirmation.Origin.STANDARD, ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", new JSONObject().put("\uD83D\uDE00".repeat(60), "x"), "")).getJSONArray("fields").length() == 1, "a long emoji label fits too");
            check(ConnectorTools.handedOver("The user declined", null).equals("The user declined")
                    && ConnectorTools.handedOver("The user declined", new JSONObject().put("returnTo", "chat")).contains("handedOver: {\"returnTo\":\"chat\"}"), "a hand-over note goes back with the answer");

            // An expired access token is refreshed once and the request retried.
            gateway.expectedToken = "token-2";
            TakuProxyRelay.TokenSupplier rotating = force -> TakuProxyRelay.TokenResult.ok(force ? "token-2" : "token-1");
            Connectors rotated = new Connectors(gateway.base(), rotating, directory, () -> now[0]);
            check(call(rotated, "list", null).getBoolean("signedIn"), "401 refreshes the token and retries");
            gateway.expectedToken = "token-1";

            // Disconnect removes the connection through the projection, retrying a stale revision.
            gateway.staleOnce = 1;
            check(call(connectors, "disconnect", "gmail").getString("state").equals("available"), "disconnect answers available");
            boolean inactive = false;
            for (int index = 0; index < gateway.items.length(); index++) {
                JSONObject item = gateway.items.getJSONObject(index);
                if (item.getString("connectionRef").equals("cr_gmail")) inactive = item.getString("authorityStatus").equals("INACTIVE");
            }
            check(inactive, "the gateway connection is removed after the stale retry");
            JSONObject afterDisconnect = app(call(connectors, "list", null), "gmail");
            check(afterDisconnect.getString("state").equals("available") && !afterDisconnect.has("needsAttention"), "a disconnected app offers Connect, not Authorize");
            // Gateway failures keep their meaning.
            gateway.status = 428;
            JSONObject setup = call(connectors, "list", null);
            check(!setup.getBoolean("signedIn") && setup.getString("code").equals("ACCOUNT_SETUP_REQUIRED"), "unfinished registration");
            // A failing gateway does not take the catalog away: the list says what failed and what it still knows.
            gateway.connected("notion", "cr_notion", "ada@example.com");
            gateway.status = 429;
            JSONObject limited = call(connectors, "list", null);
            check(limited.getBoolean("signedIn") && limited.getString("code").equals("RATE_LIMITED") && limited.getJSONArray("apps").length() == 19, "rate limit keeps the catalog");
            gateway.status = 500;
            JSONObject failing = call(connectors, "list", null);
            check(failing.getString("code").equals("GATEWAY_ERROR") && !failing.getBoolean("statesKnown") && failing.getJSONArray("apps").length() == 19, "gateway error keeps the catalog");
            check(failing.getJSONObject("gateway").getInt("status") == 500 && failing.getJSONObject("gateway").getString("code").equals("failed")
                    && failing.getJSONObject("gateway").getString("ray").equals("ray-test"), "and says which answer failed");
            check(app(failing, "notion").getString("state").equals("available"), "unknown states show as available");
            check(code(() -> connectors.control(new JSONObject().put("action", "tools").put("id", "notion"))).equals("GATEWAY_ERROR"), "a tool call reports the failure, not a missing connection");
            check(ConnectorTools.run(connectors, "list_apps", new JSONObject(), false).getString("note").contains("unknown"), "list_apps says the states are unknown");
            // Only the refresh fails: the gateway's stored connections still answer.
            gateway.status = 200;
            gateway.failRefresh = true;
            JSONObject stale = call(connectors, "list", null);
            check(stale.getString("code").equals("GATEWAY_ERROR") && stale.getBoolean("stale") && app(stale, "notion").getString("state").equals("connected"), "a failed refresh falls back to the stored connections");
            check(connectors.control(new JSONObject().put("action", "tools").put("id", "notion")).has("tools"), "and tools still work from them");
            gateway.failRefresh = false;
            gateway.refreshOverride = new JSONObject();
            JSONObject recovered = call(connectors, "list", null);
            check("GATEWAY_INVALID_RESPONSE".equals(recovered.optString("code")) && recovered.optBoolean("stale")
                    && "connected".equals(app(recovered, "notion").getString("state")),
                    "a missing projection falls back to stored connections");
            check(recovered.getJSONObject("gateway").getInt("status") == 200
                    && recovered.getJSONObject("gateway").getString("ray").equals("ray-test"),
                    "stored fallback keeps the failed refresh response metadata");
            gateway.storedOverride = new JSONObject().put("projection", new JSONObject());
            gateway.failRefresh = true;
            JSONObject doubleFailure = call(connectors, "list", null);
            check("GATEWAY_ERROR".equals(doubleFailure.getString("code")) && !doubleFailure.getBoolean("statesKnown")
                    && doubleFailure.getJSONObject("gateway").getInt("status") == 500,
                    "an invalid fallback preserves the original gateway error");
            gateway.failRefresh = false;
            int mutations = gateway.count("/projection/mutations");
            for (JSONObject malformed : new JSONObject[] {
                    new JSONObject(), new JSONObject().put("projection", new JSONObject()),
                    new JSONObject().put("projection", new JSONObject().put("items", "invalid")) }) {
                gateway.refreshOverride = malformed;
                JSONObject unknown = call(connectors, "list", null);
                check("GATEWAY_INVALID_RESPONSE".equals(unknown.getString("code"))
                        && !unknown.getBoolean("statesKnown") && !unknown.has("stale"),
                        "two malformed projections leave connection states unknown");
                check(unknown.getJSONObject("gateway").getInt("status") == 200
                        && unknown.getJSONObject("gateway").getString("ray").equals("ray-test"),
                        "invalid projection retains the gateway HTTP status and request id");
                check(code(() -> connectors.target("notion")).equals("GATEWAY_INVALID_RESPONSE"),
                        "invalid projections cannot establish a disconnection");
                check(code(() -> call(connectors, "disconnect", "notion")).equals("GATEWAY_INVALID_RESPONSE"),
                        "a missing connection list cannot confirm a disconnect");
            }
            check(mutations == gateway.count("/projection/mutations"), "no mutation with an invalid projection");
            gateway.refreshOverride = new JSONObject().put("projection", new JSONObject().put("items", new JSONArray()));
            check(!call(connectors, "list", null).has("code")
                    && code(() -> connectors.target("notion")).equals("NOT_CONNECTED"), "a real empty list is authoritative");
            gateway.refreshOverride = gateway.storedOverride = null;
            check(!call(connectors, "list", null).has("code"), "a working gateway reports no failure");
            check(code(() -> call(connectors, "connect", "nope")).equals("UNKNOWN_CONNECTOR") && code(() -> call(connectors, "connect", "yelp")).equals("UNKNOWN_CONNECTOR"), "unknown app");
            check(code(() -> call(connectors, "frobnicate", null)).equals("UNSUPPORTED_CONNECTOR_ACTION"), "unknown action");
            gateway.server.stop(0);
            JSONObject unreachable = call(connectors, "list", null);
            check(unreachable.getString("code").equals("OFFLINE") && unreachable.getBoolean("signedIn") && unreachable.getJSONArray("apps").length() == 19, "unreachable gateway keeps the catalog");
            check(code(() -> call(connectors, "connect", "gmail")).equals("OFFLINE"), "and connecting says it is unreachable");
        } finally {
            gateway.server.stop(0);
            for (File file : directory.listFiles()) file.delete();
            directory.delete();
        }
        System.out.println("ConnectorsTest: " + checks + " checks passed");
    }
}
