package org.agentos.lab;

import java.io.IOException;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local SMS reads and explicit native approvals for composing or sending. */
final class SmsBridge {
    private static final Set<String> READS = Set.of("threads", "list", "search", "get");
    record Approval(JSONObject arguments, JSONArray details) {}

    static boolean observation(JSONObject args) { return args != null && READS.contains(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) {
        return args != null && Set.of("draft_prepare", "send").contains(args.optString("action"));
    }
    static boolean sends(JSONObject args) { return args != null && "send".equals(args.optString("action")); }

    static String approvalReason(JSONObject args) {
        return sends(args) ? "Send this real SMS now? Carrier charges may apply."
                : "Open Messaging with this recipient and draft? This will not send the SMS.";
    }

    static JSONArray approvalDetails(JSONObject args) throws Exception { return prepareApproval(args).details(); }

    static Approval prepareApproval(JSONObject args) throws Exception {
        if (!requiresApproval(args)) throw new IOException("SMS_ACTION_UNSUPPORTED");
        if (args.opt("body") instanceof String text && text.length() > 1000) throw new IOException("TOO_LARGE_TO_CONFIRM");
        String body;
        try { body = SmsConfirmation.body(args.opt("body")); }
        catch (IllegalArgumentException invalid) { throw new IOException(invalid.getMessage()); }
        JSONObject request = new JSONObject().put("body", body);
        for (String key : new String[]{"address", "contactId", "threadId"}) if (args.has(key)) request.put(key, args.opt(key));
        JSONObject resolved = callProvider("resolve_recipient", request);
        String address = SmsConfirmation.address(resolved.getString("address"));
        if (!body.equals(resolved.getString("body"))) throw new IOException("SMS_PROVIDER_ERROR");
        String name = resolved.optString("contactName").replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ");
        if (name.length() > 1000) throw new IOException("TOO_LARGE_TO_CONFIRM");
        JSONArray details = new JSONArray().put("Contact: " + (name.isBlank() ? "Unknown contact" : name)
                + "\nAddress ending: " + resolved.getString("addressSuffix"))
                .put("Full message body:\n" + body)
                .put(sends(args) ? "Send a real SMS now; carrier charges may apply."
                        : "Open ACTION_SENDTO with this draft. It will NOT auto-send.");
        for (int i = 0; i < details.length(); i++)
            if (details.getString(i).length() > OffDevicePolicy.DETAIL_CHARS) throw new IOException("TOO_LARGE_TO_CONFIRM");
        // Never re-resolve a mutable contact/thread after the user has approved its current recipient.
        JSONObject frozen = new JSONObject().put("action", args.getString("action")).put("address", address).put("body", body);
        return new Approval(frozen, details);
    }

    static JSONObject control(JSONObject input) throws Exception { return control(input, null); }

    /** Confirmation travels separately from model arguments, only from NativeBridge's pending-card table. */
    static JSONObject control(JSONObject input, JSONObject confirmation) throws Exception {
        if (input == null) throw new IOException("SMS_ACTION_UNSUPPORTED");
        JSONObject args = new JSONObject(input.toString());
        String action = args.optString("action");
        if (!READS.contains(action) && !requiresApproval(args)) throw new IOException("SMS_ACTION_UNSUPPORTED");
        args.remove("action"); args.remove("confirmation");
        if (action.equals("send")) {
            if (confirmation == null || confirmation.optString("voucher").isEmpty()) throw new IOException("SMS_CONFIRMATION_REQUIRED");
            args.put("confirmation", new JSONObject(confirmation.toString()));
        }
        return callProvider(action, args);
    }

    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(PhoneAppCatalog.currentUser()),
                "--uri", "content://org.agentos.assistant.sms", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("SMS_PROVIDER_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "SMS_PROVIDER_ERROR"));
        return envelope.getJSONObject("result");
    }

    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject()
                .put("action", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"threads", "list", "search", "get", "draft_prepare", "send"})))
                .put("type", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"all", "inbox", "sent", "draft", "outbox", "failed", "queued"})).put("default", "all"))
                .put("preset", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"today", "yesterday", "last_7_days"})))
                .put("query", PhoneNativeTools.string(256)).put("address", PhoneNativeTools.string(128))
                .put("body", PhoneNativeTools.string(1000).put("minLength", 1));
        for (String key : new String[]{"from", "to", "threadId", "messageId", "contactId", "limit", "offset"}) {
            JSONObject field = new JSONObject().put("type", "integer");
            if (key.endsWith("Id") || key.equals("limit")) field.put("minimum", 1);
            if (key.equals("limit")) field.put("maximum", 50).put("default", 20);
            if (key.equals("offset")) field.put("minimum", 0).put("maximum", Integer.MAX_VALUE).put("default", 0);
            fields.put(key, field);
        }
        for (String key : new String[]{"unreadOnly", "includeRawAddress"})
            fields.put(key, new JSONObject().put("type", "boolean").put("default", false));
        return new JSONObject().put("type", "function").put("name", "sms")
                .put("description", "Read/search authoritative Android SMS or prepare a reply. ALWAYS use this tool or the SMS CLI; NEVER open Messaging to screenshot or scroll. OTP/verification, pickup and login PIN texts are redacted and NEVER body-searched, even with includeRawAddress. threads/list default to unbounded history newest first; optional preset today/yesterday/last_7_days or from/to epoch ms [from,to), max 366 days, device timezone. list/search filter threadId, type, unreadOnly and query; search requires nonblank query matching contact name, address or non-OTP body. threads returns latest snippet and counts across the filtered time/type scope; its query/unreadOnly select whole threads. limit 20 (1..50), offset 0; total and nextOffset enable paging. Addresses masked unless includeRawAddress=true. get needs messageId. draft_prepare/send require exactly one address, contactId or threadId and a nonempty body of at most 1000 characters without NUL/format controls. Never guess an ambiguous recipient. Both ALWAYS require native approval even in full mode and are blocked in read-only conversations; do not call confirm_action separately. draft_prepare only opens a prefilled ACTION_SENDTO draft. send transmits a real SMS only with a live, single-use UI confirmation bound to the exact recipient and full body. sent means handed to SmsManager, not delivery confirmed: NEVER automatically retry a send. SMS only, not MMS/RCS or delivery receipts.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }
    private SmsBridge() {}
}
