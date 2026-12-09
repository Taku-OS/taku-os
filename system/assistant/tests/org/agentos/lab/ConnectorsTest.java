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
        boolean dropExecute, hugeExecute, failRefresh;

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
                } else if (dropExecute && path.contains("/tools/execute/")) {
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
                    answer = new JSONObject().put("projection", new JSONObject().put("revision", revision).put("items", items));
                } else if (path.equals("/integrations/composio/v1/connections/link")) {
                    answer = new JSONObject().put("redirectUrl", "https://connect.example/" + new JSONObject(body).getString("toolkit") + "/" + requests.size());
                } else if (path.startsWith("/integrations/composio/v3/tools/execute/")) {
                    answer = new JSONObject().put("successful", true).put("data", new JSONObject().put("echo", new JSONObject(body)));
                    if (hugeExecute) answer.put("padding", "p".repeat(3 * 1024 * 1024));
                } else if (path.startsWith("/integrations/composio/v3/tools/")) {
                    String slug = path.substring("/integrations/composio/v3/tools/".length());
                    answer = tool(slug);
                    if (answer == null) { code = 404; answer = new JSONObject().put("error", "not found"); }
                } else if (path.startsWith("/integrations/composio/v3/tools?")) {
                    answer = path.contains("toolkit_slug=notion") ? new JSONObject().put("items", new JSONArray().put(tool("NOTION_SEARCH")))
                            : new JSONObject().put("items", new JSONArray().put(tool("GMAIL_FETCH_EMAILS")).put(tool("GMAIL_SEND_EMAIL"))
                            .put(tool("SLACK_SEND_MESSAGE")));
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

        private static JSONObject tool(String slug) throws Exception {
            switch (slug) {
                case "GMAIL_FETCH_EMAILS": return make(slug, "gmail", "readOnlyHint");
                case "GMAIL_SEND_EMAIL": return make(slug, "gmail", "createHint");
                case "GMAIL_DELETE_MESSAGE": return make(slug, "gmail", "destructiveHint");
                case "GMAIL_MYSTERY": return make(slug, "gmail", "important");
                case "SLACK_SEND_MESSAGE": return make(slug, "slack", "createHint");
                case "GOOGLEADS_CREATE_CAMPAIGN": return make(slug, "googleads", "createHint");
                case "GOOGLEADS_LIST_CAMPAIGNS": return make(slug, "googleads", "readOnlyHint");
                case "YELP_SEARCH_BUSINESSES": return make(slug, "yelp", "readOnlyHint");
                case "NOTION_SEARCH": { JSONObject bare = make(slug, "notion", "readOnlyHint"); bare.remove("toolkit"); return bare; }
                default: return null;
            }
        }

        private static JSONObject make(String slug, String toolkit, String tag) throws Exception {
            return new JSONObject().put("slug", slug).put("name", slug).put("description", "does " + slug)
                    .put("toolkit", new JSONObject().put("slug", toolkit)).put("tags", new JSONArray().put(tag))
                    .put("input_parameters", new JSONObject().put("type", "object"));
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
            check(listed.getJSONArray("connected").length() == 3 && listed.getJSONArray("connected").getJSONObject(0).getString("app").equals("gmail")
                    && listed.getJSONArray("connected").getJSONObject(0).getString("account").equals("ada@example.com"), "list_apps shows what is connected");
            check(listed.getJSONArray("notConnected").length() == 19, "and what is not");
            check(ConnectorTools.run(connectors, "search_tools", new JSONObject().put("app", "gmail").put("query", "send"), false).getJSONArray("tools").length() == 2, "search_tools");
            check(ConnectorTools.run(connectors, "execute", new JSONObject().put("app", "gmail").put("tool", "GMAIL_FETCH_EMAILS").put("arguments", "{\"max\":2}"), false)
                    .getBoolean("successful"), "execute takes its arguments as a JSON string");
            check(gateway.bodies.get(gateway.bodies.size() - 1).getJSONObject("arguments").getInt("max") == 2, "and passes them on as an object");
            check(code(() -> ConnectorTools.run(connectors, "execute", new JSONObject().put("app", "gmail").put("tool", "GMAIL_SEND_EMAIL").put("arguments", "{}"), false)).equals("CONFIRMATION_REQUIRED"), "the model cannot run a change by itself");
            check(code(() -> ConnectorTools.toolArguments(new JSONObject().put("arguments", "[1]"))).equals("INVALID_ARGUMENT"), "arguments must be an object");
            check(ConnectorTools.toolArguments(new JSONObject().put("arguments", "")).length() == 0, "no arguments");
            check(ConnectorTools.failure(new Connectors.Failure("NOT_CONNECTED", "Gmail is not connected")).equals("NOT_CONNECTED: Gmail is not connected"), "failures keep their code");

            // The confirmation card shows the app, the action and the arguments the tool will run with.
            Connectors.App gmail = Connectors.find("gmail");
            check(ConnectorTools.action(gmail, "GMAIL_SEND_EMAIL").equals("Send email") && ConnectorTools.action(Connectors.find("google-maps"), "GOOGLE_MAPS_GET_ROUTE").equals("Get route"), "action in plain words");
            JSONObject card = PhoneConfirmation.validate(ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write",
                    new JSONObject().put("recipient_email", "bob@example.com").put("subject", "Lunch").put("body", "Noon?\nSee you").put("empty", "")));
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
            JSONObject crowded = PhoneConfirmation.validate(ConnectorTools.card(gmail, "GMAIL_DELETE_MESSAGE", "destructive", many));
            JSONArray crowdedFields = crowded.getJSONArray("fields");
            check(crowdedFields.length() <= 8 && crowded.getString("confirmLabel").equals("Delete"), "a crowded destructive card still fits");
            StringBuilder crowdedText = new StringBuilder();
            for (int index = 0; index < crowdedFields.length(); index++) crowdedText.append(crowdedFields.getJSONObject(index).getString("value")).append('\n');
            for (int index = 0; index < 12; index++)
                check(crowdedText.toString().contains("value " + index + "\n") || crowdedText.toString().contains("\"value " + index + "\""), "argument " + index + " is on the card");
            check(crowdedFields.getJSONObject(crowdedFields.length() - 1).getString("style").equals("notice"), "and it warns");
            // A long value continues in the next field, never splitting a character, and loses nothing.
            String longBody = "x".repeat(498) + "\uD83D\uDE00" + "y".repeat(700) + " the hidden end";
            JSONObject longCard = PhoneConfirmation.validate(ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", new JSONObject().put("body", longBody)));
            StringBuilder joined = new StringBuilder();
            for (int index = 0; index < longCard.getJSONArray("fields").length(); index++) joined.append(longCard.getJSONArray("fields").getJSONObject(index).getString("value"));
            check(longCard.getJSONArray("fields").length() == 3 && joined.toString().equals(longBody), "a long value is shown whole across fields");
            check(longCard.getJSONArray("fields").getJSONObject(1).getString("label").equals("Body (2)"), "continued fields are numbered");
            // What cannot be shown in full is not offered for confirmation at all.
            check(code(() -> ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", new JSONObject().put("to", "bob@example.com").put("body", "z".repeat(5000)))).equals("TOO_LARGE_TO_CONFIRM"), "an action too long to show is refused");
            JSONObject wide = new JSONObject();
            for (int index = 0; index < 30; index++) wide.put("key" + index, "w".repeat(130));
            check(code(() -> ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", wide)).equals("TOO_LARGE_TO_CONFIRM"), "so are too many arguments");
            check(PhoneConfirmation.validate(ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", new JSONObject().put("body", "a\u202Eb"))).getJSONArray("fields").getJSONObject(0).getString("value").equals("a b"), "direction overrides are removed");
            // A read-only conversation reads from connected apps and changes nothing in them.
            check(ConnectorTools.refusal("readOnly", "write", gmail) != null && ConnectorTools.refusal("readOnly", "destructive", gmail) != null, "read-only blocks changes");
            check(ConnectorTools.refusal("readOnly", "read", gmail) == null && ConnectorTools.refusal("full", "write", gmail) == null && ConnectorTools.refusal("ask", "write", gmail) == null, "and nothing else");
            check(PhoneConfirmation.validate(ConnectorTools.card(gmail, "GMAIL_CREATE_LABEL", "write", new JSONObject())).getJSONArray("fields").length() == 1, "a card without arguments names the action");
            check(connectors.riskOf("gmail", "GMAIL_SEND_EMAIL").equals("write"), "risk before a card");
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
                call(accounts, "connect", "yelp");
                signedIn[0] = adaRefreshed; gateway.expectedToken = adaRefreshed;
                JSONObject sameAccount = call(accounts, "list", null);
                check(app(sameAccount, "discord").getString("state").equals("authorizing") && app(sameAccount, "yelp").getString("state").equals("connected"), "a refreshed token keeps the account's state");
                signedIn[0] = null;
                check(app(call(accounts, "list", null), "discord").getString("state").equals("available"), "signed out shows no started sign-in");
                check(code(() -> call(accounts, "disconnect", "yelp")).equals("SIGN_IN_REQUIRED"), "and changes nothing");
                signedIn[0] = bob; gateway.expectedToken = bob;
                JSONObject otherAccount = call(accounts, "list", null);
                check(app(otherAccount, "discord").getString("state").equals("available") && app(otherAccount, "yelp").getString("state").equals("available"), "another account starts from nothing");
                check(code(() -> accounts.control(new JSONObject().put("action", "tools").put("id", "yelp"))).equals("NOT_CONNECTED"), "and cannot use what the first switched on");
                check(!call(accounts, "connect", "discord").getString("authorizeUrl").equals(adaPage), "and gets its own authorization page");
            } finally {
                gateway.expectedToken = "token-1";
                for (File file : accountDirectory.listFiles()) file.delete();
                accountDirectory.delete();
            }

            // A value of characters outside the basic plane is measured as the card's validator measures it.
            for (int count : new int[] {250, 251, 500, 501}) {
                JSONObject emoji = PhoneConfirmation.validate(ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", new JSONObject().put("body", "\uD83D\uDE00".repeat(count))));
                StringBuilder whole = new StringBuilder();
                for (int index = 0; index < emoji.getJSONArray("fields").length(); index++) whole.append(emoji.getJSONArray("fields").getJSONObject(index).getString("value"));
                check(whole.toString().equals("\uD83D\uDE00".repeat(count)), count + " emoji fit a card whole");
            }
            check(PhoneConfirmation.validate(ConnectorTools.card(gmail, "GMAIL_SEND_EMAIL", "write", new JSONObject().put("\uD83D\uDE00".repeat(60), "x"))).getJSONArray("fields").length() == 1, "a long emoji label fits too");
            check(ConnectorTools.handedOver("The user declined", null).equals("The user declined")
                    && ConnectorTools.handedOver("The user declined", new JSONObject().put("returnTo", "chat")).contains("handedOver: {\"returnTo\":\"chat\"}"), "a hand-over note goes back with the answer");

            // A tool the search returned can run, even when the list entry names no toolkit; ownership still holds.
            gateway.connected("notion", "cr_notion_tools", "ada@example.com");
            JSONObject found = connectors.control(new JSONObject().put("action", "tools").put("id", "notion"));
            check(found.getJSONArray("tools").length() == 1, "an entry without a toolkit belongs to the app searched");
            check(connectors.riskOf("notion", "NOTION_SEARCH").equals("read")
                    && connectors.control(new JSONObject().put("action", "execute").put("id", "notion").put("tool", "NOTION_SEARCH")).getBoolean("successful"), "and runs");
            check(code(() -> connectors.control(new JSONObject().put("action", "execute").put("id", "gmail").put("tool", "NOTION_SEARCH"))).equals("TOOL_NOT_FOUND"), "but not as another app's tool");
            now[0] += 11 * 60_000L;
            check(code(() -> connectors.riskOf("notion", "NOTION_SEARCH")).equals("TOOL_NOT_FOUND"), "fetched by name, a tool that names no toolkit is refused");
            connectors.control(new JSONObject().put("action", "tools").put("id", "notion"));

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
            check(call(connectors, "disconnect", "yelp").getString("state").equals("available")
                    && app(call(connectors, "list", null), "yelp").getString("state").equals("available"), "Yelp switches off");

            // Gateway failures keep their meaning.
            gateway.status = 428;
            JSONObject setup = call(connectors, "list", null);
            check(!setup.getBoolean("signedIn") && setup.getString("code").equals("ACCOUNT_SETUP_REQUIRED"), "unfinished registration");
            // A failing gateway does not take the catalog away: the list says what failed and what it still knows.
            gateway.connected("notion", "cr_notion", "ada@example.com");
            gateway.status = 429;
            JSONObject limited = call(connectors, "list", null);
            check(limited.getBoolean("signedIn") && limited.getString("code").equals("RATE_LIMITED") && limited.getJSONArray("apps").length() == 22, "rate limit keeps the catalog");
            gateway.status = 500;
            JSONObject failing = call(connectors, "list", null);
            check(failing.getString("code").equals("GATEWAY_ERROR") && !failing.getBoolean("statesKnown") && failing.getJSONArray("apps").length() == 22, "gateway error keeps the catalog");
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
            check(!call(connectors, "list", null).has("code"), "a working gateway reports no failure");
            check(code(() -> call(connectors, "connect", "nope")).equals("UNKNOWN_CONNECTOR"), "unknown app");
            check(code(() -> call(connectors, "frobnicate", null)).equals("UNSUPPORTED_CONNECTOR_ACTION"), "unknown action");
            gateway.server.stop(0);
            JSONObject unreachable = call(connectors, "list", null);
            check(unreachable.getString("code").equals("OFFLINE") && unreachable.getBoolean("signedIn") && unreachable.getJSONArray("apps").length() == 22, "unreachable gateway keeps the catalog");
            check(code(() -> call(connectors, "connect", "gmail")).equals("OFFLINE"), "and connecting says it is unreachable");
        } finally {
            gateway.server.stop(0);
            for (File file : directory.listFiles()) file.delete();
            directory.delete();
        }
        System.out.println("ConnectorsTest: " + checks + " checks passed");
    }
}
