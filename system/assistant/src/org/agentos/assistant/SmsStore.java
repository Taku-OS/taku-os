package org.agentos.assistant;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.Telephony.Sms;
import android.telephony.SmsManager;
import android.telephony.SubscriptionManager;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.agentos.lab.SmsConfirmation;
import org.json.JSONArray;
import org.json.JSONObject;

/** Authoritative Telephony.Sms data shared with Messaging. No notification-derived shadow store. */
final class SmsStore {
    // Public Android columns only: vendor/sync-only columns break on real Android providers.
    private static final String[] PROJECTION = {Sms._ID, Sms.THREAD_ID, Sms.ADDRESS, Sms.DATE, Sms.BODY, Sms.TYPE, Sms.READ};
    private static final String SORT = Sms.DATE + " DESC, " + Sms._ID + " DESC";
    private static final Set<String> METHODS = Set.of("threads", "list", "search", "get", "resolve_recipient", "draft_prepare", "send");
    private record Recipient(String address, String contactName) {}

    static boolean knownMethod(String method) { return method != null && METHODS.contains(method); }

    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        try {
            return switch (method == null ? "" : method) {
                case "threads", "list", "search" -> list(context, input, method);
                case "get" -> item(get(context, id(input.opt("messageId"), "INVALID_MESSAGE_ID")), NativeAppAccess.flag(input, "includeRawAddress"));
                case "resolve_recipient" -> resolveRecipient(context, input);
                case "draft_prepare" -> draftPrepare(context, input);
                case "send" -> send(context, input);
                default -> throw new IllegalArgumentException("SMS_ACTION_UNSUPPORTED");
            };
        } catch (SecurityException denied) { throw new SecurityException("SMS_PERMISSION_DENIED"); }
    }

    static NativeAppAccess.TimeWindow window(JSONObject input, ZoneId zone, long now) {
        return input.has("preset") || input.has("from") || input.has("to")
                ? NativeAppAccess.resolveTimeWindow(input, zone, now, "today") : null;
    }

    private static JSONObject list(Context context, JSONObject input, String method) throws Exception {
        String query = text(input, "query", "", 256, "INVALID_QUERY").replaceAll("^[\\s\\p{Z}]+|[\\s\\p{Z}]+$", "");
        if (method.equals("search") && query.isEmpty()) throw new IllegalArgumentException("INVALID_QUERY");
        int type = SmsLogic.type(text(input, "type", "all", 32, "INVALID_SMS_TYPE"));
        Long threadId = input.has("threadId") ? id(input.opt("threadId"), "INVALID_THREAD_ID") : null;
        boolean unread = NativeAppAccess.flag(input, "unreadOnly"), raw = NativeAppAccess.flag(input, "includeRawAddress");
        int limit = NativeAppAccess.parseLimit(input, 20, 50), offset = NativeAppAccess.parseOffset(input);
        ZoneId zone = ZoneId.systemDefault();
        NativeAppAccess.TimeWindow window = window(input, zone, System.currentTimeMillis());
        List<String> clauses = new ArrayList<>(), args = new ArrayList<>();
        if (window != null) {
            clauses.add(Sms.DATE + ">=? AND " + Sms.DATE + "<?");
            args.add(Long.toString(window.from())); args.add(Long.toString(window.to()));
        }
        if (type != 0) { clauses.add(Sms.TYPE + "=?"); args.add(Integer.toString(type)); }
        if (threadId != null) { clauses.add(Sms.THREAD_ID + "=?"); args.add(threadId.toString()); }
        List<SmsLogic.Message> rows = read(context, clauses.isEmpty() ? null : String.join(" AND ", clauses), args.toArray(new String[0]));
        JSONArray items = new JSONArray();
        int total; Integer next;
        if (method.equals("threads")) {
            SmsLogic.Page<SmsLogic.Thread> page = SmsLogic.page(SmsLogic.threads(rows, query, unread), limit, offset);
            for (SmsLogic.Thread thread : page.items()) items.put(threadItem(thread, raw));
            total = page.total(); next = page.nextOffset();
        } else {
            rows.removeIf(row -> !SmsLogic.matches(row, threadId, type, window == null ? null : window.from(),
                    window == null ? null : window.to(), query, unread));
            rows.sort(SmsLogic.NEWEST_FIRST);
            SmsLogic.Page<SmsLogic.Message> page = SmsLogic.page(rows, limit, offset);
            for (SmsLogic.Message message : page.items()) items.put(item(message, raw));
            total = page.total(); next = page.nextOffset();
        }
        return new JSONObject().put("items", items).put("total", total).put("limit", limit).put("offset", offset)
                .put("nextOffset", next == null ? JSONObject.NULL : next).put("timezone", zone.getId());
    }

    private static List<SmsLogic.Message> read(Context context, String selection, String[] args) {
        List<SmsLogic.Message> rows = new ArrayList<>();
        Map<String, String> names = new HashMap<>();
        try (Cursor cursor = context.getContentResolver().query(Sms.CONTENT_URI, PROJECTION, selection, args, SORT)) {
            requireCursor(cursor);
            while (cursor.moveToNext()) {
                String address = cursor.getString(2);
                String name = names.computeIfAbsent(address == null ? "" : address, key -> {
                    String resolved = key.isEmpty() ? "" : DeviceEventSources.contactName(context, key);
                    return resolved == null ? "" : resolved;
                });
                rows.add(new SmsLogic.Message(cursor.getLong(0), cursor.getLong(1), cursor.getInt(5), address,
                        name, cursor.getLong(3), cursor.getInt(6) != 0, cursor.getString(4), false));
            }
        }
        return rows;
    }

    private static SmsLogic.Message get(Context context, long messageId) {
        List<SmsLogic.Message> rows = read(context, Sms._ID + "=?", new String[]{Long.toString(messageId)});
        if (rows.isEmpty()) throw new IllegalArgumentException("SMS_NOT_FOUND");
        return rows.get(0);
    }

    static JSONObject item(SmsLogic.Message row, boolean raw) throws Exception {
        JSONObject item = identity(row.address(), row.contactName(), raw)
                .put("messageId", row.messageId()).put("threadId", row.threadId()).put("type", SmsLogic.typeName(row.type()))
                .put("dateMs", row.dateMs()).put("dateIso", Instant.ofEpochMilli(row.dateMs()).toString())
                .put("isRead", row.isRead()).put("body", row.body()).put("otpRedacted", row.otpRedacted());
        if (row.otpRedacted()) item.put("redactedReason", "ONE_TIME_CODE");
        return item;
    }

    static JSONObject threadItem(SmsLogic.Thread thread, boolean raw) throws Exception {
        SmsLogic.Message latest = thread.latest();
        JSONObject item = identity(latest.address(), latest.contactName(), raw).put("threadId", latest.threadId())
                .put("messageCount", thread.messageCount()).put("unreadCount", thread.unreadCount())
                .put("latestMessageId", latest.messageId()).put("latestDateMs", latest.dateMs())
                .put("latestType", SmsLogic.typeName(latest.type())).put("latestSnippet", thread.latestSnippet())
                .put("latestOtpRedacted", latest.otpRedacted()).put("otpRedacted", latest.otpRedacted());
        if (latest.otpRedacted()) item.put("redactedReason", "ONE_TIME_CODE");
        return item;
    }

    private static JSONObject identity(String address, String name, boolean raw) throws Exception {
        JSONObject result = new JSONObject().put("contactName", name == null ? "" : name)
                .put("contactKnown", name != null && !name.isBlank()).put("addressSuffix", NativeAppAccess.phoneSuffix(address))
                .put("addressMasked", NativeAppAccess.maskPhoneNumber(address));
        if (raw) result.put("address", address);
        return result;
    }

    /** Read-only preflight for the native card. The frozen address, not a mutable contact/thread ID, runs later. */
    private static JSONObject resolveRecipient(Context context, JSONObject input) throws Exception {
        String body = SmsLogic.body(input.opt("body"));
        Recipient target = recipient(context, input);
        return identity(target.address(), target.contactName(), true).put("body", body).put("bodyLength", body.length());
    }

    private static Recipient recipient(Context context, JSONObject input) {
        int selectors = (input.has("address") ? 1 : 0) + (input.has("contactId") ? 1 : 0) + (input.has("threadId") ? 1 : 0);
        if (selectors != 1) throw new IllegalArgumentException("INVALID_SMS_RECIPIENT");
        String address;
        if (input.has("address")) address = SmsConfirmation.address(input.opt("address"));
        else if (input.has("threadId")) {
            long thread = id(input.opt("threadId"), "INVALID_THREAD_ID");
            Set<String> addresses = new LinkedHashSet<>();
            try (Cursor cursor = context.getContentResolver().query(Sms.CONTENT_URI, new String[]{Sms.ADDRESS},
                    Sms.THREAD_ID + "=?", new String[]{Long.toString(thread)}, SORT)) {
                requireCursor(cursor);
                while (cursor.moveToNext()) addresses.add(SmsConfirmation.address(cursor.getString(0)));
            }
            if (addresses.isEmpty()) throw new IllegalArgumentException("SMS_NOT_FOUND");
            if (addresses.size() != 1) throw new IllegalArgumentException("SMS_RECIPIENT_AMBIGUOUS");
            address = addresses.iterator().next();
        } else address = contactAddress(context, id(input.opt("contactId"), "INVALID_CONTACT_ID"));
        return new Recipient(address, DeviceEventSources.contactName(context, address));
    }

    private static String contactAddress(Context context, long contactId) {
        Set<String> all = new LinkedHashSet<>(), primary = new LinkedHashSet<>(), preferred = new LinkedHashSet<>();
        try (Cursor cursor = context.getContentResolver().query(Phone.CONTENT_URI,
                new String[]{Phone.NUMBER, Phone.IS_PRIMARY, Phone.IS_SUPER_PRIMARY}, Phone.CONTACT_ID + "=?",
                new String[]{Long.toString(contactId)}, Phone._ID + " ASC")) {
            requireCursor(cursor);
            while (cursor.moveToNext()) {
                String address = SmsConfirmation.address(cursor.getString(0));
                all.add(address);
                if (cursor.getInt(1) != 0) primary.add(address);
                if (cursor.getInt(2) != 0) preferred.add(address);
            }
        }
        Set<String> candidates = !preferred.isEmpty() ? preferred : !primary.isEmpty() ? primary : all;
        if (candidates.isEmpty()) throw new IllegalArgumentException("CONTACT_PHONE_UNAVAILABLE");
        if (candidates.size() != 1) throw new IllegalArgumentException("SMS_RECIPIENT_AMBIGUOUS");
        return candidates.iterator().next();
    }

    private static JSONObject draftPrepare(Context context, JSONObject input) throws Exception {
        String body = SmsLogic.body(input.opt("body"));
        Recipient target = recipient(context, input);
        Intent intent = new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(target.address())))
                .putExtra("sms_body", body).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { context.startActivity(intent); }
        catch (ActivityNotFoundException unavailable) { throw new IllegalStateException("SMS_APP_UNAVAILABLE"); }
        return new JSONObject().put("prepared", true).put("action", "ACTION_SENDTO").put("contactName", target.contactName() == null ? "" : target.contactName())
                .put("addressSuffix", NativeAppAccess.phoneSuffix(target.address())).put("bodyLength", body.length());
    }

    private static JSONObject send(Context context, JSONObject input) throws Exception {
        requireConfirmation(input); // A raw CLI call fails before any resolver/SmsManager access.
        String body = SmsLogic.body(input.opt("body"));
        Recipient target = recipient(context, input);
        consumeConfirmation(input, target.address(), body);
        int subscription = SubscriptionManager.getDefaultSmsSubscriptionId();
        if (!SubscriptionManager.isValidSubscriptionId(subscription)) throw new IllegalStateException("SMS_SUBSCRIPTION_UNAVAILABLE");
        SmsManager service = context.getSystemService(SmsManager.class);
        if (service == null) throw new IllegalStateException("SMS_SERVICE_UNAVAILABLE");
        SmsManager manager = service.createForSubscriptionId(subscription);
        ArrayList<String> parts = manager.divideMessage(body);
        if (parts.isEmpty()) throw new IllegalStateException("SMS_SERVICE_UNAVAILABLE");
        if (parts.size() == 1) manager.sendTextMessage(target.address(), null, body, null, null);
        else manager.sendMultipartTextMessage(target.address(), null, parts, null, null);
        // Accepted by SmsManager, not a delivery receipt. Never retry automatically.
        return new JSONObject().put("sent", true).put("contactName", target.contactName() == null ? "" : target.contactName())
                .put("addressSuffix", NativeAppAccess.phoneSuffix(target.address())).put("partsCount", parts.size());
    }

    static void requireConfirmation(JSONObject input) {
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (confirmation == null) throw new IllegalArgumentException("SMS_CONFIRMATION_REQUIRED");
        for (String field : new String[]{"key", "threadId", "turnId", "voucher"}) {
            if (!(confirmation.opt(field) instanceof String value) || value.isEmpty())
                throw new IllegalArgumentException("SMS_CONFIRMATION_REQUIRED");
        }
    }

    static void consumeConfirmation(JSONObject input, String address, String body) {
        requireConfirmation(input);
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (!UiConfirmationVouchers.consume(confirmation.optString("key"), confirmation.optString("threadId"),
                confirmation.optString("turnId"), SmsConfirmation.decision(address, body), confirmation.optString("voucher")))
            throw new IllegalArgumentException("SMS_CONFIRMATION_REQUIRED");
    }

    static long id(Object value, String code) {
        long id = NativeAppAccess.integer(value, code);
        if (id <= 0) throw new IllegalArgumentException(code);
        return id;
    }

    private static String text(JSONObject input, String key, String fallback, int max, String code) {
        Object value = input.has(key) ? input.opt(key) : fallback;
        if (!(value instanceof String text) || text.length() > max || text.indexOf('\0') >= 0) throw new IllegalArgumentException(code);
        return text;
    }

    private static void requireCursor(Cursor cursor) {
        if (cursor == null) throw new IllegalStateException("SMS_PROVIDER_UNAVAILABLE");
    }
    private SmsStore() {}
}
