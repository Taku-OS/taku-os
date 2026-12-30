package org.agentos.assistant;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.telecom.TelecomManager;
import android.telephony.TelephonyManager;
import android.telephony.PhoneNumberUtils;
import org.agentos.lab.SensitiveActionConfirmation;
import android.content.ActivityNotFoundException;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CallLog.Calls;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** The same authoritative call log used by the Dialer; no shadow history or notification scraping. */
final class CallsStore {
    private static final String[] PROJECTION = {Calls._ID, Calls.TYPE, Calls.NUMBER, Calls.NUMBER_PRESENTATION,
            Calls.CACHED_NAME, Calls.DATE, Calls.DURATION, Calls.IS_READ, Calls.NEW};
    private static final String SORT = Calls.DATE + " DESC, " + Calls._ID + " DESC";

    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        try {
            return switch (method == null ? "" : method) {
                case "list", "list_missed" -> list(context, input, method.equals("list_missed"));
                case "get" -> item(get(context, callId(input.opt("callId"))), NativeAppAccess.flag(input, "includeRawNumber"));
                case "mark_read" -> markRead(context, input);
                case "dial_prepare" -> dialPrepare(context, input);
                case "resolve_call" -> resolveCall(context, input);
                case "place_call" -> placeCall(context, input);
                default -> throw new IllegalArgumentException("CALLS_ACTION_UNSUPPORTED");
            };
        } catch (SecurityException denied) {
            throw new SecurityException("CALLS_PERMISSION_DENIED");
        }
    }

    private static JSONObject list(Context context, JSONObject input, boolean missed) throws Exception {
        int type = missed ? 3 : CallsLogic.type(text(input, "type", "all", 32, "INVALID_CALL_TYPE"));
        String query = text(input, "query", "", 256, "INVALID_QUERY");
        boolean unread = NativeAppAccess.flag(input, "unreadOnly");
        boolean raw = NativeAppAccess.flag(input, "includeRawNumber");
        int limit = NativeAppAccess.parseLimit(input, 20, 50), offset = NativeAppAccess.parseOffset(input);
        ZoneId zone = ZoneId.systemDefault();
        NativeAppAccess.TimeWindow window = NativeAppAccess.resolveTimeWindow(input, zone, System.currentTimeMillis(), "today");
        String selection = Calls.DATE + ">=? AND " + Calls.DATE + "<?";
        List<String> args = new ArrayList<>(List.of(Long.toString(window.from()), Long.toString(window.to())));
        if (type != 0) { selection += " AND " + Calls.TYPE + "=?"; args.add(Integer.toString(type)); }
        if (unread) selection += " AND (" + Calls.IS_READ + "=0 OR " + Calls.IS_READ + " IS NULL)";
        List<CallsLogic.Call> rows = new ArrayList<>();
        long skipped = 0;
        try (Cursor cursor = context.getContentResolver().query(Calls.CONTENT_URI, PROJECTION,
                selection, args.toArray(new String[0]), SORT)) {
            requireCursor(cursor);
            while (cursor.moveToNext()) {
                CallsLogic.Call row = read(context, cursor);
                if (!CallsLogic.matches(row, type, window.from(), window.to(), query, unread)) continue;
                if (skipped++ < offset) continue;
                rows.add(row);
                if (rows.size() > limit) break;
            }
        }
        CallsLogic.Page page = CallsLogic.page(rows, limit, offset, zone);
        JSONArray items = new JSONArray(), summary = new JSONArray();
        for (CallsLogic.Call row : page.items()) items.put(item(row, raw));
        for (CallsLogic.Summary group : page.summary()) {
            CallsLogic.Call latest = group.latest();
            summary.put(new JSONObject().put("contactName", latest.contactName()).put("contactKnown", latest.contactKnown())
                    .put("numberSuffix", NativeAppAccess.phoneSuffix(latest.number())).put("count", group.callIds().size())
                    .put("latestCallId", latest.callId()).put("latestDateMs", latest.dateMs())
                    .put("times", new JSONArray(group.times())).put("callIds", new JSONArray(group.callIds())));
        }
        return new JSONObject().put("items", items).put("summary", summary).put("limit", limit).put("offset", offset)
                .put("nextOffset", page.nextOffset() == null ? JSONObject.NULL : page.nextOffset())
                .put("from", window.from()).put("to", window.to()).put("timezone", zone.getId());
    }

    private static CallsLogic.Call get(Context context, long id) {
        try (Cursor cursor = context.getContentResolver().query(Calls.CONTENT_URI, PROJECTION,
                Calls._ID + "=?", new String[]{Long.toString(id)}, null)) {
            requireCursor(cursor);
            if (!cursor.moveToFirst()) throw new IllegalArgumentException("CALL_NOT_FOUND");
            return read(context, cursor);
        }
    }

    private static CallsLogic.Call read(Context context, Cursor cursor) {
        int presentation = cursor.getInt(3);
        String number = cursor.getString(2), name = cursor.getString(4);
        if (presentation == Calls.PRESENTATION_ALLOWED && (name == null || name.isBlank()))
            name = DeviceEventSources.contactName(context, number);
        return new CallsLogic.Call(cursor.getLong(0), cursor.getInt(1), number, presentation, name,
                cursor.getLong(5), cursor.getLong(6), cursor.getInt(7) != 0, cursor.getInt(8) != 0);
    }

    static JSONObject item(CallsLogic.Call row, boolean raw) throws Exception {
        JSONObject item = new JSONObject().put("callId", row.callId()).put("type", CallsLogic.typeName(row.type()))
                .put("contactName", row.contactName()).put("contactKnown", row.contactKnown())
                .put("numberSuffix", NativeAppAccess.phoneSuffix(row.number())).put("numberMasked", NativeAppAccess.maskPhoneNumber(row.number()))
                .put("presentation", CallsLogic.presentation(row.presentation())).put("dateMs", row.dateMs())
                .put("dateIso", Instant.ofEpochMilli(row.dateMs()).toString()).put("durationSec", row.durationSec())
                .put("isRead", row.isRead()).put("isNew", row.isNew());
        if (raw) item.put("number", row.number());
        return item;
    }

    private static JSONObject markRead(Context context, JSONObject input) throws Exception {
        Set<Long> ids = callIds(input);
        String selection = Calls._ID + " IN (" + String.join(",", Collections.nCopies(ids.size(), "?")) + ")";
        String[] args = ids.stream().map(String::valueOf).toArray(String[]::new);
        ContentValues values = new ContentValues();
        values.put(Calls.IS_READ, 1); values.put(Calls.NEW, 0);
        context.getContentResolver().update(Calls.CONTENT_URI, values, selection, args);
        Set<Long> verified = new HashSet<>();
        try (Cursor cursor = context.getContentResolver().query(Calls.CONTENT_URI,
                new String[]{Calls._ID, Calls.IS_READ, Calls.NEW}, selection, args, null)) {
            requireCursor(cursor);
            while (cursor.moveToNext()) {
                if (cursor.isNull(1) || cursor.isNull(2) || cursor.getInt(1) != 1 || cursor.getInt(2) != 0)
                    throw new IllegalStateException("CALLS_UPDATE_NOT_VERIFIED");
                verified.add(cursor.getLong(0));
            }
        }
        JSONArray updated = new JSONArray();
        for (long id : ids) if (verified.contains(id)) updated.put(id);
        return new JSONObject().put("updatedCount", updated.length()).put("callIds", updated);
    }

    static Set<Long> callIds(JSONObject input) {
        if (input.has("callId") == input.has("callIds")) throw new IllegalArgumentException("INVALID_CALL_IDS");
        Set<Long> ids = new LinkedHashSet<>();
        if (input.has("callId")) ids.add(callId(input.opt("callId")));
        else {
            JSONArray values = input.optJSONArray("callIds");
            if (values == null || values.length() < 1 || values.length() > 50)
                throw new IllegalArgumentException("INVALID_CALL_IDS");
            for (int i = 0; i < values.length(); i++) ids.add(callId(values.opt(i)));
        }
        return ids;
    }

    private static JSONObject dialPrepare(Context context, JSONObject input) throws Exception {
        if (input.has("callId") == input.has("number")) throw new IllegalArgumentException("INVALID_DIAL_TARGET");
        CallsLogic.Call row = input.has("callId") ? get(context, callId(input.opt("callId"))) : null;
        String number;
        if (row != null) {
            try { number = CallsLogic.dialableNumber(row.number()); }
            catch (IllegalArgumentException unavailable) { throw new IllegalArgumentException("CALL_NUMBER_UNAVAILABLE"); }
        } else number = CallsLogic.dialableNumber(text(input, "number", "", 128, "INVALID_PHONE_NUMBER"));
        String name = row == null ? DeviceEventSources.contactName(context, number) : row.contactName();
        Intent intent = new Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { context.startActivity(intent); }
        catch (ActivityNotFoundException unavailable) { throw new IllegalStateException("CALLS_DIALER_UNAVAILABLE"); }
        JSONObject result = new JSONObject().put("prepared", true).put("action", "ACTION_DIAL")
                .put("contactName", name == null ? "" : name).put("numberSuffix", NativeAppAccess.phoneSuffix(number));
        if (row != null) result.put("callId", row.callId());
        return result;
    }

    static JSONObject resolveCall(Context context, JSONObject input) throws Exception {
        fields(input, Set.of("number", "callId"));
        if (input.has("callId") == input.has("number")) throw new IllegalArgumentException("INVALID_DIAL_TARGET");
        CallsLogic.Call row = input.has("callId") ? get(context, callId(input.opt("callId"))) : null;
        String number;
        if (row != null) {
            try { number = CallsLogic.dialableNumber(row.number()); }
            catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("CALL_NUMBER_UNAVAILABLE"); }
        } else number = CallsLogic.dialableNumber(text(input, "number", "", 128, "INVALID_PHONE_NUMBER"));
        rejectEmergency(context, number);
        String name = DeviceEventSources.contactName(context, number);
        name = name == null ? "" : name.replaceAll("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]", " ");
        if (name.length() > 1000) throw new IllegalArgumentException("TOO_LARGE_TO_CONFIRM");
        JSONObject result = new JSONObject().put("number", number).put("contactName", name)
                .put("numberSuffix", NativeAppAccess.phoneSuffix(number)).put("numberMasked", NativeAppAccess.maskPhoneNumber(number));
        if (row != null) result.put("callId", row.callId());
        return result;
    }

    private static void rejectEmergency(Context context, String number) {
        if (CallsLogic.emergencyPrefix(number) || PhoneNumberUtils.isEmergencyNumber(number))
            throw new IllegalArgumentException("EMERGENCY_CALL_UNSUPPORTED");
        TelephonyManager phone = context.getSystemService(TelephonyManager.class);
        if (phone == null) throw new IllegalStateException("CALLS_SERVICE_UNAVAILABLE");
        // If the platform cannot determine emergency routing, fail closed instead of placing a call.
        if (phone.isEmergencyNumber(number)) throw new IllegalArgumentException("EMERGENCY_CALL_UNSUPPORTED");
    }

    static void consumeCallConfirmation(JSONObject input) {
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (confirmation == null || input.has("callId") || !(input.opt("number") instanceof String number)
                || !(input.opt("contactName") instanceof String name)) throw new IllegalArgumentException("CALLS_CONFIRMATION_REQUIRED");
        for (String field : new String[]{"key", "threadId", "turnId", "voucher"})
            if (!(confirmation.opt(field) instanceof String value) || value.isEmpty()) throw new IllegalArgumentException("CALLS_CONFIRMATION_REQUIRED");
        if (!UiConfirmationVouchers.consume(confirmation.optString("key"), confirmation.optString("threadId"),
                confirmation.optString("turnId"), SensitiveActionConfirmation.callPlaceDecision(number, name), confirmation.optString("voucher")))
            throw new IllegalArgumentException("CALLS_CONFIRMATION_REQUIRED");
    }

    private static JSONObject placeCall(Context context, JSONObject input) throws Exception {
        consumeCallConfirmation(input); // Atomic, single-use gate BEFORE permission/service/resolver access.
        fields(input, Set.of("number", "contactName", "confirmation"));
        String number = CallsLogic.dialableNumber(input.getString("number"));
        if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("CALLS_PERMISSION_DENIED");
        TelecomManager telecom = context.getSystemService(TelecomManager.class);
        if (telecom == null) throw new IllegalStateException("CALLS_SERVICE_UNAVAILABLE");
        // The number is frozen. A changed contact must never inherit the previous card's consent.
        JSONObject target = resolveCall(context, new JSONObject().put("number", number));
        if (!target.getString("contactName").equals(input.getString("contactName")))
            throw new IllegalArgumentException("CALLS_CONFIRMATION_REQUIRED");
        telecom.placeCall(Uri.fromParts("tel", number, null), new Bundle());
        return new JSONObject().put("placed", true).put("state", "submitted").put("action", "PLACE_CALL").put("contactName", input.getString("contactName"))
                .put("numberSuffix", NativeAppAccess.phoneSuffix(number)).put("numberMasked", NativeAppAccess.maskPhoneNumber(number));
    }

    private static void fields(JSONObject input, Set<String> allowed) {
        for (var keys = input.keys(); keys.hasNext();) if (!allowed.contains(keys.next())) throw new IllegalArgumentException("INVALID_ARGUMENT");
    }

    static long callId(Object value) {
        long id = NativeAppAccess.integer(value, "INVALID_CALL_ID");
        if (id <= 0) throw new IllegalArgumentException("INVALID_CALL_ID");
        return id;
    }

    private static String text(JSONObject input, String key, String fallback, int max, String code) {
        Object value = input.has(key) ? input.opt(key) : fallback;
        if (!(value instanceof String text) || text.length() > max || text.indexOf('\0') >= 0)
            throw new IllegalArgumentException(code);
        return text;
    }

    private static void requireCursor(Cursor cursor) {
        if (cursor == null) throw new IllegalStateException("CALLS_PROVIDER_UNAVAILABLE");
    }

    private CallsStore() {}
}
