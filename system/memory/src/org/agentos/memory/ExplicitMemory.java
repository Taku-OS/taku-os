package org.agentos.memory;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * User-confirmed entries live outside the capture, vector and nightly organization queues.
 * The grant belongs to this revision of this entry. Never flip general capture or read access.
 * All operations run under the owning store's monitor.
 */
final class ExplicitMemory {
    static final int MAX_TEXT = 500;
    private static final String TABLE = "explicit_memory";
    private static final String COLUMNS = "id,revision,body,allowed,source,created,modified";
    private final MemoryStore store;

    ExplicitMemory(MemoryStore store) { this.store = store; }

    static void open(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS explicit_memory("
                + "id TEXT PRIMARY KEY, operation TEXT NOT NULL UNIQUE, turn_key TEXT, "
                + "revision INTEGER NOT NULL, body TEXT, allowed INTEGER NOT NULL, "
                + "source TEXT NOT NULL, created INTEGER NOT NULL, modified INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS explicit_by_turn ON explicit_memory(turn_key)");
    }

    // Keep only the operation and turn identities after forgetting. An old retry or a
    // delayed assistant reply must never turn a removed or private item back into evidence.
    boolean owns(ChatTurn turn, String digest) {
        return exists(turn.user() ? "operation=?" : "turn_key=?", turn.user() ? digest : turn.key());
    }

    private boolean exists(String where, String value) {
        try (Cursor c = store.getReadableDatabase().rawQuery(
                "SELECT 1 FROM explicit_memory WHERE " + where + " LIMIT 1", new String[]{value})) {
            return c.moveToFirst();
        }
    }

    boolean shared() {
        return exists("allowed=?", "1");
    }

    private String checked(String raw) {
        String text = raw.strip();
        if (text.isEmpty() || text.length() > MAX_TEXT || text.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException(store.context.getString(R.string.error_invalid_content));
        if (ChatTurn.sensitive(text) || store.handoff(text))
            throw new IllegalArgumentException(store.context.getString(R.string.explicit_sensitive));
        return text;
    }

    JSONObject fromTurn(JSONObject p) throws Exception {
        ChatTurn turn = ChatTurn.read(p, store.context);
        String text = checked(p.getString("quote").replaceAll("[ \\t]+"," "));
        if (!turn.user() || !turn.text().contains(text) || ChatTurn.sensitive(turn.text()) || store.handoff(turn.text()))
            throw new IllegalArgumentException("MEMORY_USER_QUOTE_REQUIRED");
        return save(turn.digest(), turn.key(), text, p.getBoolean("allowUse"));
    }

    JSONObject manual(String operation, String text, boolean allowUse) throws Exception {
        if (operation.isBlank() || operation.length() > 128) throw new IllegalArgumentException("INVALID_OPERATION_ID");
        return save("manual:" + operation, null, checked(text), allowUse);
    }

    // The automatic recorder can arrive before or after confirmation. Match one
    // utterance, not every steer sharing its turn, and invalidate derived data.
    private void detachCapture(SQLiteDatabase db, String operation) throws Exception {
        String rawId = null;
        try (Cursor c = db.rawQuery("SELECT id,revision FROM memories WHERE digest=?", new String[]{operation})) {
            if (c.moveToFirst()) {
                if (c.getInt(1) != 1) throw new IllegalStateException("MEMORY_ALREADY_CHANGED");
                rawId = c.getString(0);
            }
        }
        if (rawId != null) store.remove(rawId, true);
        else if (android.database.DatabaseUtils.longForQuery(db,
                "SELECT count(*) FROM forgotten WHERE digest=?", new String[]{operation}) > 0)
            throw new IllegalStateException("MEMORY_FORGOTTEN");
    }

    // The command itself can quote a preference the user is withdrawing. Exclude
    // that automatic copy and the reply in exactly the same transaction as the edit.
    JSONObject manageTurn(JSONObject p) throws Exception {
        JSONObject current = get(p.getString("id"), false, true);
        if (!current.getString("body").equals(p.getString("previous")))
            throw new IllegalStateException(store.context.getString(R.string.error_memory_changed));
        ChatTurn command = ChatTurn.read(p.getJSONObject("sourceTurn"), store.context);
        if (!command.user() || ChatTurn.sensitive(command.text()) || store.handoff(command.text()))
            throw new IllegalArgumentException("MEMORY_USER_TURN_REQUIRED");
        if ("edit".equals(p.getString("action")) && !command.text().contains(p.getString("text")))
            throw new IllegalArgumentException("MEMORY_USER_QUOTE_REQUIRED");
        String operation = command.digest();
        SQLiteDatabase db = store.getWritableDatabase();
        db.beginTransaction();
        try {
            if (!exists("operation=?", operation)) {
                detachCapture(db, operation);
                long now = store.now();
                db.execSQL("INSERT INTO explicit_memory(id,operation,turn_key,revision,allowed,source,created,modified)"
                        + " VALUES(?,?,?,1,0,'taku-chat',?,?)", new Object[]{
                        "m-" + UUID.randomUUID(), operation, command.key(), now, now});
            }
            JSONObject receipt = manage(p, false);
            db.setTransactionSuccessful();
            return receipt;
        } finally {
            db.endTransaction();
        }
    }

    private JSONObject save(String operation, String turn, String text, boolean allow) throws Exception {
        SQLiteDatabase db = store.getWritableDatabase();
        JSONObject receipt;
        db.beginTransaction();
        try {
            try (Cursor c = db.rawQuery("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE operation=?",
                    new String[]{operation})) {
                if (c.moveToFirst()) {
                    if (c.isNull(2)) throw new IllegalStateException("MEMORY_FORGOTTEN");
                    if (!text.equals(c.getString(2)) || allow != (c.getInt(3) == 1))
                        throw new IllegalStateException("MEMORY_ALREADY_CHANGED");
                    receipt = item(c, false).put("created", false);
                    db.setTransactionSuccessful();
                    return receipt;
                }
            }

            long at = store.now();
            String id = "m-" + UUID.randomUUID();
            if (turn != null) {
                detachCapture(db, operation);
            }

            ContentValues values = new ContentValues();
            values.put("id", id);
            values.put("operation", operation);
            values.put("turn_key", turn);
            values.put("body", text);
            values.put("source", turn == null ? "manual" : "taku-chat");
            values.put("created", at);
            values.put("modified", at);
            values.put("revision", 1);
            values.put("allowed", allow);
            db.insertOrThrow(TABLE, null, values);
            receipt = get(id, true, false).put("created", true);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        store.changed();
        return receipt;
    }

    private static JSONObject item(Cursor c, boolean includeText) throws Exception {
        JSONObject o = new JSONObject().put("id", c.getString(0)).put("revision", c.getInt(1))
                .put("kind", "explicit").put("allowUse", c.getInt(3) == 1)
                .put("source", c.getString(4)).put("first_seen", c.getLong(5))
                .put("updatedAt", c.getLong(6)).put("seenAt", MemoryStore.localTime(c.getLong(5)));
        if (includeText) o.put("body", c.getString(2)).put("speaker", "user");
        return o;
    }

    JSONObject get(String id, boolean local, boolean includeText) throws Exception {
        try (Cursor c = store.getReadableDatabase().rawQuery("SELECT " + COLUMNS + " FROM " + TABLE
                + " WHERE id=? AND body IS NOT NULL" + (local ? "" : " AND allowed=1"), new String[]{id})) {
            if (!c.moveToFirst()) throw new IllegalArgumentException(store.context.getString(R.string.error_memory_not_found));
            return item(c, includeText);
        }
    }

    JSONArray list(boolean local, String query, Recall.Scope scope, int limit, int offset) throws Exception {
        if (query.length() > 500) throw new IllegalArgumentException(store.context.getString(R.string.error_query_too_long));
        List<String> args = new ArrayList<>(List.of(Long.toString(scope.from), Long.toString(scope.to)));
        StringBuilder where = new StringBuilder("body IS NOT NULL AND created BETWEEN ? AND ?");
        if (!local) where.append(" AND allowed=1");
        for (String term : SearchTerms.forQuery(query)) {
            where.append(" AND instr(lower(body),?)>0");
            args.add(term.toLowerCase(Locale.ROOT));
        }
        args.add(Integer.toString(limit));
        args.add(Integer.toString(offset));
        JSONArray result = new JSONArray();
        try (Cursor c = store.getReadableDatabase().rawQuery("SELECT " + COLUMNS + " FROM " + TABLE
                + " WHERE " + where + " ORDER BY modified DESC,rowid DESC LIMIT ? OFFSET ?",
                args.toArray(new String[0]))) {
            while (c.moveToNext()) result.put(item(c, true));
        }
        return result;
    }

    JSONObject manage(JSONObject p, boolean local) throws Exception {
        String id = p.getString("id");
        JSONObject current = get(id, local, false);
        int revision = p.getInt("revision");
        if (current.getInt("revision") != revision)
            throw new IllegalStateException(store.context.getString(R.string.error_memory_changed));
        ContentValues fields = new ContentValues();
        String action = p.getString("action");
        switch (action) {
            case "edit" -> fields.put("body", checked(p.getString("text")));
            case "use" -> {
                boolean allow = p.getBoolean("allowUse");
                if (allow && !local) throw new SecurityException("MEMORY_USER_CONFIRMATION_REQUIRED");
                fields.put("allowed", allow);
            }
            case "forget" -> {
                fields.putNull("body");
                fields.put("allowed", false);
            }
            default -> throw new IllegalArgumentException("INVALID_MEMORY_ACTION");
        }
        fields.put("revision", revision + 1);
        fields.put("modified", store.now());
        store.getWritableDatabase().update(TABLE, fields, "id=?", new String[]{id});
        store.markRevoked();
        store.changed();
        return action.equals("forget") ? new JSONObject().put("id", id)
                .put("revision", revision + 1).put("forgotten", true) : get(id, true, false);
    }

    void revokeAll() {
        if (!shared()) return;
        store.getWritableDatabase().execSQL("UPDATE explicit_memory SET allowed=0,revision=revision+1,modified=? "
                + "WHERE allowed=1", new Object[]{store.now()});
        store.markRevoked();
        store.changed();
    }

    void expire(long cutoff) {
        ContentValues values = new ContentValues();
        values.putNull("body");
        values.put("allowed", false);
        values.put("modified", store.now());
        if (store.getWritableDatabase().update(TABLE, values, "created<? AND body IS NOT NULL",
                new String[]{Long.toString(cutoff)}) > 0) store.markRevoked();
    }
}
