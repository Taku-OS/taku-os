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
        int revision = 1, status = 200, staleOnce;
        String expectedToken = "token-1";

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
            synchronized (this) {
                requests.add(exchange.getRequestMethod() + " " + path);
                bodies.add(body.isEmpty() ? new JSONObject() : new JSONObject(body));
            }
            try {
                JSONObject answer;
                int code = 200;
                if (!("Bearer " + expectedToken).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    code = 401; answer = new JSONObject().put("error", "Unauthorized");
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
                    answer = new JSONObject().put("projection", new JSONObject().put("revision", revision).put("items", items));
                } else if (path.equals("/integrations/composio/v1/connections/link")) {
                    answer = new JSONObject().put("redirectUrl", "https://connect.example/" + new JSONObject(body).getString("toolkit") + "/" + requests.size());
                } else if (path.startsWith("/integrations/composio/v3/tools/execute/")) {
                    answer = new JSONObject().put("successful", true).put("data", new JSONObject().put("echo", new JSONObject(body)));
                } else if (path.startsWith("/integrations/composio/v3/tools/")) {
                    String slug = path.substring("/integrations/composio/v3/tools/".length());
                    answer = tool(slug);
                    if (answer == null) { code = 404; answer = new JSONObject().put("error", "not found"); }
                } else if (path.startsWith("/integrations/composio/v3/tools?")) {
                    answer = new JSONObject().put("items", new JSONArray().put(tool("GMAIL_FETCH_EMAILS")).put(tool("GMAIL_SEND_EMAIL"))
                            .put(tool("SLACK_SEND_MESSAGE")));
                } else {
                    code = 404; answer = new JSONObject();
                }
                byte[] bytes = answer.toString().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(code, bytes.length);
                exchange.getResponseBody().write(bytes);
            } catch (Exception failure) {
                exchange.sendResponseHeaders(500, -1);
            } finally {
                exchange.close();
            }
        }

        private static JSONObject tool(String slug) {
            switch (slug) {
                case "GMAIL_FETCH_EMAILS": return make(slug, "gmail", "readOnlyHint");
                case "GMAIL_SEND_EMAIL": return make(slug, "gmail", "createHint");
                case "GMAIL_DELETE_MESSAGE": return make(slug, "gmail", "destructiveHint");
                case "GMAIL_MYSTERY": return make(slug, "gmail", "important");
                case "SLACK_SEND_MESSAGE": return make(slug, "slack", "createHint");
                case "GOOGLEADS_CREATE_CAMPAIGN": return make(slug, "googleads", "createHint");
                case "GOOGLEADS_LIST_CAMPAIGNS": return make(slug, "googleads", "readOnlyHint");
                case "YELP_SEARCH_BUSINESSES": return make(slug, "yelp", "readOnlyHint");
                default: return null;
            }
        }

        private static JSONObject make(String slug, String toolkit, String tag) {
            return new JSONObject().put("slug", slug).put("name", slug).put("description", "does " + slug)
                    .put("toolkit", new JSONObject().put("slug", toolkit)).put("tags", new JSONArray().put(tag))
                    .put("input_parameters", new JSONObject().put("type", "object"));
        }

        void connected(String toolkit, String ref, String label) {
            items.put(new JSONObject().put("connectionRef", ref).put("toolkitSlug", toolkit).put("status", "connected")
                    .put("authorityStatus", "ACTIVE").put("accountLabel", label));
            revision++;
        }
    }

    private static JSONObject app(JSONObject list, String id) {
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
            // The catalog: 22 apps, unique ids and toolkits, Composio's slugs for the odd ones.
            check(Connectors.CATALOG.size() == 22, "v1 lists 22 apps");
            java.util.Set<String> ids = new java.util.HashSet<>(), toolkits = new java.util.HashSet<>();
            for (Connectors.App entry : Connectors.CATALOG) { ids.add(entry.id); toolkits.add(entry.toolkit); }
            check(ids.size() == 22 && toolkits.size() == 22, "ids and toolkits are unique");
            check(Connectors.find("google-maps").toolkit.equals("google_maps") && Connectors.find("higgsfield").toolkit.equals("higgsfield_mcp")
                    && Connectors.find("google-calendar").toolkit.equals("googlecalendar"), "toolkit slugs");
            check(Connectors.find("yelp").kind == Connectors.Kind.INSTANT && Connectors.find("google-ads").readOnly, "Yelp needs no sign-in; Google Ads is read-only");

            // Signed out: the list still answers, nothing is connected, nothing reaches the gateway.
            token[0] = null;
            JSONObject list = call(connectors, "list", null);
            check(!list.getBoolean("signedIn") && list.getString("code").equals("SIGN_IN_REQUIRED"), "signed-out list");
            check(app(list, "gmail").getString("state").equals("available") && gateway.requests.isEmpty(), "signed out: available, no request");
            check(code(() -> call(connectors, "connect", "gmail")).equals("SIGN_IN_REQUIRED"), "connect needs sign-in");
            token[0] = "token-1";

            // Connect starts an authorization; the same page is reopened until it expires.
            JSONObject started = call(connectors, "connect", "gmail");
            check(started.getString("state").equals("authorizing") && started.getString("authorizeUrl").startsWith("https://connect.example/gmail/"), "connect returns the page");
            JSONObject linkBody = gateway.bodies.get(gateway.bodies.size() - 1);
            check(linkBody.getString("toolkit").equals("gmail") && linkBody.getString("callbackUrl").equals("taku-agent://connectors")
                    && !linkBody.has("user_id"), "link names the toolkit and the callback, never a user");
            check(app(call(connectors, "list", null), "gmail").getString("state").equals("authorizing"), "authorizing while unfinished");
            check(call(connectors, "connect", "gmail").getString("authorizeUrl").equals(started.getString("authorizeUrl")), "Authorize reopens the same page");
            check(new File(directory, "state.json").isFile(), "the started sign-in is stored");
            now[0] += Connectors.PENDING_MS + 1;
            check(app(call(connectors, "list", null), "gmail").getString("state").equals("available"), "an abandoned sign-in expires");
            String second = call(connectors, "connect", "gmail").getString("authorizeUrl");
            check(!second.equals(started.getString("authorizeUrl")), "a new page after expiry");

            // The gateway reports the connection: connected, with the account label, and the pending entry is dropped.
            gateway.connected("gmail", "cr_gmail", "ada@example.com");
            list = call(connectors, "list", null);
            check(app(list, "gmail").getString("state").equals("connected") && app(list, "gmail").getString("accountLabel").equals("ada@example.com"), "connected with label");
            check(!new String(Files.readAllBytes(new File(directory, "state.json").toPath()), StandardCharsets.UTF_8).contains("connect.example"), "pending page forgotten once connected");

            // An expired connection asks the user to authorize again.
            gateway.items.put(new JSONObject().put("connectionRef", "cr_slack").put("toolkitSlug", "slack").put("status", "needs_attention").put("authorityStatus", "ACTIVE"));
            JSONObject slack = app(call(connectors, "list", null), "slack");
            check(slack.getString("state").equals("authorizing") && slack.getBoolean("needsAttention"), "expired connection needs authorizing");

            // A no-sign-in app is switched on locally, and only while signed in.
            check(app(call(connectors, "list", null), "yelp").getString("state").equals("available"), "Yelp starts off");
            check(call(connectors, "connect", "yelp").getString("state").equals("connected"), "Yelp connects at once");
            check(app(call(connectors, "list", null), "yelp").getString("state").equals("connected"), "Yelp stays on");

            // Tools: only the app's own, each with a risk.
            JSONObject tools = connectors.control(new JSONObject().put("action", "tools").put("id", "gmail").put("query", "email"));
            check(tools.getJSONArray("tools").length() == 2, "another toolkit's tool is dropped");
            check(tools.getJSONArray("tools").getJSONObject(0).getString("risk").equals("read")
                    && tools.getJSONArray("tools").getJSONObject(1).getString("risk").equals("write"), "risk from hints");
            check(code(() -> connectors.control(new JSONObject().put("action", "tools").put("id", "discord"))).equals("NOT_CONNECTED"), "tools need a connection");

            // Reads run; writes and destructive tools wait for the user's confirmation; unknown hints count as writes.
            JSONObject read = connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "GMAIL_FETCH_EMAILS")
                    .put("arguments", new JSONObject().put("max", 3)));
            check(read.getBoolean("successful") && read.getString("risk").equals("read"), "read executes");
            check(!gateway.bodies.get(gateway.bodies.size() - 1).has("confirm"), "a read sends no confirm");
            for (String slug : new String[] {"GMAIL_SEND_EMAIL", "GMAIL_DELETE_MESSAGE", "GMAIL_MYSTERY"}) {
                int before = gateway.requests.size();
                check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", slug))).equals("CONFIRMATION_REQUIRED"), slug + " needs confirmation");
                for (String request : gateway.requests.subList(before, gateway.requests.size())) check(!request.contains("/execute/"), "unconfirmed write never reaches execute");
            }
            JSONObject sent = connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "gmail_send_email")
                    .put("arguments", new JSONObject().put("to", "a@b.c")).put("confirmed", true));
            check(sent.getBoolean("successful") && sent.getString("risk").equals("write"), "confirmed write executes");
            check(gateway.bodies.get(gateway.bodies.size() - 1).getBoolean("confirm"), "a confirmed write tells the gateway");
            check(connectors.riskOf("gmail", "gmail_delete_message").equals("destructive"), "destructive risk");
            check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "SLACK_SEND_MESSAGE").put("confirmed", true))).equals("TOOL_NOT_FOUND"), "a tool of another app is refused");
            check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "../x"))).equals("INVALID_ARGUMENT"), "tool slug is validated");

            // Google Ads stays read-only even when confirmed.
            gateway.connected("googleads", "cr_ads", "");
            check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "google-ads").put("tool", "GOOGLEADS_CREATE_CAMPAIGN").put("confirmed", true))).equals("ACTION_BLOCKED"), "Google Ads writes are blocked");
            check(connectors.control(new JSONObject().put("action", "execute").put("id", "google-ads").put("tool", "GOOGLEADS_LIST_CAMPAIGNS")).getBoolean("successful"), "Google Ads reads run");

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
            check(call(connectors, "disconnect", "yelp").getString("state").equals("available")
                    && app(call(connectors, "list", null), "yelp").getString("state").equals("available"), "Yelp switches off");

            // Gateway failures keep their meaning.
            gateway.status = 428;
            JSONObject setup = call(connectors, "list", null);
            check(!setup.getBoolean("signedIn") && setup.getString("code").equals("ACCOUNT_SETUP_REQUIRED"), "unfinished registration");
            gateway.status = 429;
            check(code(() -> call(connectors, "list", null)).equals("RATE_LIMITED"), "rate limit");
            gateway.status = 500;
            check(code(() -> call(connectors, "list", null)).equals("GATEWAY_ERROR"), "gateway error");
            gateway.status = 200;
            check(code(() -> call(connectors, "connect", "nope")).equals("UNKNOWN_CONNECTOR"), "unknown app");
            check(code(() -> call(connectors, "frobnicate", null)).equals("UNSUPPORTED_CONNECTOR_ACTION"), "unknown action");
            gateway.server.stop(0);
            check(code(() -> call(connectors, "list", null)).equals("OFFLINE"), "unreachable gateway");
        } finally {
            gateway.server.stop(0);
            for (File file : directory.listFiles()) file.delete();
            directory.delete();
        }
        System.out.println("ConnectorsTest: " + checks + " checks passed");
    }
}
