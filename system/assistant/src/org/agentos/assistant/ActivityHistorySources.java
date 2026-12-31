package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.CallLog.Calls;
import android.provider.Telephony.Sms;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Created once per query. No cursor or cached app history survives across queries. */
final class ActivityHistorySources implements ActivityHistoryStore.Source {
    private final Context context;
    private final ContentResolver resolver;
    private final Runnable checkProfile;
    private AppUsageSessions.Snapshot sessions;
    String visitRevision;
    private List<FilesLogic.FileItem> files;
    private PhotosStore.Additions photos;
    private List<JSONObject> calls, sms, recordings;
    private final java.util.Map<String,HistoryRecords.Snapshot> snapshots = new java.util.HashMap<>();

    ActivityHistorySources(Context context) {
        this(context, context.getContentResolver(), () -> ActivityHistoryProvider.checkProfile(context));
    }

    ActivityHistorySources(ContentResolver resolver, Runnable checkProfile) {
        this(null, resolver, checkProfile);
    }

    private ActivityHistorySources(Context context, ContentResolver resolver, Runnable checkProfile) {
        this.context = context;
        this.resolver = resolver;
        this.checkProfile = checkProfile;
    }

    @Override public JSONObject page(String source, long from, long to, int limit, int offset, String pkg) throws Exception {
        checkProfile.run();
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
                if (files == null) files = new FilesStore.Device(resolver)
                        .additions(from, to, ActivityHistoryStore.SCAN_LIMIT + 1);
                JSONArray items = new JSONArray();
                int start = Math.min(offset, files.size());
                int end = Math.min(files.size(), start + limit);
                for (int i = start; i < end; i++) items.put(FilesStore.item(files.get(i)));
                yield new JSONObject().put("items", items).put("nextOffset", end < files.size() ? end : JSONObject.NULL);
            }
            case "visits", "notebook", "surf", "bookmarks", "tasks" -> {
                var snapshot = snapshots.get(source);
                if (snapshot == null) {
                    snapshot = HistoryRecords.read(context,source,from,to);
                    if (source.equals("visits")) {
                        for (var row : snapshot.rows()) {
                            String token = row.getString("revision");
                            if (visitRevision != null && !visitRevision.equals(token))
                                throw new SecurityException("ACTIVITY_PERMISSION_DENIED");
                            visitRevision = token;
                        }
                    }
                    snapshots.put(source, snapshot);
                }
                yield slice(snapshot.rows(),limit,offset).put("partial",snapshot.partial());
            }
            case "recorder" -> {
                if (recordings == null) recordings = RecordingAdditions.read(this::recordingPage, from, to);
                yield slice(recordings, limit, offset);
            }
            case "photos" -> {
                if (photos == null) photos = PhotosStore.additions(resolver, from, to);
                yield photos.page(limit, offset);
            }
            case "calls" -> {
                if (calls == null) calls = readCommunications(false, from, to);
                yield slice(calls, limit, offset);
            }
            case "sms" -> {
                if (sms == null) sms = readCommunications(true, from, to);
                yield slice(sms, limit, offset);
            }
            default -> throw new IllegalArgumentException("INVALID_SOURCE");
        };
    }

    private static JSONObject slice(List<JSONObject> rows, int limit, int offset) throws Exception {
        int start = Math.min(offset, rows.size());
        int end = Math.min(rows.size(), start + limit);
        return new JSONObject().put("items", new JSONArray(rows.subList(start, end)))
                .put("nextOffset", end < rows.size() ? end : JSONObject.NULL);
    }

    // Optional native Recorder. Never send requests to another owner of the authority.
    private JSONObject recordingPage(int limit, int offset) throws Exception {
        String authority = "org.agentos.assistant.recorder";
        var provider = context.getPackageManager().resolveContentProvider(authority, 0);
        if (provider == null || !context.getPackageName().equals(provider.packageName))
            throw new IllegalStateException("RECORDER_SOURCE_UNAVAILABLE");
        JSONObject input = new JSONObject().put("limit", limit).put("offset", offset).put("includeTrashed", false);
        Bundle reply = resolver.call(Uri.parse("content://" + authority), "list", input.toString(), null);
        if (reply == null) throw new IllegalStateException("RECORDER_SOURCE_UNAVAILABLE");
        JSONObject envelope = new JSONObject(reply.getString("result"));
        if (!envelope.optBoolean("ok")) throw new IllegalStateException("RECORDER_SOURCE_UNAVAILABLE");
        return envelope.getJSONObject("result");
    }

    // Read each communication source sequentially once per request, capped at SCAN_LIMIT + 1,
    // and close the Cursor immediately. Never ask for phone numbers, contact names or bodies.
    private List<JSONObject> readCommunications(boolean isSms, long from, long to) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        String[] columns = isSms ? new String[]{Sms._ID, Sms.DATE, Sms.TYPE, Sms.READ}
                : new String[]{Calls._ID, Calls.DATE, Calls.TYPE, Calls.IS_READ, Calls.DURATION};
        String where = columns[1] + ">=? AND " + columns[1] + "<?";
        if (isSms) where += " AND " + Sms.TYPE + " IN (1,2)";
        String order = columns[1] + " DESC, " + columns[0] + " DESC";
        int cap = ActivityHistoryStore.SCAN_LIMIT + 1;
        List<JSONObject> rows = new ArrayList<>();
        try (Cursor cursor = resolver.query(isSms ? Sms.CONTENT_URI : Calls.CONTENT_URI,
                columns, where, new String[]{Long.toString(from), Long.toString(to)}, order)) {
            if (cursor == null) throw new IllegalStateException("ACTIVITY_SOURCE_UNAVAILABLE");
            while (rows.size() < cap && cursor.moveToNext()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                int type = cursor.getInt(2);
                JSONObject row = new JSONObject().put(isSms ? "messageId" : "callId", cursor.getLong(0))
                        .put("dateMs", cursor.getLong(1)).put("isRead", cursor.getInt(3) != 0)
                        .put("type", isSms ? SmsLogic.typeName(type) : CallsLogic.typeName(type));
                if (!isSms) row.put("durationSec", cursor.getLong(4));
                rows.add(row);
            }
        }
        return rows;
    }
}
