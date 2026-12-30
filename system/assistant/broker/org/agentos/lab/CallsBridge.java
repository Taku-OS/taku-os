package org.agentos.lab;

import java.io.IOException;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** On-device call-log operations; dial preparation always has its own native approval. */
final class CallsBridge {
    private static final Set<String> READS = Set.of("list", "list_missed", "get");
    record Approval(JSONObject arguments, JSONArray details) {}
    static boolean requiresVoucher(JSONObject args) { return args != null && "place_call".equals(args.optString("action")); }
    private static final String DIAL_NOTICE = "Open dialer prefilled with this number (will not auto-call)";

    static boolean observation(JSONObject args) {
        return args != null && READS.contains(args.optString("action"));
    }

    static boolean requiresApproval(JSONObject args) {
        return args != null && Set.of("dial_prepare", "place_call").contains(args.optString("action"));
    }

    static String approvalReason(JSONObject args) {
        return requiresVoucher(args) ? "Place a real phone call now? Carrier charges may apply." : requiresApproval(args) ? "Allow opening the dialer with this number? This will not place a call."
                : "Allow marking these call-log entries as read?";
    }

    static Approval prepareApproval(JSONObject args) throws Exception {
        if (!requiresVoucher(args)) return new Approval(new JSONObject(args.toString()), approvalDetails(args));
        for (var keys = args.keys(); keys.hasNext();) if (!Set.of("action", "callId", "number").contains(keys.next())) throw new IOException("INVALID_ARGUMENT");
        if (args.has("callId") == args.has("number")) throw new IOException("INVALID_DIAL_TARGET");
        JSONObject request = new JSONObject(args.toString()); request.remove("action");
        JSONObject resolved = callProvider("resolve_call", request);
        String number = resolved.getString("number"), name = resolved.getString("contactName");
        try { SensitiveActionConfirmation.callPlaceDecision(number, name); }
        catch (IllegalArgumentException invalid) { throw new IOException(invalid.getMessage()); }
        JSONObject frozen = new JSONObject().put("action", "place_call").put("number", number).put("contactName", name);
        JSONArray details = new JSONArray().put("Contact: " + (name.isBlank() ? "Unknown contact" : name))
                .put("Number: " + resolved.getString("numberMasked"));
        return new Approval(frozen, details);
    }

    static JSONArray approvalDetails(JSONObject args) throws Exception {
        if (requiresVoucher(args)) return prepareApproval(args).details();
        JSONArray details = new JSONArray();
        if (!requiresApproval(args)) {
            details.put("Mark read and clear the new flag for call IDs: "
                    + (args.has("callId") ? args.opt("callId") : args.opt("callIds")));
            return details;
        }
        if (args.has("callId") == args.has("number")) throw new IOException("INVALID_DIAL_TARGET");
        if (args.has("callId")) {
            Object id = args.opt("callId");
            if (!(id instanceof Integer || id instanceof Long) || ((Number) id).longValue() <= 0)
                throw new IOException("INVALID_CALL_ID");
            JSONObject call;
            try { call = callProvider("get", new JSONObject().put("callId", id)); }
            catch (IOException error) { throw error; }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("CALLS_PROVIDER_UNAVAILABLE", interrupted);
            } catch (Exception unavailable) { throw new IOException("CALLS_PROVIDER_UNAVAILABLE", unavailable); }
            if (!"allowed".equals(call.optString("presentation")) || call.optString("numberSuffix").isEmpty())
                throw new IOException("CALL_NUMBER_UNAVAILABLE");
            details.put("Call #" + id + "\nContact: " + approvalText(call.optString("contactName"))
                    + "\nNumber ending: " + call.getString("numberSuffix"));
        } else {
            if (!(args.opt("number") instanceof String number) || number.length() > 128)
                throw new IOException("INVALID_PHONE_NUMBER");
            String digits = number.replaceAll("[^0-9]", "");
            if (digits.isEmpty()) throw new IOException("INVALID_PHONE_NUMBER");
            details.put("Provided number ending: " + digits.substring(Math.max(0, digits.length() - 4)));
        }
        return details.put(DIAL_NOTICE);
    }

    private static String approvalText(String value) {
        String clean = value.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ");
        return clean.isBlank() ? "Unknown contact" : clean.substring(0, Math.min(200, clean.length()));
    }

    static JSONObject control(JSONObject input) throws Exception { return control(input, null); }
    static JSONObject control(JSONObject input, JSONObject confirmation) throws Exception {
        if (input == null) throw new IOException("CALLS_ACTION_UNSUPPORTED");
        JSONObject args = new JSONObject(input.toString());
        String action = args.optString("action");
        if (!READS.contains(action) && !Set.of("mark_read", "dial_prepare", "place_call").contains(action))
            throw new IOException("CALLS_ACTION_UNSUPPORTED");
        args.remove("action"); args.remove("confirmation");
        if (action.equals("place_call")) {
            if (confirmation == null || confirmation.optString("voucher").isEmpty() || args.has("callId")
                    || !(args.opt("number") instanceof String) || !(args.opt("contactName") instanceof String)) throw new IOException("CALLS_CONFIRMATION_REQUIRED");
            for (var keys = args.keys(); keys.hasNext();) if (!Set.of("number", "contactName").contains(keys.next())) throw new IOException("INVALID_ARGUMENT");
            args.put("confirmation", new JSONObject(confirmation.toString()));
        }
        return callProvider(action, args);
    }

    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(PhoneAppCatalog.currentUser()),
                "--uri", "content://org.agentos.assistant.calls", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("CALLS_PROVIDER_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "CALLS_PROVIDER_ERROR"));
        return envelope.getJSONObject("result");
    }

    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject()
                .put("action", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"list", "list_missed", "get", "mark_read", "dial_prepare", "place_call"})))
                .put("type", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"all", "missed", "incoming", "outgoing", "rejected", "blocked"})))
                .put("preset", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"today", "yesterday", "last_7_days"})))
                .put("query", new JSONObject().put("type", "string").put("maxLength", 256))
                .put("number", PhoneNativeTools.string(128));
        for (String key : new String[]{"from", "to", "callId", "limit", "offset"}) {
            JSONObject field = new JSONObject().put("type", "integer");
            if (key.equals("callId") || key.equals("limit")) field.put("minimum", 1);
            if (key.equals("limit")) field.put("maximum", 50).put("default", 20);
            if (key.equals("offset")) field.put("minimum", 0).put("maximum", Integer.MAX_VALUE).put("default", 0);
            fields.put(key, field);
        }
        fields.put("callIds", new JSONObject().put("type", "array").put("minItems", 1).put("maxItems", 50)
                .put("items", new JSONObject().put("type", "integer").put("minimum", 1)));
        for (String key : new String[]{"unreadOnly", "includeRawNumber"})
            fields.put(key, new JSONObject().put("type", "boolean").put("default", false));
        return new JSONObject().put("type", "function").put("name", "calls")
                .put("description", "Read the authoritative on-device call log. Always use this tool for missed calls and call history; never screenshot or scroll the Dialer. list defaults to all call types today; list_missed forces missed, including read and unread calls (not rejected or blocked). Use preset today/yesterday/last_7_days in the device timezone, or from/to epoch milliseconds [from,to), max 366 days, never both. last_7_days includes today. Optional query matches contact name or number; unreadOnly defaults false, limit 20 (max 50), offset 0. items preserve individual calls; summary groups this page's missed calls by full caller identity, most recent first. nextOffset is null at the end. Numbers are masked unless includeRawNumber is explicitly true; prefer callId to keep raw numbers on-device. get needs callId. mark_read needs callId or callIds (1..50) and verifies IS_READ=1, NEW=0; asks in ask mode. dial_prepare needs callId or number, always asks for approval, and only opens ACTION_DIAL prefilled: it never places a call. place_call takes exactly one callId or number, resolves and freezes the exact dialable number and contact name, and places a real phone call through TelecomManager ONLY after mandatory native approval and a single-use provider-side voucher, including in full mode. Emergency numbers/prefixes are unsupported. Raw CLI place_call cannot bypass confirmation. All writes are blocked in read-only conversations.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }

    private CallsBridge() {}
}
