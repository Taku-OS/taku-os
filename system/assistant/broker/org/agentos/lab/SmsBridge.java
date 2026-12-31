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
        return args != null && Set.of("draft_prepare", "send", "send_mms").contains(args.optString("action"));
    }
    static boolean sends(JSONObject args) { return args != null && Set.of("send", "send_mms").contains(args.optString("action")); }

    static String approvalReason(JSONObject args) {
        return args != null && "send_mms".equals(args.optString("action")) ? "Send this image and caption as a real carrier MMS now? Carrier charges may apply." : sends(args) ? "Send this real SMS now? Carrier charges may apply."
                : "Open Messaging with this recipient and draft? This will not send the SMS.";
    }

    static JSONArray approvalDetails(JSONObject args) throws Exception { return prepareApproval(args).details(); }

    static Approval prepareApproval(JSONObject args) throws Exception {
        if (!requiresApproval(args)) throw new IOException("SMS_ACTION_UNSUPPORTED");
        if ("send_mms".equals(args.optString("action"))) return prepareMms(args);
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

    private static Approval prepareMms(JSONObject args) throws Exception {
        for (var keys = args.keys(); keys.hasNext();) if (!Set.of("action", "address", "contactId", "threadId", "mediaId", "body").contains(keys.next()))
            throw new IOException("INVALID_ARGUMENT");
        String body;
        try { body = SmsConfirmation.mmsBody(args.opt("body")); }
        catch (IllegalArgumentException invalid) { throw new IOException(invalid.getMessage()); }
        Object id = args.opt("mediaId");
        if (!(id instanceof Integer || id instanceof Long) || ((Number) id).longValue() <= 0) throw new IOException("INVALID_MEDIA_ID");
        JSONObject request = new JSONObject(args.toString()); request.remove("action"); request.put("body", body);
        JSONObject resolved = callProvider("resolve_mms", request);
        String address = SmsConfirmation.address(resolved.getString("address")), digest = resolved.getString("attachmentSha256");
        if (resolved.getLong("mediaId") != ((Number) id).longValue() || !body.equals(resolved.getString("body"))) throw new IOException("SMS_PROVIDER_ERROR");
        try { SensitiveActionConfirmation.smsMmsDecision(address, body, ((Number) id).longValue(), digest); }
        catch (IllegalArgumentException invalid) { throw new IOException(invalid.getMessage()); }
        String name = resolved.optString("contactName").replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ");
        JSONArray details = new JSONArray().put("Contact: " + name + "\nAddress: " + resolved.getString("addressMasked"))
                .put("Full caption:\n" + body).put("Image #" + id + " outgoing filename: " + resolved.getString("displayName")
                        + "\n" + resolved.getString("mimeType") + ", " + resolved.getLong("sizeBytes") + " bytes"
                        + "\n" + resolved.getInt("width") + " x " + resolved.getInt("height") + "\nSHA-256: " + digest);
        for (int i = 0; i < details.length(); i++) if (details.getString(i).length() > OffDevicePolicy.DETAIL_CHARS) throw new IOException("TOO_LARGE_TO_CONFIRM");
        // Metadata is shown on the card; dispatch accepts only the four immutable operation inputs.
        JSONObject frozen = new JSONObject().put("action", "send_mms").put("address", address).put("body", body)
                .put("mediaId", id).put("attachmentSha256", digest);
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
        if (Set.of("send", "send_mms").contains(action)) {
            if (confirmation == null || confirmation.optString("voucher").isEmpty()) throw new IOException("SMS_CONFIRMATION_REQUIRED");
            args.put("confirmation", new JSONObject(confirmation.toString()));
        }
        return callProvider(action, args);
    }

    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        return NativeProviderCall.call("content://org.agentos.assistant.sms", method, args,
                "SMS_PROVIDER_UNAVAILABLE", "SMS_PROVIDER_ERROR");
    }

    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject()
                .put("action", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"threads", "list", "search", "get", "draft_prepare", "send", "send_mms"})))
                .put("type", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"all", "inbox", "sent", "draft", "outbox", "failed", "queued"})).put("default", "all"))
                .put("preset", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"today", "yesterday", "last_7_days"})))
                .put("query", PhoneNativeTools.string(256)).put("address", PhoneNativeTools.string(128))
                .put("body", PhoneNativeTools.string(1000));
        for (String key : new String[]{"from", "to", "threadId", "messageId", "contactId", "mediaId", "limit", "offset"}) {
            JSONObject field = new JSONObject().put("type", "integer");
            if (key.endsWith("Id") || key.equals("limit")) field.put("minimum", 1);
            if (key.equals("limit")) field.put("maximum", 50).put("default", 20);
            if (key.equals("offset")) field.put("minimum", 0).put("maximum", Integer.MAX_VALUE).put("default", 0);
            fields.put(key, field);
        }
        for (String key : new String[]{"unreadOnly", "includeRawAddress"})
            fields.put(key, new JSONObject().put("type", "boolean").put("default", false));
        return new JSONObject().put("type", "function").put("name", "sms")
                .put("description", "Read/search authoritative Android SMS or prepare a reply. ALWAYS use this tool or the SMS CLI; NEVER open Messaging to screenshot or scroll. OTP/verification, pickup and login PIN texts are redacted and NEVER body-searched, even with includeRawAddress. threads/list default to unbounded history newest first; optional preset today/yesterday/last_7_days or from/to epoch ms [from,to), max 366 days, device timezone. list/search filter threadId, type, unreadOnly and query; search requires nonblank query matching contact name, address or non-OTP body. threads returns latest snippet and counts across the filtered time/type scope; its query/unreadOnly select whole threads. limit 20 (1..50), offset 0; total and nextOffset enable paging. Addresses masked unless includeRawAddress=true. get needs messageId. draft_prepare/send require exactly one address, contactId or threadId and a nonempty body of at most 1000 characters without NUL/format controls. Never guess an ambiguous recipient. Both ALWAYS require native approval even in full mode and are blocked in read-only conversations; do not call confirm_action separately. draft_prepare only opens a prefilled ACTION_SENDTO draft. send transmits a real SMS only with a live, single-use UI confirmation bound to the exact recipient and full body. sent means handed to SmsManager, not delivery confirmed: NEVER automatically retry a send. send_mms takes exactly one address/contactId/threadId, mediaId for one published non-trashed JPEG/PNG/GIF/WebP <=1 MiB, and optional caption body (empty default, <=1000 characters, no control/format characters). It freezes the recipient, body, mediaId and SHA-256 of the exact attachment for mandatory native approval, even in full mode. Provider consumes a single-use voucher before reading and checks the digest again (MEDIA_CHANGED on drift). Queued MMS uses the default valid SMS subscription; sent/queued means accepted locally, not delivered. No MMS/RCS history or delivery receipts.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }
    private SmsBridge() {}
}
