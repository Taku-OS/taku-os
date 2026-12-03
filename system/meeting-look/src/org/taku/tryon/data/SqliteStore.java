// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.data;

import android.content.*;
import android.database.Cursor;
import android.database.sqlite.*;
import java.io.IOException;
import java.util.*;
import org.json.*;
import org.taku.tryon.domain.*;

/** Schema-versioned private state. Accepted request IDs are committed before returning. */
public final class SqliteStore extends SQLiteOpenHelper implements JobStore, AssetStore {
    public SqliteStore(Context context) { super(context, "tryon.db", null, 1); setWriteAheadLoggingEnabled(true); }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE assets (id TEXT PRIMARY KEY, body TEXT NOT NULL)");
        db.execSQL("CREATE TABLE drafts (id TEXT PRIMARY KEY, body TEXT NOT NULL)");
        db.execSQL("CREATE TABLE jobs (id TEXT PRIMARY KEY, body TEXT NOT NULL)");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) { throw new IllegalStateException("No migration defined"); }
    private synchronized JSONObject read(String table, String id) throws IOException {
        if (id == null) return null;
        try (Cursor cursor = getReadableDatabase().query(table, new String[]{"body"}, "id=?", new String[]{id}, null, null, null)) {
            return cursor.moveToFirst() ? new JSONObject(cursor.getString(0)) : null;
        } catch (Exception e) { throw new IOException("无法读取本地记录"); }
    }
    private synchronized void write(String table, String id, JSONObject body) throws IOException {
        try {
            ContentValues values = new ContentValues(); values.put("id", id); values.put("body", body.toString());
            if (getWritableDatabase().insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_REPLACE) == -1) throw new IOException("无法保存本地记录");
        } catch (SQLiteException e) { throw new IOException("无法保存本地记录"); }
    }
    private static String nullable(JSONObject value, String key) { return value.isNull(key) ? null : value.optString(key, null); }
    @Override public synchronized Asset get(String id) throws IOException {
        JSONObject a = read("assets", id); if (a == null) return null;
        try { return new Asset(a.getString("id"), a.getString("mimeType"), a.getString("localPath"), a.getString("sha256"), a.getLong("byteCount"), a.getInt("width"), a.getInt("height"), a.getLong("createdAt")); }
        catch (Exception e) { throw new IOException("素材记录损坏"); }
    }
    @Override public synchronized void put(Asset a) throws IOException {
        Asset previous = get(a.id);
        if (previous != null && (!previous.sha256.equals(a.sha256) || !previous.localPath.equals(a.localPath) || previous.byteCount != a.byteCount || !previous.mimeType.equals(a.mimeType))) throw new IOException("素材引用不可覆盖");
        try { write("assets", a.id, new JSONObject().put("id", a.id).put("mimeType", a.mimeType).put("localPath", a.localPath).put("sha256", a.sha256).put("byteCount", a.byteCount).put("width", a.width).put("height", a.height).put("createdAt", a.createdAt)); }
        catch (JSONException e) { throw new IOException("无法保存素材"); }
    }
    public synchronized Asset findByPath(String path) throws IOException {
        if (path == null) return null;
        try (Cursor cursor = getReadableDatabase().query("assets", new String[]{"id"}, null, null, null, null, null)) {
            while (cursor.moveToNext()) { Asset a = get(cursor.getString(0)); if (path.equals(a.localPath)) return a; }
        } return null;
    }
    @Override public synchronized Draft getDraft(String id) throws IOException {
        JSONObject d = read("drafts", id); if (d == null) return null;
        try { return new Draft(d.getString("id"), d.getLong("revision"), d.getString("personAssetId"), d.getString("garmentAssetId"), d.getLong("createdAt")); }
        catch (Exception e) { throw new IOException("草稿记录损坏"); }
    }
    @Override public synchronized void saveDraft(Draft d) throws IOException {
        try { write("drafts", d.id, new JSONObject().put("id", d.id).put("revision", d.revision).put("personAssetId", d.personAssetId).put("garmentAssetId", d.garmentAssetId).put("createdAt", d.createdAt)); }
        catch (JSONException e) { throw new IOException("无法保存草稿"); }
    }
    private Job job(JSONObject j) throws IOException {
        if (j == null) return null;
        try { return new Job(j.getString("id"), j.getString("draftId"), j.getLong("draftRevision"), j.getString("personAssetId"), j.getString("garmentAssetId"), j.getString("gatewayId"), JobState.valueOf(j.getString("state")), nullable(j, "providerRequestId"), nullable(j, "resultUrl"), nullable(j, "resultLocalPath"), nullable(j, "errorCode"), nullable(j, "errorMessage"), j.getLong("createdAt"), j.getLong("updatedAt")); }
        catch (Exception e) { throw new IOException("任务记录损坏"); }
    }
    @Override public synchronized Job getJob(String id) throws IOException { return job(read("jobs", id)); }
    @Override public synchronized void saveJob(Job j) throws IOException {
        try { write("jobs", j.id, new JSONObject().put("id", j.id).put("draftId", j.draftId).put("draftRevision", j.draftRevision).put("personAssetId", j.personAssetId).put("garmentAssetId", j.garmentAssetId).put("gatewayId", j.gatewayId).put("state", j.state.name()).put("providerRequestId", j.providerRequestId).put("resultUrl", j.resultUrl).put("resultLocalPath", j.resultLocalPath).put("errorCode", j.errorCode).put("errorMessage", j.errorMessage).put("createdAt", j.createdAt).put("updatedAt", j.updatedAt)); }
        catch (JSONException e) { throw new IOException("无法保存任务"); }
    }
    @Override public synchronized List<Job> listJobs() throws IOException {
        List<Job> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query("jobs", new String[]{"body"}, null, null, null, null, null)) {
            while (cursor.moveToNext()) { try { result.add(job(new JSONObject(cursor.getString(0)))); } catch (JSONException e) { throw new IOException("任务记录损坏"); } }
        } result.sort(Comparator.comparingLong((Job j) -> j.createdAt).reversed()); return result;
    }
}
