package org.agentos.assistant;

import java.io.IOException;
import java.util.Locale;
import org.agentos.surfaces.SurfaceSpec;
import org.json.JSONArray;
import org.json.JSONObject;

/** Exercise the same question and approval cards as the phone against a fake broker. */
public final class AssistantRequestsTest {
    private static final String THREAD = "00000000-0000-4000-8000-000000000001";
    private static final String KEY = "00000000-0000-4000-8000-000000000002";
    private static final String PRIVATE = "hidden-transport-value";
    private static int checks;
    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }

    private static JSONObject read(boolean trusted) throws Exception {
        return AssistantRequests.execute("requests/read", new JSONObject().put("threadId", THREAD).put("key", KEY), null, trusted);
    }

    private static void refused(boolean trusted, String code) throws Exception {
        try { read(trusted); throw new AssertionError("Expected " + code); }
        catch (IOException failure) { check(code.equals(failure.getMessage()), "Expected " + code + ", got " + failure.getMessage()); }
    }

    private static JSONObject reply(boolean trusted, JSONObject response) throws Exception {
        return AssistantRequests.execute("requests/respond", new JSONObject().put("threadId", THREAD)
                .put("key", KEY).put("response", response), null, trusted);
    }

    private static void rejectReply(boolean trusted, JSONObject response, String code) throws Exception {
        try { reply(trusted, response); throw new AssertionError("Expected " + code); }
        catch (IOException failure) { check(code.equals(failure.getMessage()), "Unexpected reply error " + failure); }
    }

    private static JSONObject requestId() {
        return new JSONObject().put("threadId", THREAD).put("key", KEY);
    }

    private static void rejectOperation(String method, JSONObject input, boolean trusted, String code) throws Exception {
        try {
            AssistantRequests.execute(method, input, null, trusted);
            throw new AssertionError("Expected " + code + " for " + method);
        } catch (Exception failure) {
            check(failure instanceof IOException && code.equals(failure.getMessage()),
                    "Unexpected " + method + " error " + failure);
        }
    }

    private static void rejectImplicitDecision() throws Exception {
        rejectOperation("requests/submit", requestId().put("values", new JSONObject()), true, "INVALID_ARGUMENT");
    }

    private static void restrictPhoneCard(JSONObject response) throws Exception {
        refused(false, "SECURE_INPUT_REQUIRED");
        rejectReply(false, response, "SECURE_INPUT_REQUIRED");
        rejectOperation("requests/submit", requestId().put("values", new JSONObject()), false, "SECURE_INPUT_REQUIRED");
        rejectOperation("requests/cancel", requestId(), false, "SECURE_INPUT_REQUIRED");
        rejectImplicitDecision();
    }

    private static void trustedDecisions(JSONObject row, String decision) throws Exception {
        JSONArray pending = new JSONArray().put(row);
        JSONArray responses = new JSONArray();
        NativeClient.transport = input -> {
            if ("state".equals(input.getString("op"))) {
                check(THREAD.equals(input.getString("threadId")), "Read only the target thread");
                return new JSONObject().put("requests", pending);
            }
            check("respond".equals(input.getString("op")) && KEY.equals(input.getString("key")),
                    "Use the pending request key");
            responses.put(input.getJSONObject("response"));
            pending.remove(0);
            return new JSONObject();
        };
        JSONObject explicit = new JSONObject().put("decision", decision);
        check(reply(true, explicit).getBoolean("resolved"), "Trusted explicit decision");
        pending.put(row);
        check(AssistantRequests.execute("requests/cancel", requestId(), null, true).getBoolean("resolved"),
                "Trusted cancellation");
        check(responses.similar(new JSONArray().put(explicit).put(new JSONObject().put("decision", "cancel"))),
                "Explicit decision and cancel preserve broker payloads");
    }

    private static void askUser() throws Exception {
        JSONArray options = new JSONArray().put("Activity only").put("Stop").put("Receipts only");
        JSONObject args = new JSONObject().put("question", "Which records?").put("options", options)
                .put("returnTo", PRIVATE).put("internal", PRIVATE);
        JSONObject params = new JSONObject().put("threadId", THREAD).put("arguments", args)
                .put("reason", PRIVATE).put("command", PRIVATE).put("permissions", new JSONObject().put("x", PRIVATE));
        JSONObject row = new JSONObject().put("key", KEY).put("method", "phone/askUser").put("params", params);
        JSONArray pending = new JSONArray().put(row);
        NativeClient.transport = input -> {
            if ("state".equals(input.getString("op"))) {
                check(THREAD.equals(input.getString("threadId")), "Read only the target thread");
                return new JSONObject().put("requests", pending);
            }
            check("respond".equals(input.getString("op")) && KEY.equals(input.getString("key")), "Only explicit reply");
            check(input.getJSONObject("response").similar(new JSONObject().put("optionIndex", 1)), "Exact index only");
            pending.remove(0);
            return new JSONObject();
        };
        SurfaceSpec card = BackgroundQuestion.fromPending("phone/askUser", params, Locale.ROOT).surface("ask-" + KEY, 1);
        JSONObject form = read(true);
        check(form.getBoolean("inline") && !form.getBoolean("secure") && form.getString("kind").equals("questions"),
                "An inline question is not a generic approval");
        check(form.getJSONArray("details").similar(new JSONArray().put(card.title())), "Only the question is shown");
        check(form.getJSONArray("fields").length() == 1, "Single choice");
        JSONObject field = form.getJSONArray("fields").getJSONObject(0);
        check(field.getString("id").equals("optionIndex") && field.getString("label").equals(card.title())
                && field.getString("type").equals("integer") && field.getBoolean("required") && !field.getBoolean("secret"),
                "Explicit integer index");
        check(field.getJSONArray("options").length() == card.actions().size(), "All choices are shown");
        for (int i = 0; i < card.actions().size(); i++)
            check(field.getJSONArray("options").getString(i).equals(card.actions().get(i).label()), "Ordered label " + i);
        check(!form.toString().contains(PRIVATE), "No transport data, approval fallback or return target");
        check(!AssistantRequests.execute("requests/list", new JSONObject().put("threadId", THREAD), null, true)
                .toString().contains(card.title()), "No question in list");
        JSONObject answer = new JSONObject().put("optionIndex", 1);
        restrictPhoneCard(answer);
        for (Object value : new Object[]{-1, 3, "1", 1.0, true, JSONObject.NULL})
            rejectReply(true, new JSONObject().put("optionIndex", value), "INVALID_ARGUMENT");
        rejectReply(true, new JSONObject().put("decision", "accept"), "INVALID_ARGUMENT");
        rejectReply(true, new JSONObject().put("optionIndex", 1).put("answer", "forged"), "INVALID_ARGUMENT");
        args.put("options", new JSONArray());
        refused(true, "REQUEST_UNAVAILABLE");
        rejectReply(true, answer, "REQUEST_UNAVAILABLE");
        args.put("options", options).put("mailDetails", new JSONObject().put("body", PRIVATE));
        refused(true, "REQUEST_UNAVAILABLE");
        args.remove("mailDetails");
        args.put("isSecret", true);
        refused(true, "REQUEST_UNAVAILABLE");
        rejectReply(true, answer, "REQUEST_UNAVAILABLE");
        args.remove("isSecret");
        row.put("secure", true);
        refused(true, "REQUEST_EXPIRED");
        rejectReply(true, answer, "REQUEST_EXPIRED");
        row.remove("secure");
        params.put("connector", new JSONObject().put("target", PRIVATE));
        refused(true, "REQUEST_UNAVAILABLE");
        rejectReply(true, answer, "REQUEST_UNAVAILABLE");
        params.remove("connector");
        params.put("threadId", KEY);
        refused(true, "REQUEST_EXPIRED");
        rejectReply(true, answer, "REQUEST_EXPIRED");
        params.put("threadId", "");
        refused(true, "REQUEST_EXPIRED");
        params.put("threadId", THREAD);
        check(reply(true, answer).getBoolean("resolved") && pending.length() == 0, "Selected once");
        rejectReply(true, answer, "REQUEST_EXPIRED");
    }

    public static void main(String[] unused) throws Exception {
        JSONArray fields = new JSONArray();
        for (String style : new String[] {"field", "notice", "fact"}) {
            fields.put(new JSONObject().put("label", "Label " + style).put("style", style)
                    .put("value", style.equals("notice") ? "x".repeat(500) : "Value " + style).put("debug", PRIVATE));
        }
        JSONObject card = new JSONObject().put("title", "Identify music").put("summary", "Use a single file")
                .put("confirmLabel", "Recognize").put("fields", fields).put("internal", PRIVATE);
        JSONObject params = new JSONObject().put("threadId", THREAD).put("arguments", card).put("private", PRIVATE);
        JSONObject row = new JSONObject().put("key", KEY).put("method", "phone/confirmAction").put("params", params);
        NativeClient.transport = input -> {
            if (!"state".equals(input.getString("op")) || !THREAD.equals(input.getString("threadId")))
                throw new AssertionError("Reading a request must only read this thread");
            return new JSONObject().put("requests", new JSONArray().put(row));
        };
        SurfaceSpec ui = BackgroundQuestion.fromPending("phone/confirmAction", params, Locale.ROOT).surface("ask-" + KEY, 1);
        JSONObject form = read(true);
        JSONArray details = form.getJSONArray("details");
        check(details.length() == ui.blocks().size() + 3, "Trusted request must show the complete card");
        check(details.getString(0).equals(ui.title()) && details.getString(1).equals(ui.summary()), "Title and summary");
        for (int i = 0; i < ui.blocks().size(); i++) {
            SurfaceSpec.Block block = ui.blocks().get(i);
            check(details.getString(i + 2).equals(block.label() + "\n" + block.text()), "Ordered full field " + i);
        }
        check(details.getString(details.length() - 1).equals(ui.actions().get(0).label()), "Confirm button");
        check(form.getJSONArray("fields").length() == 0 && "action".equals(form.getString("kind")), "No new input schema");
        check(!form.toString().contains(PRIVATE), "No transport or unrecognized fields");
        restrictPhoneCard(new JSONObject().put("decision", "confirm"));
        check(!AssistantRequests.execute("requests/list", new JSONObject().put("threadId", THREAD), null, true)
                .toString().contains(ui.title()), "Listing does not read card contents");
        params.put("threadId", "");
        refused(true, "REQUEST_EXPIRED");
        params.put("threadId", THREAD);
        row.put("secure", true);
        refused(true, "REQUEST_EXPIRED");
        row.remove("secure");
        params.put("connector", new JSONObject().put("target", PRIVATE).put("arguments", PRIVATE));
        refused(false, "SECURE_INPUT_REQUIRED");
        JSONObject connector = read(true);
        check(connector.getJSONArray("details").similar(details) && !connector.toString().contains(PRIVATE),
                "Trusted connector reads the visible card only");
        fields.getJSONObject(0).put("style", "html");
        refused(true, "REQUEST_UNAVAILABLE");
        refused(false, "SECURE_INPUT_REQUIRED");
        params.remove("connector");
        params.remove("arguments");
        refused(true, "REQUEST_UNAVAILABLE");
        params.put("arguments", card);
        fields.getJSONObject(0).put("style", "field");
        trustedDecisions(row, "confirm");
        row.put("method", "phone/action/requestApproval");
        params.put("reason", "Allow once");
        NativeClient.transport = input -> {
            if (!"state".equals(input.getString("op")) || !THREAD.equals(input.getString("threadId")))
                throw new AssertionError("A blocked response must not reach the broker");
            return new JSONObject().put("requests", new JSONArray().put(row));
        };
        check(read(true).getJSONArray("details").similar(new JSONArray().put("Allow once")), "Legacy reason unchanged");
        restrictPhoneCard(new JSONObject().put("decision", "accept"));
        row.put("key", THREAD);
        refused(true, "REQUEST_EXPIRED");
        row.put("key", KEY);
        trustedDecisions(row, "accept");
        askUser();
        System.out.println("AssistantRequestsTest: " + checks + " checks passed");
    }
}
