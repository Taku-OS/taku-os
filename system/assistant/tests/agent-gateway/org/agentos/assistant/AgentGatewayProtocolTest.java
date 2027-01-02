package org.agentos.assistant;

import org.json.JSONArray;
import org.agentos.lab.SensitiveActionConfirmation;
import org.json.JSONObject;

public final class AgentGatewayProtocolTest {
    private static final String THREAD = "00000000-0000-4000-8000-000000000001";
    private static final String KEY = "00000000-0000-4000-8000-000000000002";
    private static int assertions;
    private interface Checked { void run() throws Exception; }
    private static void check(boolean value) { assertions++; if (!value) throw new AssertionError(); }
    private static void rejects(Checked check) throws Exception {
        assertions++; try { check.run(); } catch (Exception expected) { return; }
        throw new AssertionError("Expected rejection");
    }
    /** The user's tap on a schedule's card, from the gateway to the task service, which reads the same arguments back in any key order. */
    private static void scheduleGrantIsProvenOnce() throws Exception {
        JSONObject tapped = new JSONObject("{\"taskId\":\"7\",\"expectedRevision\":2,\"always\":true}");
        JSONObject received = new JSONObject("{\"always\":true,\"expectedRevision\":2,\"taskId\":\"7\"}");
        String voucher = UiConfirmationVouchers.issue(SensitiveActionConfirmation.eventGrantKey(tapped), "", "", SensitiveActionConfirmation.eventGrantDecision("confirm", tapped));
        check(consumed("confirm", received, voucher));
        check(!consumed("confirm", received, voucher));
        // A tap on "just this once" allows neither the whole schedule nor another revision or run of it.
        JSONObject once = new JSONObject("{\"taskId\":\"7\",\"expectedRevision\":2}");
        for (String other : new String[]{"{\"taskId\":\"7\",\"expectedRevision\":2,\"always\":true}", "{\"taskId\":\"7\",\"expectedRevision\":3}", "{\"taskId\":\"8\",\"expectedRevision\":2}"})
            check(!consumed("confirm", new JSONObject(other), UiConfirmationVouchers.issue(SensitiveActionConfirmation.eventGrantKey(once), "", "",
                    SensitiveActionConfirmation.eventGrantDecision("confirm", once))));
    }

    private static boolean consumed(String action, JSONObject args, String voucher) {
        return UiConfirmationVouchers.consume(SensitiveActionConfirmation.eventGrantKey(args), "", "", SensitiveActionConfirmation.eventGrantDecision(action, args), voucher);
    }

    private static void rejectsWithCode(String code, Checked check) throws Exception {
        assertions++;
        try { check.run(); }
        catch (java.io.IOException expected) {
            if (code.equals(expected.getMessage())) return;
            throw new AssertionError("Expected " + code + ", got " + expected.getMessage(), expected);
        }
        throw new AssertionError("Expected " + code);
    }
    private static void primaryReplies() throws Exception {
        JSONObject provenance = new JSONObject().put("kind", "primary-assistant-reply").put("threadId", THREAD)
                .put("turnId", "turn").put("contractHash", "a".repeat(64)).put("anchorOrdinal", 1)
                .put("anchorHash", "b".repeat(64)).put("sourceItemIds", new JSONArray().put("source-a").put("source-b"));
        JSONObject reply = new JSONObject().put("schema", "taku.main-reply/1").put("id", "reply-1").put("key", "primary-card")
                .put("revision", 3).put("readableText", "Coffee\nTotal 12.50 USD").put("provenance", provenance)
                .put("lifecycle", new JSONObject().put("phase", "completed"))
                .put("card", new JSONObject().put("request", new JSONObject().put("version", 2).put("key", "primary-card").put("mode", "card")
                        .put("title", "Coffee").put("summary", "Total 12.50 USD").put("blocks", new JSONArray()).put("actions", new JSONArray()))
                        .put("view", new JSONObject().put("catalogVersion", "taku-ui-1").put("signature", "fixture")
                                .put("metrics", new JSONObject().put("level", "primary").put("ms", 0).put("inputTokens", JSONObject.NULL).put("llmUsage", JSONObject.NULL)))
                        .put("assembly", new JSONObject()));
        reply.getJSONObject("card").getJSONObject("view").put("spec", new JSONObject().put("root", "root").put("elements", new JSONObject()
                .put("root", new JSONObject().put("type", "Card").put("props", new JSONObject().put("title", new JSONObject().put("$state", "/data/title")))
                        .put("children", new JSONArray().put("authorization")))
                .put("authorization", new JSONObject().put("type", "Text").put("props", new JSONObject().put("text", new JSONObject().put("$state", "/data/summary")))
                        .put("children", new JSONArray()))));
        JSONArray items = new JSONArray().put(new JSONObject().put("id", "source-a").put("type", "agentMessage")
                .put("replyId", "reply-1").put("text", reply.getString("readableText")))
                .put(new JSONObject().put("id", "source-b").put("type", "agentMessage").put("text", ""));
        JSONObject event = new JSONObject().put("schema", "taku.session-events/1").put("brokerEpoch", KEY).put("threadId", THREAD)
                .put("seq", 12).put("method", "session/reply").put("params", new JSONObject().put("turnId", "turn").put("reply", reply).put("items", items));
        JSONObject visible = AgentGatewayProtocol.sessionEvent(event, THREAD).getJSONObject("params");
        check(visible.length() == 3 && visible.getJSONObject("reply").similar(reply) && visible.getJSONArray("items").similar(items));
        JSONObject nativeTurn = new JSONObject().put("id", "turn").put("mainReplies", new JSONObject().put("reply-1", reply)).put("items", items);
        JSONObject nativeThread = new JSONObject().put("id", THREAD).put("turns", new JSONArray().put(nativeTurn)).put("accessToken", "private");
        JSONObject snapshot = AgentGatewayProtocol.threadView(nativeThread);
        check(!snapshot.has("accessToken") && snapshot.getJSONArray("turns").getJSONObject(0).getJSONObject("mainReplies").getJSONObject("reply-1").similar(reply));
        JSONObject terminal = new JSONObject(event.toString()).put("method", "turn/completed").put("params", new JSONObject().put("turn", nativeTurn));
        check(AgentGatewayProtocol.sessionEvent(terminal, THREAD).getJSONObject("params").getJSONObject("turn").getJSONObject("mainReplies").getJSONObject("reply-1").similar(reply));
        JSONObject baseline = new JSONObject(event.toString()).put("method", "session/snapshot").put("params", new JSONObject().put("thread", nativeThread));
        check(AgentGatewayProtocol.sessionEvent(baseline, THREAD).getJSONObject("params").getJSONObject("thread").getJSONArray("turns")
                .getJSONObject(0).getJSONObject("mainReplies").getJSONObject("reply-1").similar(reply));
        provenance.put("memoryCitations",new JSONArray().put(new JSONObject().put("id","m-confidential").put("revision",1)));
        for (JSONObject wire : java.util.List.of(event, terminal, baseline)) {
            JSONObject client = AgentGatewayProtocol.sessionEvent(wire,THREAD);
            check(!client.toString().contains("memoryCitations") && client.toString().contains("Coffee"));
        }
        check(!AgentGatewayProtocol.threadView(nativeThread).toString().contains("memoryCitations"));
        check(reply.getJSONObject("provenance").has("memoryCitations"));
        provenance.remove("memoryCitations");
        JSONObject wrong = new JSONObject(event.toString());
        wrong.getJSONObject("params").getJSONObject("reply").getJSONObject("provenance").put("turnId", "other");
        rejects(() -> AgentGatewayProtocol.sessionEvent(wrong, THREAD));
        JSONObject missingItems = new JSONObject(event.toString()); missingItems.getJSONObject("params").remove("items");
        rejects(() -> AgentGatewayProtocol.sessionEvent(missingItems, THREAD));
        JSONObject extra = new JSONObject(event.toString()); extra.getJSONObject("params").put("request", new JSONObject());
        rejects(() -> AgentGatewayProtocol.sessionEvent(extra, THREAD));
        JSONObject input = new JSONObject().put("threadId", THREAD).put("turnId", "turn").put("replyId", "reply-1");
        JSONObject canonical = new JSONObject().put("ok", true).put("threadId", THREAD).put("turnId", "turn").put("reply", reply);
        int[] reads = {0};
        AgentGatewayProtocol.NativeRead nativeRead = request -> {
            reads[0]++;
            check(request.length() == 5 && request.getString("op").equals("mainReply") && request.getString("action").equals("read"));
            check(request.getString("threadId").equals(THREAD) && request.getString("turnId").equals("turn") && request.getString("replyId").equals("reply-1"));
            return canonical;
        };
        JSONObject read = AgentGatewayProtocol.replyRead(input, nativeRead);
        check(read.getJSONObject("reply").similar(visible.getJSONObject("reply")) && reads[0] == 1);
        for (String field : new String[]{"request", "view", "limit", "action"}) {
            JSONObject invalid = new JSONObject(input.toString()).put(field, "untrusted");
            check(AgentGatewayProtocol.replyRead(invalid, nativeRead).getJSONObject("error").getString("code").equals("INVALID_ARGUMENT"));
        }
        for (JSONObject invalid : new JSONObject[]{new JSONObject(input.toString()).put("threadId", "../thread"),
                new JSONObject(input.toString()).put("turnId", 3), new JSONObject(input.toString()).put("replyId", JSONObject.NULL),
                new JSONObject(input.toString()).put("replyId", "x".repeat(161)), new JSONObject().put("threadId", THREAD)})
            check(AgentGatewayProtocol.replyRead(invalid, nativeRead).getJSONObject("error").getString("code").equals("INVALID_ARGUMENT"));
        check(reads[0] == 1);
        for (String code : new String[]{"THREAD_UNAVAILABLE", "TURN_UNAVAILABLE", "REPLY_UNAVAILABLE", "INVALID_ARGUMENT"}) {
            JSONObject error = AgentGatewayProtocol.replyReadError(code);
            check(AgentGatewayProtocol.replyRead(input, request -> error).similar(error));
        }
        check(AgentGatewayProtocol.replyRead(input, request -> {throw new java.io.IOException("socket lost");})
                .getJSONObject("error").getString("code").equals("REPLY_UNAVAILABLE"));
        check(AgentGatewayProtocol.replyRead(input, request -> {throw new java.io.IOException();})
                .getJSONObject("error").getString("code").equals("REPLY_UNAVAILABLE"));
        JSONObject summaries = AgentGatewayProtocol.replyRead(new JSONObject().put("threadId", THREAD).put("turnId", "turn"), request -> {
            check(request.length() == 4 && !request.has("replyId"));
            return new JSONObject().put("ok", true).put("threadId", THREAD).put("turnId", "turn").put("replies", new JSONArray()
                    .put(new JSONObject().put("id", "reply-1").put("readableText", "Coffee\nTotal 12.50 USD").put("hasCard", true)));
        });
        check(summaries.getJSONArray("replies").length() == 1 && !summaries.has("reply"));
        JSONObject protectedRead = new JSONObject(input.toString()).put("action", "read");
        JSONObject key = new JSONObject().put("turnId","turn").put("replyId","reply-1").put("replyRevision",4);
        JSONObject batch = new JSONObject().put("action","checkMany").put("threadId",THREAD).put("replies",new JSONArray().put(key));
        check(AgentGatewayProtocol.request("memoryCitation",batch.toString()).getJSONArray("replies").length()==1);
        rejects(() -> AgentGatewayProtocol.request("memoryCitation",batch.put("refs", new JSONArray()).toString()));
        batch.remove("refs");
        for (int i=0;i<32;i++) batch.getJSONArray("replies").put(key);
        rejects(() -> AgentGatewayProtocol.request("memoryCitation",batch.toString()));
        JSONObject reference = new JSONObject(protectedRead.toString()).put("replyRevision", 4);
        check(AgentGatewayProtocol.request("memoryCitation", reference.toString()).getInt("replyRevision") == 4);
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("memoryCitation",
                new JSONObject(reference.toString()).put("id", "unrelated").toString()));
        reference.put("action", "edit").put("index", 0);
        rejectsWithCode("INVALID_ARGUMENT", () -> AgentGatewayProtocol.request("memoryCitation", reference.toString()));
        reference.put("replacement", "I like tea.");
        check(AgentGatewayProtocol.request("memoryCitation", reference.toString()).getString("replacement").equals("I like tea."));
        for (Object invalid : new Object[]{-1, 2, 0.5, "0"}) {
            rejectsWithCode("INVALID_ARGUMENT", () -> AgentGatewayProtocol.request("memoryCitation",
                    new JSONObject(reference.toString()).put("index", invalid).toString()));
        }
        reference.put("action", "forget").remove("replacement");
        check(AgentGatewayProtocol.request("memoryCitation", reference.toString()).getInt("index") == 0);
        check(AgentGatewayProtocol.request("mainReply", protectedRead.toString()).getString("replyId").equals("reply-1"));
        rejectsWithCode("INVALID_ARGUMENT", () -> AgentGatewayProtocol.request("mainReply", new JSONObject(protectedRead.toString()).put("action", "write").toString()));
    }
    private static void cachedAndStreamedMailPrivacy() throws Exception {
        JSONObject mail = new JSONObject().put("id", "mail").put("type", "dynamicToolCall").put("tool", "mail")
                .put("arguments", new JSONObject().put("subject", "synthetic subject").put("text", "synthetic body"));
        JSONObject unrelated = new JSONObject(mail.toString()).put("id", "plugin-mail").put("namespace", "other");
        JSONObject thread = new JSONObject().put("id", THREAD).put("turns", new JSONArray().put(
                new JSONObject().put("id", "turn").put("items", new JSONArray().put(mail).put(unrelated))));
        JSONArray visible = AgentGatewayProtocol.threadView(thread).getJSONArray("turns").getJSONObject(0).getJSONArray("items");
        check(!visible.getJSONObject(0).has("arguments") && visible.getJSONObject(1).has("arguments") && mail.has("arguments"));
        JSONObject event = new JSONObject().put("schema", "taku.session-events/1").put("brokerEpoch", KEY).put("threadId", THREAD)
                .put("method", "item/started").put("seq", 1)
                .put("params", new JSONObject().put("turnId", "turn").put("item", mail));
        JSONObject shown = AgentGatewayProtocol.sessionEvent(event, THREAD).getJSONObject("params").getJSONObject("item");
        check(shown.getString("id").equals("mail") && !shown.has("arguments") && mail.has("arguments"));
    }

    private static final java.util.Set<String> LOCAL = java.util.Set.of("composer/read", "composer/write", "composer/import",
            "composer/removeAttachment", "composer/plugin/remove", "composer/quote/clear", "composer/handoff", "composer/restore",
            "composer/preserveDraft", "setMainThread", "subscribeSession", "unsubscribeSession");

    /** Every action has one lane; LOCAL is exactly the calls that never wait on the Broker. */
    private static void lanes() {
        for (String action : AgentGatewayProtocol.ACTIONS) {
            GatewayAdmission.Lane lane = AgentGatewayProtocol.lane(action);
            GatewayAdmission.Lane expected = LOCAL.contains(action) ? GatewayAdmission.Lane.LOCAL
                    : "live/calls".equals(action) ? GatewayAdmission.Lane.RESOURCE : GatewayAdmission.Lane.BROKER;
            if (lane != expected) throw new AssertionError(action + " runs in " + lane + ", expected " + expected);
            assertions++;
        }
        check(AgentGatewayProtocol.ACTIONS.containsAll(LOCAL));
        // Broker-bound reads stay in the Broker lane, however often the chat asks for them.
        for (String action : new String[]{"listThreads", "readMainThread", "resumeThread", "readSession", "getWorkspaces",
                "composer/options/read", "composer/options/write", "composer/receipt", "composer/settle", "composer/release",
                "unsubscribeMatter", "sendMessage", "steer", "composer/submit", "events", "nativeMatter", "assistInvocation", "unknown"})
            check(AgentGatewayProtocol.lane(action) == GatewayAdmission.Lane.BROKER);
        check(AgentGatewayProtocol.lane(java.util.List.of("events", KEY)) == GatewayAdmission.Lane.LOCAL);
        check(AgentGatewayProtocol.lane(java.util.List.of("result", KEY)) == GatewayAdmission.Lane.LOCAL);
        for (String resource : new String[]{"preview", "audio", "audio-transcript", "attachment", "sent", "app-icon", "media"})
            check(AgentGatewayProtocol.lane(java.util.List.of(resource, KEY)) == GatewayAdmission.Lane.RESOURCE);
        check(AgentGatewayProtocol.lane(java.util.List.of("matter-events", KEY)) == GatewayAdmission.Lane.BROKER);
        check(AgentGatewayProtocol.lane(java.util.List.of("unknown")) == GatewayAdmission.Lane.BROKER);
        check(AgentGatewayProtocol.lane(java.util.List.of()) == GatewayAdmission.Lane.BROKER);
    }

    /** resumeThread may skip its snapshot; readSession's first frame excludes refresh and statusOnly. */
    private static void openingReads() throws Exception {
        check(AgentGatewayProtocol.request("resumeThread", new JSONObject().put("threadId", THREAD).toString()).length() == 1);
        check(AgentGatewayProtocol.request("resumeThread", new JSONObject().put("threadId", THREAD).put("selectOnly", true).toString()).getBoolean("selectOnly"));
        rejects(() -> AgentGatewayProtocol.request("resumeThread", new JSONObject().put("threadId", THREAD).put("selectOnly", "true").toString()));
        rejects(() -> AgentGatewayProtocol.request("resumeThread", new JSONObject().put("threadId", THREAD).put("refresh", true).toString()));
        rejects(() -> AgentGatewayProtocol.request("markThreadRead", new JSONObject().put("threadId", THREAD).put("selectOnly", true).toString()));
        check(AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("firstFrame", true).toString()).getBoolean("firstFrame"));
        check(!AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("firstFrame", false).put("refresh", true).toString()).getBoolean("firstFrame"));
        rejectsWithCode("INVALID_FIRST_FRAME", () -> AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("firstFrame", 1).toString()));
        rejectsWithCode("INVALID_FIRST_FRAME", () -> AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("firstFrame", true).put("refresh", true).toString()));
        rejectsWithCode("INVALID_FIRST_FRAME", () -> AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("firstFrame", true).put("statusOnly", true).toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("getWorkspaces", new JSONObject().put("threadId", THREAD).put("firstFrame", true).toString()));

        JSONObject ready = new JSONObject().put("ready", true).put("activeTurnId", "turn");
        AgentGatewayProtocol.SessionState answered = AgentGatewayProtocol.sessionState(true, () -> ready);
        check(!answered.getPending() && answered.getFailure() == null && answered.getState() == ready);
        // Only a timeout of a first frame is pending; the state is not ready, so the chat never marks it read.
        AgentGatewayProtocol.SessionState slow = AgentGatewayProtocol.sessionState(true, () -> { throw new java.net.SocketTimeoutException("slow"); });
        check(slow.getPending() && !AgentGatewayProtocol.nativeView(slow.getState(), THREAD).getBoolean("ready"));
        check(AgentGatewayProtocol.NATIVE_PENDING.equals("pending"));
        AgentGatewayProtocol.SessionState broken = AgentGatewayProtocol.sessionState(true, () -> { throw new java.io.IOException("connect failed"); });
        check(!broken.getPending() && broken.getFailure() != null && !broken.getState().getBoolean("ready"));
        AgentGatewayProtocol.SessionState full = AgentGatewayProtocol.sessionState(false, () -> { throw new java.net.SocketTimeoutException("slow"); });
        check(!full.getPending() && !full.getState().getBoolean("ready"));
    }

    /** A Feed card's reply: the Taku app's page may send it; an Agent's open access may not. */
    private static void connectorReplies() throws Exception {
        String card = "rec.connector.gmail.0123456789abcdef0123";
        String handle = "ab".repeat(32);
        JSONObject reply = new JSONObject().put("id", "gmail").put("cardId", card).put("actionId", "reply").put("confirmation", handle).put("text", "Thanks, will do.")
                .put("cc", new JSONArray().put("grace@example.com"));
        JSONObject request = ConnectorsRequest.request("reply", reply, true);
        check(request.getString("action").equals("reply") && request.getString("cardId").equals(card) && request.getString("text").equals("Thanks, will do.")
                && request.getString("actionId").equals("reply") && request.getString("confirmation").equals(handle)
                && request.getJSONArray("cc").length() == 1 && !request.has("to") && !request.has("threadId"));
        // An Agent cannot send as the user confirmed: open access has no reply sheet.
        rejectsWithCode("UNSUPPORTED_CONNECTOR_ACTION", () -> ConnectorsRequest.request("reply", reply));
        for (String op : new String[] {"reply-target", "reply", "reply-resolve"})
            check(!ConnectorsRequest.OPERATIONS.contains(op) && ConnectorsRequest.PAGE_OPERATIONS.contains(op));
        // Send names the sheet it was confirmed on.
        rejectsWithCode("INVALID_ARGUMENT", () -> ConnectorsRequest.request("reply", new JSONObject(reply.toString()).put("confirmation", "shown"), true));
        JSONObject noHandle = new JSONObject(reply.toString());
        noHandle.remove("confirmation");
        rejectsWithCode("INVALID_ARGUMENT", () -> ConnectorsRequest.request("reply", noHandle, true));
        rejectsWithCode("INVALID_ARGUMENT", () -> ConnectorsRequest.request("reply", new JSONObject(reply.toString()).put("actionId", "a b"), true));
        JSONObject target = ConnectorsRequest.request("reply-target", new JSONObject().put("id", "gmail").put("cardId", card).put("actionId", "reply"), true);
        check(target.getString("action").equals("reply-target") && target.getString("actionId").equals("reply") && !target.has("text"));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> ConnectorsRequest.request("reply-target", new JSONObject().put("id", "gmail").put("cardId", card).put("actionId", "reply").put("text", "x"), true));
        JSONObject resolve = ConnectorsRequest.request("reply-resolve", new JSONObject().put("id", "gmail").put("cardId", card).put("revision", 7).put("sent", false), true);
        check(resolve.getLong("revision") == 7 && !resolve.getBoolean("sent"));
        rejectsWithCode("INVALID_ARGUMENT", () -> ConnectorsRequest.request("reply-resolve", new JSONObject().put("id", "gmail").put("cardId", card).put("revision", 0).put("sent", true), true));
        rejectsWithCode("INVALID_ARGUMENT", () -> ConnectorsRequest.request("reply-resolve", new JSONObject().put("id", "gmail").put("cardId", card).put("revision", 1.5).put("sent", true), true));
        rejectsWithCode("INVALID_ARGUMENT", () -> ConnectorsRequest.request("reply-resolve", new JSONObject().put("id", "gmail").put("cardId", card).put("revision", 3), true));
        // The thread and the recipient come from the card in the broker, never from the caller.
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> ConnectorsRequest.request("reply", new JSONObject(reply.toString()).put("to", "eve@example.com"), true));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> ConnectorsRequest.request("reply", new JSONObject(reply.toString()).put("threadId", "x"), true));
        rejectsWithCode("INVALID_ARGUMENT", () -> ConnectorsRequest.request("reply", new JSONObject(reply.toString()).put("cardId", "card-1"), true));
        rejectsWithCode("INVALID_ARGUMENT", () -> ConnectorsRequest.request("reply", new JSONObject(reply.toString()).put("text", " "), true));
        rejectsWithCode("INVALID_ARGUMENT", () -> ConnectorsRequest.request("reply", new JSONObject(reply.toString()).put("text", "a".repeat(4001)), true));
        JSONArray many = new JSONArray();
        for (int i = 0; i < 11; i++) many.put("p" + i + "@example.com");
        rejectsWithCode("INVALID_ARGUMENT", () -> ConnectorsRequest.request("reply", new JSONObject(reply.toString()).put("cc", many), true));
        rejectsWithCode("INVALID_ARGUMENT", () -> ConnectorsRequest.request("reply", new JSONObject(reply.toString()).put("cc", "grace@example.com"), true));
        // The page's other operations stay what they were.
        check(ConnectorsRequest.request("list", new JSONObject()).getString("action").equals("list"));
        // Exercise the outer gateway as well: only a reply carries text.
        for (String op : ConnectorsRequest.PAGE_OPERATIONS) {
            JSONObject input = op.equals("reply") ? new JSONObject(reply.toString()) : new JSONObject();
            if (op.equals("reply-target")) input.put("cardId", card).put("actionId", "reply");
            if (op.equals("reply-resolve")) input.put("cardId", card).put("revision", 2).put("sent", true);
            input.put("operation", op);
            if (!op.equals("list")) input.put("id", "gmail");
            if (op.equals("permit")) input.put("risk", "read").put("policy", "ask");
            if (op.equals("trigger")) input.put("trigger", "GMAIL_NEW_GMAIL_MESSAGE");
            if (op.equals("trigger") || op.equals("reminders")) input.put("enabled", true);
            JSONObject page = AgentGatewayProtocol.request("connectors", input.toString());
            check(op.equals(page.remove("operation")));
            check(op.equals(ConnectorsRequest.request(op, page, true).getString("action")));
        }
    }

    public static void main(String[] args) throws Exception {
        // The system broker's legacy endpoint must stay out of the signed UI protocol.
        for (String action : new String[]{"evaluate", "set_budget", "clear_budget"}) {
            JSONObject budget = new JSONObject().put("action", action).put("packageName", "com.instagram.android")
                    .put("permissionMode", "full").put("confirmed", true).put("dailyLimitMinutes", 1);
            rejects(() -> AgentGatewayProtocol.request("nativeContentWellbeing", budget.toString()));
        }
        cachedAndStreamedMailPrivacy();
        connectorReplies();
        lanes();
        openingReads();
        JSONArray speech = new JSONArray();
        for (int i = 0; i < 400; i++) speech.put(new JSONObject().put("role", i % 2 == 0 ? "user" : "assistant")
                .put("text", "a".repeat(150)).put("at", i));
        JSONObject callRecord = new JSONObject().put("threadId", THREAD).put("callId", KEY).put("transcript", speech);
        check(callRecord.toString().length() > 48000);
        check(AgentGatewayProtocol.request("live/saveCall", callRecord.toString()).getJSONArray("transcript").length() == 400);
        rejects(() -> AgentGatewayProtocol.request("live/calls", callRecord.toString()));
        speech.put(speech.get(0));
        rejects(() -> AgentGatewayProtocol.request("live/saveCall", callRecord.toString()));
        // BUG-0063: TAKU's conversation is one shared record; "" (no thread yet) is a value, not a missing ID.
        check(AgentGatewayProtocol.request("readMainThread", "{}").length() == 0);
        check(AgentGatewayProtocol.request("setMainThread", "{\"threadId\":\"\"}").getString("threadId").isEmpty());
        check(AgentGatewayProtocol.request("setMainThread", "{\"threadId\":\"0f0e0d0c-0b0a-4908-8706-050403020100\"}").has("threadId"));
        rejects(() -> AgentGatewayProtocol.request("setMainThread", "{\"threadId\":\"not-a-thread\"}"));
        rejects(() -> AgentGatewayProtocol.request("setMainThread", "{}"));
        rejects(() -> AgentGatewayProtocol.request("setMainThread", "{\"threadId\":\"\",\"extra\":1}"));
        rejects(() -> AgentGatewayProtocol.request("readMainThread", "{\"threadId\":\"0f0e0d0c-0b0a-4908-8706-050403020100\"}"));
        JSONObject send = new JSONObject().put("threadId", THREAD).put("requestId", KEY).put("text", "Hello");
        check(AgentGatewayProtocol.request("sendMessage", send.toString()).getString("text").equals("Hello"));
        JSONObject live = new JSONObject(send.toString()).put("taskId", "12345");
        for (String action : new String[]{"live/task-read", "live/task-replace", "live/task-cancel"}) {
            check(AgentGatewayProtocol.request(action, live.toString()).similar(live));
            for (String field : new String[]{"threadId", "taskId", "requestId", "text"}) {
                JSONObject missing = new JSONObject(live.toString()); missing.remove(field);
                rejects(() -> AgentGatewayProtocol.request(action, missing.toString()));
                JSONObject wrongType = new JSONObject(live.toString()).put(field, 12);
                rejects(() -> AgentGatewayProtocol.request(action, wrongType.toString()));
            }
            for (String field : new String[]{"turnId", "action", "permissionMode", "goalActive"})
                rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put(field, "untrusted").toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("threadId", "../thread").toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("requestId", "../receipt").toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("taskId", "../12345").toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("taskId", "1".repeat(21)).toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("text", " ").toString()));
            rejects(() -> AgentGatewayProtocol.request(action, new JSONObject(live.toString()).put("text", "x".repeat(16001)).toString()));
        }
        rejects(() -> AgentGatewayProtocol.request("rpc", "{}"));
        rejects(() -> AgentGatewayProtocol.request("sendMessage", new JSONObject(send.toString()).put("command", "sh").toString()));
        rejects(() -> AgentGatewayProtocol.request("sendMessage", new JSONObject(send.toString()).put("text", " ").toString()));
        rejects(() -> AgentGatewayProtocol.request("sendMessage", new JSONObject(send.toString()).put("threadId", "../../secret").toString()));
        rejects(() -> AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("refresh", "true").toString()));
        rejects(() -> AgentGatewayProtocol.request("openSettings", "{\"page\":\"file:///data\"}"));
        check(AgentGatewayProtocol.request("bindSystemAi", "{\"scene\":\"memory.text\",\"group\":\"memory\"}").getString("group").equals("memory"));
        rejects(() -> AgentGatewayProtocol.request("bindSystemAi", "{\"scene\":\"memory.text\",\"group\":\"memory\",\"credentials\":\"secret\"}"));
        rejects(() -> AgentGatewayProtocol.request("readSystemAi", "{\"command\":\"settings\"}"));
        check(AgentGatewayProtocol.request("openMagpieManagement", "{}").length() == 0);
        check(AgentGatewayProtocol.request("readAccount", "{}").length() == 0);
        rejects(() -> AgentGatewayProtocol.request("readAccount", "{\"refreshToken\":true}"));
        check(AgentGatewayProtocol.request("connectChatGpt", "{}").length() == 0);
        rejects(() -> AgentGatewayProtocol.request("connectChatGpt", "{\"url\":\"https://example.com\"}"));
        check(AgentGatewayProtocol.request("cancelChatGpt", "{}").length() == 0);
        check(AgentGatewayProtocol.request("readJev", "{}").length() == 0);
        check(AgentGatewayProtocol.request("enableJev", "{}").length() == 0);
        rejects(() -> AgentGatewayProtocol.request("enableJev", "{\"model\":\"x\"}"));
        check(AgentGatewayProtocol.request("connectJev", "{\"key\":\"sk-or-v1-abc\"}").getString("key").equals("sk-or-v1-abc"));
        rejects(() -> AgentGatewayProtocol.request("connectJev", "{}"));
        rejects(() -> AgentGatewayProtocol.request("connectJev", "{\"key\":\"\"}"));
        rejects(() -> AgentGatewayProtocol.request("connectJev", "{\"key\":\"k\",\"model\":\"x\"}"));
        check(AgentGatewayProtocol.request("openSettings", "{\"page\":\"account\"}").getString("page").equals("account"));
        rejectsWithCode("INVALID_SETTINGS_PAGE", () -> AgentGatewayProtocol.request("openSettings", "{\"page\":\"login\"}"));
        rejects(() -> AgentGatewayProtocol.request("openMagpieManagement", "{\"url\":\"https://example.com\"}"));
        check(AgentGatewayProtocol.request("takuAccountRead", "{}").length() == 0);
        rejects(() -> AgentGatewayProtocol.request("takuAccountRead", "{\"url\":\"https://example.com\"}"));
        check(AgentGatewayProtocol.request("takuAccountLogin", "{\"email\":\"a@taku.ai\"}").length() == 1);
        // The password only ever arrives as the secret field's descriptor.
        rejects(() -> AgentGatewayProtocol.request("takuAccountLogin", "{\"email\":\"a@taku.ai\",\"password\":\"secret\"}"));
        rejects(() -> AgentGatewayProtocol.request("takuAccountLogin", "{}"));
        check(AgentGatewayProtocol.request("takuAccountSendCode", "{\"email\":\"a@taku.ai\"}").length() == 1);
        rejects(() -> AgentGatewayProtocol.request("takuAccountSendCode", "{}"));
        check(AgentGatewayProtocol.request("takuAccountCodeLogin", "{\"email\":\"a@taku.ai\",\"code\":\"123456\"}").length() == 2);
        rejects(() -> AgentGatewayProtocol.request("takuAccountCodeLogin", "{\"email\":\"a@taku.ai\"}"));
        rejects(() -> AgentGatewayProtocol.request("takuAccountCodeLogin", "{\"email\":\"a@taku.ai\",\"code\":\"1\",\"password\":\"x\"}"));
        check(AgentGatewayProtocol.request("takuAccountGoogle", "{}").length() == 0);
        check(AgentGatewayProtocol.request("takuAccountGoogle", "{\"fromConnectors\":true}").getBoolean("fromConnectors"));
        rejects(() -> AgentGatewayProtocol.request("takuAccountGoogle", "{\"fromConnectors\":\"true\"}"));
        rejects(() -> AgentGatewayProtocol.request("takuAccountGoogle", "{\"redirectUri\":\"https://example.com\"}"));
        check(AgentGatewayProtocol.request("takuAccountCancel", "{}").length() == 0);
        check(AgentGatewayProtocol.request("takuAccountClearExpired", "{}").length() == 0);
        check(AgentGatewayProtocol.request("takuAccountRefresh", "{}").length() == 0);
        rejects(() -> AgentGatewayProtocol.request("takuAccountRefresh", "{\"password\":\"secret\"}"));
        check(AgentGatewayProtocol.request("takuAccountLogout", "{}").length() == 0);
        rejects(() -> AgentGatewayProtocol.request("takuAccountLogout", "{\"command\":\"sh\"}"));
        rejectsWithCode("UNSUPPORTED_PLUGIN_OPERATION", () -> AgentGatewayProtocol.request("pluginManager", "{\"operation\":\"rpc\"}"));
        rejectsWithCode("INVALID_argument", () -> AgentGatewayProtocol.request("pluginManager", "{\"operation\":\"show\",\"argument\":\"\"}"));
        rejectsWithCode("INVALID_name", () -> AgentGatewayProtocol.request("pluginManager", "{\"operation\":\"call-tool\",\"name\":false}"));
        rejectsWithCode("INVALID_arguments", () -> AgentGatewayProtocol.request("pluginManager", "{\"operation\":\"call-tool\",\"arguments\":[]}"));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("pluginManager", "{\"operation\":\"ping\",\"command\":\"sh\"}"));
        // The Proactivity page's view of the event bus: the GUI operations only, `args` left to the task service.
        for (String operation : new String[]{"status", "list", "set", "delete", "authorize", "proposals", "confirm", "decline", "acknowledge", "log"})
            check(AgentGatewayProtocol.request("events", new JSONObject().put("operation", operation).put("args", new JSONObject()).toString()).getString("operation").equals(operation));
        JSONObject binding = AgentGatewayProtocol.request("events", new JSONObject().put("operation", "set").put("args", new JSONObject()
                .put("threadId", THREAD).put("source", "calendar").put("matchKey", "*").put("doNotDisturb", JSONObject.NULL)).toString()).getJSONObject("args");
        check(binding.getString("source").equals("calendar") && binding.has("doNotDisturb") && binding.isNull("doNotDisturb"));
        // Producing events, purging a conversation and the buffer stay with the Agent interface.
        for (String operation : new String[]{"publish", "purge", "buffer", "clearBuffer", "rpc", "wait"})
            rejectsWithCode("UNSUPPORTED_EVENT_OPERATION", () -> AgentGatewayProtocol.request("events", new JSONObject().put("operation", operation).put("args", new JSONObject()).toString()));
        scheduleGrantIsProvenOnce();
        // A request can never name the native operation or its action itself, or bring its own proof of a tap.
        for (String key : new String[]{"op", "action", "uiVoucher"})
            rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("events", new JSONObject().put("operation", "list").put("args", new JSONObject().put(key, "appPermissions")).toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("events", "{\"operation\":\"list\",\"args\":{},\"threadId\":\"" + THREAD + "\"}"));
        rejectsWithCode("INVALID_operation", () -> AgentGatewayProtocol.request("events", "{\"operation\":7,\"args\":{}}"));
        rejects(() -> AgentGatewayProtocol.request("events", "{\"operation\":\"list\"}"));
        // The chat's figurine card names one generated figurine package and nothing else.
        String figurine = "org.agentos.localapp.figurine.f0123456789abcdef0123456789abcdef";
        for (String action : new String[]{"figurine/read", "figurine/view"}) {
            check(AgentGatewayProtocol.request(action, new JSONObject().put("package", figurine).toString()).getString("package").equals(figurine));
            rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request(action,
                    new JSONObject().put("package", figurine).put("apk", "/data/local/tmp/other.apk").toString()));
            rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request(action,
                    new JSONObject().put("package", figurine).put("owner", "thread-1").toString()));
            for (Object name : new Object[]{"org.agentos.localapp.menu.m0123456789abcdef0123456789abcdef", figurine.toUpperCase(java.util.Locale.ROOT),
                    figurine + "0", "../" + figurine, "com.android.settings", 7})
                rejectsWithCode("INVALID_FIGURINE_PACKAGE", () -> AgentGatewayProtocol.request(action, new JSONObject().put("package", name).toString()));
            rejectsWithCode("INVALID_FIGURINE_PACKAGE", () -> AgentGatewayProtocol.request(action, "{}"));
            rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request(action,
                    new JSONObject().put("package", figurine).put("claim", true).toString()));
        }
        // Home asks where the island stands with the figurine, and may claim it with a boolean, nothing else.
        check(AgentGatewayProtocol.request("figurine/island", new JSONObject().put("package", figurine).toString()).getString("package").equals(figurine));
        check(AgentGatewayProtocol.request("figurine/island", new JSONObject().put("package", figurine).put("claim", true).toString()).getBoolean("claim"));
        for (Object claim : new Object[]{"true", 1, JSONObject.NULL})
            rejectsWithCode("INVALID_ARGUMENT", () -> AgentGatewayProtocol.request("figurine/island",
                    new JSONObject().put("package", figurine).put("claim", claim).toString()));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("figurine/island",
                new JSONObject().put("package", figurine).put("claim", true).put("owner", "thread-1").toString()));
        rejectsWithCode("INVALID_FIGURINE_PACKAGE", () -> AgentGatewayProtocol.request("figurine/island", "{\"claim\":true}"));
        // nativeFigurineDelivery: ready only when the chat passes the client rules and declares the figurine receipt.
        JSONObject delivered = AgentGatewayProtocol.figurineDelivery(null, "taku-menu-app\n taku-figurine-app ", null);
        check(delivered.similar(new JSONObject().put("ready", true).put("contractVersion", 1)
                .put("actions", new org.json.JSONArray().put("figurine/read").put("figurine/view").put("figurine/island")).put("chatCard", true)));
        check(AgentGatewayProtocol.ACTIONS.containsAll(AgentGatewayProtocol.FIGURINE_ACTIONS));
        for (String receipts : new String[]{null, "", "taku-menu-app", "taku-figurine-apps", "taku-figurine-app,taku-menu-app"}) {
            JSONObject undeclared = AgentGatewayProtocol.figurineDelivery(null, receipts, null);
            check(!undeclared.getBoolean("ready") && !undeclared.getBoolean("chatCard") && "CHAT_CARD_UNSUPPORTED".equals(undeclared.getString("reason")));
        }
        for (String problem : new String[]{"CHAT_NOT_INSTALLED", "CHAT_DISABLED", "CHAT_UNTRUSTED", "CHAT_UNAUTHORIZED"}) {
            JSONObject refused = AgentGatewayProtocol.figurineDelivery(problem, "taku-figurine-app", null);
            check(!refused.getBoolean("ready") && !refused.getBoolean("chatCard") && problem.equals(refused.getString("reason")));
        }
        JSONObject locked = AgentGatewayProtocol.figurineDelivery(null, "taku-figurine-app", "USER_LOCKED");
        check(!locked.getBoolean("ready") && locked.getBoolean("chatCard") && "USER_LOCKED".equals(locked.getString("reason")));
        rejects(() -> AgentGatewayProtocol.request("events", "{\"operation\":\"list\",\"args\":[]}"));
        rejectsWithCode("UNSUPPORTED_ACTION", () -> AgentGatewayProtocol.request("events/list", "{}"));
        check(AgentGatewayProtocol.request("reorderSystemAi", "{\"group\":\"memory\",\"members\":[\"a\",\"b\"]}").getJSONArray("members").length()==2);
        rejects(() -> AgentGatewayProtocol.request("steer", new JSONObject().put("threadId", THREAD)
                .put("expectedTurnId", "turn-1").put("text", "extra").toString()));
        // CON-518: sameTurn (optional boolean) limits a steer to its expected turn, with no publish-after-turn fallback.
        check(AgentGatewayProtocol.request("steer", new JSONObject().put("threadId", THREAD).put("expectedTurnId", "turn-1")
                .put("text", "extra").put("requestId", THREAD).put("sameTurn", true).toString()).getBoolean("sameTurn"));
        rejectsWithCode("INVALID_ARGUMENT", () -> AgentGatewayProtocol.request("steer", new JSONObject().put("threadId", THREAD)
                .put("expectedTurnId", "turn-1").put("text", "extra").put("requestId", THREAD).put("sameTurn", "yes").toString()));
        rejects(() -> AgentGatewayProtocol.request("cancelQueued", new JSONObject().put("threadId", THREAD)
                .put("taskId", "../ready").toString()));
        check(AgentGatewayProtocol.request("cancelQueued", new JSONObject().put("threadId", THREAD)
                .put("taskId", "12345").toString()).getString("taskId").equals("12345"));
        for (String scope : new String[]{"taku.control", "taku.root", "memory.read", "memory.write"}) {
            JSONObject grant = new JSONObject().put("packageName", "org.agentos.permissionprobe.control")
                    .put("scope", scope).put("allowed", true);
            check(AgentGatewayProtocol.request("setAppPermissionScope", grant.toString()).similar(grant));
        }
        JSONObject threadWorkspaces = new JSONObject().put("threadId", THREAD);
        JSONObject homeWorkspaces = new JSONObject().put("scope", "home");
        check(AgentGatewayProtocol.request("getWorkspaces", threadWorkspaces.toString()).similar(threadWorkspaces));
        check(AgentGatewayProtocol.request("getWorkspaces", homeWorkspaces.toString()).similar(homeWorkspaces));
        rejects(() -> AgentGatewayProtocol.request("getWorkspaces", "{}"));
        rejectsWithCode("UNSUPPORTED_PARAMETER", () -> AgentGatewayProtocol.request("getWorkspaces",
                new JSONObject().put("scope", "home").put("threadId", THREAD).toString()));
        for (Object scope : new Object[]{"desktop", "", true, JSONObject.NULL}) {
            rejectsWithCode("INVALID_WORKSPACE_SCOPE", () -> AgentGatewayProtocol.request("getWorkspaces",
                    new JSONObject().put("scope", scope).toString()));
        }
        rejects(() -> AgentGatewayProtocol.request("openWorkspace", new JSONObject().put("threadId", THREAD)
                .put("screenKey", "default").put("generation", KEY).toString()));
        JSONObject workspaceLease = new JSONObject().put("threadId", THREAD)
                .put("screenKey", "task-0123456789abcdef0123").put("generation", KEY);
        check(AgentGatewayProtocol.request("openWorkspace", workspaceLease.toString()).similar(workspaceLease));
        JSONObject homeWorkspace = new JSONObject(workspaceLease.toString()).put("source", "home");
        check(AgentGatewayProtocol.request("openWorkspace", homeWorkspace.toString()).similar(homeWorkspace));
        for (Object source : new Object[]{"session", "", true, JSONObject.NULL}) {
            homeWorkspace.put("source", source);
            rejectsWithCode("INVALID_WORKSPACE_SOURCE",
                    () -> AgentGatewayProtocol.request("openWorkspace", homeWorkspace.toString()));
        }
        JSONObject question = new JSONObject().put("key", KEY).put("method", "phone/confirmAction")
                .put("params", new JSONObject().put("threadId", THREAD));
        JSONObject auth = new JSONObject().put("key", "auth").put("method", "account/chatgptAuthTokens/refresh")
                .put("params", new JSONObject().put("threadId", THREAD).put("accessToken", "sensitive"));
        JSONObject other = new JSONObject(question.toString()); other.getJSONObject("params").put("threadId", KEY);
        JSONObject state = new JSONObject().put("ready", true).put("requests", new JSONArray().put(question).put(auth).put(other))
                .put("credentials", new JSONObject().put("accessToken", "sensitive"));
        JSONObject view = AgentGatewayProtocol.nativeView(state, THREAD);
        check(view.getJSONArray("requests").length() == 1);
        check(view.getInt("unsupportedRequestCount") == 1);
        check(!view.has("credentials"));
        check(AgentGatewayProtocol.pending(state, THREAD, KEY).getString("method").equals("phone/confirmAction"));
        rejects(() -> AgentGatewayProtocol.pending(state, KEY, "auth"));
        rejects(() -> AgentGatewayProtocol.pending(state, THREAD, "auth"));
        JSONObject cleaned = (JSONObject) AgentGatewayProtocol.clean(new JSONObject().put("text", "ordinary conversation")
                .put("nested", new JSONObject().put("AccessToken", "secret").put("api_key", "secret").put("value", 1)), 0);
        check(cleaned.getJSONObject("nested").length() == 1);
        check(cleaned.getString("text").equals("ordinary conversation"));
        for (String code : new String[]{"RUNTIME_NOT_INSTALLED", "RUNTIME_NOT_FOUND", "RUNTIME_UNAVAILABLE", "BACKGROUND_FAILED"}) {
            JSONObject task = (JSONObject) AgentGatewayProtocol.clean(new JSONObject().put("state", "failed").put("messageCode", code), 0);
            check(task.getString("messageCode").equals(code));
        }
        JSONObject secretQuestion = new JSONObject().put("key", KEY).put("method", "item/tool/requestUserInput")
                .put("params", new JSONObject().put("threadId", THREAD).put("questions", new JSONArray()
                        .put(new JSONObject().put("id", "secret").put("isSecret", true))));
        JSONObject secretState = new JSONObject().put("requests", new JSONArray().put(secretQuestion));
        check(AgentGatewayProtocol.nativeView(secretState, THREAD).getJSONArray("requests").length() == 0);
        rejects(() -> AgentGatewayProtocol.pending(secretState, THREAD, KEY));
        check(((JSONObject) AgentGatewayProtocol.clean(new JSONObject().put("access_token", "secret"), 0)).length() == 0);
        JSONObject globalAuth = new JSONObject(auth.toString()); globalAuth.getJSONObject("params").remove("threadId");
        JSONObject globalView = AgentGatewayProtocol.nativeView(new JSONObject().put("requests", new JSONArray().put(globalAuth)), THREAD);
        check(globalView.getInt("unsupportedRequestCount") == 1 && globalView.getJSONArray("requests").length() == 0);
        JSONObject subscribe = new JSONObject().put("threadId", THREAD).put("brokerEpoch", KEY).put("afterSeq", 12);
        check(AgentGatewayProtocol.request("subscribeSession", subscribe.toString()).getLong("afterSeq") == 12);
        rejects(() -> AgentGatewayProtocol.request("subscribeSession", new JSONObject(subscribe.toString()).put("afterSeq", -1).toString()));
        rejects(() -> AgentGatewayProtocol.request("subscribeSession", new JSONObject(subscribe.toString()).put("afterSeq", "12").toString()));
        rejects(() -> AgentGatewayProtocol.request("subscribeSession", new JSONObject(subscribe.toString()).put("afterSeq", 1.5).toString()));
        rejects(() -> AgentGatewayProtocol.request("subscribeSession", new JSONObject().put("threadId", THREAD).put("afterSeq", 1).toString()));
        rejects(() -> AgentGatewayProtocol.request("subscribeSession", new JSONObject(subscribe.toString()).put("method", "account/read").toString()));
        check(AgentGatewayProtocol.request("unsubscribeSession", new JSONObject().put("subscriptionId", KEY).toString()).getString("subscriptionId").equals(KEY));
        check(AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("statusOnly", true).toString()).getBoolean("statusOnly"));
        rejects(() -> AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("statusOnly", true).put("refresh", true).toString()));
        // `live:true` marks Live Talk's reads (locked-reads setting); only a boolean is accepted.
        check(AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("refresh", true).put("live", true).toString()).getBoolean("live"));
        check(AgentGatewayProtocol.request("readTaskDetail", new JSONObject().put("taskId", "42").put("live", true).toString()).getBoolean("live"));
        rejects(() -> AgentGatewayProtocol.request("readSession", new JSONObject().put("threadId", THREAD).put("live", "true").toString()));
        rejects(() -> AgentGatewayProtocol.request("readTaskDetail", new JSONObject().put("taskId", "42").put("live", 1).toString()));
        rejects(() -> AgentGatewayProtocol.request("readTaskDetail", new JSONObject().put("taskId", "42").put("locked", true).toString()));
        JSONObject delta = new JSONObject().put("schema", "taku.session-events/1").put("brokerEpoch", KEY).put("threadId", THREAD)
                .put("seq", 1).put("method", "item/agentMessage/delta").put("params", new JSONObject().put("turnId", "turn")
                        .put("itemId", "item").put("delta", "中文🙂").put("authorization", "secret").put("extra", "private"));
        String typed = "Notes\n\n[taku.menu-context/1]\nmy own words";
        for (String key : new String[]{"threadName", "name"}) {
            JSONObject rename = new JSONObject(delta.toString()).put("method", "thread/name/updated")
                    .put("params", new JSONObject().put(key, "Lunch\n\n[taku.menu-co"));
            check(AgentGatewayProtocol.sessionEvent(rename, THREAD).getJSONObject("params").getString(key).equals("Lunch"));
            rename.getJSONObject("params").put(key, typed);
            check(AgentGatewayProtocol.sessionEvent(rename, THREAD).getJSONObject("params").getString(key).equals(typed));
        }
        JSONObject visibleDelta = AgentGatewayProtocol.sessionEvent(delta, THREAD);
        check(visibleDelta.getJSONObject("params").length() == 3 && visibleDelta.getJSONObject("params").getString("delta").equals("中文🙂"));
        rejects(() -> AgentGatewayProtocol.sessionEvent(delta, KEY));
        rejects(() -> AgentGatewayProtocol.sessionEvent(new JSONObject(delta.toString()).put("method", "account/updated"), THREAD));
        // A public reasoning summary streams by its own event; raw reasoning content has none.
        JSONObject thought = new JSONObject(delta.toString()).put("method", "item/reasoning/summaryTextDelta").put("params", new JSONObject().put("turnId", "turn")
                .put("itemId", "rs_1").put("summaryIndex", 1).put("delta", "**Weighing** 中文🙂").put("threadId", THREAD).put("extra", "private"));
        JSONObject visibleThought = AgentGatewayProtocol.sessionEvent(thought, THREAD).getJSONObject("params");
        check(visibleThought.length() == 4 && visibleThought.getString("delta").equals("**Weighing** 中文🙂") && visibleThought.getInt("summaryIndex") == 1
                && visibleThought.getString("itemId").equals("rs_1"));
        rejects(() -> AgentGatewayProtocol.sessionEvent(new JSONObject(thought.toString()).put("method", "item/reasoning/textDelta"), THREAD));
        rejects(() -> AgentGatewayProtocol.sessionEvent(new JSONObject(thought.toString()).put("method", "item/reasoning/summaryPartAdded"), THREAD));
        JSONObject thinking = new JSONObject(delta.toString()).put("method", "item/completed").put("params", new JSONObject().put("turnId", "turn").put("completedAtMs", 22_500)
                .put("item", new JSONObject().put("id", "rs_1").put("type", "reasoning").put("summary", new JSONArray().put("Final thought")).put("durationMs", 21_500)));
        JSONObject visibleThinking = AgentGatewayProtocol.sessionEvent(thinking, THREAD).getJSONObject("params");
        check(visibleThinking.length() == 2 && visibleThinking.getJSONObject("item").getJSONArray("summary").getString(0).equals("Final thought")
                && visibleThinking.getJSONObject("item").getInt("durationMs") == 21_500);
        JSONObject streamSnapshot = new JSONObject(delta.toString()).put("method", "session/snapshot").put("params", new JSONObject().put("thread",
                new JSONObject().put("id", THREAD).put("turns", new JSONArray()).put("accessToken", "secret")));
        check(!AgentGatewayProtocol.sessionEvent(streamSnapshot, THREAD).getJSONObject("params").getJSONObject("thread").has("accessToken"));
        rejects(() -> AgentGatewayProtocol.sessionEvent(new JSONObject(streamSnapshot.toString()).put("params", new JSONObject().put("thread", new JSONObject().put("id", KEY))), THREAD));
        // Generated UI: bounded Jev questions, a larger fence only for the catalog prompt and saved layouts.
        JSONObject uiQuestion = new JSONObject().put("type", "choice").put("instructions", "Pick the root").put("criteria", new JSONObject().put("card", "A card"));
        JSONObject decide = new JSONObject().put("state", new JSONObject()).put("questions", new JSONObject().put("root", uiQuestion));
        check(AgentGatewayProtocol.request("decide", decide.toString()).has("questions"));
        rejects(() -> AgentGatewayProtocol.request("decide", new JSONObject(decide.toString()).put("questions", new JSONObject()).toString()));
        JSONObject manyOptions = new JSONObject();
        for (int i = 0; i < 241; i++) manyOptions.put("option_" + i, "Option " + i);
        check(AgentGatewayProtocol.request("decide", new JSONObject(decide.toString()).put("questions", new JSONObject()
                .put("reaction", new JSONObject(uiQuestion.toString()).put("criteria", manyOptions))).toString()).has("questions"));
        rejects(() -> AgentGatewayProtocol.request("decide", new JSONObject(decide.toString()).put("questions", new JSONObject()
                .put("root", new JSONObject(uiQuestion.toString()).put("criteria", new JSONObject()))).toString()));
        rejects(() -> AgentGatewayProtocol.request("decide", new JSONObject(decide.toString()).put("questions", new JSONObject().put("root", new JSONObject(uiQuestion.toString()).put("type", "noul"))).toString()));
        rejects(() -> AgentGatewayProtocol.request("decide", new JSONObject(decide.toString()).put("model", "other").toString()));
        JSONObject generate = new JSONObject().put("requestId", KEY).put("instructions", "x".repeat(70_000)).put("prompt", "Water tracker").put("catalogVersion", "taku-ui-1");
        rejects(() -> AgentGatewayProtocol.request("generateUi", generate.toString()));
        check(AgentGatewayProtocol.request("generateUi", new JSONObject(generate.toString()).put("instructions", "x".repeat(59_000)).toString()).has("prompt"));
        rejects(() -> AgentGatewayProtocol.request("generateUi", new JSONObject(generate.toString()).put("instructions", "x").put("catalogVersion", "../v").toString()));
        JSONObject pin = new JSONObject().put("source",new JSONObject().put("kind","matter").put("matterId",THREAD+"/coffee-weekday")).put("requestId",KEY);
        check(PanelProtocol.parse("panels/pin",pin).getJSONObject("source").getString("matterId").equals(THREAD+"/coffee-weekday"));
        rejects(() -> PanelProtocol.parse("panels/pin",new JSONObject(pin.toString()).put("request",new JSONObject())));
        rejects(() -> PanelProtocol.parse("panels/pin",new JSONObject(pin.toString()).put("source",new JSONObject().put("kind","matter").put("matterId",THREAD+"/../escape"))));
        rejects(() -> AgentGatewayProtocol.request("sendMessage", new JSONObject(send.toString()).put("text", "x".repeat(60_000)).toString()));
        check(PanelProtocol.parse("panels/list",new JSONObject().put("cursor",JSONObject.NULL)).length()==1);
        check(PanelProtocol.INSTANCE.describe().getString("version").equals("taku.panels/1"));
        for(Object limit:new Object[]{0,101,1.5,"2"})rejects(()->PanelProtocol.parse("panels/list",new JSONObject().put("limit",limit)));
        rejects(()->PanelProtocol.parse("panels/rename",new JSONObject().put("panelId",THREAD).put("requestId",KEY).put("expectedMetadataRevision",-1).put("title","name")));
        check(PanelProtocol.parse("panels/rename",new JSONObject().put("panelId",THREAD).put("requestId",KEY).put("expectedMetadataRevision",0).put("title","  "+"𐐀".repeat(120)+"  ")).getString("title").codePointCount(0,240)==120);
        primaryReplies();
        System.out.println("AgentGatewayProtocolTest: " + assertions + " assertions passed");
    }
}
