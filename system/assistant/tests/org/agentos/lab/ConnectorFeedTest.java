package org.agentos.lab;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Triggers, the account's event queue and the Home Feed cards made from it, against a fake Taku
 * Workers gateway that answers in the shapes of the real one (ComposioTriggersService,
 * DataProxyComposioEventsStore and ComposioWebhookService in taku-workers) and a fake Home Feed.
 */
public final class ConnectorFeedTest {
    private static int checks;

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private static final String MESSAGE = "composio.trigger.message";

    /** The gateway: connections, trigger types, switched-on triggers and the event queue of one account. */
    private static final class Gateway {
        final HttpServer server;
        final List<String> requests = new ArrayList<>();
        final List<JSONObject> bodies = new ArrayList<>();
        final JSONArray items = new JSONArray(), active = new JSONArray(), events = new JSONArray();
        String expectedToken;
        long seq = 100, acked;
        int nextTrigger = 1;
        boolean quotaExceeded, rateLimited;

        Gateway() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        synchronized int count(String part) {
            int count = 0;
            for (String request : requests) if (request.contains(part)) count++;
            return count;
        }

        synchronized int exact(String request) {
            int count = 0;
            for (String seen : requests) if (seen.equals(request)) count++;
            return count;
        }

        synchronized String last(String part) {
            for (int index = requests.size() - 1; index >= 0; index--) if (requests.get(index).contains(part)) return requests.get(index);
            return "";
        }

        synchronized JSONObject lastBody(String part) {
            for (int index = requests.size() - 1; index >= 0; index--) if (requests.get(index).contains(part)) return bodies.get(index);
            return new JSONObject();
        }

        void connected(String toolkit, String ref) throws Exception {
            items.put(new JSONObject().put("connectionRef", ref).put("toolkitSlug", toolkit).put("status", "connected")
                    .put("authorityStatus", "ACTIVE").put("accountLabel", "ada@example.com"));
        }

        /** Queues one event as the webhook receiver stores it. */
        synchronized long event(String toolkit, String ref, String trigger, String type, Object payload, long at) throws Exception {
            seq += 3;   // The queue's numbers are shared by every account, so one account's have gaps.
            events.put(new JSONObject().put("seq", seq).put("eventId", "wh_" + seq).put("connectionRef", ref).put("toolkit", toolkit)
                    .put("triggerSlug", trigger).put("eventType", type).put("payload", payload)
                    .put("occurredAt", Instant.ofEpochMilli(at).toString()).put("receivedAt", Instant.ofEpochMilli(at).toString()));
            return seq;
        }

        private static JSONObject type(String slug, String toolkit, boolean recommended, String... required) throws Exception {
            JSONObject type = new JSONObject().put("slug", slug).put("name", slug.replace('_', ' ')).put("description", "reports " + slug)
                    .put("toolkit", toolkit).put("type", "webhook").put("recommended", recommended);
            if (required.length > 0) type.put("config", new JSONObject().put("required", new JSONArray(java.util.Arrays.asList(required))));
            return type;
        }

        private void handle(HttpExchange exchange) throws java.io.IOException {
            String path = exchange.getRequestURI().toString().replace("/integrations/composio", ""), method = exchange.getRequestMethod();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            try {
                JSONObject answer;
                int code = 200;
                synchronized (this) {
                    requests.add(method + " " + path);
                    bodies.add(body.isEmpty() ? new JSONObject() : new JSONObject(body));
                    if (!("Bearer " + expectedToken).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                        code = 401; answer = new JSONObject().put("error", "Unauthorized");
                    } else if (path.startsWith("/v1/projection/mutations")) {
                        String ref = new JSONObject(body).getJSONObject("mutation").getString("connectionRef");
                        for (int index = 0; index < items.length(); index++)
                            if (items.getJSONObject(index).getString("connectionRef").equals(ref)) items.getJSONObject(index).put("status", "deleted").put("authorityStatus", "INACTIVE");
                        answer = new JSONObject().put("outcome", "applied");
                    } else if (path.startsWith("/v1/projection")) {
                        answer = new JSONObject().put("projection", new JSONObject().put("revision", 1).put("items", items));
                    } else if (path.startsWith("/v1/triggers/types?toolkit=")) {
                        String toolkit = path.substring(path.indexOf('=') + 1);
                        JSONArray types = new JSONArray();
                        if (toolkit.equals("gmail")) types.put(type("GMAIL_EMAIL_SENT_TRIGGER", "gmail", false)).put(type("GMAIL_NEW_GMAIL_MESSAGE", "gmail", true))
                                .put(type("GMAIL_LABELLED", "gmail", false, "labelId"));
                        if (toolkit.equals("slack")) types.put(type("SLACK_DIRECT_MESSAGE_RECEIVED", "slack", true));
                        if (toolkit.equals("googlecalendar")) types.put(type("GOOGLECALENDAR_EVENT_STARTING_SOON_TRIGGER", "googlecalendar", true));
                        if (toolkit.equals("notion")) types.put(type("NOTION_PAGE_CREATED", "notion", true));
                        answer = ok(new JSONObject().put("toolkit", toolkit).put("triggers", types));
                    } else if (path.equals("/v1/triggers") && method.equals("GET")) {
                        answer = ok(new JSONObject().put("triggers", active));
                    } else if (path.equals("/v1/triggers") && method.equals("POST")) {
                        JSONObject request = new JSONObject(body);
                        if (rateLimited) {
                            code = 429; answer = error("rate_limited", "Too many trigger mutation requests; retry later.", null);
                        } else if (quotaExceeded) {
                            code = 429; answer = error("rate_limited", "Maximum active triggers limit (20) reached", "trigger_quota_exceeded");
                        } else {
                            JSONObject instance = new JSONObject().put("triggerId", "ti_" + nextTrigger++).put("triggerSlug", request.getString("triggerSlug"))
                                    .put("toolkit", "gmail").put("connectionRef", request.getString("connectionRef")).put("status", "active")
                                    .put("config", request.optJSONObject("config") == null ? new JSONObject() : request.getJSONObject("config"));
                            active.put(instance);
                            answer = ok(new JSONObject().put("trigger", instance));
                        }
                    } else if (path.startsWith("/v1/triggers/") && method.equals("DELETE")) {
                        String id = path.substring("/v1/triggers/".length());
                        int found = -1;
                        for (int index = 0; index < active.length(); index++) if (active.getJSONObject(index).getString("triggerId").equals(id)) found = index;
                        if (found < 0) {
                            code = 404; answer = error("not_found", "Trigger instance not found for current user", "trigger_not_found");
                        } else {
                            active.remove(found);
                            answer = ok(new JSONObject().put("deleted", true).put("triggerId", id));
                        }
                    } else if (path.startsWith("/v1/events/ack")) {
                        acked = new JSONObject(body).getLong("upToSeq");
                        answer = ok(new JSONObject().put("ackedCount", 1));
                    } else if (path.startsWith("/v1/events?")) {
                        long after = Long.parseLong(path.replaceAll(".*after=([0-9]+).*", "$1"));
                        int limit = Integer.parseInt(path.replaceAll(".*limit=([0-9]+).*", "$1"));
                        JSONArray page = new JSONArray();
                        boolean more = false;
                        for (int index = 0; index < events.length(); index++) {
                            JSONObject event = events.getJSONObject(index);
                            if (event.getLong("seq") <= after) continue;
                            if (page.length() == Math.min(limit, 50)) { more = true; break; }
                            page.put(event);
                        }
                        answer = ok(new JSONObject().put("events", page).put("hasMore", more)
                                .put("nextCursor", page.length() == 0 ? after : page.getJSONObject(page.length() - 1).getLong("seq")));
                    } else {
                        code = 404; answer = new JSONObject();
                    }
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

        private static JSONObject ok(JSONObject data) throws Exception {
            return new JSONObject().put("ok", true).put("kind", "ok").put("data", data);
        }

        private static JSONObject error(String kind, String message, String hint) throws Exception {
            JSONObject error = new JSONObject().put("message", message);
            if (hint != null) error.put("hint", hint);
            return new JSONObject().put("ok", false).put("kind", kind).put("error", error);
        }
    }

    /** The Home Feed: the cards it holds, by ID, and every call it received. */
    private static final class Feed implements ConnectorFeed.Feed {
        final java.util.Map<String, JSONObject> cards = new java.util.LinkedHashMap<>();
        final List<String> calls = new ArrayList<>();
        boolean unavailable;
        String refuse;

        @Override public void call(String method, JSONObject argument) throws Exception {
            if (unavailable) throw new java.io.IOException("Home Feed is unavailable");
            if (refuse != null) throw new ConnectorFeed.Refused(refuse, "refused");
            if (method.equals("feed/publish")) {
                JSONObject card = new JSONObject(argument.getJSONObject("card").toString());
                calls.add("publish " + card.getString("id"));
                cards.put(card.getString("id"), card);
            } else {
                String id = argument.getString("id");
                calls.add("retract " + id);
                if (cards.remove(id) == null) throw new ConnectorFeed.Refused("NOT_FOUND", "no such card");
            }
        }

        JSONObject only(String app) {
            JSONObject found = null;
            for (JSONObject card : cards.values()) if (card.optString("id").startsWith("rec.connector." + app + ".")) {
                if (found != null) throw new AssertionError("more than one card of " + app);
                found = card;
            }
            if (found == null) throw new AssertionError("no card of " + app);
            return found;
        }

        int of(String app) {
            int count = 0;
            for (String id : cards.keySet()) if (id.startsWith("rec.connector." + app + ".")) count++;
            return count;
        }
    }

    private static String jwt(String subject) throws Exception {
        java.util.Base64.Encoder encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        return encoder.encodeToString("{\"alg\":\"none\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + encoder.encodeToString(new JSONObject().put("sub", subject).put("iat", 1).toString().getBytes(StandardCharsets.UTF_8)) + ".sig";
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

    private static JSONObject trigger(Connectors connectors, String id, String trigger, boolean enabled) throws Exception {
        return connectors.control(new JSONObject().put("action", "trigger").put("id", id).put("trigger", trigger).put("enabled", enabled));
    }

    private static JSONObject row(JSONObject listed, String trigger) throws Exception {
        JSONArray rows = listed.getJSONArray("triggers");
        for (int index = 0; index < rows.length(); index++) if (rows.getJSONObject(index).getString("trigger").equals(trigger)) return rows.getJSONObject(index);
        throw new AssertionError("missing trigger " + trigger);
    }

    private static JSONObject gmail(String thread, String subject, String sender, String body, String... labels) throws Exception {
        return new JSONObject().put("thread_id", thread).put("message_id", thread + "m").put("subject", subject).put("sender", sender)
                .put("message_text", body).put("preview", new JSONObject().put("subject", subject).put("body", body))
                .put("label_ids", new JSONArray(java.util.Arrays.asList(labels.length == 0 ? new String[] {"INBOX", "UNREAD"} : labels)));
    }

    /** Sorted-key JSON, so two cards compare by content. */
    private static String canonical(Object value) throws Exception {
        if (value instanceof JSONObject object) {
            List<String> keys = new ArrayList<>();
            for (Iterator<String> it = object.keys(); it.hasNext(); ) keys.add(it.next());
            java.util.Collections.sort(keys);
            StringBuilder out = new StringBuilder("{");
            for (String key : keys) out.append(out.length() > 1 ? "," : "").append(JSONObject.quote(key)).append(':').append(canonical(object.get(key)));
            return out.append('}').toString();
        }
        if (value instanceof JSONArray array) {
            StringBuilder out = new StringBuilder("[");
            for (int index = 0; index < array.length(); index++) out.append(index > 0 ? "," : "").append(canonical(array.get(index)));
            return out.append(']').toString();
        }
        return value instanceof String text ? JSONObject.quote(text) : String.valueOf(value);
    }

    public static void main(String[] args) throws Exception {
        Gateway gateway = new Gateway();
        File directory = Files.createTempDirectory("connector-feed-test").toFile();
        long start = Instant.parse("2026-12-17T08:00:00Z").toEpochMilli();
        long[] now = {start};
        String[] token = {jwt("user-1")}, language = {"en"};
        gateway.expectedToken = token[0];
        TakuProxyRelay.TokenSupplier tokens = force -> TakuProxyRelay.TokenResult.ok(token[0]);
        Connectors connectors = new Connectors(gateway.base(), tokens, directory, () -> now[0]);
        String account = Connectors.subject(token[0]);
        Feed feed = new Feed();
        ConnectorFeed cards = new ConnectorFeed(directory, feed, () -> now[0], () -> language[0], ZoneId.of("UTC"));
        try {
            gateway.connected("gmail", "cr_gmail");
            gateway.connected("slack", "cr_slack");
            gateway.connected("googlecalendar", "cr_cal");
            gateway.connected("notion", "cr_notion");

            // ---- Triggers: what an app can report, and its switches.
            JSONObject listed = connectors.control(new JSONObject().put("action", "triggers").put("id", "gmail"));
            JSONArray rows = listed.getJSONArray("triggers");
            check(rows.length() == 3 && rows.getJSONObject(0).getString("trigger").equals("GMAIL_NEW_GMAIL_MESSAGE") && rows.getJSONObject(0).getBoolean("recommended"),
                    "the gateway's recommended trigger is listed first");
            check(!rows.getJSONObject(0).getBoolean("enabled") && listed.getInt("enabledTotal") == 0 && listed.getInt("limit") == 20, "nothing is on at first");
            check(row(listed, "GMAIL_LABELLED").getJSONArray("requires").getString(0).equals("labelId"), "a trigger says which settings it needs");
            check(row(listed, "GMAIL_NEW_GMAIL_MESSAGE").getBoolean("feed") && !row(listed, "GMAIL_EMAIL_SENT_TRIGGER").getBoolean("feed"), "and whether its events become Home Feed cards");
            check(!expects(connectors), "no trigger on: no events expected");

            check(trigger(connectors, "gmail", "gmail_new_gmail_message", true).getString("trigger").equals("GMAIL_NEW_GMAIL_MESSAGE"), "switching on answers with the gateway's slug");
            JSONObject posted = gateway.lastBody("POST /v1/triggers");
            check(posted.getString("connectionRef").equals("cr_gmail") && posted.getString("triggerSlug").equals("GMAIL_NEW_GMAIL_MESSAGE") && !posted.has("config"),
                    "the gateway gets the connection and the trigger");
            listed = connectors.control(new JSONObject().put("action", "triggers").put("id", "gmail"));
            check(row(listed, "GMAIL_NEW_GMAIL_MESSAGE").getBoolean("enabled") && listed.getInt("enabledTotal") == 1 && expects(connectors), "it is listed as on, and events are expected");
            check(code(() -> trigger(connectors, "gmail", "GMAIL_NOPE", true)).equals("TRIGGER_NOT_FOUND"), "a trigger the app does not list");
            check(code(() -> trigger(connectors, "google-drive", "GMAIL_NEW_GMAIL_MESSAGE", true)).equals("NOT_CONNECTED"), "an app that is not connected");
            gateway.quotaExceeded = true;
            check(code(() -> trigger(connectors, "gmail", "GMAIL_EMAIL_SENT_TRIGGER", true)).equals("TRIGGER_LIMIT"), "the gateway's twenty-trigger limit");
            gateway.quotaExceeded = false;
            gateway.rateLimited = true;
            check(code(() -> trigger(connectors, "gmail", "GMAIL_EMAIL_SENT_TRIGGER", true)).equals("RATE_LIMITED"), "the gateway's hourly limit on trigger changes");
            gateway.rateLimited = false;
            for (String[] pair : new String[][] {{"slack", "SLACK_DIRECT_MESSAGE_RECEIVED"}, {"google-calendar", "GOOGLECALENDAR_EVENT_STARTING_SOON_TRIGGER"}, {"notion", "NOTION_PAGE_CREATED"}})
                trigger(connectors, pair[0], pair[1], true);
            // The fake names every instance's toolkit gmail; the client matches by connection and slug, as the gateway does.

            // ---- The queue: read from where the device stopped, in pages, then acknowledged.
            List<JSONObject> heard = new ArrayList<>();
            check(connectors.pull(heard::add) == 0 && gateway.last("GET /v1/events").contains("after=0&limit=50") && gateway.count("/v1/events/ack") == 0,
                    "an empty queue is read from the start and nothing is acknowledged");
            long first = gateway.event("gmail", "cr_gmail", "GMAIL_NEW_GMAIL_MESSAGE", MESSAGE, gmail("18f0a1b2c3d4e5f6", "Quarterly report", "Ada Lovelace <ada@example.com>", "Numbers attached."), now[0]);
            gateway.event("gmail", "cr_other", "GMAIL_NEW_GMAIL_MESSAGE", MESSAGE, gmail("aaaaaaaaaaaaaaaa", "Not this connection", "x@example.com", "x"), now[0]);
            gateway.event("gmail", "cr_gmail", "GMAIL_NEW_GMAIL_MESSAGE", "composio.trigger.disabled", new JSONObject().put("reason", "auth"), now[0]);
            gateway.event("yelp", "cr_yelp", "YELP_SOMETHING", MESSAGE, new JSONObject(), now[0]);
            long last = gateway.event("gmail", "cr_gmail", "GMAIL_NEW_GMAIL_MESSAGE", MESSAGE,
                    new JSONObject().put("truncated", true).put("originalBytes", 40_000)
                            .put("preview", "{\"thread_id\":\"18f0ffffffffffff\",\"subject\":\"Big \\\"news\\\" letter\",\"sender\":\"News <news@example.com>\",\"label_ids\":[\"INBOX\"],\"message_text\":\"" + "x".repeat(7000)), now[0]);
            int lists = gateway.exact("GET /v1/triggers");
            check(connectors.pull(heard::add) == 2 && heard.size() == 2, "only this connection's reports are handed on");
            check(heard.get(0).getString("app").equals("gmail") && heard.get(0).getString("eventId").equals("wh_" + first) && heard.get(0).getLong("receivedAt") == now[0]
                    && heard.get(0).getJSONObject("payload").getString("subject").equals("Quarterly report") && !heard.get(0).has("payloadTruncated"), "an event as the sink gets it");
            JSONObject cut = heard.get(1);
            check(cut.getBoolean("payloadTruncated") && cut.getJSONObject("payload").getString("subject").equals("Big \"news\" letter")
                    && cut.getJSONObject("payload").getString("thread_id").equals("18f0ffffffffffff") && cut.getJSONObject("payload").getJSONArray("label_ids").getString(0).equals("INBOX")
                    && !cut.getJSONObject("payload").has("message_text") && !cut.getJSONObject("payload").has("preview"),
                    "a payload the gateway cut keeps the plain fields that can still be read, and nothing of the cut text");
            check(gateway.exact("GET /v1/triggers") == lists + 1, "a notice about a trigger has the triggers listed again");
            check(gateway.acked == last && gateway.lastBody("/v1/events/ack").getLong("upToSeq") == last, "everything read is acknowledged up to the last event");
            check(connectors.pull(heard::add) == 0 && gateway.last("GET /v1/events").contains("after=" + last + "&"), "the next read starts after it");
            for (int index = 0; index < 60; index++)
                gateway.event("gmail", "cr_gmail", "GMAIL_NEW_GMAIL_MESSAGE", MESSAGE, gmail("18f0a1b2c3d4e5f6", "Quarterly report", "Ada", "again " + index), now[0]);
            int reads = gateway.count("GET /v1/events");
            heard.clear();
            check(connectors.pull(heard::add) == 60 && gateway.count("GET /v1/events") == reads + 2, "more than a page is read in pages of fifty");
            long refusedAt = gateway.event("gmail", "cr_gmail", "GMAIL_NEW_GMAIL_MESSAGE", MESSAGE, gmail("18f0a1b2c3d4e5f6", "Quarterly report", "Ada", "refused"), now[0]);
            boolean threw = false;
            try {
                connectors.pull(event -> { throw new IllegalStateException("EVENT_RATE_LIMITED"); });
            } catch (IllegalStateException expected) {
                threw = true;
            }
            heard.clear();
            check(threw && connectors.pull(heard::add) == 1 && heard.get(0).getString("eventId").equals("wh_" + refusedAt), "an event the sink refused is offered again");

            // ---- Cards: one per thread, conversation, event or page.
            connectors.attach(cards);
            long calendarStart = now[0] + 10 * 60_000L;
            gateway.event("gmail", "cr_gmail", "GMAIL_NEW_GMAIL_MESSAGE", MESSAGE, gmail("18f0a1b2c3d4e5f6", "Quarterly report", "Ada Lovelace <ada@example.com>", "Numbers attached.\nPlease   review by Friday."), now[0]);
            gateway.event("slack", "cr_slack", "SLACK_DIRECT_MESSAGE_RECEIVED", MESSAGE, new JSONObject().put("channel", "D024BE91L").put("channel_type", "im").put("user", "U0123ABCD").put("team_id", "T0123ABCD")
                    .put("bot_id", "").put("text", "Can you look at the deploy?").put("ts", "1765958400.000200"), now[0]);
            gateway.event("googlecalendar", "cr_cal", "GOOGLECALENDAR_EVENT_STARTING_SOON_TRIGGER", MESSAGE, new JSONObject().put("event_id", "evt_1").put("calendar_id", "primary").put("summary", "Design review")
                    .put("start_time", Instant.ofEpochMilli(calendarStart).toString()).put("start_timestamp", calendarStart / 1000).put("minutes_until_start", 10).put("countdown_window_minutes", 15)
                    .put("location", "Room 4").put("html_link", "https://calendar.google.com/calendar/event?eid=abc").put("hangout_link", "https://meet.google.com/abc-defg-hij"), now[0]);
            gateway.event("notion", "cr_notion", "NOTION_PAGE_CREATED", MESSAGE, new JSONObject().put("page_id", "3f1c2b6a-0000-4000-8000-000000000001").put("event_id", "ne_1").put("event_type", "page.created")
                    .put("timestamp", Instant.ofEpochMilli(now[0]).toString()).put("workspace_id", "ws_1").put("workspace_name", "Acme")
                    .put("data", new JSONObject().put("parent", new JSONObject().put("type", "page_id"))).put("authors", new JSONArray().put(new JSONObject().put("id", "u1").put("type", "person"))), now[0]);
            connectors.pull(event -> {});
            check(feed.cards.size() == 4 && feed.of("gmail") == 1 && feed.of("slack") == 1 && feed.of("google-calendar") == 1 && feed.of("notion") == 1, "each of the four triggers makes one card");
            JSONObject mail = feed.only("gmail"), dm = feed.only("slack"), meeting = feed.only("google-calendar"), page = feed.only("notion");
            check(mail.getString("id").matches("rec\\.connector\\.gmail\\.[0-9a-f]{20}") && mail.getString("schema").equals("taku.feed-card/1")
                    && mail.getJSONObject("source").getString("app").equals("Gmail") && mail.getLong("expiresAt") == now[0] + ConnectorFeed.MESSAGE_MS && !mail.getBoolean("pinned"),
                    "a card's envelope: its own ID prefix, the app, a day to live");
            JSONObject mailBody = mail.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements");
            check(mailBody.getJSONObject("title").getJSONObject("props").getString("text").equals("Quarterly report")
                    && mailBody.getJSONObject("incoming").getJSONObject("props").getString("text").equals("Numbers attached. Please review by Friday.")
                    && mailBody.getJSONObject("from").getJSONObject("props").getString("text").equals("From Ada Lovelace")
                    && mailBody.getJSONObject("header").getJSONObject("props").getString("trailing").equals("Ada Lovelace"), "an email card: subject, sender's name, the first lines as one line");
            check(mail.getJSONObject("actions").getJSONObject("open").getJSONObject("intent").getString("url").equals("https://mail.google.com/mail/#all/18f0a1b2c3d4e5f6")
                    && mail.getJSONObject("actions").getJSONObject("go").getJSONObject("intent").getString("type").equals("ask-taku")
                    && mail.getJSONObject("actions").getJSONObject("go").getJSONObject("intent").getString("prompt").contains("thread ID 18f0a1b2c3d4e5f6"), "it opens the thread, or hands it to Taku with the thread's ID");
            check(dm.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements").getJSONObject("title").getJSONObject("props").getString("text").equals("New direct message")
                    && dm.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements").getJSONObject("from").getJSONObject("props").getString("text").equals("Slack")
                    && dm.getJSONObject("actions").getJSONObject("open").getJSONObject("intent").getString("url").equals("https://slack.com/app_redirect?channel=D024BE91L&team=T0123ABCD")
                    && !dm.toString().contains("U0123ABCD"), "a direct message card: the service gives the sender only as an ID, which the card does not show");
            check(cards.item(new JSONObject().put("app", "slack").put("appName", "Slack").put("trigger", "SLACK_DIRECT_MESSAGE_RECEIVED").put("eventId", "n").put("receivedAt", now[0])
                    .put("payload", new JSONObject().put("channel", "D024BE91L").put("user_name", "Grace").put("text", "hi")), now[0]).getString("who").equals("Grace"), "a sender's name is used when an event has one");
            check(meeting.getLong("expiresAt") == calendarStart + ConnectorFeed.MEETING_AFTER_START_MS && meeting.getDouble("rank") > mail.getDouble("rank")
                    && meeting.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements").getJSONObject("detail").getJSONObject("props").getString("text").equals("Starts at 08:10 · Room 4")
                    && meeting.getJSONObject("actions").getJSONObject("open").getJSONObject("intent").getString("url").startsWith("https://calendar.google.com/"),
                    "an event card: when and where, above messages, gone half an hour after it starts");
            check(page.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements").getJSONObject("title").getJSONObject("props").getString("text").equals("New page")
                    && page.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements").getJSONObject("detail").getJSONObject("props").getString("text").equals("New page in Notion · Acme")
                    && page.getJSONObject("actions").getJSONObject("open").getJSONObject("intent").getString("url").equals("https://www.notion.so/3f1c2b6a000040008000000000000001"),
                    "a page card: the event has the page's ID and workspace only, so the link is made from the ID");
            JSONObject titled = cards.item(new JSONObject().put("app", "notion").put("appName", "Notion").put("trigger", "NOTION_PAGE_CREATED").put("eventId", "n").put("receivedAt", now[0])
                    .put("payload", new JSONObject().put("id", "page-9").put("url", "https://www.notion.so/Launch-plan-3f1c")
                            .put("properties", new JSONObject().put("Name", new JSONObject().put("type", "title").put("title", new JSONArray().put(new JSONObject().put("plain_text", "Launch plan")))))), now[0]);
            check(titled.getString("title").equals("Launch plan") && titled.getString("link").equals("https://www.notion.so/Launch-plan-3f1c"), "a title property and an address are used when an event has them");
            for (JSONObject card : feed.cards.values()) {
                JSONObject elements = card.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements"), actions = card.getJSONObject("actions");
                for (Iterator<String> names = elements.keys(); names.hasNext(); ) {
                    JSONObject element = elements.getJSONObject(names.next());
                    JSONArray children = element.getJSONArray("children");
                    for (int index = 0; index < children.length(); index++) check(elements.has(children.getString(index)), "every child of a card is one of its elements");
                    if (element.has("on")) check(actions.has(element.getJSONObject("on").getJSONObject("press").getJSONObject("params").getString("actionId")), "every button has its action");
                }
                check(card.getString("summary").length() <= 200 && card.getJSONObject("pin").getString("label").length() <= 24 && card.getJSONObject("pin").getString("detail").length() <= 32, "the Feed's text limits");
            }

            // The cards as the Home Feed's own validator reads them (src/feed/connectorFeedCards.test.ts checks this file).
            JSONArray golden = new JSONArray().put(mail).put(dm).put(meeting).put(page);
            File fixture = new File("system/agent-app/src/feed/fixtures/connectorFeedCards.json");
            if ("1".equals(System.getenv("TAKU_UPDATE_FIXTURES"))) {
                fixture.getParentFile().mkdirs();
                Files.write(fixture.toPath(), (golden.toString(2) + "\n").getBytes(StandardCharsets.UTF_8));
            }
            check(fixture.isFile() && canonical(new JSONArray(new String(Files.readAllBytes(fixture.toPath()), StandardCharsets.UTF_8))).equals(canonical(golden)),
                    "the cards match the fixture the Home Feed's validator checks (TAKU_UPDATE_FIXTURES=1 rewrites it)");

            // A later event about the same thread replaces its card; the same event again changes nothing.
            String mailId = mail.getString("id");
            now[0] += 60_000;
            long reply = gateway.event("gmail", "cr_gmail", "GMAIL_NEW_GMAIL_MESSAGE", MESSAGE, gmail("18f0a1b2c3d4e5f6", "Re: Quarterly report", "Grace Hopper <grace@example.com>", "Looks right to me."), now[0]);
            connectors.pull(event -> {});
            check(feed.of("gmail") == 1 && feed.only("gmail").getString("id").equals(mailId) && feed.only("gmail").getString("summary").startsWith("Grace Hopper: Re: Quarterly report")
                    && feed.only("gmail").getLong("createdAt") == now[0], "a reply in the thread replaces the thread's card");
            int published = feed.calls.size();
            check(cards.accept(account, new JSONObject().put("app", "gmail").put("appName", "Gmail").put("trigger", "GMAIL_NEW_GMAIL_MESSAGE").put("eventId", "wh_" + reply)
                    .put("receivedAt", now[0]).put("payload", gmail("18f0a1b2c3d4e5f6", "Re: Quarterly report", "Grace", "Looks right to me."))).equals("duplicate")
                    && feed.calls.size() == published, "an event offered twice publishes once");

            // The same event reported as starting soon again says nothing new; a moved event does.
            JSONObject soon = new JSONObject().put("app", "google-calendar").put("appName", "Google Calendar").put("trigger", "GOOGLECALENDAR_EVENT_STARTING_SOON_TRIGGER").put("receivedAt", now[0]);
            JSONObject soonData = new JSONObject().put("event_id", "evt_1").put("summary", "Design review").put("start_timestamp", calendarStart / 1000).put("location", "Room 4");
            int before = feed.calls.size();
            check(cards.accept(account, new JSONObject(soon.toString()).put("eventId", "again").put("payload", soonData)).equals("duplicate") && feed.calls.size() == before,
                    "an event reported as starting soon a second time publishes nothing (the start is read from start_timestamp too)");
            check(cards.accept(account, new JSONObject(soon.toString()).put("eventId", "moved").put("payload", new JSONObject(soonData.toString()).put("start_timestamp", calendarStart / 1000 + 300))).equals("updated")
                    && feed.only("google-calendar").getLong("expiresAt") == calendarStart + 300_000L + ConnectorFeed.MEETING_AFTER_START_MS, "an event that moved replaces its card");
            cards.accept(account, new JSONObject(soon.toString()).put("eventId", "back").put("payload", soonData));

            // What makes no card.
            String[][] none = {
                    {"GMAIL_NEW_GMAIL_MESSAGE", "filtered", gmail("18f0000000000001", "50% off", "Shop", "Sale", "INBOX", "CATEGORY_PROMOTIONS").toString()},
                    {"GMAIL_NEW_GMAIL_MESSAGE", "filtered", gmail("18f0000000000002", "Archived by a filter", "Bot", "x", "UNREAD").toString()},
                    {"GMAIL_NEW_GMAIL_MESSAGE", "one_time_code", gmail("18f0000000000003", "Your verification code is 482913", "Bank", "Do not share it.").toString()},
                    {"GMAIL_NEW_GMAIL_MESSAGE", "no_id", new JSONObject().put("subject", "No thread").toString()},
                    {"GMAIL_EMAIL_SENT_TRIGGER", "not_a_feed_trigger", gmail("18f0000000000004", "Sent", "Me", "x").toString()},
            };
            for (String[] entry : none)
                check(cards.accept(account, new JSONObject().put("app", "gmail").put("appName", "Gmail").put("trigger", entry[0]).put("eventId", "x" + entry[2].hashCode())
                        .put("receivedAt", now[0]).put("payload", new JSONObject(entry[2]))).equals(entry[1]), entry[1] + " makes no card: " + entry[2]);
            check(cards.accept(account, new JSONObject().put("app", "google-calendar").put("appName", "Google Calendar").put("trigger", "GOOGLECALENDAR_EVENT_STARTING_SOON_TRIGGER").put("eventId", "late")
                    .put("receivedAt", now[0]).put("payload", new JSONObject().put("event_id", "evt_old").put("start_time", Instant.ofEpochMilli(now[0] - 3_600_000L).toString()))).equals("expired"),
                    "an event that is already over when it is read makes no card");
            check(feed.cards.size() == 4, "none of them reached the Feed");

            // At most three cards an app: the one updated longest ago gives way.
            for (int index = 1; index <= 3; index++) {
                now[0] += 1000;
                check(cards.accept(account, new JSONObject().put("app", "gmail").put("appName", "Gmail").put("trigger", "GMAIL_NEW_GMAIL_MESSAGE").put("eventId", "more" + index)
                        .put("receivedAt", now[0]).put("payload", gmail("18f00000000000a" + index, "Thread " + index, "Ada", "text"))).equals("published"), "another thread, another card");
            }
            check(feed.of("gmail") == ConnectorFeed.PER_APP && !feed.cards.containsKey(mailId) && feed.calls.contains("retract " + mailId), "a fourth thread withdraws the oldest card");

            // The Home Feed out of reach: the card is kept and published at the next look.
            feed.unavailable = true;
            now[0] += 1000;
            check(cards.accept(account, new JSONObject().put("app", "slack").put("appName", "Slack").put("trigger", "SLACK_DIRECT_MESSAGE_RECEIVED").put("eventId", "dm2")
                    .put("receivedAt", now[0]).put("payload", new JSONObject().put("channel", "D0000000002").put("user_name", "Linus").put("text", "ping"))).equals("published")
                    && feed.of("slack") == 1, "a card the Feed could not take yet");
            JSONObject listing = connectors.control(new JSONObject().put("action", "feed"));
            check(listing.getInt("perApp") == 3 && listing.getJSONArray("triggers").length() == 4 && listing.getJSONArray("cards").length() == 7, "feed lists the tracked items");
            JSONObject newest = listing.getJSONArray("cards").getJSONObject(0);
            check(newest.getString("id").equals("slack") && newest.getString("kind").equals("message") && !newest.getBoolean("published") && newest.getString("title").isEmpty()
                    && !newest.has("text") && !newest.has("who"), "newest first, with whether it reached the Feed and never the message itself");
            feed.unavailable = false;
            connectors.tendFeed();
            check(feed.of("slack") == 2 && connectors.control(new JSONObject().put("action", "feed")).getJSONArray("cards").getJSONObject(0).getBoolean("published"), "it is published at the next look");
            feed.refuse = "INVALID_CARD";
            check(cards.accept(account, new JSONObject().put("app", "notion").put("appName", "Notion").put("trigger", "NOTION_PAGE_CREATED").put("eventId", "p2")
                    .put("receivedAt", now[0]).put("payload", new JSONObject().put("id", "page-2").put("title", "Refused"))).equals("published"), "a card the Feed refuses outright");
            feed.refuse = null;
            check(connectors.control(new JSONObject().put("action", "feed")).getJSONArray("cards").length() == 7, "is dropped, not tried forever");

            // Chinese system language.
            language[0] = "zh";
            now[0] += 1000;
            cards.accept(account, new JSONObject().put("app", "gmail").put("appName", "Gmail").put("trigger", "GMAIL_NEW_GMAIL_MESSAGE").put("eventId", "zh1")
                    .put("receivedAt", now[0]).put("payload", gmail("18f00000000000b1", "", "王小明 <wang@example.com>", "周五前请确认。")));
            JSONObject chinese = null;
            for (JSONObject card : feed.cards.values()) if (card.getString("summary").contains("（无主题）")) chinese = card;
            check(chinese != null && chinese.getJSONObject("actions").getJSONObject("go").getString("label").equals("问 Taku")
                    && chinese.getJSONObject("ui").getJSONObject("spec").getJSONObject("elements").getJSONObject("from").getJSONObject("props").getString("text").equals("来自 王小明"), "a card in Chinese");
            language[0] = "en";

            // Expiry: half an hour after the event started its card is withdrawn; messages stay their day.
            String meetingId = meeting.getString("id");
            now[0] = calendarStart + ConnectorFeed.MEETING_AFTER_START_MS - 1;
            connectors.tendFeed();
            check(feed.cards.containsKey(meetingId), "an event's card stays until then");
            now[0] += 1;
            connectors.tendFeed();
            check(!feed.cards.containsKey(meetingId) && feed.of("slack") == 2, "and is withdrawn when it expires");

            // Switching a trigger off, and disconnecting, withdraw the app's cards.
            trigger(connectors, "slack", "SLACK_DIRECT_MESSAGE_RECEIVED", false);
            check(feed.of("slack") == 0 && gateway.count("DELETE /v1/triggers/") == 1, "a trigger switched off takes its cards with it");
            check(trigger(connectors, "slack", "SLACK_DIRECT_MESSAGE_RECEIVED", false).getBoolean("enabled") == false && gateway.count("DELETE /v1/triggers/") == 1, "switching off what is off changes nothing");
            connectors.control(new JSONObject().put("action", "disconnect").put("id", "notion"));
            check(feed.of("notion") == 0, "a disconnected app's cards are withdrawn");

            // What is kept survives a restart; another account's cards are withdrawn, never shown to it.
            check(new File(directory, "feed.json").isFile() && feed.of("gmail") == 3, "the cards' items are kept");
            ConnectorFeed restarted = new ConnectorFeed(directory, feed, () -> now[0], () -> language[0], ZoneId.of("UTC"));
            check(restarted.list(account).length() == 3, "and read again after a restart");
            restarted.tend(null);
            check(feed.of("gmail") == 3, "an unknown account (signed out, offline) changes nothing");
            check(restarted.list("sub:user-2").length() == 0 && feed.cards.isEmpty(), "another account signing in withdraws the cards");
        } finally {
            gateway.server.stop(0);
            for (File file : directory.listFiles()) file.delete();
            directory.delete();
        }
        System.out.println("ConnectorFeedTest: " + checks + " checks passed");
    }

    private static boolean expects(Connectors connectors) {
        return connectors.expectsEvents();
    }
}
