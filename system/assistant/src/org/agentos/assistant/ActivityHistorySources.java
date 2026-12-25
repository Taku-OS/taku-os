package org.agentos.assistant;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.CallLog.Calls;
import android.provider.Telephony.Sms;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Created once per query. No cursor or cached app history survives across queries. */
final class ActivityHistorySources implements ActivityHistoryStore.Source {
    private final Context context;
    private AppUsageSessions.Snapshot sessions;
    private List<FilesLogic.FileItem> files;
    private List<JSONObject> recordings;

    ActivityHistorySources(Context context) { this.context = context; }

    @Override public JSONObject page(String source, long from, long to, int limit, int offset, String pkg) throws Exception {
        ActivityHistoryProvider.checkProfile(context);
        return switch (source) {
            case "app_usage" -> {
                if (sessions == null) {
                    JSONObject args = new JSONObject().put("from", from).put("to", to);
                    if (pkg != null) args.put("packageName", pkg);
                    sessions = AppUsageSessions.snapshot(context, args);
                }
                yield sessions.page(limit, offset);
            }
            case "files" -> {
                if (files == null) files = new FilesStore.Device(context.getContentResolver())
                        .additions(from, to, ActivityHistoryStore.SCAN_LIMIT + 1);
                JSONArray items = new JSONArray();
                int end = Math.min(files.size(), offset + limit);
                for (int i = offset; i < end; i++) items.put(FilesStore.item(files.get(i)));
                yield new JSONObject().put("items", items).put("nextOffset", end < files.size() ? end : JSONObject.NULL);
            }
            case "recorder" -> {
                if (recordings == null) recordings = RecordingAdditions.read(this::recordingPage, from, to);
                int end = Math.min(recordings.size(), offset + limit);
                yield new JSONObject().put("items", new JSONArray(recordings.subList(offset, end)))
                        .put("nextOffset", end < recordings.size() ? end : JSONObject.NULL);
            }
            case "photos" -> PhotosStore.additions(context.getContentResolver(), from, to, limit, offset);
            case "calls", "sms" -> communications(source.equals("sms"), from, to, limit, offset);
            default -> throw new IllegalArgumentException("INVALID_SOURCE");
        };
    }

    // Optional native Recorder. Never send requests to another owner of the authority.
    private JSONObject recordingPage(int limit, int offset) throws Exception {
        String authority = "org.agentos.assistant.recorder";
        var provider = context.getPackageManager().resolveContentProvider(authority, 0);
        if (provider == null || !context.getPackageName().equals(provider.packageName))
            throw new IllegalStateException("RECORDER_SOURCE_UNAVAILABLE");
        JSONObject input = new JSONObject().put("limit", limit).put("offset", offset).put("includeTrashed", false);
        Bundle reply = context.getContentResolver().call(Uri.parse("content://" + authority), "list", input.toString(), null);
        if (reply == null) throw new IllegalStateException("RECORDER_SOURCE_UNAVAILABLE");
        JSONObject envelope = new JSONObject(reply.getString("result"));
        if (!envelope.optBoolean("ok")) throw new IllegalStateException("RECORDER_SOURCE_UNAVAILABLE");
        return envelope.getJSONObject("result");
    }

    // Use the same Android records and type mappings as CallsStore / SmsStore, but never ask
    // the provider for phone numbers, contact names or message bodies, even for matching.
    private JSONObject communications(boolean sms, long from, long to, int limit, int offset) throws Exception {
        String[] columns = sms ? new String[]{Sms._ID, Sms.DATE, Sms.TYPE, Sms.READ}
                : new String[]{Calls._ID, Calls.DATE, Calls.TYPE, Calls.IS_READ, Calls.DURATION};
        String where = columns[1] + ">=? AND " + columns[1] + "<?";
        if (sms) where += " AND " + Sms.TYPE + " IN (1,2)";
        String order = columns[1] + " DESC, " + columns[0] + " DESC";
        JSONArray items = new JSONArray();
        boolean more = false;
        try (Cursor cursor = context.getContentResolver().query(sms ? Sms.CONTENT_URI : Calls.CONTENT_URI,
                columns, where, new String[]{Long.toString(from), Long.toString(to)}, order)) {
            if (cursor == null) throw new IllegalStateException("ACTIVITY_SOURCE_UNAVAILABLE");
            if (offset > 0) cursor.moveToPosition(offset - 1);
            while (cursor.moveToNext()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (items.length() == limit) { more = true; break; }
                int type = cursor.getInt(2);
                JSONObject row = new JSONObject().put(sms ? "messageId" : "callId", cursor.getLong(0))
                        .put("dateMs", cursor.getLong(1)).put("isRead", cursor.getInt(3) != 0)
                        .put("type", sms ? SmsLogic.typeName(type) : CallsLogic.typeName(type));
                if (!sms) row.put("durationSec", cursor.getLong(4));
                items.put(row);
            }
        }
        return new JSONObject().put("items", items).put("nextOffset", more ? offset + limit : JSONObject.NULL);
    }
}
