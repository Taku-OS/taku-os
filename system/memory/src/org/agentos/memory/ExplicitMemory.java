package org.agentos.memory;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import org.agentos.notebook.NotebookStore;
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
    private static final String SELECT = "SELECT " + COLUMNS + ScheduleMemory.TIME_COLUMNS
            + ",note_id,note_revision FROM " + ScheduleMemory.WITH_TIME
            + " LEFT JOIN note_evidence ON explicit_id=id";
    private final MemoryStore store;
    private long lastCatalog = -1;
    private boolean notesAvailable = true;

    boolean notesAvailable() { return notesAvailable; }

    // Keep both the grant and its link during an outage. The same exclusion is
    // used for direct reads, lexical results, counts and vector candidates.
    String verified(String id) {
        return notesAvailable ? "" : " AND " + id + " NOT IN (SELECT explicit_id FROM note_evidence)";
    }

    record Note(String id, int revision) {}

    ExplicitMemory(MemoryStore store) { this.store = store; }

    static void open(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS explicit_memory("
                + "id TEXT PRIMARY KEY, operation TEXT NOT NULL UNIQUE, turn_key TEXT, "
                + "revision INTEGER NOT NULL, body TEXT, allowed INTEGER NOT NULL, "
                + "source TEXT NOT NULL, created INTEGER NOT NULL, modified INTEGER NOT NULL)");
        ScheduleMemory.open(db);
        db.execSQL("CREATE TABLE IF NOT EXISTS note_evidence(explicit_id TEXT PRIMARY KEY,"
                + "note_id TEXT NOT NULL,note_revision INTEGER NOT NULL)");
        db.execSQL("CREATE TRIGGER IF NOT EXISTS clear_note_evidence AFTER UPDATE OF body ON explicit_memory"
                + " BEGIN DELETE FROM note_evidence WHERE explicit_id=OLD.id; END");
        db.execSQL("CREATE INDEX IF NOT EXISTS explicit_by_turn ON explicit_memory(turn_key)");
        db.execSQL("CREATE TABLE IF NOT EXISTS explicit_captures(utterance TEXT PRIMARY KEY,turn_key TEXT NOT NULL)");
        db.execSQL("CREATE INDEX IF NOT EXISTS explicit_reply ON explicit_captures(turn_key)");
    }

    // A link authorizes a specific excerpt of a particular revision. Never
    // silently replace it with the new contents or grant access to the whole note.
    void reconcileNotes() {
        long generation = NotebookStore.generation();
        if (notesAvailable && generation == lastCatalog) return;
        var links = new java.util.HashMap<String,Note>();
        SQLiteDatabase db = store.getWritableDatabase();
        try (Cursor rows = db.rawQuery("SELECT explicit_id,note_id,note_revision FROM note_evidence",null)) {
            while (rows.moveToNext()) links.put(rows.getString(0),new Note(rows.getString(1),rows.getInt(2)));
        }
        if (!links.isEmpty()) {
            try {
                var current = new NotebookStore(store.context).noteRevisions(
                        links.values().stream().map(Note::id).distinct().toList());
                links.values().removeIf(note -> current.getOrDefault(note.id,0)==note.revision);
            } catch (java.io.IOException error) {
                notesAvailable = false;
                return; // Leave the generation unconsumed for the next read.
            }
        }
        if (!links.isEmpty()) {
            db.beginTransaction();
            try {
                for (String id : links.keySet())
                    db.execSQL("UPDATE explicit_memory SET body=NULL,allowed=0,modified=?,revision=revision+1 WHERE id=?",
                            new Object[]{store.now(),id});
                store.markRevoked();
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
            store.changed();
        }
        notesAvailable = true;
        lastCatalog = generation;
    }

    // Keep only the operation and turn identities after forgetting. An old retry or a
    // delayed assistant reply must never turn a removed or private item back into evidence.
    boolean owns(ChatTurn turn, String digest) {
        String column = turn.user() ? "utterance" : "turn_key";
        String value = turn.user() ? digest : turn.key();
        try (Cursor c = store.getReadableDatabase().rawQuery(
                "SELECT 1 FROM explicit_captures WHERE " + column + "=? LIMIT 1", new String[]{value})) {
            if (c.moveToFirst()) return true;
        }
        // Earlier builds used a whole-message operation for both ownership and replay.
        return exists(turn.user() ? "operation=?" : "turn_key=?", value);
    }

    private boolean exists(String where, String... values) {
        try (Cursor c = store.getReadableDatabase().rawQuery(
                "SELECT 1 FROM explicit_memory WHERE " + where + " LIMIT 1", values)) {
            return c.moveToFirst();
        }
    }

    boolean shared() {
        return exists("allowed=?" + verified("id"), "1");
    }

    private String checked(String raw) {
        String text = raw.strip();
        if (text.isEmpty() || text.length() > MAX_TEXT || text.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException(store.context.getString(R.string.error_invalid_content));
        if (ChatTurn.sensitive(text) || store.handoff(text))
            throw new IllegalArgumentException(store.context.getString(R.string.explicit_sensitive));
        return text;
    }

    // Match the original words shown on the card. ChatTurn normalizes whitespace
    // for automatic capture, which must not change the approved quote or its offsets.
    private static int quoteStart(JSONObject source, String quote) throws Exception {
        String raw = source.getString("text");
        int start = raw.indexOf(quote);
        if (start < 0 || raw.length() > 8000)
            throw new IllegalArgumentException("MEMORY_USER_QUOTE_REQUIRED");
        return start;
    }

    JSONObject fromTurn(JSONObject p) throws Exception {
        ChatTurn turn = ChatTurn.read(p, store.context);
        String text = checked(p.getString("quote"));
        if (!turn.user() || ChatTurn.sensitive(turn.text()) || store.handoff(turn.text()))
            throw new IllegalArgumentException("MEMORY_USER_QUOTE_REQUIRED");
        int start = quoteStart(p, text);
        String utterance = turn.digest();
        String operation = utterance + ":" + start + ":" + text.length();
        // Pre-span receipts have no original offsets. Never revive a forgotten
        // legacy entry or silently replace its current revision on retry.
        if (exists("operation=? AND (body IS NULL OR revision>1 OR body=?)", utterance, text))
            operation = utterance;
        return save(operation, turn, utterance, text, p.getBoolean("allowUse"),
                p.has("schedule") ? ScheduleMemory.Slot.parse(p.getJSONObject("schedule")) : null);
    }

    JSONObject agent(JSONObject input) throws Exception {
        String key=input.getString("operationId");
        if(key.isBlank() || key.length()>128)throw new IllegalArgumentException("INVALID_OPERATION_ID");
        return save("agent:"+key,null,null,checked(input.getString("text")),true,null);
    }

    JSONObject manual(String operation, String text, boolean allowUse) throws Exception {
        if (operation.isBlank() || operation.length() > 128) throw new IllegalArgumentException("INVALID_OPERATION_ID");
        return save("manual:" + operation, null, null, checked(text), allowUse, null);
    }

    // The automatic recorder can arrive before or after confirmation. Match one
    // utterance, not every steer sharing its turn, and invalidate derived data.
    private void claimCapture(SQLiteDatabase db, ChatTurn turn, String operation) throws Exception {
        if (owns(turn, operation)) return;
        String rawId = null;
        try (Cursor c = db.rawQuery("SELECT id,revision FROM memories WHERE digest=?", new String[]{operation})) {
            if (c.moveToFirst()) {
                if (c.getInt(1) != 1) throw new IllegalStateException("MEMORY_ALREADY_CHANGED");
                rawId = c.getString(0);
            }
        }
        if (rawId != null) store.remove(rawId, MemoryStore.Removal.PROMOTED);
        else if (android.database.DatabaseUtils.longForQuery(db,
                "SELECT count(*) FROM forgotten WHERE digest=?", new String[]{operation}) > 0)
            throw new IllegalStateException("MEMORY_FORGOTTEN");
        db.execSQL("INSERT INTO explicit_captures(utterance,turn_key) VALUES(?,?)",
                new Object[]{operation, turn.key()});
    }

    // The command itself can quote a preference the user is withdrawing. Exclude
    // that automatic copy and the reply in exactly the same transaction as the edit.
    JSONObject manageTurn(JSONObject p) throws Exception {
        JSONObject current = get(p.getString("id"), false, true);
        if (!current.getString("body").equals(p.getString("previous")))
            throw new IllegalStateException(store.context.getString(R.string.error_memory_changed));
        JSONObject source = p.getJSONObject("sourceTurn");
        ChatTurn command = ChatTurn.read(source, store.context);
        if (!command.user() || ChatTurn.sensitive(command.text()) || store.handoff(command.text()))
            throw new IllegalArgumentException("MEMORY_USER_TURN_REQUIRED");
        if ("edit".equals(p.getString("action"))) quoteStart(source, checked(p.getString("text")));
        SQLiteDatabase db = store.getWritableDatabase();
        db.beginTransaction();
        try {
            claimCapture(db, command, command.digest());
            ScheduleMemory.Slot correction = "edit".equals(p.getString("action")) && p.has("schedule")
                    ? ScheduleMemory.Slot.parse(p.getJSONObject("schedule")) : null;
            JSONObject receipt = manage(p, false, correction);
            db.setTransactionSuccessful();
            return receipt;
        } finally {
            db.endTransaction();
        }
    }

    JSONObject excerpt(String operation,String text,boolean allow,Note note,boolean agent) throws Exception {
        if(operation.isBlank() || operation.length()>128)throw new IllegalArgumentException("INVALID_OPERATION_ID");
        return save((agent?"agent:":"manual:")+operation,null,null,checked(text),allow,null,note);
    }

    private JSONObject save(String operation, ChatTurn turn, String utterance, String text, boolean allow, ScheduleMemory.Slot slot) throws Exception {
        return save(operation,turn,utterance,text,allow,slot,null);
    }

    private JSONObject save(String operation, ChatTurn turn, String utterance, String text, boolean allow,
                            ScheduleMemory.Slot slot,Note note) throws Exception {
        SQLiteDatabase db = store.getWritableDatabase();
        JSONObject receipt;
        db.beginTransaction();
        try {
            try (Cursor c = db.rawQuery(SELECT + " WHERE operation=?",
                    new String[]{operation})) {
                if (c.moveToFirst()) {
                    if (c.isNull(2)) throw new IllegalStateException("MEMORY_FORGOTTEN");
                    if (!java.util.Objects.equals(note,link(c)) || !text.equals(c.getString(2)) || allow != (c.getInt(3) == 1)
                            || !java.util.Objects.equals(slot, ScheduleMemory.slot(c,7)))
                        throw new IllegalStateException("MEMORY_ALREADY_CHANGED");
                    receipt = item(c, false).put("created", false);
                    db.setTransactionSuccessful();
                    return receipt;
                }
            }

            long at = store.now();
            String id = "m-" + UUID.randomUUID();
            if (turn != null) claimCapture(db, turn, utterance);

            ContentValues values = new ContentValues();
            values.put("id", id);
            values.put("operation", operation);
            values.put("turn_key", turn == null ? null : turn.key());
            values.put("body", text);
            boolean agent=operation.startsWith("agent:");
            String source=turn!=null?"taku-chat":agent?"agent":"manual";
            if(note!=null)source=agent?"agent-note":"note";
            values.put("source",source);
            values.put("created", at);
            values.put("modified", at);
            values.put("revision", 1);
            values.put("allowed", allow);
            db.insertOrThrow(TABLE, null, values);
            if (slot != null) ScheduleMemory.attach(db,id,slot);
            if (note != null) db.execSQL("INSERT INTO note_evidence VALUES(?,?,?)",
                    new Object[]{id,note.id,note.revision});
            receipt = get(id, true, false).put("created", true);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        if (allow) store.immediate.indexLater(receipt.getString("id"));
        store.changed();
        store.decisions.signal();
        return receipt;
    }

    private static Note link(Cursor c) { return c.isNull(10)?null:new Note(c.getString(10),c.getInt(11)); }

    private JSONObject item(Cursor c, boolean includeText) throws Exception {
        JSONObject o = new JSONObject().put("id", c.getString(0)).put("revision", c.getInt(1))
                .put("kind", "explicit").put("allowUse", c.getInt(3) == 1)
                .put("source", c.getString(4)).put("first_seen", c.getLong(5))
                .put("updatedAt", c.getLong(6)).put("seenAt", MemoryStore.localTime(c.getLong(5)));
        ScheduleMemory.Slot slot=ScheduleMemory.slot(c,7);
        if (slot!=null) o.put("schedule",slot.json(store.now()));
        Note note=link(c);
        if(note!=null)o.put("noteId",note.id).put("noteRevision",note.revision);
        if (includeText) o.put("body", c.getString(2)).put("speaker",
                note!=null?"reference":"agent".equals(c.getString(4))?"assistant":"user");
        return o;
    }

    JSONObject get(String id, boolean local, boolean includeText) throws Exception {
        try (Cursor c = store.getReadableDatabase().rawQuery(SELECT
                + " WHERE id=? AND body IS NOT NULL" + verified("id") + (local ? "" : " AND allowed=1"), new String[]{id})) {
            if (!c.moveToFirst()) throw new IllegalArgumentException(store.context.getString(R.string.error_memory_not_found));
            return item(c, includeText);
        }
    }

    JSONArray list(boolean local, String query, Recall.Scope scope, int limit, int offset) throws Exception {
        return list(local, query, scope, limit, offset, false);
    }

    JSONArray list(boolean local, String query, Recall.Scope scope, int limit, int offset, boolean current) throws Exception {
        return list(local,query,scope,limit,offset,current,null);
    }

    record Totals(int shared,int privateCount) {}

    Totals totals() {
        try(Cursor row=store.getReadableDatabase().rawQuery(
                "SELECT count(*),coalesce(sum(allowed),0) FROM explicit_memory WHERE body IS NOT NULL" + verified("id"),null)){
            row.moveToFirst();
            return new Totals(row.getInt(1),row.getInt(0)-row.getInt(1));
        }
    }

    JSONArray list(boolean local,String query,Recall.Scope scope,int limit,int offset,boolean current,Boolean allowed) throws Exception {
        if (query.length() > 500) throw new IllegalArgumentException(store.context.getString(R.string.error_query_too_long));
        List<String> args = new ArrayList<>(List.of(Long.toString(scope.from), Long.toString(scope.to)));
        StringBuilder where = new StringBuilder("body IS NOT NULL AND created BETWEEN ? AND ?");
        where.append(verified("id"));
        if (!local) where.append(" AND allowed=1");
        else if (allowed!=null) where.append(allowed?" AND allowed=1":" AND allowed=0");
        if (current) {
            where.append(ScheduleMemory.CURRENT);
            args.add(Long.toString(store.now()));
        }
        for (String term : SearchTerms.forQuery(query)) {
            where.append(" AND instr(lower(body),?)>0");
            args.add(term.toLowerCase(Locale.ROOT));
        }
        args.add(Integer.toString(limit));
        args.add(Integer.toString(offset));
        JSONArray result = new JSONArray();
        try (Cursor c = store.getReadableDatabase().rawQuery(SELECT
                + " WHERE " + where + " ORDER BY modified DESC,explicit_memory.rowid DESC LIMIT ? OFFSET ?",
                args.toArray(new String[0]))) {
            while (c.moveToNext()) result.put(item(c, true));
        }
        return result;
    }

    JSONObject manage(JSONObject p, boolean local) throws Exception {
        return manage(p,local,null);
    }

    // Broker-confirmed edits and card corrections both replace the slot in the text-edit transaction.
    JSONObject manage(JSONObject p, boolean local, ScheduleMemory.Slot correction) throws Exception {
        String id = p.getString("id");
        String action = p.getString("action");
        JSONObject current = get(id, local, action.equals("edit"));
        int revision = p.getInt("revision");
        if (current.getInt("revision") != revision)
            throw new IllegalStateException(store.context.getString(R.string.error_memory_changed));
        ContentValues fields = new ContentValues();
        switch (action) {
            case "edit" -> {
                String text = checked(p.getString("text"));
                // SQLite fires UPDATE OF body even for identical values. Its triggers
                // detach the source note and remove the confirmed schedule.
                if (text.equals(current.getString("body")) && (correction == null ||
                        current.has("schedule") && correction.equals(ScheduleMemory.Slot.parse(current.getJSONObject("schedule"))))) {
                    return get(id, local, false);
                }
                fields.put("body", text);
                if ("agent".equals(p.optString("editor"))) fields.put("source","agent");
                else if(current.has("noteId") || "agent".equals(current.optString("source")))fields.put("source","manual");
            }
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
        SQLiteDatabase db = store.getWritableDatabase();
        db.beginTransaction();
        try {
            if (action.equals("forget")) store.forgotten.forget(get(id, local, true).getString("body"), id, null);
            db.update(TABLE, fields, "id=?", new String[]{id});
            if (correction != null) ScheduleMemory.attach(db,id,correction);
            store.markRevoked();
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        store.changed();
        store.decisions.signal();
        if (action.equals("forget")) return new JSONObject().put("id", id)
                .put("revision", revision + 1).put("forgotten", true);
        JSONObject receipt = get(id, true, false);
        if (receipt.getBoolean("allowUse")) store.immediate.indexLater(id);
        return receipt;
    }

    int revokeAll() {
        SQLiteDatabase db = store.getWritableDatabase();
        int revoked;
        db.beginTransaction();
        try (var update = db.compileStatement("UPDATE explicit_memory SET allowed=0,revision=revision+1,"
                + "modified=? WHERE allowed=1")) {
            update.bindLong(1, store.now());
            revoked = update.executeUpdateDelete();
            if (revoked > 0) store.markRevoked();
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        if (revoked > 0) { store.changed(); store.decisions.signal(); }
        return revoked;
    }

    void expire(long cutoff) {
        ContentValues values = new ContentValues();
        values.putNull("body");
        values.put("allowed", false);
        values.put("modified", store.now());
        if (store.getWritableDatabase().update(TABLE, values, "created<? AND body IS NOT NULL",
                new String[]{Long.toString(cutoff)}) > 0) { store.markRevoked(); store.decisions.signal(); }
    }
}
