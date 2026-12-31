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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.agentos.lab.SmsConfirmation;
import org.agentos.lab.SensitiveActionConfirmation;
import org.json.JSONArray;
import org.json.JSONObject;

/** Authoritative Telephony.Sms data shared with Messaging. No notification-derived shadow store. */
final class SmsStore {
    // Public Android columns only: vendor/sync-only columns break on real Android providers.
    private static final String[] PROJECTION = {Sms._ID, Sms.THREAD_ID, Sms.ADDRESS, Sms.DATE, Sms.BODY, Sms.TYPE, Sms.READ};
    private static final String SORT = Sms.DATE + " DESC, " + Sms._ID + " DESC";
    private static final Set<String> METHODS = Set.of("threads", "list", "search", "get", "resolve_recipient", "draft_prepare", "send", "resolve_mms", "send_mms");
    private record Recipient(String address, String contactName) {}

    static boolean knownMethod(String method) { return method != null && METHODS.contains(method); }

    private static final NativeProviderJobs JOBS = new NativeProviderJobs("SmsQuery", 4, 2);

    static JSONObject dispatch(int uid, Context context, String method, JSONObject input) throws Exception {
        if ("list".equals(method) || "search".equals(method) || "threads".equals(method)
                || NativeProviderJobs.handles(method))
            return JOBS.call(uid, method, input, null, true, () -> call(context, method, input));
        return call(context, method, input);
    }

    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        try {
            return switch (method == null ? "" : method) {
                case "threads", "list", "search" -> list(new Device(context), input, method);
                case "get" -> item(get(context, id(input.opt("messageId"), "INVALID_MESSAGE_ID")), NativeAppAccess.flag(input, "includeRawAddress"));
                case "resolve_recipient" -> resolveRecipient(context, input);
                case "draft_prepare" -> draftPrepare(context, input);
                case "send" -> send(context, input);
                case "resolve_mms" -> resolveMms(context, input);
                case "send_mms" -> sendMms(context, input);
                default -> throw new IllegalArgumentException("SMS_ACTION_UNSUPPORTED");
            };
        } catch (SecurityException denied) { throw new SecurityException("SMS_PERMISSION_DENIED"); }
    }

    static NativeAppAccess.TimeWindow window(JSONObject input, ZoneId zone, long now) {
        return input.has("preset") || input.has("from") || input.has("to")
                ? NativeAppAccess.resolveTimeWindow(input, zone, now, "today") : null;
    }

    interface Source {
        Cursor query(String[] columns, String selection, String[] args, String order);
        String contactName(String address);
    }

    private record Device(Context context) implements Source {
        public Cursor query(String[] columns, String selection, String[] args, String order) {
            return context.getContentResolver().query(Sms.CONTENT_URI, columns, selection, args, order);
        }
        public String contactName(String address) { return DeviceEventSources.contactName(context, address); }
    }

    private static final int BATCH = 128;
    private static final String[] THREAD_COLUMNS = {Sms._ID, Sms.THREAD_ID, Sms.DATE, Sms.READ};

    /** SMS providers do not consistently support limit/offset. Traverse an ordered ID cursor
     * and resolve bodies only for the selected page, or in small batches for text search. */
    static JSONObject list(Source source, JSONObject input, String method) throws Exception {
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
        boolean threads = method.equals("threads");
        if (unread && !threads) clauses.add(Sms.READ + "=0");
        String selection = clauses.isEmpty() ? null : String.join(" AND ", clauses);
        Reader reader = new Reader(source, selection, args);
        JSONArray items = new JSONArray();
        int total;
        try (Cursor index = source.query(threads ? THREAD_COLUMNS : new String[]{Sms._ID},
                selection, args.toArray(new String[0]), SORT)) {
            requireCursor(index);
            if (threads) {
                total = reader.threads(index, items, raw, query, unread, limit, offset);
            } else {
                total = reader.messages(index, items, raw, query, limit, offset);
            }
        }
        long end = (long) offset + items.length();
        return new JSONObject().put("items", items).put("total", total).put("limit", limit).put("offset", offset)
                .put("nextOffset", end < total && items.length() > 0 ? end : JSONObject.NULL).put("timezone", zone.getId());
    }

    private static final class Summary {
        final long latestId, date, thread;
        int count, unread;
        boolean matched;
        Summary(Cursor index) {
            latestId = index.getLong(0); thread = index.getLong(1); date = index.getLong(2);
        }
    }

    private static final class Reader {
        final Source source;
        final String selection;
        final List<String> args;
        final Map<String, String> names = new LinkedHashMap<>(128, .75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, String> entry) { return size() > 256; }
        };

        Reader(Source source, String selection, List<String> args) {
            this.source = source; this.selection = selection; this.args = args;
        }

        int messages(Cursor index, JSONArray items, boolean raw, String query, int limit, int offset) throws Exception {
            int size = index.getCount(), matched = 0;
            boolean pageOnly = query.isEmpty();
            if (pageOnly && (offset >= size || !index.moveToPosition(offset))) return size;
            List<Long> ids = new ArrayList<>();
            if (pageOnly) ids.add(index.getLong(0));
            do {
                int batch = pageOnly ? limit : BATCH;
                while (ids.size() < batch && index.moveToNext()) ids.add(index.getLong(0));
                if (ids.isEmpty()) break;
                Map<Long, SmsLogic.Message> rows = read(ids);
                for (long id : ids) {
                    SmsLogic.Message row = rows.get(id);
                    if (row == null) throw new IllegalStateException("SMS_HISTORY_CHANGED");
                    if (pageOnly || matches(row, query) && matched++ >= offset && items.length() < limit)
                        items.put(item(named(row), raw));
                }
                ids.clear();
            } while (!pageOnly);
            return pageOnly ? size : matched;
        }

        int threads(Cursor index, JSONArray items, boolean raw, String query, boolean unread, int limit, int offset) throws Exception {
            Map<Long, Summary> groups = new HashMap<>();
            List<Long> search = new ArrayList<>();
            // The first message for a thread is its latest, including the ID tie-break.
            while (index.moveToNext()) {
                checkCancelled();
                Summary group = groups.computeIfAbsent(index.getLong(1), ignored -> new Summary(index));
                group.count++;
                if (index.getInt(3) == 0) group.unread++;
                if (!query.isEmpty() && !group.matched) {
                    search.add(index.getLong(0));
                    if (search.size() == BATCH) matchThreads(search, groups, query);
                }
            }
            if (!search.isEmpty()) matchThreads(search, groups, query);
            var selected = groups.values().stream().filter(group -> (!unread || group.unread > 0)
                    && (query.isEmpty() || group.matched)).sorted(java.util.Comparator
                    .comparingLong((Summary group) -> group.date).thenComparingLong(group -> group.thread).reversed()).toList();
            var page = SmsLogic.page(selected, limit, offset);
            Map<Long, SmsLogic.Message> latest = read(page.items().stream().map(group -> group.latestId).toList());
            for (Summary group : page.items()) {
                SmsLogic.Message row = latest.get(group.latestId);
                if (row == null || row.threadId() != group.thread) throw new IllegalStateException("SMS_HISTORY_CHANGED");
                items.put(threadItem(new SmsLogic.Thread(named(row), group.count, group.unread), raw));
            }
            return page.total();
        }

        private void matchThreads(List<Long> ids, Map<Long, Summary> groups, String query) {
            Map<Long, SmsLogic.Message> rows = read(ids);
            for (long id : ids) {
                SmsLogic.Message row = rows.get(id);
                Summary group = row == null ? null : groups.get(row.threadId());
                if (group == null) throw new IllegalStateException("SMS_HISTORY_CHANGED");
                if (!group.matched) group.matched = matches(row, query);
            }
            ids.clear();
        }

        private boolean matches(SmsLogic.Message row, String query) {
            return SmsLogic.matchesQuery(row, query) || SmsLogic.matchesQuery(named(row), query);
        }

        private SmsLogic.Message named(SmsLogic.Message row) {
            checkCancelled();
            if (row.address().isEmpty()) return row;
            String name = names.computeIfAbsent(row.address(), key -> {
                String value = source.contactName(key);
                return value == null ? "" : value;
            });
            return new SmsLogic.Message(row.messageId(), row.threadId(), row.type(), row.address(), name,
                    row.dateMs(), row.isRead(), row.body(), row.otpRedacted());
        }

        private Map<Long, SmsLogic.Message> read(List<Long> ids) {
            Map<Long, SmsLogic.Message> rows = new HashMap<>();
            if (ids.isEmpty()) return rows;
            checkCancelled();
            String where = (selection == null ? "" : selection + " AND ") + Sms._ID + " IN ("
                    + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ")";
            List<String> bound = new ArrayList<>(args);
            for (long id : ids) bound.add(Long.toString(id));
            try (Cursor cursor = source.query(PROJECTION, where, bound.toArray(new String[0]), null)) {
                requireCursor(cursor);
                while (cursor.moveToNext()) {
                    checkCancelled();
                    long id = cursor.getLong(0);
                    rows.put(id, new SmsLogic.Message(id, cursor.getLong(1), cursor.getInt(5), cursor.getString(2),
                            "", cursor.getLong(3), cursor.getInt(6) != 0, cursor.getString(4), false));
                }
            }
            return rows;
        }
    }

    private static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) throw new IllegalStateException("OPERATION_CANCELLED");
    }

    private static SmsLogic.Message get(Context context, long messageId) {
        Reader reader = new Reader(new Device(context), null, List.of());
        SmsLogic.Message message = reader.read(List.of(messageId)).get(messageId);
        if (message == null) throw new IllegalArgumentException("SMS_NOT_FOUND");
        return reader.named(message);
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
        if (input.has("contactId") || input.has("threadId") || !input.has("address")) throw new IllegalArgumentException("SMS_CONFIRMATION_REQUIRED");
        String body = SmsLogic.body(input.opt("body"));
        String address = SmsConfirmation.address(input.opt("address"));
        consumeConfirmation(input, address, body);
        Recipient target = new Recipient(address, DeviceEventSources.contactName(context, address));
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

    private static void fields(JSONObject input, Set<String> allowed) {
        for (var keys = input.keys(); keys.hasNext();) if (!allowed.contains(keys.next())) throw new IllegalArgumentException("INVALID_ARGUMENT");
    }
    private static JSONObject resolveMms(Context context, JSONObject input) throws Exception {
        fields(input, Set.of("address", "contactId", "threadId", "mediaId", "body"));
        String body = SmsConfirmation.mmsBody(input.opt("body"));
        Recipient target = recipient(context, input);
        SmsMmsAttachment.Image image = SmsMmsAttachment.read(context.getContentResolver(), id(input.opt("mediaId"), "INVALID_MEDIA_ID"));
        return image.metadata().put("address", target.address()).put("contactName", target.contactName() == null ? "" : target.contactName())
                .put("addressSuffix", NativeAppAccess.phoneSuffix(target.address())).put("addressMasked", NativeAppAccess.maskPhoneNumber(target.address()))
                .put("body", body).put("bodyLength", body.length());
    }
    static void consumeMmsConfirmation(JSONObject input) {
        requireConfirmation(input);
        if (input.has("contactId") || input.has("threadId") || !(input.opt("address") instanceof String address)
                || !(input.opt("body") instanceof String body) || !(input.opt("attachmentSha256") instanceof String digest))
            throw new IllegalArgumentException("SMS_CONFIRMATION_REQUIRED");
        long mediaId = id(input.opt("mediaId"), "INVALID_MEDIA_ID");
        JSONObject c = input.optJSONObject("confirmation");
        if (!UiConfirmationVouchers.consume(c.optString("key"), c.optString("threadId"), c.optString("turnId"),
                SensitiveActionConfirmation.smsMmsDecision(address, body, mediaId, digest), c.optString("voucher")))
            throw new IllegalArgumentException("SMS_CONFIRMATION_REQUIRED");
    }
    private static JSONObject sendMms(Context context, JSONObject input) throws Exception {
        consumeMmsConfirmation(input); // Consume atomically BEFORE reading attachment/contacts or touching SmsManager.
        fields(input, Set.of("address", "body", "mediaId", "attachmentSha256", "confirmation"));
        String address = input.getString("address"), body = input.getString("body");
        SmsMmsAttachment.Image image = SmsMmsAttachment.read(context.getContentResolver(), input.getLong("mediaId"));
        SmsMmsAttachment.verify(image, input.getString("attachmentSha256"));
        int subscription = SubscriptionManager.getDefaultSmsSubscriptionId();
        if (!SubscriptionManager.isValidSubscriptionId(subscription)) throw new IllegalStateException("SMS_SUBSCRIPTION_UNAVAILABLE");
        SmsManager service = context.getSystemService(SmsManager.class);
        if (service == null) throw new IllegalStateException("SMS_SERVICE_UNAVAILABLE");
        String name = DeviceEventSources.contactName(context, address);
        byte[] pdu = SmsMmsPdu.encode(address, body, image.bytes(), image.mimeType(), image.displayName(), java.util.UUID.randomUUID().toString());
        Uri uri = MmsPduProvider.stage(context, pdu);
        try { service.createForSubscriptionId(subscription).sendMultimediaMessage(context, uri, null, null, null); }
        catch (Exception failure) { MmsPduProvider.discard(context, uri); throw failure; }
        // Queued locally, never a carrier delivery assertion. The service reads asynchronously; URI/file expire after ten minutes.
        return image.metadata().put("queued", true).put("state", "submitted").put("type", "mms")
                .put("addressSuffix", NativeAppAccess.phoneSuffix(address)).put("addressMasked", NativeAppAccess.maskPhoneNumber(address))
                .put("contactName", name == null ? "" : name).put("bodyLength", body.length());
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
